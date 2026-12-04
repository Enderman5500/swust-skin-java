package cn.edu.swust.mc.skin.plugins.portmanager;

import cn.edu.swust.mc.skin.Authz;
import cn.edu.swust.mc.skin.Json;
import cn.edu.swust.mc.skin.Web;
import cn.edu.swust.mc.skin.plugin.PluginContext;
import cn.edu.swust.mc.skin.plugin.PluginRequest;
import cn.edu.swust.mc.skin.plugin.SkinPlugin;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;

/**
 * 服务器端口管理插件。
 *
 * <p>端口记录保存到 {@code data/plugin-data/port-manager/ports.json}，Minecraft
 * 面板插件通过这个共享文件获取“已标记可用于 MC”的端口。插件同时读取
 * /proc/net 下的监听端口，管理员可以在后台看到系统当前开放端口。</p>
 */
public final class PortManagerPlugin implements SkinPlugin {
    private static final int MAX_BATCH = 256;
    private PluginContext context;
    private Path registryFile;
    private Path dataDir;

    @Override
    public void activate(PluginContext context) throws Exception {
        this.context = context;
        this.dataDir = context.dataDir();
        this.registryFile = dataDir.resolve("ports.json");
        if (!Files.isRegularFile(registryFile)) writeRegistry(Map.of());
        context.registerAdminRoute("GET", "/admin/ports", this::overview);
        context.registerAdminRoute("POST", "/admin/ports", this::addRange);
        context.registerAdminRoute("PUT", "/admin/ports", this::update);
        context.registerAdminRoute("DELETE", "/admin/ports", this::remove);
        context.registerAdminRoute("POST", "/admin/ports/firewall", this::reconcileFirewall);
        context.info("端口管理插件已就绪");
    }

    private Object overview(PluginRequest request) {
        Map<Integer, RegistryPort> registry = readRegistry();
        Map<Integer, ListenerState> listeners = scanListeners();
        TreeMap<Integer, Map<String, Object>> merged = new TreeMap<>();
        for (RegistryPort entry : registry.values()) {
            Map<String, Object> item = entry.toView();
            ListenerState listener = listeners.get(entry.port);
            item.put("listening", listener != null);
            item.put("listeningTcp", listener != null && listener.tcp);
            item.put("listeningUdp", listener != null && listener.udp);
            item.put("scope", listener == null ? "none" : listener.scope);
            merged.put(entry.port, item);
        }
        for (ListenerState listener : listeners.values()) {
            if (merged.containsKey(listener.port)) continue;
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("port", listener.port);
            item.put("protocols", listener.protocols());
            item.put("remark", "");
            item.put("minecraft", false);
            item.put("enabled", true);
            item.put("registered", false);
            item.put("listening", true);
            item.put("listeningTcp", listener.tcp);
            item.put("listeningUdp", listener.udp);
            item.put("scope", listener.scope);
            item.put("createdAt", null);
            item.put("updatedAt", null);
            merged.put(listener.port, item);
        }
        int registered = registry.size();
        int mcPorts = (int) registry.values().stream().filter(entry -> entry.minecraft && entry.enabled).count();
        int listening = (int) listeners.values().stream().filter(entry -> "public".equals(entry.scope)).count();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("items", new ArrayList<>(merged.values()));
        data.put("summary", Map.of(
                "registered", registered,
                "minecraft", mcPorts,
                "listening", listening,
                "system", listeners.size()
        ));
        data.put("firewall", firewallState());
        return data;
    }

    private Object addRange(PluginRequest request) throws Exception {
        Map<String, Object> body = request.json();
        int start = number(body.get("start"), 0);
        int end = number(body.get("end"), start);
        if (start < 1 || start > 65535 || end < 1 || end > 65535 || end < start) {
            throw Web.badRequest("端口范围不合法");
        }
        if (end - start + 1 > MAX_BATCH) {
            throw Web.badRequest("一次最多开放 " + MAX_BATCH + " 个连续端口");
        }
        boolean tcp = Boolean.TRUE.equals(body.get("tcp"));
        boolean udp = Boolean.TRUE.equals(body.get("udp"));
        if (!tcp && !udp) throw Web.badRequest("至少选择 TCP 或 UDP");
        boolean minecraft = Boolean.TRUE.equals(body.get("minecraft"));
        String remark = text(body.get("remark"), 200);
        String now = Instant.now().toString();
        Map<Integer, RegistryPort> registry = readRegistry();
        List<Integer> changed = new ArrayList<>();
        for (int port = start; port <= end; port++) {
            RegistryPort old = registry.get(port);
            Set<String> protocols = new LinkedHashSet<>();
            if (tcp) protocols.add("tcp");
            if (udp) protocols.add("udp");
            if (old != null) {
                if (old.tcp) protocols.add("tcp");
                if (old.udp) protocols.add("udp");
            }
            String nextRemark = remark.isEmpty() && old != null ? old.remark : remark;
            boolean nextMinecraft = minecraft || (old != null && old.minecraft);
            registry.put(port, new RegistryPort(port, protocols.contains("tcp"), protocols.contains("udp"),
                    nextRemark, nextMinecraft, old == null || old.enabled,
                    old == null ? now : old.createdAt, now));
            changed.add(port);
        }
        writeRegistry(registry);
        List<String> warnings = applyFirewall(changed, tcp, udp, true);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("added", changed.size());
        result.put("warnings", warnings);
        result.put("overview", overview(request));
        return result;
    }

    private Object update(PluginRequest request) throws Exception {
        Map<String, Object> body = request.json();
        List<Integer> targets = new ArrayList<>();
        if (body.get("ports") instanceof List<?> list) {
            for (Object item : list) {
                int port = number(item, 0);
                if (port > 0 && port <= 65535 && !targets.contains(port)) targets.add(port);
            }
        } else {
            int port = number(body.get("port"), 0);
            if (port > 0 && port <= 65535) targets.add(port);
        }
        if (targets.isEmpty()) throw Web.badRequest("缺少端口");
        if (targets.size() > MAX_BATCH) throw Web.badRequest("一次最多修改 " + MAX_BATCH + " 个端口");
        Map<Integer, RegistryPort> registry = readRegistry();
        String now = Instant.now().toString();
        int changed = 0;
        for (int port : targets) {
            RegistryPort old = registry.get(port);
            if (old == null) continue;
            boolean enabled = body.containsKey("enabled") ? Boolean.TRUE.equals(body.get("enabled")) : old.enabled;
            boolean minecraft = body.containsKey("minecraft") ? Boolean.TRUE.equals(body.get("minecraft")) : old.minecraft;
            String remark = body.containsKey("remark") ? text(body.get("remark"), 200) : old.remark;
            registry.put(port, new RegistryPort(port, old.tcp, old.udp, remark, minecraft, enabled,
                    old.createdAt, now));
            changed++;
        }
        if (changed == 0) throw Web.notFound("端口未登记");
        writeRegistry(registry);
        return overview(request);
    }

    private Object remove(PluginRequest request) throws Exception {
        List<Integer> targets = new ArrayList<>();
        int start = number(request.query("start"), 0);
        int end = number(request.query("end"), 0);
        if (start > 0 || end > 0) {
            if (start < 1 || start > 65535 || end < 1 || end > 65535 || end < start) {
                throw Web.badRequest("端口范围不合法");
            }
            if (end - start + 1 > MAX_BATCH) throw Web.badRequest("一次最多删除 " + MAX_BATCH + " 个端口");
            for (int port = start; port <= end; port++) targets.add(port);
        } else {
            int port = number(request.query("port"), 0);
            if (port < 1 || port > 65535) throw Web.badRequest("端口不合法");
            targets.add(port);
        }
        Map<Integer, RegistryPort> registry = readRegistry();
        List<Integer> tcpPorts = new ArrayList<>();
        List<Integer> udpPorts = new ArrayList<>();
        for (int port : targets) {
            RegistryPort old = registry.remove(port);
            if (old == null) continue;
            if (old.tcp) tcpPorts.add(port);
            if (old.udp) udpPorts.add(port);
        }
        if (tcpPorts.isEmpty() && udpPorts.isEmpty()) throw Web.notFound("端口未登记");
        writeRegistry(registry);
        List<String> warnings = new ArrayList<>();
        warnings.addAll(applyFirewall(tcpPorts, true, false, false));
        warnings.addAll(applyFirewall(udpPorts, false, true, false));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("warnings", warnings);
        result.put("overview", overview(request));
        return result;
    }

    /**
     * 主机防火墙未运行时端口由云安全组/系统监听决定，不做无意义修改。
     * 检测到 firewalld / ufw 时尽力同步，权限不足则把原因返回给管理界面。
     */
    private Object reconcileFirewall(PluginRequest request) {
        Map<Integer, RegistryPort> registry = readRegistry();
        List<String> warnings = new ArrayList<>();
        for (String tool : List.of("firewalld", "ufw")) {
            if (!firewallActive(tool)) continue;
            for (RegistryPort entry : registry.values()) {
                if (!entry.enabled) continue;
                warnings.addAll(applyFirewall(List.of(entry.port), entry.tcp, entry.udp, true));
            }
        }
        return Map.of("firewall", firewallState(), "warnings", warnings);
    }

    private Map<String, Object> firewallState() {
        Map<String, Object> state = new LinkedHashMap<>();
        boolean firewalld = firewallActive("firewalld");
        boolean ufw = firewallActive("ufw");
        state.put("firewalld", firewalld);
        state.put("ufw", ufw);
        state.put("active", firewalld || ufw);
        state.put("tool", firewalld ? "firewalld" : ufw ? "ufw" : "none");
        state.put("message", firewalld || ufw
                ? "检测到主机防火墙，新增端口时会同步开放规则"
                : "未检测到运行中的主机防火墙，端口开放状态以系统监听和云安全组为准");
        return state;
    }

    private boolean firewallActive(String tool) {
        try {
            ProcessBuilder builder = "firewalld".equals(tool)
                    ? new ProcessBuilder("firewall-cmd", "--state")
                    : new ProcessBuilder("ufw", "status");
            builder.redirectErrorStream(true);
            Process process = builder.start();
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            process.waitFor(3, TimeUnit.SECONDS);
            String lower = output.toLowerCase(Locale.ROOT).trim();
            if ("firewalld".equals(tool)) {
                // 注意 "FirewallD is not running" 也包含 running，必须按整行精确判断。
                for (String line : lower.split("\\R")) {
                    if ("running".equals(line.trim())) return true;
                }
                return false;
            }
            return lower.contains("status: active");
        } catch (Exception ignored) {
            return false;
        }
    }

    private List<String> applyFirewall(List<Integer> ports, boolean tcp, boolean udp, boolean open) {
        List<String> warnings = new ArrayList<>();
        if (ports.isEmpty()) return warnings;
        boolean firewalld = firewallActive("firewalld");
        boolean ufw = !firewalld && firewallActive("ufw");
        if (!firewalld && !ufw) return warnings;
        List<String> commands = new ArrayList<>();
        for (int port : ports) {
            if (firewalld) {
                if (tcp) commands.add((open ? "--add-port=" : "--remove-port=") + port + "/tcp");
                if (udp) commands.add((open ? "--add-port=" : "--remove-port=") + port + "/udp");
            } else {
                if (tcp) commands.add(open ? "allow " + port + "/tcp" : "delete allow " + port + "/tcp");
                if (udp) commands.add(open ? "allow " + port + "/udp" : "delete allow " + port + "/udp");
            }
        }
        if (commands.isEmpty()) return warnings;
        boolean sudo = !"root".equals(System.getProperty("user.name", ""));
        if (firewalld) {
            for (String command : commands) {
                if (!runCommand(firewalldCommand(sudo, "--permanent", command), warnings)) return warnings;
            }
            runCommand(firewalldCommand(sudo, "--reload"), warnings);
            return warnings;
        }
        for (String command : commands) {
            List<String> args = new ArrayList<>();
            if (sudo) args.add("sudo");
            if (sudo) args.add("-n");
            args.add("ufw");
            args.addAll(List.of(command.split(" ")));
            runCommand(args, warnings);
        }
        return warnings;
    }

    private List<String> firewalldCommand(boolean sudo, String... args) {
        List<String> command = new ArrayList<>();
        if (sudo) {
            command.add("sudo");
            command.add("-n");
        }
        command.add("firewall-cmd");
        command.addAll(List.of(args));
        return command;
    }

    private boolean runCommand(List<String> command, List<String> warnings) {
        try {
            ProcessBuilder builder = new ProcessBuilder(command);
            builder.redirectErrorStream(true);
            Process process = builder.start();
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
            boolean finished = process.waitFor(8, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                warnings.add("防火墙命令执行超时：" + String.join(" ", command));
                return false;
            }
            if (process.exitValue() != 0) {
                String lower = output.toLowerCase(Locale.ROOT);
                if (lower.contains("effective uid is not 0") || lower.contains("password is required")
                        || lower.contains("not in the sudoers")) {
                    warnings.add("检测到主机防火墙，但站点进程没有提权权限，规则未同步。"
                            + "请在服务器上手动放行端口，或为站点服务配置受控的防火墙权限。");
                } else {
                    warnings.add("防火墙规则同步失败：" + (output.isEmpty()
                            ? String.join(" ", command) : output));
                }
                return false;
            }
            return true;
        } catch (Exception e) {
            warnings.add("无法执行防火墙命令：" + e.getMessage());
            return false;
        }
    }

    private synchronized Map<Integer, RegistryPort> readRegistry() {
        Map<Integer, RegistryPort> result = new TreeMap<>();
        try {
            if (!Files.isRegularFile(registryFile)) return result;
            Object parsed = Json.MAPPER.readValue(Files.readAllBytes(registryFile), Object.class);
            Map<?, ?> root = parsed instanceof Map<?, ?> map ? map : Map.of();
            Object rawPorts = root.get("ports");
            if (!(rawPorts instanceof Map<?, ?> ports)) return result;
            for (Map.Entry<?, ?> entry : ports.entrySet()) {
                int port = number(entry.getKey(), 0);
                if (port < 1 || port > 65535 || !(entry.getValue() instanceof Map<?, ?> value)) continue;
                result.put(port, RegistryPort.from(port, value));
            }
        } catch (Exception e) {
            context.error("端口登记读取失败", e);
        }
        return result;
    }

    private synchronized void writeRegistry(Map<Integer, RegistryPort> registry) throws IOException {
        Map<String, Object> ports = new LinkedHashMap<>();
        for (RegistryPort entry : registry.values()) ports.put(String.valueOf(entry.port), entry.toMap());
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("version", 1);
        root.put("updatedAt", Instant.now().toString());
        root.put("ports", ports);
        Files.createDirectories(dataDir);
        Path temp = registryFile.resolveSibling("ports.json.tmp");
        Files.write(temp, Json.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsBytes(root));
        try {
            Files.move(temp, registryFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (Exception e) {
            Files.move(temp, registryFile, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private Map<Integer, ListenerState> scanListeners() {
        Map<Integer, ListenerState> result = new TreeMap<>();
        Path proc = Path.of("/proc/net");
        if (Files.isDirectory(proc)) {
            scanProc(proc.resolve("tcp"), result, true);
            scanProc(proc.resolve("tcp6"), result, true);
            scanProc(proc.resolve("udp"), result, false);
            scanProc(proc.resolve("udp6"), result, false);
            if (!result.isEmpty()) return result;
        }
        scanSs(result);
        return result;
    }

    private void scanProc(Path file, Map<Integer, ListenerState> result, boolean tcp) {
        if (!Files.isRegularFile(file)) return;
        try {
            List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            for (int i = 1; i < lines.size(); i++) {
                String[] fields = lines.get(i).trim().split("\\s+");
                if (fields.length < 4) continue;
                String state = fields[3];
                if (tcp && !"0A".equalsIgnoreCase(state)) continue;
                if (!tcp && !"07".equalsIgnoreCase(state)) continue;
                int colon = fields[1].lastIndexOf(':');
                if (colon < 0) continue;
                int port;
                try {
                    port = Integer.parseInt(fields[1].substring(colon + 1), 16);
                } catch (NumberFormatException ignored) {
                    continue;
                }
                if (port < 1 || port > 65535) continue;
                String address = fields[1].substring(0, colon);
                result.computeIfAbsent(port, key -> new ListenerState(key))
                        .add(tcp, scopeOf(address));
            }
        } catch (IOException ignored) {
        }
    }

    private void scanSs(Map<Integer, ListenerState> result) {
        try {
            ProcessBuilder builder = new ProcessBuilder("ss", "-H", "-lntu");
            builder.redirectErrorStream(true);
            Process process = builder.start();
            List<String> lines = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).lines().toList();
            process.waitFor(3, TimeUnit.SECONDS);
            for (String line : lines) {
                String[] fields = line.trim().split("\\s+");
                if (fields.length < 5) continue;
                String protocol = fields[0].toLowerCase(Locale.ROOT);
                String local = fields[4];
                int colon = local.lastIndexOf(':');
                if (colon < 0) continue;
                int port;
                try {
                    port = Integer.parseInt(local.substring(colon + 1));
                } catch (NumberFormatException ignored) {
                    continue;
                }
                if (port < 1 || port > 65535) continue;
                result.computeIfAbsent(port, ListenerState::new)
                        .add(protocol.startsWith("tcp"), local.startsWith("127.") || local.startsWith("[::1]")
                                ? "local" : "public");
            }
        } catch (Exception ignored) {
        }
    }

    private static String scopeOf(String hexAddress) {
        String address = hexAddress.toLowerCase(Locale.ROOT);
        if (address.endsWith("0100007f") || address.equals("00000000000000000000000001000000")) return "local";
        if (address.matches("0+")) return "public";
        return "public";
    }

    private static int number(Object value, int fallback) {
        if (value instanceof Number number) return number.intValue();
        try {
            return Integer.parseInt(String.valueOf(value));
        } catch (Exception e) {
            return fallback;
        }
    }

    private static String text(Object value, int max) {
        String text = value == null ? "" : String.valueOf(value).trim();
        return text.length() <= max ? text : text.substring(0, max);
    }

    private static final class ListenerState {
        final int port;
        boolean tcp;
        boolean udp;
        String scope = "local";

        ListenerState(int port) {
            this.port = port;
        }

        void add(boolean tcp, String nextScope) {
            if (tcp) this.tcp = true;
            else this.udp = true;
            if ("public".equals(nextScope)) this.scope = "public";
        }

        List<String> protocols() {
            List<String> protocols = new ArrayList<>();
            if (tcp) protocols.add("tcp");
            if (udp) protocols.add("udp");
            return protocols;
        }
    }

    private record RegistryPort(int port, boolean tcp, boolean udp, String remark, boolean minecraft,
                                boolean enabled, String createdAt, String updatedAt) {
        static RegistryPort from(int port, Map<?, ?> value) {
            List<String> protocols = new ArrayList<>();
            Object raw = value.get("protocols");
            if (raw instanceof List<?> list) {
                for (Object item : list) protocols.add(String.valueOf(item).toLowerCase(Locale.ROOT));
            }
            boolean tcp = protocols.contains("tcp") || Boolean.TRUE.equals(value.get("tcp"));
            boolean udp = protocols.contains("udp") || Boolean.TRUE.equals(value.get("udp"));
            return new RegistryPort(port, tcp, udp,
                    text(value.get("remark"), 200),
                    Boolean.TRUE.equals(value.get("minecraft")),
                    !Boolean.FALSE.equals(value.get("enabled")),
                    Authz.str(value.get("createdAt")),
                    Authz.str(value.get("updatedAt")));
        }

        Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("port", port);
            map.put("protocols", protocols());
            map.put("remark", remark);
            map.put("minecraft", minecraft);
            map.put("enabled", enabled);
            map.put("createdAt", createdAt);
            map.put("updatedAt", updatedAt);
            return map;
        }

        Map<String, Object> toView() {
            Map<String, Object> map = toMap();
            map.put("registered", true);
            return map;
        }

        List<String> protocols() {
            List<String> values = new ArrayList<>();
            if (tcp) values.add("tcp");
            if (udp) values.add("udp");
            return values;
        }
    }
}
