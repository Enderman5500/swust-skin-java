package cn.edu.swust.mc.skin.plugins.mcserverpanel;

import cn.edu.swust.mc.skin.Json;
import cn.edu.swust.mc.skin.plugin.PluginContext;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/** 实例元数据与实例目录管理。 */
final class InstanceStore {
    static final String DEFAULT_STARTUP = "java -Xms512M -Xmx1024M -jar server.jar nogui";

    private final PluginContext context;
    private final Path dataDir;
    private final Path instancesDir;
    private final Path file;

    InstanceStore(PluginContext context) throws IOException {
        this.context = context;
        this.dataDir = context.dataDir();
        this.instancesDir = dataDir.resolve("instances");
        this.file = dataDir.resolve("instances.json");
        Files.createDirectories(instancesDir);
    }

    synchronized List<Instance> list() {
        List<Instance> result = new ArrayList<>(read().values());
        result.sort(Comparator.comparingInt(Instance::port).reversed());
        return result;
    }

    synchronized Instance find(String id) {
        if (id == null || id.isBlank()) return null;
        return read().get(id);
    }

    synchronized Instance require(String id) {
        Instance instance = find(id);
        if (instance == null) throw new IllegalArgumentException("实例不存在");
        return instance;
    }

    synchronized Instance create(String name, int port, String startup, int cpuCores, int maxMemoryMb) throws IOException {
        String cleanName = cleanName(name);
        Map<String, Instance> map = read();
        String now = Instant.now().toString();
        String id;
        do {
            id = "mc-" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        } while (map.containsKey(id));
        Instance instance = new Instance(id, cleanName, port, new ArrayList<>(), startup, cpuCores,
                maxMemoryMb, "", "", now, now, false, 1440, 3, "", "");
        Path dir = instancesDir.resolve(id);
        Files.createDirectories(dir);
        map.put(id, instance);
        write(map);
        return instance;
    }

    synchronized void save(Instance instance) throws IOException {
        instance.updatedAt = Instant.now().toString();
        Map<String, Instance> map = read();
        map.put(instance.id, instance);
        write(map);
    }

    synchronized void delete(Instance instance) throws IOException {
        Map<String, Instance> map = read();
        map.remove(instance.id);
        write(map);
        deleteRecursive(instancesDir.resolve(instance.id));
    }

    Path dir(Instance instance) {
        return dir(instance.id);
    }

    Path dir(String id) {
        return instancesDir.resolve(id).normalize();
    }

    Path dataDir() {
        return dataDir;
    }

    private Map<String, Instance> read() {
        Map<String, Instance> result = new LinkedHashMap<>();
        if (!Files.isRegularFile(file)) return result;
        try {
            Object parsed = Json.MAPPER.readValue(Files.readAllBytes(file), Object.class);
            Map<?, ?> root = parsed instanceof Map<?, ?> map ? map : Map.of();
            Object raw = root.get("instances");
            if (raw instanceof List<?> list) {
                for (Object item : list) {
                    if (!(item instanceof Map<?, ?> map)) continue;
                    Instance instance = Instance.from(map);
                    if (instance != null) result.put(instance.id, instance);
                }
            }
        } catch (Exception e) {
            context.error("实例数据读取失败", e);
        }
        return result;
    }

    private void write(Map<String, Instance> map) throws IOException {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("version", 1);
        root.put("updatedAt", Instant.now().toString());
        root.put("instances", map.values().stream().map(Instance::toMap).toList());
        Path temp = file.resolveSibling("instances.json.tmp");
        Files.write(temp, Json.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsBytes(root));
        try {
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (Exception e) {
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static String cleanName(String value) {
        String name = value == null ? "" : value.trim();
        if (name.isEmpty()) throw new IllegalArgumentException("实例名称不能为空");
        if (name.length() > 64) throw new IllegalArgumentException("实例名称不能超过 64 个字符");
        return name;
    }

    static void deleteRecursive(Path path) throws IOException {
        if (!Files.exists(path)) return;
        try (var stream = Files.walk(path)) {
            for (Path item : stream.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(item);
            }
        }
    }

    record PortBinding(int port, String protocol) {
        PortBinding {
            protocol = protocol == null ? "tcp" : protocol.trim().toLowerCase(Locale.ROOT);
            if (!"tcp".equals(protocol) && !"udp".equals(protocol)) protocol = "tcp";
        }

        static PortBinding from(Object item) {
            int port = 0;
            String protocol = "tcp";
            if (item instanceof Map<?, ?> map) {
                port = number(map.get("port"), 0);
                String value = map.get("protocol") == null ? "" : String.valueOf(map.get("protocol"));
                if (!value.isBlank()) protocol = value;
            } else if (item instanceof String text) {
                String[] parts = text.trim().split("[:/]", 2);
                port = number(parts[0], 0);
                if (parts.length > 1 && !parts[1].isBlank()) protocol = parts[1];
            } else {
                port = number(item, 0);
            }
            if (port < 1 || port > 65535) return null;
            return new PortBinding(port, protocol);
        }

        Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("port", port);
            map.put("protocol", protocol);
            return map;
        }

        String key() {
            return port + "/" + protocol;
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

    static final class Instance {
        String id;
        String name;
        int port;
        List<PortBinding> extraPorts;
        String startup;
        int cpuCores;
        int maxMemoryMb;
        String domain;
        String javaPath;
        String createdAt;
        String updatedAt;
        boolean backupEnabled;
        int backupIntervalMinutes;
        int backupRetention;
        String backupLastAt;
        String backupNextAt;

        Instance(String id, String name, int port, List<PortBinding> extraPorts, String startup,
                 int cpuCores, int maxMemoryMb, String domain, String javaPath,
                 String createdAt, String updatedAt, boolean backupEnabled, int backupIntervalMinutes,
                 int backupRetention, String backupLastAt, String backupNextAt) {
            this.id = id;
            this.name = name;
            this.port = port;
            this.extraPorts = extraPorts == null ? new ArrayList<>() : extraPorts;
            this.startup = startup == null || startup.isBlank() ? DEFAULT_STARTUP : startup.trim();
            this.cpuCores = Math.max(1, cpuCores);
            this.maxMemoryMb = Math.max(256, maxMemoryMb);
            this.domain = domain == null ? "" : domain.trim();
            this.javaPath = javaPath == null ? "" : javaPath.trim();
            this.createdAt = createdAt;
            this.updatedAt = updatedAt;
            this.backupEnabled = backupEnabled;
            this.backupIntervalMinutes = BackupService.normalizeInterval(backupIntervalMinutes);
            this.backupRetention = BackupService.normalizeRetention(backupRetention);
            this.backupLastAt = backupLastAt == null ? "" : backupLastAt.trim();
            this.backupNextAt = backupNextAt == null ? "" : backupNextAt.trim();
        }

        String id() {
            return id;
        }

        int port() {
            return port;
        }

        String name() {
            return name;
        }

        int cpuCores() {
            return cpuCores;
        }

        int maxMemoryMb() {
            return maxMemoryMb;
        }

        List<PortBinding> bindings() {
            List<PortBinding> values = new ArrayList<>();
            values.add(new PortBinding(port, "tcp"));
            for (PortBinding extra : extraPorts) {
                if (!values.contains(extra)) values.add(extra);
            }
            return values;
        }

        Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("id", id);
            map.put("name", name);
            map.put("port", port);
            map.put("extraPorts", extraPorts.stream().map(PortBinding::toMap).toList());
            map.put("startup", startup);
            map.put("cpuCores", cpuCores);
            map.put("maxMemoryMb", maxMemoryMb);
            map.put("domain", domain);
            map.put("javaPath", javaPath);
            map.put("createdAt", createdAt);
            map.put("updatedAt", updatedAt);
            map.put("backupEnabled", backupEnabled);
            map.put("backupIntervalMinutes", backupIntervalMinutes);
            map.put("backupRetention", backupRetention);
            map.put("backupLastAt", backupLastAt);
            map.put("backupNextAt", backupNextAt);
            return map;
        }

        static Instance from(Map<?, ?> map) {
            String id = str(map.get("id")).trim();
            if (id.isEmpty()) return null;
            List<PortBinding> extra = new ArrayList<>();
            if (map.get("extraPorts") instanceof List<?> list) {
                for (Object item : list) {
                    PortBinding binding = PortBinding.from(item);
                    if (binding != null && !extra.contains(binding)) extra.add(binding);
                }
            }
            return new Instance(id, str(map.get("name")), num(map.get("port"), 25565), extra,
                    str(map.get("startup")), num(map.get("cpuCores"), 1),
                    num(map.get("maxMemoryMb"), 1024), str(map.get("domain")),
                    str(map.get("javaPath")), str(map.get("createdAt")), str(map.get("updatedAt")),
                    bool(map.get("backupEnabled")), num(map.get("backupIntervalMinutes"), 1440),
                    num(map.get("backupRetention"), 3), str(map.get("backupLastAt")),
                    str(map.get("backupNextAt")));
        }

        private static String str(Object value) {
            return value == null ? "" : String.valueOf(value);
        }

        private static int num(Object value, int fallback) {
            if (value instanceof Number number) return number.intValue();
            try {
                return Integer.parseInt(String.valueOf(value));
            } catch (Exception e) {
                return fallback;
            }
        }

        private static boolean bool(Object value) {
            if (value instanceof Boolean flag) return flag;
            return "true".equalsIgnoreCase(String.valueOf(value));
        }
    }
}
