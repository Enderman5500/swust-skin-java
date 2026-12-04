package cn.edu.swust.mc.skin.plugins.mcserverpanel;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** server.properties 的识别、描述、编辑与端口强制同步。 */
final class MinecraftConfig {
    static final String FILE_NAME = "server.properties";
    private static final List<String> GROUP_ORDER = List.of(
            "常用", "网络", "游戏", "世界", "玩家", "性能", "资源包", "控制台", "其他");

    private static final Map<String, Meta> META = new LinkedHashMap<>();

    static {
        add("motd", "A Minecraft Server", "string", "常用", true,
                "服务器列表里显示的描述，支持 § 颜色与格式代码以及换行。");
        add("server-port", "25565", "int", "网络", true,
                "服务器监听端口。由实例分配端口自动写入，面板中不可修改。");
        add("max-players", "20", "int", "玩家", true,
                "允许同时在线的最大玩家数量。");
        add("online-mode", "true", "boolean", "玩家", true,
                "开启后向 Mojang 验证正版账号；离线服需要关闭。");
        add("difficulty", "easy", "enum", "游戏", true,
                "游戏难度。", "peaceful", "easy", "normal", "hard");
        add("gamemode", "survival", "enum", "游戏", true,
                "新玩家默认游戏模式。", "survival", "creative", "adventure", "spectator");
        add("pvp", "true", "boolean", "游戏", true,
                "是否允许玩家之间互相伤害。");
        add("level-name", "world", "string", "世界", true,
                "主世界存档目录名称，也是世界文件夹名称。");
        add("view-distance", "10", "int", "性能", true,
                "服务器向每个玩家发送的区块视距，数值越大越吃性能。");
        add("simulation-distance", "10", "int", "性能", true,
                "实体与方块刻模拟距离，通常不高于视距。");
        add("white-list", "false", "boolean", "玩家", true,
                "开启白名单后，只有列表中的玩家可以进入。");
        add("enforce-whitelist", "false", "boolean", "玩家", true,
                "白名单变更时立即踢出不在名单内的在线玩家。");

        add("server-ip", "", "string", "网络", false,
                "绑定到指定本机 IP；留空表示监听所有网卡。");
        add("enable-query", "false", "boolean", "网络", false,
                "开启 GameSpy4 查询协议，供服务器列表网站读取信息。");
        add("query.port", "25565", "int", "网络", false,
                "查询协议使用的 UDP 端口。");
        add("enable-rcon", "false", "boolean", "网络", false,
                "开启 RCON 远程控制台。");
        add("rcon.port", "25575", "int", "网络", false,
                "RCON 监听端口。");
        add("rcon.password", "", "string", "网络", false,
                "RCON 连接密码，开启 RCON 时务必设置强密码。");
        add("network-compression-threshold", "256", "int", "网络", false,
                "超过该字节数的数据包启用压缩，-1 表示关闭。");
        add("prevent-proxy-connections", "false", "boolean", "网络", false,
                "拒绝通过代理/VPN 连接的玩家，依赖 Mojang 会话服务器判断。");
        add("use-native-transport", "true", "boolean", "网络", false,
                "在 Linux 上使用原生传输优化数据包收发。");
        add("enable-status", "true", "boolean", "网络", false,
                "是否响应服务器列表状态请求。");
        add("accepts-transfers", "false", "boolean", "网络", false,
                "允许通过 transfer 数据包转入本服务器。");
        add("rate-limit", "0", "int", "网络", false,
                "单玩家每秒数据包上限，0 表示不限制。");

        add("allow-flight", "false", "boolean", "游戏", false,
                "允许生存模式玩家飞行；关闭时可能把使用飞行 MOD 的玩家踢出。");
        add("allow-nether", "true", "boolean", "游戏", false,
                "是否允许玩家进入下界。");
        add("spawn-monsters", "true", "boolean", "游戏", false,
                "是否生成敌对生物。");
        add("spawn-animals", "true", "boolean", "游戏", false,
                "是否生成被动动物。");
        add("spawn-npcs", "true", "boolean", "游戏", false,
                "是否生成村民等 NPC。");
        add("generate-structures", "true", "boolean", "游戏", false,
                "新世界是否生成村庄、要塞等结构。");
        add("hardcore", "false", "boolean", "游戏", false,
                "极限模式：死亡后玩家会被切换到旁观者模式。");
        add("force-gamemode", "false", "boolean", "游戏", false,
                "玩家每次登录时强制切换为默认游戏模式。");
        add("player-idle-timeout", "0", "int", "玩家", false,
                "玩家挂机多少分钟后被踢出，0 表示不踢。");
        add("spawn-protection", "16", "int", "玩家", false,
                "出生点保护半径，0 表示关闭；仅对非 OP 玩家生效。");
        add("max-world-size", "29999984", "int", "世界", false,
                "世界边界的最大半径，单位为方块。");
        add("op-permission-level", "4", "int", "玩家", false,
                "OP 默认权限等级，1–4。");
        add("function-permission-level", "2", "int", "玩家", false,
                "函数命令默认权限等级，1–4。");
        add("level-type", "minecraft:normal", "string", "世界", false,
                "世界生成器类型，例如 minecraft:normal、flat、large_biomes。");
        add("level-seed", "", "string", "世界", false,
                "世界种子；留空则随机生成。");
        add("generator-settings", "{}", "string", "世界", false,
                "自定义世界生成器 JSON，通常配合 level-type 使用。");
        add("max-build-height", "384", "int", "世界", false,
                "旧版本世界最大建造高度；现代版本通常由维度决定。");
        add("sync-chunk-writes", "true", "boolean", "性能", false,
                "区块写入是否同步刷盘，关闭可提升性能但降低断电安全性。");
        add("entity-broadcast-range-percentage", "100", "int", "性能", false,
                "实体同步距离百分比，降低可减少带宽和 CPU 占用。");
        add("max-tick-time", "60000", "int", "性能", false,
                "单个 tick 超过该毫秒数时视为服务器卡死，-1 表示禁用 watchdog。");
        add("max-chained-neighbor-updates", "1000000", "int", "性能", false,
                "相邻方块更新链的最大长度，用于防止红石卡服。");

        add("resource-pack", "", "string", "资源包", false,
                "服务器资源包下载地址。");
        add("resource-pack-sha1", "", "string", "资源包", false,
                "资源包 SHA-1 校验值。");
        add("require-resource-pack", "false", "boolean", "资源包", false,
                "强制玩家接受资源包，否则无法进入。");
        add("resource-pack-prompt", "", "string", "资源包", false,
                "资源包确认界面的提示文字。");
        add("initial-enabled-packs", "vanilla", "string", "世界", false,
                "新世界默认启用的数据包，多个用逗号分隔。");
        add("initial-disabled-packs", "", "string", "世界", false,
                "新世界默认禁用的数据包。");
        add("enable-command-block", "false", "boolean", "控制台", false,
                "允许使用命令方块。");
        add("log-ips", "true", "boolean", "控制台", false,
                "是否在日志中记录玩家 IP。");
        add("broadcast-console-to-ops", "true", "boolean", "控制台", false,
                "把控制台命令与结果广播给在线 OP。");
        add("broadcast-rcon-to-ops", "true", "boolean", "控制台", false,
                "把 RCON 命令与结果广播给在线 OP。");
        add("debug", "false", "boolean", "控制台", false,
                "输出调试日志，通常仅在排查问题时开启。");
        add("hide-online-players", "false", "boolean", "玩家", false,
                "在服务器列表状态中隐藏在线玩家名单。");
        add("pause-when-empty-seconds", "60", "int", "性能", false,
                "无人在线多少秒后暂停服务器，0 表示不暂停。");
        add("text-filtering-config", "", "string", "控制台", false,
                "文本过滤服务配置，留空表示不启用。");
        add("text-filtering-version", "0", "int", "控制台", false,
                "文本过滤配置版本号。");
        add("enable-code-of-conduct", "false", "boolean", "控制台", false,
                "启用服务器行为准则提示。");
        add("bug-report-link", "", "string", "控制台", false,
                "客户端崩溃报告中的反馈链接。");
    }

    private final InstanceStore store;

    MinecraftConfig(InstanceStore store) {
        this.store = store;
    }

    Path file(InstanceStore.Instance instance) {
        return store.dir(instance).resolve(FILE_NAME);
    }

    Map<String, Object> view(InstanceStore.Instance instance) {
        Path file = file(instance);
        Map<String, String> values = new LinkedHashMap<>();
        boolean exists = Files.isRegularFile(file);
        if (exists) {
            try {
                values.putAll(parse(Files.readAllLines(file, StandardCharsets.UTF_8)));
            } catch (Exception ignored) {
            }
        }
        values.put("server-port", String.valueOf(instance.port()));
        Set<String> keys = new LinkedHashSet<>();
        for (Meta meta : META.values()) keys.add(meta.key);
        keys.addAll(values.keySet());
        List<Map<String, Object>> properties = new ArrayList<>();
        for (String key : keys) {
            Meta meta = META.get(key);
            String value = values.getOrDefault(key, meta == null ? "" : meta.defaultValue);
            String type = meta == null ? inferType(value) : meta.type;
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("key", key);
            item.put("value", value);
            item.put("type", type);
            item.put("group", meta == null ? "其他" : meta.group);
            item.put("common", meta != null && meta.common);
            item.put("description", meta == null ? "服务器配置文件中的自定义属性。" : meta.description);
            item.put("default", meta == null ? "—" : meta.defaultValue);
            item.put("options", meta == null ? List.of() : meta.options);
            item.put("readonly", "server-port".equals(key));
            properties.add(item);
        }
        properties.sort((left, right) -> {
            int a = GROUP_ORDER.indexOf(String.valueOf(left.get("group")));
            int b = GROUP_ORDER.indexOf(String.valueOf(right.get("group")));
            if (a < 0) a = 99;
            if (b < 0) b = 99;
            if (a != b) return Integer.compare(a, b);
            return String.valueOf(left.get("key")).compareTo(String.valueOf(right.get("key")));
        });
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("exists", exists);
        data.put("file", FILE_NAME);
        data.put("properties", properties);
        data.put("groups", GROUP_ORDER);
        data.put("managedPort", instance.port());
        return data;
    }

    Map<String, Object> save(InstanceStore.Instance instance, Map<String, Object> values) throws IOException {
        Map<String, String> update = new LinkedHashMap<>();
        if (values != null) {
            for (Map.Entry<String, Object> entry : values.entrySet()) {
                String key = entry.getKey();
                if (key == null || key.isBlank() || key.length() > 128) continue;
                if ("server-port".equals(key)) continue;
                Meta meta = META.get(key);
                String value = entry.getValue() == null ? "" : String.valueOf(entry.getValue());
                if (meta != null) value = validate(meta, value);
                update.put(key, value);
            }
        }
        Path file = file(instance);
        List<String> lines = Files.isRegularFile(file)
                ? new ArrayList<>(Files.readAllLines(file, StandardCharsets.UTF_8))
                : new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            KeyValue parsed = parseLine(line);
            if (parsed == null || !update.containsKey(parsed.key)) continue;
            lines.set(i, parsed.key + "=" + escape(update.get(parsed.key)));
            seen.add(parsed.key);
        }
        for (Map.Entry<String, String> entry : update.entrySet()) {
            if (!seen.contains(entry.getKey())) lines.add(entry.getKey() + "=" + escape(entry.getValue()));
        }
        enforcePort(lines, instance.port());
        write(file, lines);
        return view(instance);
    }

    Map<String, Object> create(InstanceStore.Instance instance) throws IOException {
        Path file = file(instance);
        if (Files.isRegularFile(file)) return view(instance);
        List<String> lines = new ArrayList<>();
        lines.add("#Minecraft server properties");
        lines.add("#Generated by SWUSTMC server panel");
        for (Meta meta : META.values()) {
            lines.add(meta.key + "=" + escape("server-port".equals(meta.key)
                    ? String.valueOf(instance.port()) : meta.defaultValue));
        }
        write(file, lines);
        return view(instance);
    }

    /** 上传、编辑、保存配置或启动前调用，确保端口无法被绕过修改。 */
    void enforcePort(InstanceStore.Instance instance) throws IOException {
        Path file = file(instance);
        if (!Files.isRegularFile(file)) return;
        List<String> lines = new ArrayList<>(Files.readAllLines(file, StandardCharsets.UTF_8));
        if (enforcePort(lines, instance.port())) write(file, lines);
    }

    private static boolean enforcePort(List<String> lines, int port) {
        String desired = "server-port=" + port;
        boolean changed = false;
        boolean seen = false;
        for (int i = 0; i < lines.size(); i++) {
            KeyValue parsed = parseLine(lines.get(i));
            if (parsed == null || !"server-port".equals(parsed.key)) continue;
            if (!desired.equals(lines.get(i))) {
                lines.set(i, desired);
                changed = true;
            }
            seen = true;
        }
        if (!seen) {
            lines.add(desired);
            changed = true;
        }
        return changed;
    }

    private static String validate(Meta meta, String value) {
        String result = value == null ? "" : value.trim();
        switch (meta.type) {
            case "boolean" -> {
                if (!"true".equalsIgnoreCase(result) && !"false".equalsIgnoreCase(result)) {
                    throw new IllegalArgumentException(meta.key + " 必须是 true 或 false");
                }
                return result.toLowerCase(Locale.ROOT);
            }
            case "int" -> {
                try {
                    Integer.parseInt(result);
                } catch (NumberFormatException e) {
                    throw new IllegalArgumentException(meta.key + " 必须是整数");
                }
                return result;
            }
            case "float" -> {
                try {
                    Double.parseDouble(result);
                } catch (NumberFormatException e) {
                    throw new IllegalArgumentException(meta.key + " 必须是数字");
                }
                return result;
            }
            case "enum" -> {
                if (!meta.options.contains(result)) {
                    throw new IllegalArgumentException(meta.key + " 只能是：" + String.join(" / ", meta.options));
                }
                return result;
            }
            default -> {
                if (result.length() > 4096) throw new IllegalArgumentException(meta.key + " 内容过长");
                return value;
            }
        }
    }

    private static Map<String, String> parse(List<String> lines) {
        Map<String, String> result = new LinkedHashMap<>();
        for (String line : lines) {
            KeyValue parsed = parseLine(line);
            if (parsed != null) result.put(parsed.key, parsed.value);
        }
        return result;
    }

    private static KeyValue parseLine(String line) {
        if (line == null) return null;
        String text = line.stripLeading();
        if (text.isEmpty() || text.startsWith("#") || text.startsWith("!")) return null;
        int index = -1;
        boolean escaped = false;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (escaped) {
                escaped = false;
                continue;
            }
            if (ch == '\\') {
                escaped = true;
                continue;
            }
            if (ch == '=' || ch == ':') {
                index = i;
                break;
            }
        }
        if (index < 0) return null;
        String key = unescape(text.substring(0, index).trim());
        String value = unescape(text.substring(index + 1).trim());
        return key.isEmpty() ? null : new KeyValue(key, value);
    }

    private static String unescape(String value) {
        StringBuilder out = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch != '\\' || i + 1 >= value.length()) {
                out.append(ch);
                continue;
            }
            char next = value.charAt(++i);
            switch (next) {
                case 'n' -> out.append('\n');
                case 'r' -> out.append('\r');
                case 't' -> out.append('\t');
                case 'f' -> out.append('\f');
                case 'u' -> {
                    if (i + 4 < value.length()) {
                        try {
                            out.append((char) Integer.parseInt(value.substring(i + 1, i + 5), 16));
                            i += 4;
                        } catch (NumberFormatException e) {
                            out.append('u');
                        }
                    } else {
                        out.append('u');
                    }
                }
                default -> out.append(next);
            }
        }
        return out.toString();
    }

    private static String escape(String value) {
        if (value == null) return "";
        StringBuilder out = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            switch (ch) {
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                case '\f' -> out.append("\\f");
                default -> out.append(ch);
            }
        }
        return out.toString();
    }

    private static String inferType(String value) {
        if ("true".equalsIgnoreCase(value) || "false".equalsIgnoreCase(value)) return "boolean";
        if (value != null && value.matches("-?\\d+")) return "int";
        if (value != null && value.matches("-?\\d+\\.\\d+")) return "float";
        return "string";
    }

    private static void write(Path file, List<String> lines) throws IOException {
        Files.createDirectories(file.getParent());
        Path temp = file.resolveSibling(FILE_NAME + ".tmp");
        Files.write(temp, (String.join("\n", lines) + "\n").getBytes(StandardCharsets.UTF_8));
        try {
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (Exception e) {
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void add(String key, String defaultValue, String type, String group,
                            boolean common, String description, String... options) {
        META.put(key, new Meta(key, defaultValue, type, group, common, description, List.of(options)));
    }

    private record KeyValue(String key, String value) {
    }

    private record Meta(String key, String defaultValue, String type, String group, boolean common,
                        String description, List<String> options) {
    }
}
