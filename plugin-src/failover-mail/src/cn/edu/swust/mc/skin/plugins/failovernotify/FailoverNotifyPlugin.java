package cn.edu.swust.mc.skin.plugins.failovernotify;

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
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * 故障邮件通知：备用站上的插件监听故障切换标记，在切到阿里云备用站和切回生产站时
 * 向管理后台配置的多个邮箱发送通知。仅注册后台页面，不提供公开页面。
 */
public final class FailoverNotifyPlugin implements SkinPlugin {
    private static final String ID = "failover-mail";
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
            .withZone(ZoneId.systemDefault());
    private static final Pattern EMAIL = Pattern.compile("^[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}$");
    private static final int MAX_RECIPIENTS = 20;
    private static final long RETRY_MILLIS = 5 * 60 * 1000L;

    private PluginContext context;
    private Path configFile;
    private Path stateFile;
    private Path activeFile;
    private Path graceFile;
    private ScheduledExecutorService scheduler;
    private volatile long lastAttempt;
    private volatile String lastAttemptEvent = "";
    private long activeSince;

    @Override
    public void activate(PluginContext context) throws Exception {
        this.context = context;
        Path dataDir = context.dataDir();
        configFile = dataDir.resolve("config.json");
        Path root = Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
        stateFile = root.resolve(".failover-mail-state.json");
        activeFile = root.resolve(".failover-active");
        graceFile = root.resolve(".failover-grace");
        if (!Files.isRegularFile(configFile)) saveConfig(true, List.of());

        context.registerAdminRoute("GET", "/admin/config", this::getConfig);
        context.registerAdminRoute("PUT", "/admin/config", this::putConfig);
        context.registerAdminRoute("POST", "/admin/test", this::test);
        scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "failover-mail");
            thread.setDaemon(true);
            return thread;
        });
        scheduler.scheduleWithFixedDelay(this::checkSafely, 8, 15, TimeUnit.SECONDS);
        context.info("故障邮件通知插件已就绪");
    }

    @Override
    public void deactivate() {
        if (scheduler != null) scheduler.shutdownNow();
        scheduler = null;
    }

    private Object getConfig(PluginRequest request) throws IOException {
        Map<String, Object> config = readConfig();
        Map<String, Object> state = readState();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", Boolean.TRUE.equals(config.get("enabled")));
        out.put("recipients", config.get("recipients"));
        out.put("lastEvent", state.getOrDefault("lastEvent", ""));
        out.put("lastEventAt", state.getOrDefault("lastEventAt", ""));
        return out;
    }

    private Object putConfig(PluginRequest request) throws IOException {
        Map<String, Object> body = request.json();
        boolean enabled = body.containsKey("enabled")
                ? Authz.bool(body.get("enabled")) : Boolean.TRUE.equals(readConfig().get("enabled"));
        List<String> recipients = parseRecipients(body.get("recipients"));
        if (recipients.size() > MAX_RECIPIENTS) {
            throw Web.badRequest("最多只能填写 " + MAX_RECIPIENTS + " 个邮箱");
        }
        saveConfig(enabled, recipients);
        context.info("故障邮件通知配置已更新：" + recipients.size() + " 个收件人");
        return getConfig(request);
    }

    private Object test(PluginRequest request) throws IOException {
        Map<String, Object> config = readConfig();
        @SuppressWarnings("unchecked")
        List<String> recipients = (List<String>) config.getOrDefault("recipients", List.of());
        if (recipients.isEmpty()) throw Web.badRequest("请先填写收件邮箱");
        List<String> ok = new ArrayList<>();
        List<String> failed = new ArrayList<>();
        for (String email : recipients) {
            if (context.sendMail(email, "【星空社】故障邮件通知测试", testHtml())) ok.add(email);
            else failed.add(email);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("sent", ok);
        out.put("failed", failed);
        return out;
    }

    private void checkSafely() {
        try {
            check();
        } catch (Exception e) {
            context.warn("检查故障状态失败：" + e.getMessage());
        }
    }

    private void check() throws IOException {
        Map<String, Object> config = readConfig();
        if (!Boolean.TRUE.equals(config.get("enabled"))) return;
        @SuppressWarnings("unchecked")
        List<String> recipients = (List<String>) config.getOrDefault("recipients", List.of());
        if (recipients.isEmpty()) return;

        boolean active = Files.exists(activeFile);
        boolean grace = Files.exists(graceFile);
        Map<String, Object> state = readState();
        String lastEvent = Authz.str(state.get("lastEvent"));
        long now = System.currentTimeMillis();
        String event = null;
        if (grace && !"recovered".equals(lastEvent)) {
            activeSince = 0;
            event = "recovered";
        } else if (active && !grace && !"failover".equals(lastEvent)) {
            // 切换脚本先写标记、再更新 DNS；如果 DNS 更新失败会删除标记。
            // 等标记稳定 20 秒再发信，避免一次失败的切换尝试误发告警。
            if (activeSince == 0) activeSince = now;
            if (now - activeSince >= 20000) event = "failover";
        } else if (!active) {
            activeSince = 0;
        }
        if (event == null) return;

        if (event.equals(lastAttemptEvent) && now - lastAttempt < RETRY_MILLIS) return;
        lastAttemptEvent = event;
        lastAttempt = now;

        String subject = "failover".equals(event)
                ? "【星空社】生产服务器异常，已切换至阿里云备用站"
                : "【星空社】生产服务器已恢复，已切回生产站";
        String html = eventHtml(event);
        int sent = 0;
        for (String email : recipients) {
            if (context.sendMail(email, subject, html)) sent++;
        }
        if (sent > 0) {
            state.put("lastEvent", event);
            state.put("lastEventAt", TIME.format(Instant.now()));
            writeState(state);
            context.info("故障邮件已发送（" + event + "）：成功 " + sent + "/" + recipients.size());
        } else {
            context.warn("故障邮件发送失败（" + event + "），将稍后重试");
        }
    }

    private Map<String, Object> readConfig() throws IOException {
        if (!Files.isRegularFile(configFile)) return Map.of("enabled", true, "recipients", List.of());
        Map<String, Object> raw = Json.MAPPER.readValue(configFile.toFile(), Map.class);
        boolean enabled = !raw.containsKey("enabled") || Authz.bool(raw.get("enabled"));
        List<String> recipients = parseRecipients(raw.get("recipients"));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", enabled);
        out.put("recipients", recipients);
        return out;
    }

    private void saveConfig(boolean enabled, List<String> recipients) throws IOException {
        Files.createDirectories(configFile.getParent());
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("enabled", enabled);
        data.put("recipients", recipients);
        writeAtomic(configFile, Json.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(data));
    }

    private Map<String, Object> readState() {
        try {
            if (!Files.isRegularFile(stateFile)) return new LinkedHashMap<>();
            return new LinkedHashMap<>(Json.MAPPER.readValue(stateFile.toFile(), Map.class));
        } catch (Exception e) {
            return new LinkedHashMap<>();
        }
    }

    private void writeState(Map<String, Object> state) {
        try {
            writeAtomic(stateFile, Json.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(state));
        } catch (IOException e) {
            context.warn("保存故障邮件状态失败：" + e.getMessage());
        }
    }

    @SuppressWarnings("unchecked")
    private List<String> parseRecipients(Object raw) {
        List<String> values = new ArrayList<>();
        if (raw instanceof List<?> list) {
            for (Object item : list) values.add(Authz.str(item));
        } else {
            values.addAll(List.of(Authz.str(raw).split("[\\s,;，；]+")));
        }
        Set<String> unique = new LinkedHashSet<>();
        for (String value : values) {
            String email = value == null ? "" : value.trim();
            if (email.isEmpty()) continue;
            if (!EMAIL.matcher(email).matches()) throw Web.badRequest("邮箱格式不正确：" + email);
            unique.add(email);
        }
        return new ArrayList<>(unique);
    }

    private void writeAtomic(Path file, String content) throws IOException {
        Files.createDirectories(file.getParent());
        Path temp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.writeString(temp, content, StandardCharsets.UTF_8);
        try {
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (Exception e) {
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private String eventHtml(String event) {
        String time = TIME.format(Instant.now());
        boolean failover = "failover".equals(event);
        String title = failover ? "生产服务器异常，已切换到阿里云备用站" : "生产服务器已恢复，已切回生产站";
        String body = failover
                ? """
                  <p>生产服务器的健康检查连续失败，系统已自动把 <b>www.swustmc.com</b> 和裸域切换到阿里云备用站。</p>
                  <p>备用站可继续使用登录、账号、皮肤、Yggdrasil 认证和域功能；服务器面板实例与端口数据不会同步，故障期间面板相关功能不可用。</p>
                  <p>DNS 缓存最长 10 分钟，部分用户可能暂时仍看到旧地址。</p>
                  """
                : """
                  <p>生产服务器已恢复，备用站已完成数据反向同步，系统已把 <b>www.swustmc.com</b> 和裸域切回生产站。</p>
                  <p>目前处于 15 分钟代理窗口，仍被旧 DNS 缓存指向备用站的请求会转发到生产站，不会写入备用库造成数据丢失。</p>
                  <p>窗口结束后备用站恢复本地服务，生产同步任务继续运行。</p>
                  """;
        return """
                <!doctype html>
                <html lang="zh-CN"><body style="margin:0;padding:0;background:#f3f7fb;font-family:Arial,'Microsoft YaHei',sans-serif;color:#1d2b3a">
                <div style="max-width:600px;margin:32px auto;padding:30px;background:#fff;border:1px solid #dbe6f0;border-radius:14px">
                  <p style="margin:0 0 8px;font-size:12px;letter-spacing:2px;color:#5b7892">SWUST SKIN SERVER</p>
                  <h2 style="margin:0 0 18px;font-size:22px">%s</h2>
                  <p style="margin:0 0 12px;color:#66788a">时间：%s</p>
                  %s
                  <p style="margin:20px 0 0;color:#7a8794;font-size:12px">本邮件由皮肤站故障邮件通知插件自动发送。</p>
                </div></body></html>
                """.formatted(title, time, body);
    }

    private String testHtml() {
        return """
                <!doctype html><html lang="zh-CN"><body style="font-family:Arial,'Microsoft YaHei',sans-serif">
                <h2>故障邮件通知测试</h2>
                <p>如果你收到这封邮件，说明皮肤站的 SMTP 配置和故障邮件通知插件工作正常。</p>
                <p>正式通知会在生产站切换到阿里云备用站，以及恢复切回生产站时发送。</p>
                </body></html>
                """;
    }
}
