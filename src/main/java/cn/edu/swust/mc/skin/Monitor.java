package cn.edu.swust.mc.skin;

import com.sun.management.OperatingSystemMXBean;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.lang.management.ManagementFactory;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.FileStore;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.Set;

/**
 * 管理后台服务器监控：CPU、内存、磁盘、温度与基础主机信息。
 *
 * 数据优先从 /proc 与 /sys 读取，非 Linux 环境回退到 JVM/FileStore。
 * 温度传感器只有系统暴露时才显示，不执行外部命令，也不要求 root。
 */
public final class Monitor {
    private static final Object LOCK = new Object();
    private static long[] lastCpuTimes;
    private static long[][] lastCoreTimes;
    private static long lastCpuAt;

    private Monitor() {
    }

    public static void register(App app) {
        app.router.get("/api/admin/monitor", ctx -> {
            Auth.requirePermission(ctx, "system:setting:view");
            ctx.ok(snapshot());
        });
    }

    public static Map<String, Object> snapshot() {
        synchronized (LOCK) {
            Map<String, Object> out = new LinkedHashMap<>();
            Map<String, Object> cpu = cpu();
            out.put("cpu", cpu);
            out.put("memory", memory());
            out.put("disks", disks());
            out.put("temperatures", temperatures());
            out.put("host", host(cpu));
            out.put("generatedAt", Security.isoNow());
            return out;
        }
    }

    private static Map<String, Object> cpu() {
        long total = -1;
        long idle = -1;
        List<long[]> coreTimes = new ArrayList<>();
        for (String line : readLines("/proc/stat")) {
            if (line.startsWith("cpu ")) {
                long[] times = cpuTimes(line);
                if (times != null) {
                    total = times[0];
                    idle = times[1];
                }
            } else if (line.matches("^cpu\\d+\\s.*")) {
                long[] times = cpuTimes(line);
                if (times != null) coreTimes.add(times);
            }
        }

        double usage = -1;
        long now = System.currentTimeMillis();
        if (total >= 0 && idle >= 0) {
            if (lastCpuTimes != null && now - lastCpuAt >= 250) {
                long totalDelta = total - lastCpuTimes[0];
                long idleDelta = idle - lastCpuTimes[1];
                if (totalDelta > 0) {
                    usage = 100.0 * (1.0 - (double) idleDelta / totalDelta);
                }
            }
            lastCpuTimes = new long[]{total, idle};
            lastCpuAt = now;
        }
        if (usage < 0) {
            OperatingSystemMXBean bean = osBean();
            if (bean != null) {
                double load = bean.getCpuLoad();
                if (load >= 0 && load <= 1) usage = load * 100.0;
            }
        }
        usage = clampPercent(usage);

        List<Double> perCore = new ArrayList<>();
        if (!coreTimes.isEmpty()) {
            boolean canCompare = lastCoreTimes != null
                    && lastCoreTimes.length == coreTimes.size()
                    && now - lastCpuAt >= 0;
            for (int i = 0; i < coreTimes.size(); i++) {
                double coreUsage = 0;
                if (canCompare) {
                    long totalDelta = coreTimes.get(i)[0] - lastCoreTimes[i][0];
                    long idleDelta = coreTimes.get(i)[1] - lastCoreTimes[i][1];
                    if (totalDelta > 0) coreUsage = 100.0 * (1.0 - (double) idleDelta / totalDelta);
                }
                perCore.add(round(clampPercent(coreUsage)));
            }
            lastCoreTimes = coreTimes.toArray(new long[0][]);
        }

        if (perCore.isEmpty()) perCore.addAll(windowsPerCore());
        double[] load = loadAverage();
        Map<String, Object> cpu = new LinkedHashMap<>();
        cpu.put("usage", round(usage));
        cpu.put("load1", load[0]);
        cpu.put("load5", load[1]);
        cpu.put("load15", load[2]);
        cpu.put("cores", !perCore.isEmpty()
                ? perCore.size()
                : (coreTimes.isEmpty() ? Runtime.getRuntime().availableProcessors() : coreTimes.size()));
        cpu.put("perCore", perCore);
        cpu.put("model", cpuModel());
        return cpu;
    }

    private static long[] cpuTimes(String line) {
        String[] parts = line.trim().split("\\s+");
        if (parts.length < 5) return null;
        long total = 0;
        for (int i = 1; i <= 8 && i < parts.length; i++) {
            total += parseLong(parts[i]);
        }
        long idle = parseLong(parts[4]) + parseLong(parts[5]);
        return new long[]{total, idle};
    }

    /** Windows 本地开发环境的每核心回退；生产 Linux 不会走到这里。 */
    private static List<Double> windowsPerCore() {
        if (!System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")) {
            return List.of();
        }
        String script = "Get-Counter '\\Processor(*)\\% Processor Time' -ErrorAction SilentlyContinue | "
                + "Select-Object -ExpandProperty CounterSamples | "
                + "ForEach-Object { $_.InstanceName + '=' + [math]::Round($_.CookedValue,1) }";
        Process process = null;
        try {
            process = new ProcessBuilder("powershell.exe", "-NoProfile", "-NonInteractive", "-Command", script)
                    .redirectErrorStream(true)
                    .start();
            if (!process.waitFor(3, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return List.of();
            }
            TreeMap<Integer, Double> values = new TreeMap<>();
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    int eq = line.indexOf('=');
                    if (eq <= 0) continue;
                    String name = line.substring(0, eq).trim();
                    if (!name.matches("\\d+")) continue;
                    try {
                        values.put(Integer.parseInt(name),
                                round(clampPercent(Double.parseDouble(line.substring(eq + 1).trim()))));
                    } catch (Exception ignored) {
                    }
                }
            }
            return new ArrayList<>(values.values());
        } catch (Exception ignored) {
            if (process != null) process.destroyForcibly();
            return List.of();
        }
    }

    private static Map<String, Object> memory() {
        long total = 0;
        long available = 0;
        long swapTotal = 0;
        long swapFree = 0;
        List<String> lines = readLines("/proc/meminfo");
        for (String line : lines) {
            int colon = line.indexOf(':');
            if (colon <= 0) continue;
            String key = line.substring(0, colon);
            String[] parts = line.substring(colon + 1).trim().split("\\s+");
            if (parts.length == 0) continue;
            long kb = parseLong(parts[0]);
            switch (key) {
                case "MemTotal" -> total = kb * 1024L;
                case "MemAvailable" -> available = kb * 1024L;
                case "SwapTotal" -> swapTotal = kb * 1024L;
                case "SwapFree" -> swapFree = kb * 1024L;
                default -> {
                }
            }
        }
        OperatingSystemMXBean bean = osBean();
        if (total <= 0 && bean != null) total = Math.max(0, bean.getTotalMemorySize());
        if (available <= 0 && bean != null) available = Math.max(0, bean.getFreeMemorySize());
        if (total <= 0) {
            Runtime runtime = Runtime.getRuntime();
            total = runtime.totalMemory();
            available = runtime.freeMemory();
        }
        long used = Math.max(0, total - available);
        long swapUsed = Math.max(0, swapTotal - swapFree);
        Map<String, Object> memory = new LinkedHashMap<>();
        memory.put("total", total);
        memory.put("used", used);
        memory.put("available", available);
        memory.put("percent", round(percent(used, total)));
        memory.put("swapTotal", swapTotal);
        memory.put("swapUsed", swapUsed);
        memory.put("swapPercent", round(percent(swapUsed, swapTotal)));
        return memory;
    }

    private static List<Map<String, Object>> disks() {
        List<Map<String, Object>> out = new ArrayList<>();
        Set<String> mounts = new LinkedHashSet<>();
        Set<String> devices = new LinkedHashSet<>();
        if (Files.isReadable(Path.of("/proc/mounts"))) {
            for (String line : readLines("/proc/mounts")) {
                String[] parts = line.trim().split("\\s+");
                if (parts.length < 3) continue;
                String device = unescapeMount(parts[0]);
                String mount = unescapeMount(parts[1]);
                String fs = parts[2].toLowerCase(Locale.ROOT);
                if (!isPhysicalFileSystem(device, fs)) continue;
                if (!devices.add(device)) continue;
                if (!mounts.add(mount)) continue;
                addDisk(out, device, mount, fs);
            }
        }
        if (out.isEmpty()) {
            for (FileStore store : FileSystems.getDefault().getFileStores()) {
                try {
                    long total = store.getTotalSpace();
                    long free = store.getUsableSpace();
                    if (total <= 0) continue;
                    Map<String, Object> disk = new LinkedHashMap<>();
                    disk.put("device", store.name());
                    disk.put("mount", store.name());
                    disk.put("fs", store.type());
                    disk.put("total", total);
                    disk.put("used", total - free);
                    disk.put("free", free);
                    disk.put("percent", round(percent(total - free, total)));
                    out.add(disk);
                } catch (Exception ignored) {
                }
            }
        }
        out.sort(Comparator.comparing(item -> String.valueOf(item.get("mount"))));
        return out;
    }

    private static void addDisk(List<Map<String, Object>> out, String device, String mount, String fs) {
        try {
            File file = new File(mount);
            long total = file.getTotalSpace();
            long free = file.getUsableSpace();
            if (total <= 0) return;
            long used = Math.max(0, total - free);
            Map<String, Object> disk = new LinkedHashMap<>();
            disk.put("device", device);
            disk.put("mount", mount);
            disk.put("fs", fs);
            disk.put("total", total);
            disk.put("used", used);
            disk.put("free", Math.max(0, free));
            disk.put("percent", round(percent(used, total)));
            out.add(disk);
        } catch (Exception ignored) {
        }
    }

    private static boolean isPhysicalFileSystem(String device, String fs) {
        if (device.startsWith("/dev/")) return true;
        if ("zfs".equals(fs)) return true;
        return Set.of("ext2", "ext3", "ext4", "xfs", "btrfs", "f2fs", "vfat", "ntfs", "ntfs3")
                .contains(fs) && !device.equals("none") && !device.equals("tmpfs");
    }

    private static List<Map<String, Object>> temperatures() {
        List<Map<String, Object>> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        Set<String> seenNames = new LinkedHashSet<>();

        Path hwmonRoot = Path.of("/sys/class/hwmon");
        if (Files.isDirectory(hwmonRoot)) {
            try (DirectoryStream<Path> chips = Files.newDirectoryStream(hwmonRoot, "hwmon*")) {
                for (Path chip : chips) {
                    String name = readText(chip.resolve("name")).trim();
                    if (name.isEmpty()) name = chip.getFileName().toString();
                    seenNames.add(name.toLowerCase(Locale.ROOT));
                    try (DirectoryStream<Path> inputs = Files.newDirectoryStream(chip, "temp*_input")) {
                        for (Path input : inputs) {
                            String file = input.getFileName().toString();
                            String index = file.substring(4, file.length() - 6);
                            long raw = parseLong(readText(input).trim());
                            double celsius = raw > 1000 ? raw / 1000.0 : raw;
                            if (raw <= 0 || celsius < -40 || celsius > 150) continue;
                            String label = readText(chip.resolve("temp" + index + "_label")).trim();
                            String display;
                            if ("gigabyte_wmi".equalsIgnoreCase(name)) {
                                display = "主板温度 " + index;
                            } else if ("acpitz".equalsIgnoreCase(name)) {
                                display = "机箱温度";
                            } else {
                                display = name + (label.isEmpty() || label.equalsIgnoreCase(name)
                                        ? " temp" + index : " " + label);
                            }
                            if (!seen.add(display)) continue;
                            out.add(sensor(display, celsius, "hwmon"));
                        }
                    } catch (Exception ignored) {
                    }
                }
            } catch (Exception ignored) {
            }
        }

        Path thermalRoot = Path.of("/sys/class/thermal");
        if (Files.isDirectory(thermalRoot)) {
            try (DirectoryStream<Path> zones = Files.newDirectoryStream(thermalRoot, "thermal_zone*")) {
                for (Path zone : zones) {
                    String type = readText(zone.resolve("type")).trim();
                    long raw = parseLong(readText(zone.resolve("temp")).trim());
                    double celsius = raw > 1000 ? raw / 1000.0 : raw;
                    if (raw <= 0 || celsius < -40 || celsius > 150) continue;
                    if (!type.isEmpty() && seenNames.contains(type.toLowerCase(Locale.ROOT))) continue;
                    String display = type.isEmpty() ? zone.getFileName().toString() : type;
                    if (!seen.add(display)) continue;
                    out.add(sensor(display, celsius, "thermal"));
                }
            } catch (Exception ignored) {
            }
        }

        out.sort(Comparator.comparingInt((Map<String, Object> item) -> temperatureRank(String.valueOf(item.get("label"))))
                .thenComparing(item -> String.valueOf(item.get("label"))));
        if (out.size() > 24) return new ArrayList<>(out.subList(0, 24));
        return out;
    }

    private static int temperatureRank(String label) {
        String value = label.toLowerCase(Locale.ROOT);
        if (value.contains("k10temp") || value.contains("coretemp") || value.contains("cpu")) return 0;
        if (value.contains("nvme") || value.contains("composite")) return 1;
        if (value.contains("acpitz")) return 3;
        return 2;
    }

    private static Map<String, Object> sensor(String label, double celsius, String source) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("label", label);
        item.put("celsius", round(celsius));
        item.put("source", source);
        return item;
    }

    private static Map<String, Object> host(Map<String, Object> cpu) {
        String hostname = "";
        try {
            hostname = InetAddress.getLocalHost().getHostName();
        } catch (Exception ignored) {
            hostname = System.getenv().getOrDefault("HOSTNAME", "");
        }
        String kernel = readText("/proc/sys/kernel/osrelease").trim();
        if (kernel.isEmpty()) kernel = System.getProperty("os.version", "");
        String uptimeLine = firstLine("/proc/uptime");
        double uptime = 0;
        if (uptimeLine != null) {
            String[] parts = uptimeLine.trim().split("\\s+");
            if (parts.length > 0) uptime = parseDouble(parts[0]);
        }
        if (uptime <= 0) uptime = ManagementFactory.getRuntimeMXBean().getUptime() / 1000.0;
        Map<String, Object> host = new LinkedHashMap<>();
        host.put("hostname", hostname);
        host.put("os", System.getProperty("os.name", "") + " " + System.getProperty("os.version", ""));
        host.put("kernel", kernel);
        host.put("arch", System.getProperty("os.arch", ""));
        host.put("java", System.getProperty("java.version", ""));
        host.put("uptimeSeconds", Math.round(uptime));
        host.put("cpuModel", cpu.get("model"));
        host.put("cores", cpu.get("cores"));
        return host;
    }

    private static double[] loadAverage() {
        String value = firstLine("/proc/loadavg");
        if (value != null) {
            String[] parts = value.trim().split("\\s+");
            if (parts.length >= 3) {
                return new double[]{round(parseDouble(parts[0])), round(parseDouble(parts[1])), round(parseDouble(parts[2]))};
            }
        }
        java.lang.management.OperatingSystemMXBean base = ManagementFactory.getOperatingSystemMXBean();
        double load = base.getSystemLoadAverage();
        return new double[]{load < 0 ? 0 : round(load), 0, 0};
    }

    private static String cpuModel() {
        for (String line : readLines("/proc/cpuinfo")) {
            if (line.toLowerCase(Locale.ROOT).startsWith("model name")) {
                int colon = line.indexOf(':');
                if (colon >= 0) return line.substring(colon + 1).trim();
            }
            if (line.toLowerCase(Locale.ROOT).startsWith("hardware")) {
                int colon = line.indexOf(':');
                if (colon >= 0) return line.substring(colon + 1).trim();
            }
        }
        String identifier = System.getenv().getOrDefault("PROCESSOR_IDENTIFIER", "").trim();
        if (!identifier.isEmpty()) return identifier;
        return System.getProperty("os.arch", "");
    }

    private static OperatingSystemMXBean osBean() {
        java.lang.management.OperatingSystemMXBean base = ManagementFactory.getOperatingSystemMXBean();
        return base instanceof OperatingSystemMXBean bean ? bean : null;
    }

    private static String firstLine(String file) {
        for (String line : readLines(file)) {
            if (!line.isBlank()) return line;
        }
        return null;
    }

    private static List<String> readLines(String file) {
        try {
            return Files.readAllLines(Path.of(file), StandardCharsets.UTF_8);
        } catch (Exception ignored) {
            return List.of();
        }
    }

    private static String readText(Path file) {
        try {
            return Files.readString(file, StandardCharsets.UTF_8);
        } catch (Exception ignored) {
            return "";
        }
    }

    private static String readText(String file) {
        return readText(Path.of(file));
    }

    private static String unescapeMount(String value) {
        return value.replace("\\040", " ").replace("\\011", "\t")
                .replace("\\012", "\n").replace("\\134", "\\");
    }

    private static long parseLong(String value) {
        try {
            return Long.parseLong(value.trim());
        } catch (Exception ignored) {
            return 0;
        }
    }

    private static double parseDouble(String value) {
        try {
            return Double.parseDouble(value.trim());
        } catch (Exception ignored) {
            return 0;
        }
    }

    private static double percent(long value, long total) {
        if (total <= 0) return 0;
        return Math.max(0, Math.min(100, value * 100.0 / total));
    }

    private static double clampPercent(double value) {
        if (!Double.isFinite(value)) return 0;
        return Math.max(0, Math.min(100, value));
    }

    private static double round(double value) {
        return Math.round(value * 10.0) / 10.0;
    }
}
