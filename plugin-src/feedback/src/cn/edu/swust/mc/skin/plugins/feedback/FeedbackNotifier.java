package cn.edu.swust.mc.skin.plugins.feedback;

import cn.edu.swust.mc.skin.AuthUser;
import cn.edu.swust.mc.skin.Config;
import cn.edu.swust.mc.skin.MailService;
import cn.edu.swust.mc.skin.Web;
import cn.edu.swust.mc.skin.plugin.PluginContext;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

/**
 * 反馈邮件提醒。
 *
 * <p>邮件在后台线程发送，发送失败只记录日志，不影响反馈主流程。收件人邮箱来自：
 * 分类默认处理人、当前处理人、通知设置里的默认处理人以及反馈提交时保存的作者邮箱。</p>
 */
final class FeedbackNotifier {

    private static final Pattern EMAIL = Pattern.compile("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$");
    private static final int DEFAULT_DAILY_LIMIT = 10;
    private static final int MAX_DAILY_LIMIT = 1000;
    private static final String DEFAULT_SUBJECT = "【{siteName}】问题反馈提醒：{title}";
    private static final String DEFAULT_BODY = """
            你好，{recipient}：

            {message}

            反馈：{title}
            分类：{category}
            类型：{type}
            严重程度：{severity}
            当前状态：{status}
            处理人：{assignees}

            查看详情：{url}
            """;
    private static final Map<String, String> TYPE_LABELS = Map.of(
            "bug", "缺陷反馈", "suggestion", "功能建议", "question", "使用咨询", "other", "其他");
    private static final Map<String, String> SEVERITY_LABELS = Map.of(
            "low", "轻微", "normal", "一般", "high", "严重", "critical", "致命");
    private static final Map<String, String> STATUS_LABELS = Map.of(
            "pending", "待处理", "processing", "处理中", "resolved", "已解决",
            "rejected", "不予处理", "archived", "已归档");

    private final FeedbackStore store;
    private final PluginContext context;
    private final Config config;
    private final MailService mail;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "feedback-mail");
        thread.setDaemon(true);
        return thread;
    });

    FeedbackNotifier(FeedbackStore store, PluginContext context, Config config, MailService mail) {
        this.store = store;
        this.context = context;
        this.config = config;
        this.mail = mail;
    }

    boolean mailReady() {
        return mail != null && mail.enabled();
    }

    void shutdown() {
        executor.shutdownNow();
    }

    // ------------------------------------------------------------------ 设置

    synchronized Map<String, Object> settings() {
        return settings(store.notifications());
    }

    synchronized Map<String, Object> settingsForAdmin() {
        Map<String, Object> result = settings();
        result.put("mailEnabled", mailReady());
        result.put("adminEmail", config == null ? "" : config.adminEmail);
        return result;
    }

    private static Map<String, Object> settings(Map<String, Object> stored) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("enabled", !stored.containsKey("enabled") || truthy(stored.get("enabled")));
        String subject = trim(str(stored.get("subjectTemplate")));
        result.put("subjectTemplate", subject.isEmpty() ? DEFAULT_SUBJECT : subject);
        String body = str(stored.get("bodyTemplate"));
        result.put("bodyTemplate", body.isBlank() ? DEFAULT_BODY : body);
        result.put("defaultAssignees", sanitizeAssignees(
                stored.get("defaultAssignees") != null ? stored.get("defaultAssignees") : stored.get("defaultAssignee")));
        int legacyLimit = dailyLimit(stored.get("dailyLimit"));
        result.put("receiveLimit", stored.containsKey("receiveLimit")
                ? dailyLimit(stored.get("receiveLimit")) : legacyLimit);
        result.put("sendLimit", stored.containsKey("sendLimit")
                ? dailyLimit(stored.get("sendLimit")) : legacyLimit);
        return result;
    }

    synchronized Map<String, Object> saveSettings(Map<String, Object> body) {
        String subject = trim(str(body.get("subjectTemplate")));
        if (subject.isEmpty()) subject = DEFAULT_SUBJECT;
        if (subject.length() > 240) throw Web.badRequest("邮件主题不能超过 240 个字符");
        String bodyTemplate = str(body.get("bodyTemplate"));
        if (bodyTemplate.isBlank()) bodyTemplate = DEFAULT_BODY;
        if (bodyTemplate.length() > 20000) throw Web.badRequest("邮件正文不能超过 20000 个字符");
        Map<String, Object> next = new LinkedHashMap<>();
        next.put("enabled", !body.containsKey("enabled") || truthy(body.get("enabled")));
        next.put("subjectTemplate", subject);
        next.put("bodyTemplate", bodyTemplate);
        Object rawAssignees = body.containsKey("defaultAssignees")
                ? body.get("defaultAssignees") : body.get("defaultAssignee");
        next.put("defaultAssignees", sanitizeAssignees(rawAssignees));
        int legacyLimit = dailyLimit(body.get("dailyLimit"));
        next.put("receiveLimit", body.containsKey("receiveLimit")
                ? dailyLimit(body.get("receiveLimit")) : legacyLimit);
        next.put("sendLimit", body.containsKey("sendLimit")
                ? dailyLimit(body.get("sendLimit")) : legacyLimit);
        store.writeNotifications(next);
        return settingsForAdmin();
    }

    /** 操作前预览：本次提交/通知预计会发给多少人，以及操作人今日是否还有发送额度。 */
    Map<String, Object> previewRecipients(List<Map<String, Object>> categoryAssignees, String actorId) {
        Map<String, Object> result = new LinkedHashMap<>();
        int count = 0;
        boolean sendAllowed = false;
        int sendRemaining = 0;
        if (mailReady()) {
            Map<String, Object> settings = settings();
            if (truthy(settings.get("enabled"))) {
                Set<String> emails = new LinkedHashSet<>();
                for (Map<String, Object> assignee : categoryAssignees) {
                    String email = trim(str(assignee.get("email")));
                    if (validEmail(email)) emails.add(email.toLowerCase());
                }
                if (emails.isEmpty()) {
                    for (Map<String, Object> person : sanitizeAssignees(settings.get("defaultAssignees"))) {
                        String email = trim(str(person.get("email")));
                        if (validEmail(email)) emails.add(email.toLowerCase());
                    }
                }
                if (emails.isEmpty() && config != null && validEmail(config.adminEmail)) {
                    emails.add(config.adminEmail.toLowerCase());
                }
                count = emails.size();
                if (count > 0) {
                    int limit = dailyLimit(settings.get("sendLimit"));
                    sendRemaining = store.sendQuotaRemaining(actorId, limit);
                    sendAllowed = sendRemaining > 0;
                }
            }
        }
        result.put("available", count > 0);
        result.put("recipients", count);
        result.put("sendAllowed", sendAllowed);
        result.put("sendRemaining", sendRemaining);
        return result;
    }

    /** 当前用户今日剩余的通知发送次数。 */
    Map<String, Object> sendQuota(String userId) {
        Map<String, Object> settings = settings();
        int limit = dailyLimit(settings.get("sendLimit"));
        int remaining = store.sendQuotaRemaining(userId, limit);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("limit", limit);
        result.put("remaining", remaining);
        result.put("allowed", remaining > 0);
        return result;
    }

    /** 发送测试邮件给当前管理员，同步返回结果，方便在远程环境验证 SMTP。 */
    void sendTest(AuthUser user) {
        if (user == null || !validEmail(user.email)) {
            throw Web.badRequest("当前账号没有可用邮箱，无法发送测试邮件");
        }
        if (!mailReady()) {
            throw new Web.HttpError(503, "mail_disabled",
                    "宿主邮件服务未启用或 SMTP 配置不完整，请检查 .env 中的 MAIL_* 配置");
        }
        Map<String, Object> settings = settings();
        Map<String, Object> doc = FeedbackStore.row();
        doc.put("id", "test");
        doc.put("title", "这是一封测试邮件");
        doc.put("authorName", FeedbackService.displayName(user));
        doc.put("categoryName", "测试分类");
        doc.put("type", "bug");
        doc.put("severity", "normal");
        doc.put("status", "pending");
        doc.put("assignees", new ArrayList<Map<String, Object>>());
        String message = "这是一封来自问题反馈插件的测试邮件，收到即表示通知配置可用。";
        String subject = renderSubject(settings, doc, FeedbackService.displayName(user), message);
        String html = renderBody(settings, doc, FeedbackService.displayName(user), message);
        try {
            mail.send(user.email, subject, html);
        } catch (IOException e) {
            throw new Web.HttpError(502, "mail_send_failed", "测试邮件发送失败：" + e.getMessage());
        }
    }

    // ------------------------------------------------------------------ 事件

    /** 新反馈：优先发给分类默认处理人；没有则发给通知设置里的默认处理人负责指派。 */
    void onSubmit(Map<String, Object> doc, List<Map<String, Object>> categoryAssignees, String actorId) {
        if (!mailReady()) return;
        Map<String, Object> settings = settings();
        if (!truthy(settings.get("enabled"))) return;

        Map<String, String> recipients = new LinkedHashMap<>();
        for (Map<String, Object> assignee : categoryAssignees) {
            String email = trim(str(assignee.get("email")));
            if (validEmail(email)) recipients.putIfAbsent(email, str(assignee.get("name")));
        }
        String message;
        if (!recipients.isEmpty()) {
            message = "你收到了一个新的问题反馈，请及时处理。";
        } else {
            for (Map<String, Object> person : sanitizeAssignees(settings.get("defaultAssignees"))) {
                String email = trim(str(person.get("email")));
                if (validEmail(email)) recipients.putIfAbsent(email, str(person.get("name")));
            }
            if (recipients.isEmpty() && config != null && validEmail(config.adminEmail)) {
                recipients.put(config.adminEmail, "管理员");
            }
            message = "有新的问题反馈需要你指派处理人，请前往反馈管理页处理。";
        }
        if (recipients.isEmpty() || !allowSend(settings, actorId)) return;
        sendAll(settings, doc, recipients, message);
    }

    /** 处理人名单变化：新增与移除的成员分别收到提醒（操作者本人除外）。 */
    void onAssigneesChanged(Map<String, Object> doc, List<Map<String, Object>> added,
                            List<Map<String, Object>> removed, String actorId) {
        if (!mailReady()) return;
        Map<String, Object> settings = settings();
        if (!truthy(settings.get("enabled"))) return;
        Map<String, String> addedRecipients = recipients(added, actorId);
        Map<String, String> removedRecipients = recipients(removed, actorId);
        if (addedRecipients.isEmpty() && removedRecipients.isEmpty()) return;
        if (!allowSend(settings, actorId)) return;
        if (!addedRecipients.isEmpty()) {
            sendAll(settings, doc, addedRecipients, "你被指派为以下反馈的处理人。");
        }
        if (!removedRecipients.isEmpty()) {
            sendAll(settings, doc, removedRecipients, "你已从以下反馈的处理人中移除。");
        }
    }

    /** 管理员给出结论（已解决 / 不予处理）时通知提交人。 */
    void onConcluded(Map<String, Object> doc, String status, String actorId) {
        if (!mailReady()) return;
        Map<String, Object> settings = settings();
        if (!truthy(settings.get("enabled"))) return;
        String email = trim(str(doc.get("authorEmail")));
        if (!validEmail(email)) return;
        String label = STATUS_LABELS.getOrDefault(status, status);
        Map<String, String> recipients = new LinkedHashMap<>();
        recipients.put(email, str(doc.get("authorName")));
        if (!allowSend(settings, actorId)) return;
        sendAll(settings, doc, recipients, "你的反馈已被标记为「" + label + "」。");
    }

    /** 消耗操作人的一次“确认发送通知”额度。 */
    private boolean allowSend(Map<String, Object> settings, String actorId) {
        int limit = dailyLimit(settings.get("sendLimit"));
        if (store.consumeSendQuota(actorId, limit)) return true;
        context.warn("用户 " + actorId + " 今日发送通知次数已达上限（" + limit + "），本次通知跳过");
        return false;
    }

    // ------------------------------------------------------------------ 发送

    private void sendAll(Map<String, Object> settings, Map<String, Object> doc,
                         Map<String, String> recipients, String message) {
        if (recipients.isEmpty()) return;
        int limit = dailyLimit(settings.get("receiveLimit"));
        int count = 0;
        for (Map.Entry<String, String> entry : recipients.entrySet()) {
            if (count++ >= 20) break;
            String email = entry.getKey();
            String name = entry.getValue();
            if (!store.consumeNotificationQuota(email, limit)) {
                context.warn("用户 " + email + " 今日通知已达上限（" + limit + "），本次通知跳过");
                continue;
            }
            String subject = renderSubject(settings, doc, name, message);
            String html = renderBody(settings, doc, name, message);
            executor.submit(() -> {
                try {
                    mail.send(email, subject, html);
                } catch (Exception e) {
                    context.warn("反馈邮件发送失败（" + email + "）：" + e.getMessage());
                }
            });
        }
    }

    private static Map<String, String> recipients(List<Map<String, Object>> people, String excludeId) {
        Map<String, String> result = new LinkedHashMap<>();
        Set<String> seen = new LinkedHashSet<>();
        for (Map<String, Object> person : people) {
            String id = str(person.get("id"));
            if (!excludeId.isBlank() && excludeId.equals(id)) continue;
            if (!seen.add(id)) continue;
            String email = trim(str(person.get("email")));
            if (validEmail(email)) result.putIfAbsent(email, str(person.get("name")));
        }
        return result;
    }

    private String renderSubject(Map<String, Object> settings, Map<String, Object> doc,
                                 String recipient, String message) {
        String subject = replace(str(settings.get("subjectTemplate")), values(doc, recipient, message));
        subject = subject.replace("\r", " ").replace("\n", " ").trim();
        if (subject.length() > 240) subject = subject.substring(0, 240);
        return subject.isEmpty() ? "问题反馈提醒" : subject;
    }

    private String renderBody(Map<String, Object> settings, Map<String, Object> doc,
                              String recipient, String message) {
        String template = escapeHtml(str(settings.get("bodyTemplate")));
        Map<String, String> values = values(doc, recipient, message);
        Map<String, String> escaped = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : values.entrySet()) {
            escaped.put(entry.getKey(), escapeHtml(entry.getValue()));
        }
        String body = replace(template, escaped).replace("\r\n", "\n").replace("\n", "<br>");
        return "<div style=\"font-family:-apple-system,BlinkMacSystemFont,'Segoe UI',sans-serif;"
                + "font-size:14px;line-height:1.8;color:#1f2d3d\">" + body + "</div>";
    }

    private Map<String, String> values(Map<String, Object> doc, String recipient, String message) {
        Map<String, String> values = new LinkedHashMap<>();
        values.put("title", str(doc.get("title")));
        values.put("id", str(doc.get("id")));
        values.put("author", str(doc.get("authorName")));
        values.put("category", str(doc.get("categoryName")).isEmpty() ? "未分类" : str(doc.get("categoryName")));
        values.put("type", TYPE_LABELS.getOrDefault(str(doc.get("type")), str(doc.get("type"))));
        values.put("severity", SEVERITY_LABELS.getOrDefault(str(doc.get("severity")), str(doc.get("severity"))));
        values.put("status", STATUS_LABELS.getOrDefault(str(doc.get("status")), str(doc.get("status"))));
        values.put("assignees", assigneeNames(doc));
        values.put("url", url());
        values.put("recipient", recipient == null || recipient.isBlank() ? "用户" : recipient);
        values.put("message", message == null ? "" : message);
        values.put("siteName", siteName());
        return values;
    }

    private String url() {
        String base = config == null ? "" : trim(config.baseUrl);
        return base + "/#/plugin/feedback";
    }

    private String siteName() {
        Map<String, Object> settings = context.settings();
        String shortName = trim(str(settings.get("site_short_name")));
        if (!shortName.isEmpty()) return shortName;
        String name = trim(str(settings.get("site_name")));
        return name.isEmpty() ? "星空社" : name;
    }

    private static String assigneeNames(Map<String, Object> doc) {
        List<String> names = new ArrayList<>();
        if (doc.get("assignees") instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> map) {
                    String name = str(map.get("name"));
                    if (!name.isBlank()) names.add(name);
                }
            }
        }
        return names.isEmpty() ? "尚未指派" : String.join("、", names);
    }

    private static String replace(String template, Map<String, String> values) {
        String result = template;
        for (Map.Entry<String, String> entry : values.entrySet()) {
            result = result.replace("{" + entry.getKey() + "}", entry.getValue());
        }
        return result;
    }

    private static Map<String, Object> sanitizeAssignee(Object raw) {
        Map<String, Object> result = new LinkedHashMap<>();
        String id = "";
        String name = "";
        String email = "";
        if (raw instanceof Map<?, ?> map) {
            id = trim(str(map.get("id")));
            name = trim(str(map.get("name")));
            email = trim(str(map.get("email"))).toLowerCase();
        }
        if (!validEmail(email)) {
            return result;
        }
        result.put("id", id);
        result.put("name", name.isEmpty() ? email : name);
        result.put("email", email);
        return result;
    }

    private static List<Map<String, Object>> sanitizeAssignees(Object raw) {
        List<Map<String, Object>> result = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        if (raw instanceof List<?> list) {
            for (Object item : list) {
                Map<String, Object> person = sanitizeAssignee(item);
                if (person.isEmpty()) continue;
                String email = str(person.get("email"));
                if (seen.add(email)) result.add(person);
            }
        } else {
            Map<String, Object> person = sanitizeAssignee(raw);
            if (!person.isEmpty()) result.add(person);
        }
        return result;
    }

    private static int dailyLimit(Object raw) {
        if (raw == null) return DEFAULT_DAILY_LIMIT;
        try {
            int value = Integer.parseInt(String.valueOf(raw).trim());
            return Math.max(1, Math.min(MAX_DAILY_LIMIT, value));
        } catch (NumberFormatException e) {
            return DEFAULT_DAILY_LIMIT;
        }
    }

    private static boolean validEmail(String value) {
        return value != null && !value.isBlank() && EMAIL.matcher(value.trim()).matches();
    }

    private static boolean truthy(Object value) {
        if (value instanceof Boolean bool) return bool;
        return value != null && Boolean.parseBoolean(String.valueOf(value));
    }

    private static String str(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static String trim(String value) {
        return value == null ? "" : value.trim();
    }

    private static String escapeHtml(String value) {
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&#39;");
    }
}
