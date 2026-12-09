package cn.edu.swust.mc.skin.plugins.mcserverpanel;

import cn.edu.swust.mc.skin.Json;
import cn.edu.swust.mc.skin.plugin.PluginContext;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** 自动识别、手动添加和下载 Java 运行时。 */
final class JavaManager {
    private static final Pattern VERSION = Pattern.compile("version\\s+\"?([^\"\\s]+)", Pattern.CASE_INSENSITIVE);
    private static final List<Integer> DOWNLOAD_VERSIONS = List.of(8, 11, 17, 21, 25);

    private final PluginContext context;
    private final Path dataDir;
    private final Path javaDir;
    private final Path manualFile;
    private final Map<String, Job> jobs = new ConcurrentHashMap<>();
    private final HttpClient http = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.ALWAYS)
            .connectTimeout(Duration.ofSeconds(20))
            .build();
    private volatile List<Map<String, Object>> cache;
    private volatile long cacheAt;

    JavaManager(PluginContext context) throws IOException {
        this.context = context;
        this.dataDir = context.dataDir();
        this.javaDir = dataDir.resolve("java");
        this.manualFile = dataDir.resolve("java-paths.json");
        Files.createDirectories(javaDir);
    }

    synchronized List<Map<String, Object>> detect(boolean refresh) {
        long now = System.currentTimeMillis();
        if (!refresh && cache != null && now - cacheAt < 30_000) return cache;
        Map<String, JavaInfo> found = new LinkedHashMap<>();
        add(found, System.getProperty("java.home"), "站点运行时");
        add(found, System.getenv("JAVA_HOME"), "JAVA_HOME");
        add(found, "/opt/swust-skin/runtime", "站点运行时");
        add(found, "/usr/lib/jvm", "系统 JVM");
        add(found, "/usr/java", "系统 JVM");
        for (String path : pathJava()) add(found, path, "系统 PATH");
        for (String path : manualPaths()) add(found, path, "手动添加");
        if (Files.isDirectory(javaDir)) {
            try (var stream = Files.walk(javaDir, 5)) {
                stream.filter(path -> path.getFileName().toString().equals("java")
                                || path.getFileName().toString().equals("java.exe"))
                        .filter(Files::isRegularFile)
                        .forEach(path -> add(found, path.toString(), "面板下载"));
            } catch (IOException ignored) {
            }
        }
        List<JavaInfo> infos = new ArrayList<>(found.values());
        infos.sort(Comparator.comparingInt(JavaInfo::major).reversed()
                .thenComparing(JavaInfo::path));
        List<Map<String, Object>> result = new ArrayList<>();
        for (int i = 0; i < infos.size(); i++) {
            JavaInfo info = infos.get(i);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("path", info.path());
            item.put("version", info.version());
            item.put("major", info.major());
            item.put("source", info.source());
            item.put("default", i == 0);
            result.add(item);
        }
        cache = result;
        cacheAt = now;
        return cache;
    }

    Map<String, Object> overview() {
        List<Map<String, Object>> items = detect(true);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("items", items);
        data.put("defaultPath", defaultPath());
        Map<String, Object> versions = new LinkedHashMap<>();
        for (int version : DOWNLOAD_VERSIONS) {
            versions.put(String.valueOf(version), items.stream()
                    .anyMatch(item -> ((Number) item.get("major")).intValue() == version));
        }
        data.put("versions", versions);
        data.put("platform", platform());
        return data;
    }

    String defaultPath() {
        List<Map<String, Object>> items = detect(false);
        for (Map<String, Object> item : items) {
            if (Boolean.TRUE.equals(item.get("default"))) return String.valueOf(item.get("path"));
        }
        return "";
    }

    synchronized Map<String, Object> addManual(String pathText) throws IOException {
        if (pathText == null || pathText.isBlank()) throw new IllegalArgumentException("请填写 Java 路径");
        Path path = Path.of(pathText.trim());
        if (!path.isAbsolute()) throw new IllegalArgumentException("请填写绝对路径");
        if (!Files.isRegularFile(path) || !Files.isExecutable(path)) {
            throw new IllegalArgumentException("文件不存在或不可执行：" + path);
        }
        JavaInfo info = inspect(path.toString(), "手动添加");
        if (info == null) throw new IllegalArgumentException("无法识别该 Java 版本");
        Set<String> paths = new LinkedHashSet<>(manualPaths());
        paths.add(path.toString());
        writeManual(paths);
        return info.toMap();
    }

    synchronized void removeManual(String pathText) throws IOException {
        Set<String> paths = new LinkedHashSet<>(manualPaths());
        paths.remove(pathText);
        writeManual(paths);
    }

    synchronized Map<String, Object> startDownload(String versionText) throws IOException {
        int version;
        try {
            version = Integer.parseInt(versionText);
        } catch (Exception e) {
            throw new IllegalArgumentException("Java 版本不合法");
        }
        if (!DOWNLOAD_VERSIONS.contains(version)) {
            throw new IllegalArgumentException("仅支持下载 Java 8 / 11 / 17 / 21 / 25");
        }
        String id = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        Job job = new Job(id, version);
        jobs.put(id, job);
        Thread.ofVirtual().name("java-download-" + version).start(() -> runDownload(job));
        Map<String, Object> result = job.view();
        result.put("supported", DOWNLOAD_VERSIONS);
        return result;
    }

    Map<String, Object> job(String id) {
        Job job = jobs.get(id);
        if (job == null) throw new IllegalArgumentException("下载任务不存在");
        return job.view();
    }

    private void runDownload(Job job) {
        Path archive = null;
        Path extract = null;
        try {
            job.status = "downloading";
            String platform = platform();
            String arch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT).contains("aarch64")
                    ? "aarch64" : "x64";
            String url = "https://api.adoptium.net/v3/assets/latest/" + job.major
                    + "/hotspot?architecture=" + arch
                    + "&image_type=jre&os=" + platform + "&vendor=eclipse";
            job.message = "正在查询 Adoptium…";
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(30))
                    .header("Accept", "application/json")
                    .GET().build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() != 200) {
                throw new IOException("Adoptium 返回 HTTP " + response.statusCode());
            }
            com.fasterxml.jackson.databind.JsonNode root = Json.MAPPER.readTree(response.body());
            if (!root.isArray() || root.isEmpty()) throw new IOException("没有找到适合当前系统的 Java " + job.major + " 安装包");
            com.fasterxml.jackson.databind.JsonNode pkg = root.get(0).path("binary").path("package");
            String link = pkg.path("link").asText("");
            String name = pkg.path("name").asText("java.tar.gz");
            long size = pkg.path("size").asLong(0);
            if (link.isBlank()) throw new IOException("Adoptium 没有返回下载地址");
            job.total = size;
            job.message = "正在下载 " + name;
            Path downloads = javaDir.resolve(".downloads");
            Files.createDirectories(downloads);
            archive = downloads.resolve(name);
            try {
                downloadWithHttp(link, archive, job);
            } catch (Exception httpError) {
                // 部分服务器运行时的 cacerts 不完整，失败后改用系统 curl（使用系统 CA）。
                job.message = "HTTP 下载失败，改用系统 curl 重试…";
                context.warn("Java HTTP 下载失败，尝试 curl：" + httpError.getMessage());
                Files.deleteIfExists(archive);
                downloadWithCurl(link, archive, job);
            }
            job.downloaded = Files.size(archive);
            job.status = "extracting";
            job.message = "正在解压 Java " + job.major + "…";
            extract = javaDir.resolve(".extract-" + job.id);
            Files.createDirectories(extract);
            extractArchive(archive, extract);
            Path javaBin = findJavaBin(extract);
            if (javaBin == null) throw new IOException("安装包中未找到 bin/java");
            Path installRoot = javaBin.getParent().getParent();
            Path target = javaDir.resolve("java-" + job.major + "-" + System.currentTimeMillis());
            Files.createDirectories(target.getParent());
            try {
                Files.move(installRoot, target, StandardCopyOption.ATOMIC_MOVE);
            } catch (Exception e) {
                copyDirectory(installRoot, target);
            }
            JavaInfo info = inspect(target.resolve("bin").resolve(isWindows() ? "java.exe" : "java").toString(), "面板下载");
            if (info == null) throw new IOException("安装完成但无法运行 Java");
            job.status = "done";
            job.message = "Java " + info.version() + " 已安装";
            job.path = info.path();
            cache = null;
            context.info("Java " + info.version() + " 下载完成：" + info.path());
        } catch (Exception e) {
            job.status = "error";
            job.message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            context.error("Java 下载失败", e);
        } finally {
            try {
                if (archive != null) Files.deleteIfExists(archive);
                if (extract != null) InstanceStore.deleteRecursive(extract);
            } catch (Exception ignored) {
            }
        }
    }

    private void downloadWithHttp(String link, Path archive, Job job) throws Exception {
        HttpRequest download = HttpRequest.newBuilder(URI.create(link))
                .timeout(Duration.ofMinutes(20))
                .header("User-Agent", "SWUSTMC-MC-Panel/1.0")
                .GET().build();
        HttpResponse<InputStream> stream = http.send(download, HttpResponse.BodyHandlers.ofInputStream());
        if (stream.statusCode() != 200) throw new IOException("下载失败，HTTP " + stream.statusCode());
        try (InputStream input = stream.body();
             java.io.OutputStream output = Files.newOutputStream(archive)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = input.read(buffer)) >= 0) {
                output.write(buffer, 0, read);
                job.downloaded += read;
                if (job.downloaded > 300L * 1024 * 1024) {
                    throw new IOException("Java 安装包超过 300 MB，已中止下载");
                }
            }
        }
    }

    private void downloadWithCurl(String link, Path archive, Job job) throws Exception {
        List<String> command = new ArrayList<>(List.of("curl", "-L", "--fail", "--silent", "--show-error",
                "--connect-timeout", "30", "--max-time", "1200"));
        if (isWindows()) command.add("--ssl-no-revoke");
        command.addAll(List.of("-o", archive.toString(), link));
        ProcessBuilder builder = new ProcessBuilder(command);
        builder.redirectErrorStream(true);
        Process process;
        try {
            process = builder.start();
        } catch (IOException e) {
            throw new IOException("下载失败且未找到系统 curl：" + e.getMessage(), e);
        }
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (!process.waitFor(20, TimeUnit.MINUTES)) {
            process.destroyForcibly();
            throw new IOException("curl 下载超时");
        }
        if (process.exitValue() != 0) {
            throw new IOException("curl 下载失败：" + output.strip());
        }
        job.downloaded = Files.size(archive);
    }

    private void add(Map<String, JavaInfo> found, String candidate, String source) {
        if (candidate == null || candidate.isBlank()) return;
        Path path = Path.of(candidate);
        if (Files.isDirectory(path)) {
            Path bin = path.resolve("bin").resolve(isWindows() ? "java.exe" : "java");
            if (Files.isRegularFile(bin)) addOne(found, bin, source);
            if (!"站点运行时".equals(source) && !"JAVA_HOME".equals(source)) {
                try (var stream = Files.list(path)) {
                    for (Path child : stream.filter(Files::isDirectory).toList()) {
                        Path childBin = child.resolve("bin").resolve(isWindows() ? "java.exe" : "java");
                        if (Files.isRegularFile(childBin)) addOne(found, childBin, source);
                    }
                } catch (Exception ignored) {
                }
            }
            return;
        }
        addOne(found, path, source);
    }

    private void addOne(Map<String, JavaInfo> found, Path path, String source) {
        if (!Files.isRegularFile(path) || !Files.isExecutable(path)) return;
        try {
            String key = path.toRealPath().toString();
            if (found.containsKey(key)) return;
            JavaInfo info = inspect(key, source);
            if (info != null) found.put(key, info);
        } catch (Exception ignored) {
        }
    }

    private JavaInfo inspect(String path, String source) {
        try {
            ProcessBuilder builder = new ProcessBuilder(path, "-version");
            builder.redirectErrorStream(true);
            Process process = builder.start();
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return null;
            }
            if (process.exitValue() != 0) return null;
            Matcher matcher = VERSION.matcher(output);
            if (!matcher.find()) return null;
            String version = matcher.group(1);
            int major = major(version);
            return new JavaInfo(path, version, major, source);
        } catch (Exception e) {
            return null;
        }
    }

    /** 读取某个 Java home 的主版本，用于选择匹配的容器基础镜像。 */
    int majorFor(Path javaHome) {
        if (javaHome == null) return 0;
        Path binary = javaHome.resolve("bin").resolve(isWindows() ? "java.exe" : "java");
        if (!Files.isExecutable(binary)) return 0;
        JavaInfo info = inspect(binary.toString(), "镜像选择");
        return info == null ? 0 : info.major();
    }

    private List<String> pathJava() {
        List<String> result = new ArrayList<>();
        String path = System.getenv("PATH");
        if (path == null) return result;
        for (String part : path.split(java.io.File.pathSeparator)) {
            Path candidate = Path.of(part).resolve(isWindows() ? "java.exe" : "java");
            if (Files.isRegularFile(candidate)) result.add(candidate.toString());
        }
        return result;
    }

    private List<String> manualPaths() {
        List<String> result = new ArrayList<>();
        if (!Files.isRegularFile(manualFile)) return result;
        try {
            Object parsed = Json.MAPPER.readValue(Files.readAllBytes(manualFile), Object.class);
            if (parsed instanceof Map<?, ?> map && map.get("paths") instanceof List<?> list) {
                for (Object item : list) result.add(String.valueOf(item));
            }
        } catch (Exception ignored) {
        }
        return result;
    }

    private void writeManual(Set<String> paths) throws IOException {
        Map<String, Object> root = Map.of("paths", new ArrayList<>(paths));
        Files.write(manualFile, Json.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsBytes(root));
        cache = null;
    }

    private static void extractArchive(Path archive, Path target) throws Exception {
        String name = archive.getFileName().toString().toLowerCase(Locale.ROOT);
        if (name.endsWith(".zip")) {
            try (ZipInputStream zip = new ZipInputStream(Files.newInputStream(archive), StandardCharsets.UTF_8)) {
                ZipEntry entry;
                while ((entry = zip.getNextEntry()) != null) {
                    Path destination = target.resolve(entry.getName()).normalize();
                    if (!destination.startsWith(target)) throw new IOException("压缩包包含越界路径");
                    if (entry.isDirectory()) {
                        Files.createDirectories(destination);
                    } else {
                        Files.createDirectories(destination.getParent());
                        Files.copy(zip, destination, StandardCopyOption.REPLACE_EXISTING);
                    }
                }
            }
            return;
        }
        if (name.endsWith(".tar.gz") || name.endsWith(".tgz")) {
            ProcessBuilder builder = new ProcessBuilder("tar", "-xzf", archive.toString(), "-C", target.toString());
            builder.redirectErrorStream(true);
            Process process = builder.start();
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (!process.waitFor(180, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new IOException("解压超时");
            }
            if (process.exitValue() != 0) throw new IOException("解压失败：" + output.strip());
            return;
        }
        throw new IOException("不支持的 Java 安装包格式：" + name);
    }

    private static Path findJavaBin(Path root) throws IOException {
        try (var stream = Files.walk(root, 6)) {
            return stream.filter(path -> path.getFileName().toString().equals("java")
                            || path.getFileName().toString().equals("java.exe"))
                    .filter(Files::isRegularFile)
                    .filter(path -> path.getParent() != null && "bin".equals(path.getParent().getFileName().toString()))
                    .findFirst().orElse(null);
        }
    }

    private static void copyDirectory(Path source, Path target) throws IOException {
        try (var stream = Files.walk(source)) {
            for (Path path : stream.toList()) {
                Path destination = target.resolve(source.relativize(path).toString());
                if (Files.isDirectory(path)) Files.createDirectories(destination);
                else {
                    Files.createDirectories(destination.getParent());
                    Files.copy(path, destination, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }

    private static int major(String version) {
        try {
            if (version.startsWith("1.")) {
                int dot = version.indexOf('.', 2);
                return Integer.parseInt(dot < 0 ? version.substring(2) : version.substring(2, dot));
            }
            int dot = version.indexOf('.');
            return Integer.parseInt(dot < 0 ? version : version.substring(0, dot));
        } catch (Exception e) {
            return 0;
        }
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    private static String platform() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (os.contains("win")) return "windows";
        if (os.contains("mac") || os.contains("darwin")) return "mac";
        return "linux";
    }

    record JavaInfo(String path, String version, int major, String source) {
        Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("path", path);
            map.put("version", version);
            map.put("major", major);
            map.put("source", source);
            return map;
        }
    }

    private static final class Job {
        final String id;
        final int major;
        final long startedAt = System.currentTimeMillis();
        volatile String status = "queued";
        volatile String message = "等待开始";
        volatile long downloaded;
        volatile long total;
        volatile String path = "";

        Job(String id, int major) {
            this.id = id;
            this.major = major;
        }

        Map<String, Object> view() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("id", id);
            map.put("major", major);
            map.put("status", status);
            map.put("message", message);
            map.put("downloaded", downloaded);
            map.put("total", total);
            map.put("path", path);
            map.put("startedAt", Instant.ofEpochMilli(startedAt).toString());
            map.put("done", "done".equals(status) || "error".equals(status));
            return map;
        }
    }
}
