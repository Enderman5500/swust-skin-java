package cn.edu.swust.mc.skin;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 启动器「浏览器登录」：设备码授权流程。
 *
 * 1. 启动器 POST /api/auth/launcher/device 领取 deviceCode + userCode；
 * 2. 启动器打开浏览器 /#/launcher-login?code=USER_CODE；
 * 3. 网页复用当前登录会话，用户确认授权（无需再次输入密码）；
 * 4. 启动器用 deviceCode 轮询 /api/auth/launcher/device/token 换取 Yggdrasil 令牌。
 *
 * deviceCode 只保存在启动器侧，服务端只存 SHA-256；userCode 可公开但一次性使用。
 */
public final class LauncherLogin {
    private static final int CODE_MINUTES = 10;
    private static final int POLL_SECONDS = 2;

    private LauncherLogin() {
    }

    public static void register(App app) {
        Web.Router router = app.router;

        router.post("/api/auth/launcher/device", ctx -> {
            ensureEnabled(app);
            String ip = Web.clientIp(ctx.exchange, app.config.trustProxy);
            app.rateLimiter.hit("launcher-device:" + ip, 20, 10 * 60 * 1000L,
                    "登录请求过于频繁，请稍后再试");

            Map<String, Object> body = ctx.json();
            String clientName = Authz.str(body.get("clientName")).trim();
            if (clientName.length() > 40) clientName = clientName.substring(0, 40);
            if (clientName.isEmpty()) clientName = "星启启动器";

            clean(app);
            String deviceCode = Security.randomToken(32);
            String userCode = newUserCode(app.db);
            String now = Security.isoNow();
            String expiresAt = Instant.now().plus(CODE_MINUTES, ChronoUnit.MINUTES).toString();
            app.db.update("""
                    INSERT INTO launcher_login_requests
                    (device_hash, user_code, status, client_name, created_at, expires_at)
                    VALUES (?, ?, 'PENDING', ?, ?, ?)
                    """, Security.sha256(deviceCode), userCode, clientName, now, expiresAt);

            Map<String, Object> out = new LinkedHashMap<>();
            out.put("deviceCode", deviceCode);
            out.put("userCode", userCode);
            out.put("verificationUrl", app.config.baseUrl.replaceAll("/+$", "")
                    + "/#/launcher-login?code=" + userCode);
            out.put("interval", POLL_SECONDS);
            out.put("expiresIn", CODE_MINUTES * 60);
            ctx.ok(out);
        });

        router.get("/api/auth/launcher/device/info", ctx -> {
            String ip = Web.clientIp(ctx.exchange, app.config.trustProxy);
            app.rateLimiter.hit("launcher-info:" + ip, 60, 10 * 60 * 1000L,
                    "查询过于频繁，请稍后再试");

            String code = normalizeCode(ctx.query("code"));
            if (code.isEmpty()) throw Web.badRequest("缺少登录码");
            Map<String, Object> row = byCode(app.db, code);
            if (row == null) throw Web.notFound("登录请求不存在或已失效");
            ensureFresh(app, row);

            Map<String, Object> out = new LinkedHashMap<>();
            out.put("status", Authz.str(row.get("status")));
            out.put("clientName", Authz.str(row.get("client_name")));
            out.put("expiresAt", Authz.str(row.get("expires_at")));
            out.put("siteName", Settings.get(app.db, "site_name"));
            out.put("loggedIn", ctx.user != null);
            if (ctx.user != null) out.put("user", publicUser(ctx.user));
            ctx.ok(out);
        });

        router.post("/api/auth/launcher/device/approve", ctx -> {
            ensureEnabled(app);
            if (ctx.session == null) throw Web.forbidden("请使用网页登录会话授权");
            AuthUser user = Auth.requireUser(ctx);
            String ip = Web.clientIp(ctx.exchange, app.config.trustProxy);
            app.rateLimiter.hit("launcher-approve:" + ip, 20, 10 * 60 * 1000L,
                    "授权操作过于频繁，请稍后再试");
            app.rateLimiter.hit("launcher-approve-user:" + user.id, 10, 10 * 60 * 1000L,
                    "授权操作过于频繁，请稍后再试");

            Map<String, Object> body = ctx.json();
            String code = normalizeCode(Authz.str(body.get("code")));
            if (code.isEmpty()) throw Web.badRequest("缺少登录码");
            Map<String, Object> row = byCode(app.db, code);
            if (row == null) throw Web.notFound("登录请求不存在或已失效");
            ensureFresh(app, row);

            String status = Authz.str(row.get("status"));
            if ("PENDING".equals(status)) {
                int changed = app.db.update("""
                        UPDATE launcher_login_requests
                        SET status = 'APPROVED', user_id = ?, approved_at = ?
                        WHERE device_hash = ? AND status = 'PENDING'
                        """, user.id, Security.isoNow(), row.get("device_hash"));
                if (changed == 0) throw Web.conflict("登录请求状态已变化，请回到启动器重新发起");
            } else if ("APPROVED".equals(status)) {
                if (!user.id.equals(Authz.str(row.get("user_id")))) {
                    throw Web.conflict("该登录请求已被其他账号授权");
                }
            } else {
                throw Web.conflict("该登录请求已完成或已取消");
            }

            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("user", publicUser(user));
            ctx.ok(out);
        });

        router.post("/api/auth/launcher/device/token", ctx -> {
            ensureEnabled(app);
            Map<String, Object> body = ctx.json();
            String deviceCode = Authz.str(body.get("deviceCode")).trim();
            if (deviceCode.isEmpty()) throw Web.badRequest("缺少设备码");
            Map<String, Object> row = app.db.one("""
                    SELECT * FROM launcher_login_requests WHERE device_hash = ?
                    """, Security.sha256(deviceCode));
            if (row == null) throw new Web.HttpError(410, "expired", "登录请求不存在或已过期");
            ensureFresh(app, row);

            String status = Authz.str(row.get("status"));
            if ("PENDING".equals(status)) {
                ctx.ok(Map.of("status", "pending"));
                return;
            }
            if ("DENIED".equals(status)) throw Web.forbidden("登录请求已被拒绝");
            if (!"APPROVED".equals(status)) {
                throw new Web.HttpError(410, "expired", "登录请求已完成，请重新发起");
            }

            int changed = app.db.update("""
                    UPDATE launcher_login_requests SET status = 'CONSUMED'
                    WHERE device_hash = ? AND status = 'APPROVED'
                    """, row.get("device_hash"));
            if (changed == 0) throw new Web.HttpError(410, "expired", "登录请求已完成，请重新发起");

            String userId = Authz.str(row.get("user_id"));
            Map<String, Object> user = app.db.one("SELECT * FROM users WHERE id = ?", userId);
            if (user == null) throw Web.forbidden("账号不存在");
            String clientToken = Authz.str(body.get("clientToken")).trim();
            if (clientToken.length() > 64) clientToken = clientToken.substring(0, 64);

            Map<String, Object> token;
            try {
                token = app.yggdrasil.issueForUser(userId,
                        clientToken.isEmpty() ? null : clientToken);
            } catch (Yggdrasil.YggdrasilError e) {
                throw new Web.HttpError(e.status, e.code, e.getMessage());
            }
            Map<String, Object> out = new LinkedHashMap<>(token);
            out.put("status", "approved");
            out.put("serverName", Settings.get(app.db, "site_name"));
            out.put("username", Authz.str(user.get("username")));
            out.put("nickname", Authz.str(user.get("nickname")));
            ctx.ok(out);
        });
    }

    private static void ensureEnabled(App app) {
        if (!app.yggdrasil.enabled()) {
            throw new Web.HttpError(403, "yggdrasil_disabled", "本站未启用 Yggdrasil 认证");
        }
    }

    private static void clean(App app) {
        app.db.update("DELETE FROM launcher_login_requests WHERE expires_at <= ?", Security.isoNow());
    }

    private static Map<String, Object> byCode(Database db, String code) {
        return db.one("SELECT * FROM launcher_login_requests WHERE user_code = ?", code);
    }

    private static void ensureFresh(App app, Map<String, Object> row) {
        if (Authz.str(row.get("expires_at")).compareTo(Security.isoNow()) <= 0) {
            app.db.update("DELETE FROM launcher_login_requests WHERE device_hash = ?", row.get("device_hash"));
            throw new Web.HttpError(410, "expired", "登录请求已过期，请回到启动器重新发起");
        }
    }

    /** 12 位十六进制，显示为 XXXX-XXXX-XXXX；48 bit 熵 + IP 限流，避免被枚举。 */
    private static String newUserCode(Database db) {
        for (int i = 0; i < 20; i++) {
            String raw = Security.randomHex(6).toUpperCase(Locale.ROOT);
            String code = raw.substring(0, 4) + "-" + raw.substring(4, 8) + "-" + raw.substring(8, 12);
            if (byCode(db, code) == null) return code;
        }
        throw new IllegalStateException("无法生成启动器登录码");
    }

    private static String normalizeCode(String value) {
        String raw = String.valueOf(value == null ? "" : value)
                .replaceAll("[^0-9A-Fa-f]", "").toUpperCase(Locale.ROOT);
        if (raw.length() != 12) return "";
        return raw.substring(0, 4) + "-" + raw.substring(4, 8) + "-" + raw.substring(8, 12);
    }

    private static Map<String, Object> publicUser(AuthUser user) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", user.id);
        out.put("username", user.username);
        out.put("nickname", user.nickname);
        out.put("avatar", Avatars.url(user.avatarFileId));
        return out;
    }
}
