package cn.edu.swust.mc.skin.plugins.mcserverpanel;

import cn.edu.swust.mc.skin.Json;
import cn.edu.swust.mc.skin.plugin.PluginContext;
import org.apache.sshd.common.file.virtualfs.VirtualFileSystemFactory;
import org.apache.sshd.common.session.Session;
import org.apache.sshd.server.SshServer;
import org.apache.sshd.server.auth.password.UserAuthPasswordFactory;
import org.apache.sshd.server.forward.RejectAllForwardingFilter;
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider;
import org.apache.sshd.sftp.server.SftpSubsystemFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** 面向单个实例目录的临时 SFTP 网关。 */
final class SftpService {
    private static final Set<Integer> MINUTES = Set.of(10, 30, 60, 120);

    private final PluginContext context;
    private final InstanceStore store;
    private final Path dataDir;
    private final Path settingsFile;
    private final SecureRandom random = new SecureRandom();
    private final Map<String, Token> tokens = new ConcurrentHashMap<>();
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "mc-sftp-expiry");
        thread.setDaemon(true);
        return thread;
    });

    private SshServer server;
    private VirtualFileSystemFactory fileSystem;
    private int port = 2222;

    SftpService(PluginContext context, InstanceStore store) throws IOException {
        this.context = context;
        this.store = store;
        this.dataDir = context.dataDir();
        this.settingsFile = dataDir.resolve("sftp.json");
        readSettings();
        scheduler.scheduleAtFixedRate(this::cleanup, 20, 20, TimeUnit.SECONDS);
    }

    synchronized Map<String, Object> settings() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("port", port);
        result.put("running", server != null && server.isStarted());
        result.put("boundPort", server != null && server.isStarted() ? server.getPort() : 0);
        result.put("tokenCount", activeTokens().size());
        result.put("hint", "临时令牌通过内置 SFTP 网关访问实例目录；请确保该端口已在防火墙/云安全组放行。");
        return result;
    }

    synchronized Map<String, Object> updateSettings(Map<String, Object> body) throws IOException {
        int next = PortRegistry.number(body == null ? null : body.get("port"), port);
        if (next < 1 || next > 65535) throw new IllegalArgumentException("SFTP 端口不合法");
        boolean restart = server != null && server.isStarted() && next != port;
        port = next;
        writeSettings();
        if (restart) {
            stopServer();
            if (!tokens.isEmpty()) startServer();
        }
        return settings();
    }

    synchronized Map<String, Object> open(String instanceId, int minutes, String host) throws IOException {
        if (!MINUTES.contains(minutes)) throw new IllegalArgumentException("令牌时长只能选择 10、30、60、120 分钟");
        InstanceStore.Instance instance = store.require(instanceId);
        startServer();
        String tokenId = random(12);
        String username = "mc_" + instance.id().replace("-", "").substring(0, 10) + "_" + random(4);
        String password = random(32);
        long expiresAt = System.currentTimeMillis() + minutes * 60_000L;
        Token token = new Token(tokenId, username, password, instance.id(), instance.name(),
                System.currentTimeMillis(), expiresAt);
        tokens.put(username, token);
        Path home = store.dir(instance);
        Files.createDirectories(home);
        fileSystem.setUserHomeDir(username, home.toRealPath());
        scheduler.schedule(() -> expire(username, tokenId), minutes, TimeUnit.MINUTES);
        String hostName = stripPort(host);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", tokenId);
        result.put("host", hostName);
        result.put("port", port);
        result.put("username", username);
        result.put("password", password);
        result.put("instance", instance.name());
        result.put("minutes", minutes);
        result.put("expiresAt", Instant.ofEpochMilli(expiresAt).toString());
        result.put("command", "sftp -P " + port + " " + username + "@" + hostName);
        return result;
    }

    synchronized List<Map<String, Object>> list() {
        cleanup();
        List<Map<String, Object>> result = new ArrayList<>();
        for (Token token : activeTokens()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", token.id);
            item.put("username", token.username);
            item.put("instance", token.instanceName);
            item.put("instanceId", token.instanceId);
            item.put("createdAt", Instant.ofEpochMilli(token.createdAt).toString());
            item.put("expiresAt", Instant.ofEpochMilli(token.expiresAt).toString());
            item.put("remainingSeconds", Math.max(0, (token.expiresAt - System.currentTimeMillis()) / 1000));
            result.add(item);
        }
        // activeTokens() 已按 expiresAt 升序排列；expiresAt 在返回给前端时是 ISO 字符串，
        // 不能在这里再按 long 排序，否则会抛 String cannot be cast to Long。
        return result;
    }

    synchronized void revoke(String id) {
        Token found = tokens.values().stream().filter(token -> token.id.equals(id)).findFirst().orElse(null);
        if (found == null) return;
        tokens.remove(found.username);
        closeSessions(found.username);
    }

    synchronized Map<String, Object> tokenForTest(String username) {
        Token token = tokens.get(username);
        if (token == null) return Map.of();
        return Map.of("instanceId", token.instanceId, "expiresAt", token.expiresAt);
    }

    private void startServer() throws IOException {
        if (server != null && server.isStarted()) return;
        stopServer();
        SshServer ssh = SshServer.setUpDefaultServer();
        ssh.setHost("0.0.0.0");
        ssh.setPort(port);
        ssh.setKeyPairProvider(new SimpleGeneratorHostKeyProvider(dataDir.resolve("sftp-hostkey.ser")));
        ssh.setForwardingFilter(RejectAllForwardingFilter.INSTANCE);
        ssh.setUserAuthFactories(List.of(new UserAuthPasswordFactory()));
        ssh.setPasswordAuthenticator((username, password, session) -> {
            Token token = tokens.get(username);
            if (token == null || token.expiresAt <= System.currentTimeMillis()) return false;
            return MessageDigest.isEqual(token.password.getBytes(StandardCharsets.UTF_8),
                    password == null ? new byte[0] : password.getBytes(StandardCharsets.UTF_8));
        });
        fileSystem = new VirtualFileSystemFactory();
        ssh.setFileSystemFactory(fileSystem);
        ssh.setSubsystemFactories(List.of(new SftpSubsystemFactory()));
        try {
            ssh.start();
        } catch (IOException e) {
            throw new IllegalStateException("SFTP 端口 " + port + " 启动失败，可能已被占用：" + e.getMessage(), e);
        }
        server = ssh;
        context.info("临时 SFTP 网关已启动：0.0.0.0:" + port);
    }

    private void stopServer() {
        if (server != null) {
            try {
                server.stop(true);
            } catch (Exception ignored) {
            }
            server = null;
            fileSystem = null;
        }
    }

    private void cleanup() {
        long now = System.currentTimeMillis();
        for (Token token : new ArrayList<>(tokens.values())) {
            if (token.expiresAt <= now) expire(token.username, token.id);
        }
    }

    private void expire(String username, String tokenId) {
        Token token = tokens.get(username);
        if (token == null || !token.id.equals(tokenId)) return;
        tokens.remove(username);
        closeSessions(username);
        context.info("临时 SFTP 令牌已过期：" + username);
    }

    private void closeSessions(String username) {
        SshServer ssh = server;
        if (ssh == null) return;
        for (Session session : ssh.getActiveSessions()) {
            try {
                if (username.equals(session.getUsername())) session.close(true);
            } catch (Exception ignored) {
            }
        }
    }

    private List<Token> activeTokens() {
        long now = System.currentTimeMillis();
        return tokens.values().stream()
                .filter(token -> token.expiresAt > now)
                .sorted(Comparator.comparingLong(token -> token.expiresAt))
                .toList();
    }

    private void readSettings() {
        if (!Files.isRegularFile(settingsFile)) return;
        try {
            Object parsed = Json.MAPPER.readValue(Files.readAllBytes(settingsFile), Object.class);
            if (parsed instanceof Map<?, ?> map) {
                int value = PortRegistry.number(map.get("port"), 2222);
                if (value >= 1 && value <= 65535) port = value;
            }
        } catch (Exception ignored) {
        }
    }

    private void writeSettings() throws IOException {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("port", port);
        Files.write(settingsFile, Json.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsBytes(data));
    }

    private String random(int bytes) {
        byte[] data = new byte[bytes];
        random.nextBytes(data);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(data);
    }

    private static String stripPort(String host) {
        String value = host == null ? "" : host.trim();
        if (value.isEmpty()) return "服务器地址";
        if (value.startsWith("[")) {
            int end = value.indexOf(']');
            return end > 0 ? value.substring(1, end) : value;
        }
        int colon = value.lastIndexOf(':');
        if (colon > 0 && value.indexOf(':') == colon) return value.substring(0, colon);
        return value;
    }

    synchronized void shutdown() {
        scheduler.shutdownNow();
        tokens.clear();
        stopServer();
    }

    private record Token(String id, String username, String password, String instanceId,
                         String instanceName, long createdAt, long expiresAt) {
    }
}
