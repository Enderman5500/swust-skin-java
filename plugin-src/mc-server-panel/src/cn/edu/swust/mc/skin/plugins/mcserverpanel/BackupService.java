package cn.edu.swust.mc.skin.plugins.mcserverpanel;

import cn.edu.swust.mc.skin.Web;
import cn.edu.swust.mc.skin.plugin.PluginContext;
import cn.edu.swust.mc.skin.plugin.PluginResponse;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import java.util.zip.Deflater;

import org.apache.commons.compress.archivers.zip.DefaultBackingStoreSupplier;
import org.apache.commons.compress.archivers.zip.ParallelScatterZipCreator;
import org.apache.commons.compress.archivers.zip.Zip64Mode;
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream;
import org.apache.commons.compress.archivers.zip.ZipMethod;
import org.apache.commons.compress.parallel.InputStreamSupplier;

/** 实例自动备份：定时打包实例目录、按留存数量清理并支持下载。 */
final class BackupService {
    static final List<Integer> INTERVALS = List.of(30, 60, 180, 360, 720, 1440, 4320, 10080, 21600, 43200);
    static final int DEFAULT_INTERVAL = 1440;
    static final int DEFAULT_RETENTION = 3;
    static final int MAX_RETENTION = 10;
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
            .withZone(ZoneId.systemDefault());

    private final PluginContext context;
    private final InstanceStore store;
    private final Path backupsDir;
    private final ScheduledExecutorService scheduler;
    private final Set<String> active = ConcurrentHashMap.newKeySet();

    BackupService(PluginContext context, InstanceStore store) throws IOException {
        this.context = context;
        this.store = store;
        this.backupsDir = context.dataDir().resolve("backups").normalize();
        Files.createDirectories(backupsDir);
        this.scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "mc-server-panel-backup");
            thread.setDaemon(true);
            return thread;
        });
    }

    void start() {
        scheduler.scheduleWithFixedDelay(this::tick, 15, 30, TimeUnit.SECONDS);
    }

    void shutdown() {
        scheduler.shutdownNow();
    }

    Map<String, Object> settings(InstanceStore.Instance instance) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("enabled", instance.backupEnabled);
        data.put("intervalMinutes", instance.backupIntervalMinutes);
        data.put("retention", instance.backupRetention);
        data.put("lastAt", instance.backupLastAt);
        data.put("nextAt", instance.backupNextAt);
        data.put("running", active.contains(instance.id()));
        data.put("maxRetention", MAX_RETENTION);
        data.put("defaultRetention", DEFAULT_RETENTION);
        List<Map<String, Object>> intervals = new ArrayList<>();
        for (int minutes : INTERVALS) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("minutes", minutes);
            item.put("label", intervalLabel(minutes));
            intervals.add(item);
        }
        data.put("intervals", intervals);
        return data;
    }

    Map<String, Object> view(InstanceStore.Instance instance) {
        Map<String, Object> data = settings(instance);
        data.put("items", list(instance));
        data.put("directory", backupDir(instance).toString());
        return data;
    }

    Map<String, Object> update(InstanceStore.Instance instance, Map<String, Object> body) throws IOException {
        int interval = instance.backupIntervalMinutes;
        if (body.containsKey("intervalMinutes")) {
            interval = number(body.get("intervalMinutes"), interval);
            if (!INTERVALS.contains(interval)) throw Web.badRequest("备份间隔不合法");
        }
        int retention = instance.backupRetention;
        if (body.containsKey("retention")) {
            retention = number(body.get("retention"), retention);
            if (retention < 1 || retention > MAX_RETENTION) {
                throw Web.badRequest("备份留存数量需在 1–" + MAX_RETENTION + " 之间");
            }
        }
        boolean enabled = body.containsKey("enabled")
                ? Boolean.parseBoolean(String.valueOf(body.get("enabled")))
                : instance.backupEnabled;

        boolean wasEnabled = instance.backupEnabled;
        int oldInterval = instance.backupIntervalMinutes;
        instance.backupEnabled = enabled;
        instance.backupIntervalMinutes = interval;
        instance.backupRetention = retention;
        if (!enabled) {
            instance.backupNextAt = "";
        } else if (!wasEnabled || interval != oldInterval || parse(instance.backupNextAt) == null) {
            instance.backupNextAt = Instant.now().plusSeconds(interval * 60L).toString();
        }
        store.save(instance);
        cleanup(instance);
        return view(instance);
    }

    Map<String, Object> run(InstanceStore.Instance instance) throws IOException {
        if (!active.add(instance.id())) {
            throw Web.conflict("该实例的备份正在进行中，请稍后再试");
        }
        Path temp = null;
        try {
            Path dir = backupDir(instance);
            Files.createDirectories(dir);
            Instant started = Instant.now();
            String name = fileName(dir, started);
            temp = dir.resolve("." + name + ".tmp");
            long zipped = zip(store.dir(instance), temp);
            Path target = dir.resolve(name);
            try {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (Exception e) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
            temp = null;
            // 备份期间用户可能改过名称、启动参数或备份设置：先取最新元数据再写回，
            // 避免用备份开始前的旧实例对象覆盖这些改动。
            InstanceStore.Instance fresh = store.find(instance.id());
            if (fresh != null) {
                fresh.backupLastAt = started.toString();
                if (fresh.backupEnabled) {
                    fresh.backupNextAt = Instant.now()
                            .plusSeconds(fresh.backupIntervalMinutes * 60L).toString();
                }
                store.save(fresh);
                instance.backupEnabled = fresh.backupEnabled;
                instance.backupIntervalMinutes = fresh.backupIntervalMinutes;
                instance.backupRetention = fresh.backupRetention;
                instance.backupLastAt = fresh.backupLastAt;
                instance.backupNextAt = fresh.backupNextAt;
            }
            cleanup(instance);

            Map<String, Object> data = new LinkedHashMap<>(metadata(target));
            data.put("sourceBytes", zipped);
            context.info("实例 " + instance.name() + " 备份完成：" + name + "（" + zipped + " 字节）");
            return data;
        } catch (UncheckedIOException e) {
            throw e.getCause() == null ? new IOException("打包实例文件失败", e) : e.getCause();
        } finally {
            if (temp != null) {
                try {
                    Files.deleteIfExists(temp);
                } catch (IOException ignored) {
                    // 临时文件清理失败不影响备份结果
                }
            }
            active.remove(instance.id());
        }
    }

    PluginResponse download(InstanceStore.Instance instance, String name) throws IOException {
        String fileName = name == null ? "" : name.trim();
        if (fileName.isEmpty() || fileName.contains("/") || fileName.contains("\\")
                || fileName.contains("..") || !fileName.toLowerCase().endsWith(".zip")) {
            throw Web.badRequest("备份文件名不合法");
        }
        Path dir = backupDir(instance);
        Path file = dir.resolve(fileName).normalize();
        if (!file.startsWith(dir) || !Files.isRegularFile(file)) throw Web.notFound("备份文件不存在");
        long size = Files.size(file);
        String etag = "\"" + size + "-" + Files.getLastModifiedTime(file).toMillis() + "\"";
        return PluginResponse.file(file, "application/zip", etag, "no-store");
    }

    void deleteAll(String instanceId) throws IOException {
        InstanceStore.deleteRecursive(backupDir(instanceId));
    }

    private void tick() {
        try {
            Instant now = Instant.now();
            for (InstanceStore.Instance instance : store.list()) {
                if (!instance.backupEnabled) continue;
                Instant next = parse(instance.backupNextAt);
                if (next == null) {
                    instance.backupNextAt = now.plusSeconds(instance.backupIntervalMinutes * 60L).toString();
                    store.save(instance);
                    continue;
                }
                if (now.isBefore(next)) continue;
                try {
                    run(instance);
                } catch (Exception e) {
                    context.error("实例 " + instance.name() + " 自动备份失败", e);
                    InstanceStore.Instance fresh = store.find(instance.id());
                    if (fresh != null && fresh.backupEnabled) {
                        fresh.backupNextAt = Instant.now().plusSeconds(300).toString();
                        try {
                            store.save(fresh);
                        } catch (IOException saveError) {
                            context.error("自动备份重试时间保存失败", saveError);
                        }
                    }
                }
            }
        } catch (Exception e) {
            context.error("自动备份调度失败", e);
        }
    }

    private List<Map<String, Object>> list(InstanceStore.Instance instance) {
        Path dir = backupDir(instance);
        List<Path> files = new ArrayList<>();
        if (Files.isDirectory(dir)) {
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, "*.zip")) {
                for (Path path : stream) {
                    if (Files.isRegularFile(path)) files.add(path);
                }
            } catch (IOException e) {
                context.warn("读取实例备份列表失败：" + e.getMessage());
            }
        }
        files.sort(Comparator.comparingLong(BackupService::modified).reversed()
                .thenComparing(path -> path.getFileName().toString(), Comparator.reverseOrder()));
        List<Map<String, Object>> items = new ArrayList<>();
        for (Path path : files) {
            items.add(metadata(path));
        }
        return items;
    }

    private void cleanup(InstanceStore.Instance instance) {
        Path dir = backupDir(instance);
        if (!Files.isDirectory(dir)) return;
        List<Path> files = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, "*.zip")) {
            for (Path path : stream) {
                if (Files.isRegularFile(path)) files.add(path);
            }
        } catch (IOException e) {
            context.warn("清理实例备份失败：" + e.getMessage());
            return;
        }
        files.sort(Comparator.comparingLong(BackupService::modified).reversed()
                .thenComparing(path -> path.getFileName().toString(), Comparator.reverseOrder()));
        for (int index = instance.backupRetention; index < files.size(); index++) {
            try {
                Files.deleteIfExists(files.get(index));
            } catch (IOException e) {
                context.warn("删除过期备份失败：" + files.get(index).getFileName() + "：" + e.getMessage());
            }
        }
    }

    private long zip(Path source, Path target) throws IOException {
        if (!Files.isDirectory(source)) throw Web.notFound("实例目录不存在");
        long sourceBytes = 0;

        // ZIP 的 deflate 是单线程的。Commons Compress 的 ParallelScatterZipCreator
        // 会把每个文件独立压缩到临时文件，最后按顺序汇总成标准 zip，从而吃满多核。
        int workers = Math.max(1, Math.min(8, Runtime.getRuntime().availableProcessors() - 2));
        ExecutorService executor = Executors.newFixedThreadPool(workers, runnable -> {
            Thread thread = new Thread(runnable, "mc-server-panel-zip");
            thread.setDaemon(true);
            return thread;
        });
        Path tempDir = Files.createTempDirectory(target.getParent(), ".parallel-");
        try (OutputStream fileOut = Files.newOutputStream(target);
             ZipArchiveOutputStream zip = new ZipArchiveOutputStream(fileOut)) {
            zip.setEncoding(StandardCharsets.UTF_8.name());
            zip.setUseZip64(Zip64Mode.AsNeeded);
            ParallelScatterZipCreator scatter = new ParallelScatterZipCreator(
                    executor,
                    new DefaultBackingStoreSupplier(tempDir),
                    Deflater.DEFAULT_COMPRESSION);

            try (Stream<Path> stream = Files.walk(source)) {
                for (Path path : (Iterable<Path>) stream::iterator) {
                    if (path.equals(source) || Files.isSymbolicLink(path)) continue;
                    String name = source.relativize(path).toString().replace('\\', '/');
                    if (name.isEmpty()) continue;
                    if (Files.isDirectory(path)) {
                        ZipArchiveEntry entry = new ZipArchiveEntry(name.endsWith("/") ? name : name + "/");
                        entry.setMethod(ZipMethod.DEFLATED.getCode());
                        entry.setTime(Files.getLastModifiedTime(path).toMillis());
                        scatter.addArchiveEntry(entry, InputStream::nullInputStream);
                        continue;
                    }
                    if (!Files.isRegularFile(path)) continue;
                    long size = Files.size(path);
                    ZipArchiveEntry entry = new ZipArchiveEntry(name);
                    entry.setMethod(ZipMethod.DEFLATED.getCode());
                    entry.setTime(Files.getLastModifiedTime(path).toMillis());
                    InputStreamSupplier input = () -> {
                        try {
                            return Files.newInputStream(path);
                        } catch (IOException e) {
                            throw new UncheckedIOException(e);
                        }
                    };
                    scatter.addArchiveEntry(entry, input);
                    sourceBytes += size;
                }
            }

            try {
                scatter.writeTo(zip);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("备份压缩被中断", e);
            } catch (ExecutionException e) {
                Throwable cause = e.getCause();
                if (cause instanceof UncheckedIOException uio) {
                    Throwable nested = uio.getCause();
                    if (nested instanceof IOException io2) throw io2;
                    if (nested instanceof RuntimeException runtime) throw runtime;
                    throw new IOException("并行压缩失败", nested == null ? uio : nested);
                }
                if (cause instanceof IOException io) throw io;
                throw new IOException("并行压缩失败", cause);
            }
        } finally {
            executor.shutdownNow();
            try (Stream<Path> paths = Files.walk(tempDir)) {
                paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                    try {
                        Files.deleteIfExists(path);
                    } catch (IOException ignored) {
                        // 临时文件清理失败不影响备份结果
                    }
                });
            } catch (IOException ignored) {
                // 同上
            }
        }
        return sourceBytes;
    }

    private String fileName(Path dir, Instant started) {
        String base = "backup-" + STAMP.format(started);
        String name = base + ".zip";
        int suffix = 2;
        while (Files.exists(dir.resolve(name))) {
            name = base + "-" + suffix + ".zip";
            suffix++;
        }
        return name;
    }

    private Map<String, Object> metadata(Path file) {
        Map<String, Object> item = new LinkedHashMap<>();
        long modified = modified(file);
        item.put("name", file.getFileName().toString());
        item.put("size", size(file));
        item.put("createdAt", Instant.ofEpochMilli(modified).toString());
        return item;
    }

    private Path backupDir(InstanceStore.Instance instance) {
        return backupDir(instance.id());
    }

    private Path backupDir(String instanceId) {
        Path dir = backupsDir.resolve(instanceId == null ? "" : instanceId).normalize();
        if (!dir.startsWith(backupsDir)) throw new IllegalArgumentException("实例 ID 不合法");
        return dir;
    }

    private static long modified(Path path) {
        try {
            return Files.getLastModifiedTime(path).toMillis();
        } catch (IOException e) {
            return 0;
        }
    }

    private static long size(Path path) {
        try {
            return Files.size(path);
        } catch (IOException e) {
            return 0;
        }
    }

    private static Instant parse(String value) {
        if (value == null || value.isBlank()) return null;
        try {
            return Instant.parse(value);
        } catch (Exception e) {
            return null;
        }
    }

    static int normalizeInterval(int minutes) {
        return INTERVALS.contains(minutes) ? minutes : DEFAULT_INTERVAL;
    }

    static int normalizeRetention(int retention) {
        if (retention < 1) return DEFAULT_RETENTION;
        return Math.min(retention, MAX_RETENTION);
    }

    static String intervalLabel(int minutes) {
        return switch (minutes) {
            case 30 -> "30 分钟";
            case 60 -> "1 小时";
            case 180 -> "3 小时";
            case 360 -> "6 小时";
            case 720 -> "12 小时";
            case 1440 -> "1 天";
            case 4320 -> "3 天";
            case 10080 -> "7 天";
            case 21600 -> "15 天";
            case 43200 -> "1 个月（30 天）";
            default -> minutes + " 分钟";
        };
    }

    private static int number(Object value, int fallback) {
        if (value instanceof Number number) return number.intValue();
        try {
            return Integer.parseInt(String.valueOf(value));
        } catch (Exception e) {
            return fallback;
        }
    }
}
