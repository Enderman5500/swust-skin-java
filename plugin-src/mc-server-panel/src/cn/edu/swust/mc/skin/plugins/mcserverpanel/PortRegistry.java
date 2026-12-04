package cn.edu.swust.mc.skin.plugins.mcserverpanel;

import cn.edu.swust.mc.skin.Json;
import cn.edu.swust.mc.skin.plugin.PluginContext;

import java.io.IOException;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 读取端口管理插件登记的共享端口表。
 * 两边约定共享文件位于 plugin-data/port-manager/ports.json。
 */
final class PortRegistry {
    private final PluginContext context;
    private final Path registryFile;

    PortRegistry(PluginContext context) {
        this.context = context;
        this.registryFile = context.dataDir().resolve("../port-manager/ports.json").normalize();
    }

    synchronized Registry read() {
        Map<Integer, Entry> ports = new LinkedHashMap<>();
        try {
            if (Files.isRegularFile(registryFile)) {
                Object parsed = Json.MAPPER.readValue(Files.readAllBytes(registryFile), Object.class);
                Map<?, ?> root = parsed instanceof Map<?, ?> map ? map : Map.of();
                if (root.get("ports") instanceof Map<?, ?> values) {
                    for (Map.Entry<?, ?> item : values.entrySet()) {
                        int port = number(item.getKey(), 0);
                        if (port < 1 || port > 65535 || !(item.getValue() instanceof Map<?, ?> raw)) continue;
                        Set<String> protocols = new LinkedHashSet<>();
                        if (raw.get("protocols") instanceof List<?> list) {
                            for (Object value : list) protocols.add(String.valueOf(value).toLowerCase());
                        }
                        ports.put(port, new Entry(port,
                                protocols.contains("tcp") || Boolean.TRUE.equals(raw.get("tcp")),
                                protocols.contains("udp") || Boolean.TRUE.equals(raw.get("udp")),
                                str(raw.get("remark")),
                                Boolean.TRUE.equals(raw.get("minecraft")),
                                !Boolean.FALSE.equals(raw.get("enabled"))));
                    }
                }
            }
        } catch (Exception e) {
            context.error("共享端口表读取失败", e);
        }
        return new Registry(ports, Instant.now().toString());
    }

    List<Map<String, Object>> options(List<InstanceStore.Instance> instances, String currentInstanceId) {
        Registry registry = read();
        Map<String, String> used = new LinkedHashMap<>();
        for (InstanceStore.Instance instance : instances) {
            for (InstanceStore.PortBinding binding : instance.bindings()) {
                used.putIfAbsent(binding.key(), instance.name() + " · " + instance.id());
            }
        }
        List<Map<String, Object>> result = new ArrayList<>();
        for (Entry entry : registry.ports.values()) {
            if (!entry.minecraft || !entry.enabled) continue;
            for (String protocol : entry.protocols()) {
                String owner = used.get(bindingKey(entry.port, protocol));
                boolean current = false;
                if (owner != null && currentInstanceId != null) {
                    current = owner.endsWith(" · " + currentInstanceId);
                }
                boolean free = owner == null || current;
                boolean listening = portInUse(entry.port, protocol);
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("port", entry.port);
                item.put("protocol", protocol);
                item.put("protocols", List.of(protocol));
                item.put("remark", entry.remark);
                item.put("usedBy", owner);
                item.put("usedByCurrent", current);
                item.put("listening", listening && !current);
                item.put("available", free && (!listening || current));
                result.add(item);
            }
        }
        result.sort(java.util.Comparator
                .comparingInt((Map<String, Object> item) -> (int) item.get("port"))
                .thenComparing(item -> "tcp".equals(item.get("protocol")) ? 0 : 1));
        return result;
    }

    synchronized int allocate(List<InstanceStore.Instance> instances) {
        Registry registry = read();
        Set<String> used = new LinkedHashSet<>();
        for (InstanceStore.Instance instance : instances) {
            for (InstanceStore.PortBinding binding : instance.bindings()) used.add(binding.key());
        }
        for (Entry entry : registry.ports.values()) {
            if (!entry.minecraft || !entry.enabled || !entry.tcp) continue;
            if (used.contains(bindingKey(entry.port, "tcp"))) continue;
            if (portInUse(entry.port, "tcp")) continue;
            return entry.port;
        }
        return -1;
    }

    synchronized void validate(int port, String protocol, List<InstanceStore.Instance> instances,
                               String currentInstanceId, boolean allowCurrent, boolean requireTcp) {
        String normalized = protocol == null ? "tcp" : protocol.toLowerCase();
        if (!"tcp".equals(normalized) && !"udp".equals(normalized)) {
            throw new IllegalArgumentException("端口协议不合法");
        }
        if (port < 1 || port > 65535) throw new IllegalArgumentException("端口不合法");
        Registry registry = read();
        Entry entry = registry.ports.get(port);
        if (entry == null) throw new IllegalArgumentException("端口 " + port + " 未在端口管理中登记");
        if (!entry.enabled) throw new IllegalArgumentException("端口 " + port + " 已停用");
        if (!entry.minecraft) throw new IllegalArgumentException("端口 " + port + " 未标记为可用于 Minecraft");
        if (requireTcp && !"tcp".equals(normalized)) {
            throw new IllegalArgumentException("Minecraft Java 主端口必须使用 TCP");
        }
        if ("tcp".equals(normalized) && !entry.tcp) {
            throw new IllegalArgumentException("端口 " + port + " 没有开放 TCP");
        }
        if ("udp".equals(normalized) && !entry.udp) {
            throw new IllegalArgumentException("端口 " + port + " 没有开放 UDP");
        }
        boolean currentUsesBinding = false;
        String key = bindingKey(port, normalized);
        for (InstanceStore.Instance instance : instances) {
            boolean current = currentInstanceId != null && instance.id().equals(currentInstanceId);
            boolean usesBinding = instance.bindings().stream().anyMatch(binding -> binding.key().equals(key));
            if (current && usesBinding) currentUsesBinding = true;
            if (current) continue;
            if (usesBinding) {
                throw new IllegalArgumentException("端口 " + port + " 的 " + normalized.toUpperCase()
                        + " 已被实例「" + instance.name() + "」使用");
            }
        }
        if (portInUse(port, normalized) && !(allowCurrent && currentUsesBinding)) {
            throw new IllegalArgumentException("端口 " + port + " 的 " + normalized.toUpperCase()
                    + " 当前已被系统监听，无法分配");
        }
    }

    static String bindingKey(int port, String protocol) {
        return port + "/" + ("udp".equalsIgnoreCase(protocol) ? "udp" : "tcp");
    }

    static boolean portInUse(int port, String protocol) {
        if ("udp".equals(protocol)) {
            try (DatagramSocket socket = new DatagramSocket(null)) {
                socket.setReuseAddress(false);
                socket.bind(new InetSocketAddress(InetAddress.getByName("0.0.0.0"), port));
            } catch (Exception e) {
                return true;
            }
            return false;
        }
        try (ServerSocket socket = new ServerSocket()) {
            socket.setReuseAddress(false);
            socket.bind(new InetSocketAddress(InetAddress.getByName("0.0.0.0"), port), 1);
        } catch (IOException e) {
            return true;
        }
        return false;
    }

    static int number(Object value, int fallback) {
        if (value instanceof Number number) return number.intValue();
        try {
            return Integer.parseInt(String.valueOf(value));
        } catch (Exception e) {
            return fallback;
        }
    }

    private static String str(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    record Entry(int port, boolean tcp, boolean udp, String remark, boolean minecraft, boolean enabled) {
        List<String> protocols() {
            List<String> result = new ArrayList<>();
            if (tcp) result.add("tcp");
            if (udp) result.add("udp");
            return result;
        }
    }

    record Registry(Map<Integer, Entry> ports, String readAt) {
    }
}
