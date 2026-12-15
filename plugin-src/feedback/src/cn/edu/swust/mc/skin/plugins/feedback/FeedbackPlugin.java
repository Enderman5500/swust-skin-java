package cn.edu.swust.mc.skin.plugins.feedback;

import cn.edu.swust.mc.skin.AuthUser;
import cn.edu.swust.mc.skin.Config;
import cn.edu.swust.mc.skin.MailService;
import cn.edu.swust.mc.skin.Web;
import cn.edu.swust.mc.skin.plugin.PluginContext;
import cn.edu.swust.mc.skin.plugin.PluginRequest;
import cn.edu.swust.mc.skin.plugin.SkinPlugin;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 问题反馈插件入口。
 *
 * <p>宿主路由为精确匹配，所有动态参数统一通过查询串（反馈 ID）或 JSON body 传递。
 * 用户端接口只服务当前登录者本人，管理端接口由宿主按管理员身份保护。
 */
public final class FeedbackPlugin implements SkinPlugin {

    private FeedbackService service;
    private FeedbackNotifier notifier;

    @Override
    public void activate(PluginContext ctx) throws Exception {
        FeedbackStore store = new FeedbackStore(ctx);
        Config config = null;
        MailService mail = null;
        try {
            config = new Config();
            mail = new MailService(config);
        } catch (Throwable e) {
            ctx.warn("邮件服务初始化失败，通知功能将不可用：" + e.getMessage());
        }
        notifier = new FeedbackNotifier(store, ctx, config, mail);
        service = new FeedbackService(store, notifier);
        ctx.info("数据目录：" + ctx.dataDir());

        // ---------------- 用户端 ----------------
        ctx.registerRoute("GET", "/me/feedbacks", request ->
                service.myPage(requireUser(request), query(request)));
        ctx.registerRoute("GET", "/categories", request -> {
            requireUser(request);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("records", service.userCategories());
            return result;
        });
        ctx.registerRoute("GET", "/notify-preview", request -> {
            AuthUser user = requireUser(request);
            return service.notifyPreview(request.query("categoryId"), user.id);
        });
        ctx.registerRoute("GET", "/notify-send-quota", request ->
                service.notifySendQuota(requireUser(request)));
        ctx.registerRoute("GET", "/me/stats", request ->
                service.myStats(requireUser(request)));
        ctx.registerRoute("GET", "/me/feedback", request ->
                service.myFeedback(requireUser(request), feedbackId(request)));
        ctx.registerRoute("POST", "/me/feedbacks", request ->
                service.submit(requireUser(request), request.json()));
        ctx.registerRoute("PUT", "/me/feedback", request ->
                service.update(requireUser(request), feedbackId(request), request.json()));
        ctx.registerRoute("POST", "/me/comment", request -> {
            Map<String, Object> body = request.json();
            return service.comment(requireUser(request), feedbackId(request), text(body.get("content")));
        });
        ctx.registerRoute("POST", "/me/archive", request ->
                service.archive(requireUser(request), feedbackId(request)));
        ctx.registerRoute("DELETE", "/me/feedback", request -> {
            service.withdraw(requireUser(request), feedbackId(request));
            return Map.of("deleted", true);
        });
        ctx.registerRoute("POST", "/attachment", request -> {
            requireUser(request);
            try {
                return service.uploadAttachment(
                        request.body((int) FeedbackService.MAX_ATTACHMENT_BYTES), request.query("name"));
            } catch (Web.HttpError e) {
                throw e;
            } catch (Throwable e) {
                // 把底层链接/存储异常转成可读错误，避免只剩“服务器内部错误”。
                String reason = e.getMessage();
                if (reason == null || reason.isBlank()) reason = e.getClass().getSimpleName();
                if (reason.length() > 160) reason = reason.substring(0, 160);
                throw new Web.HttpError(500, "attachment_failed", "附件上传失败：" + reason);
            }
        });
        // 附件使用不可猜测的随机文件名，允许直接以图片方式访问，避免反向代理或跨端场景下因登录态丢失而无法预览。
        ctx.registerRoute("GET", "/attachment", request ->
                service.attachment(request.query("file")));
        // 以 JSON data URL 返回附件，兼容不支持 PluginResponse 二进制的宿主版本。
        ctx.registerRoute("GET", "/attachment-data", request ->
                service.attachmentData(request.query("file")));

        // ---------------- 管理端 ----------------
        ctx.registerAdminRoute("GET", "/admin/feedbacks", request -> service.adminPage(query(request)));
        ctx.registerAdminRoute("GET", "/admin/stats", request -> service.adminStats());
        ctx.registerAdminRoute("GET", "/admin/categories", request -> service.adminCategories());
        ctx.registerAdminRoute("POST", "/admin/category/save", request ->
                service.saveCategory(request.json()));
        ctx.registerAdminRoute("POST", "/admin/category/delete", request -> {
            Map<String, Object> body = request.json();
            return service.deleteCategory(required(text(body.get("id")), "id"));
        });
        ctx.registerAdminRoute("GET", "/admin/notifications", request ->
                notifier.settingsForAdmin());
        ctx.registerAdminRoute("POST", "/admin/notifications", request ->
                notifier.saveSettings(request.json()));
        ctx.registerAdminRoute("POST", "/admin/notifications/test", request -> {
            notifier.sendTest(requireUser(request));
            return Map.of("sent", true);
        });
        ctx.registerAdminRoute("GET", "/admin/feedback", request ->
                service.adminFeedback(feedbackId(request)));
        ctx.registerAdminRoute("POST", "/admin/reply", request -> service.adminReply(
                operator(request), feedbackId(request), text(request.json().get("content"))));
        ctx.registerAdminRoute("POST", "/admin/note", request -> service.adminNote(
                operator(request), feedbackId(request), text(request.json().get("content"))));
        ctx.registerAdminRoute("PUT", "/admin/status", request -> {
            Map<String, Object> body = request.json();
            return service.adminStatus(operator(request), feedbackId(request),
                    text(body.get("status")), text(body.get("note")), notifyFlag(body));
        });
        ctx.registerAdminRoute("POST", "/admin/archive", request ->
                service.adminArchive(operator(request), feedbackId(request)));
        ctx.registerAdminRoute("PUT", "/admin/assignee", request -> {
            Map<String, Object> body = request.json();
            return service.adminAssign(operator(request), feedbackId(request),
                    assigneeInput(body), notifyFlag(body));
        });
        ctx.registerAdminRoute("PUT", "/admin/severity", request -> service.adminSeverity(
                operator(request), feedbackId(request), text(request.json().get("severity"))));
        ctx.registerAdminRoute("DELETE", "/admin/feedback", request -> {
            service.adminDelete(feedbackId(request));
            return Map.of("deleted", true);
        });

        ctx.info("问题反馈插件已就绪");
    }

    @Override
    public void deactivate() {
        if (notifier != null) notifier.shutdown();
    }

    private static AuthUser requireUser(PluginRequest request) {
        AuthUser user = request.user();
        if (user == null) throw Web.unauthorized("请先登录");
        return user;
    }

    private static AuthUser operator(PluginRequest request) {
        AuthUser user = request.user();
        if (user == null) throw Web.unauthorized("请先登录");
        if (!user.admin) throw Web.forbidden("没有权限执行此操作");
        return user;
    }

    private static String feedbackId(PluginRequest request) {
        return required(request.query("id"), "id");
    }

    private static String required(String value, String name) {
        if (value == null || value.isBlank()) throw Web.badRequest("缺少参数：" + name);
        return value.trim();
    }

    private static FeedbackService.Query query(PluginRequest request) {
        return new FeedbackService.Query(
                text(request.query("keyword")),
                filterStatus(request.query("status")),
                filterType(request.query("type")),
                filterSeverity(request.query("severity")),
                text(request.query("categoryId")),
                text(request.query("assigneeId")),
                bool(request.query("unassigned")),
                bool(request.query("open")),
                text(request.query("authorId")),
                time(request.query("from")),
                time(request.query("to")),
                number(request.query("page"), 1),
                number(request.query("size"), 10));
    }

    private static List<Map<String, String>> assigneeInput(Map<String, Object> body) {
        List<Map<String, String>> result = new ArrayList<>();
        Object raw = body.get("assignees");
        if (raw instanceof List<?> items) {
            for (Object item : items) {
                Map<String, String> entry = new LinkedHashMap<>();
                if (item instanceof Map<?, ?> map) {
                    entry.put("id", text(map.get("id")));
                    entry.put("name", text(map.get("name")));
                    entry.put("email", text(map.get("email")));
                } else if (item != null) {
                    entry.put("id", text(item));
                    entry.put("name", text(item));
                }
                result.add(entry);
            }
        }
        if (result.isEmpty() && body.get("assigneeIds") instanceof List<?> ids) {
            for (Object id : ids) {
                Map<String, String> entry = new LinkedHashMap<>();
                entry.put("id", text(id));
                entry.put("name", text(id));
                result.add(entry);
            }
        }
        return result;
    }

    private static String filterStatus(String raw) {
        String value = filterValue(raw);
        if (value.isEmpty()) return "";
        return switch (value) {
            case "pending", "processing", "resolved", "rejected", "archived" -> value;
            case "closed" -> "archived";
            default -> "";
        };
    }

    private static String filterType(String raw) {
        String value = filterValue(raw);
        return switch (value) {
            case "bug", "suggestion", "question", "other" -> value;
            default -> "";
        };
    }

    private static String filterSeverity(String raw) {
        String value = filterValue(raw);
        return switch (value) {
            case "low", "normal", "high", "critical" -> value;
            default -> "";
        };
    }

    private static String filterValue(String raw) {
        if (raw == null) return "";
        String value = raw.trim().toLowerCase(Locale.ROOT);
        return "all".equals(value) ? "" : value;
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static boolean bool(String raw) {
        if (raw == null) return false;
        String value = raw.trim();
        return "true".equalsIgnoreCase(value) || "1".equals(value);
    }

    /** 请求体里的 notify 开关；缺省视为发送（保持接口兼容）。 */
    private static boolean notifyFlag(Map<String, Object> body) {
        if (body == null || !body.containsKey("notify")) return true;
        Object value = body.get("notify");
        if (value instanceof Boolean bool) return bool;
        String raw = text(value).trim();
        return !("false".equalsIgnoreCase(raw) || "0".equals(raw) || "no".equalsIgnoreCase(raw));
    }

    private static Long time(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static int number(String raw, int fallback) {
        if (raw == null || raw.isBlank()) return fallback;
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
