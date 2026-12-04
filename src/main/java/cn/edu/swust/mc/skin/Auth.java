package cn.edu.swust.mc.skin;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class Auth {
    private static final String DUMMY_HASH = Security.hashPassword(Security.randomToken(16));

    private Auth() {
    }

    public record Credentials(Map<String, Object> row, boolean needsRehash) {
    }

    public record LoginResult(Credentials credentials, boolean ambiguous) {
        static LoginResult invalidResult() {
            return new LoginResult(null, false);
        }

        static LoginResult ambiguousResult() {
            return new LoginResult(null, true);
        }
    }

    public record CreatedSession(String token, String csrf, String expiresAt) {
    }

    /**
     * 邮箱唯一，直接定位；用户名可重复，因此逐个候选账号用其唯一邮箱作为账号键验证密码。
     * 同名且密码也相同（例如迁移账号的同一初始密码）时无法区分，要求改用邮箱登录。
     */
    public static LoginResult login(Database db, String identifier, String password) {
        String value = identifier == null ? "" : identifier.trim();
        if (value.isEmpty()) {
            Security.verifyPassword(password == null ? "" : password, DUMMY_HASH);
            return LoginResult.invalidResult();
        }
        if (value.contains("@")) {
            Map<String, Object> user = db.one("""
                    SELECT * FROM users
                    WHERE email = ? COLLATE NOCASE AND status = 'ACTIVE'
                    LIMIT 1
                    """, value);
            return verifyCandidate(user, password, false);
        }

        List<Map<String, Object>> candidates = db.query("""
                SELECT * FROM users
                WHERE username = ? COLLATE NOCASE AND status = 'ACTIVE'
                ORDER BY create_time ASC
                LIMIT 21
                """, value);
        if (candidates.isEmpty()) {
            Security.verifyPassword(password == null ? "" : password, DUMMY_HASH);
            return LoginResult.invalidResult();
        }
        if (candidates.size() > 20) return LoginResult.ambiguousResult();

        Map<String, Object> matched = null;
        for (Map<String, Object> candidate : candidates) {
            String stored = Authz.str(candidate.get("password"));
            if (!Security.verifyPassword(password == null ? "" : password, stored)) continue;
            if (matched != null) return LoginResult.ambiguousResult();
            matched = candidate;
        }
        if (matched == null) return LoginResult.invalidResult();
        String stored = Authz.str(matched.get("password"));
        return new LoginResult(new Credentials(matched, !stored.matches("^\\$2[aby]\\$10\\$.*")), false);
    }

    private static LoginResult verifyCandidate(Map<String, Object> user, String password, boolean ambiguous) {
        String stored = user == null ? DUMMY_HASH : Authz.str(user.get("password"));
        boolean valid = Security.verifyPassword(password == null ? "" : password, stored);
        if (user == null || !valid) return ambiguous ? LoginResult.ambiguousResult() : LoginResult.invalidResult();
        return new LoginResult(new Credentials(user, !stored.matches("^\\$2[aby]\\$10\\$.*")), false);
    }

    public static Credentials authenticate(Database db, String identifier, String password) {
        LoginResult result = login(db, identifier, password);
        return result.ambiguous() ? null : result.credentials();
    }

    public static CreatedSession createSession(Database db, String userId, Config config,
                                               String ip, String userAgent) {
        String token = Security.randomToken(32);
        String csrf = Security.randomToken(24);
        String createdAt = Security.isoNow();
        String expiresAt = Instant.now().plus(config.sessionDays, ChronoUnit.DAYS).toString();
        db.update("DELETE FROM sessions WHERE expires_at <= ?", createdAt);
        db.update("""
                INSERT INTO sessions (token_hash, user_id, csrf, created_at, expires_at, ip, user_agent)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """, Security.sha256(token), userId, csrf, createdAt, expiresAt,
                ip == null ? null : ip, truncate(userAgent, 300));
        return new CreatedSession(token, csrf, expiresAt);
    }

    public static Web.Session loadSession(Database db, String token) {
        if (token == null || token.isEmpty()) return null;
        String tokenHash = Security.sha256(token);
        Map<String, Object> session = db.one(
                "SELECT user_id, csrf, expires_at FROM sessions WHERE token_hash = ?", tokenHash);
        if (session == null) return null;
        if (Authz.str(session.get("expires_at")).compareTo(Security.isoNow()) <= 0) {
            db.update("DELETE FROM sessions WHERE token_hash = ?", tokenHash);
            return null;
        }
        Map<String, Object> row = db.one("SELECT * FROM users WHERE id = ?", Authz.str(session.get("user_id")));
        if (row == null || !"ACTIVE".equals(Authz.str(row.get("status")))) {
            db.update("DELETE FROM sessions WHERE token_hash = ?", tokenHash);
            return null;
        }
        Web.Session loaded = new Web.Session();
        loaded.tokenHash = tokenHash;
        loaded.csrf = Authz.str(session.get("csrf"));
        loaded.expiresAt = Authz.str(session.get("expires_at"));
        loaded.user = Authz.authUser(db, row);
        return loaded;
    }

    public static void destroySession(Database db, String token) {
        if (token == null || token.isEmpty()) return;
        db.update("DELETE FROM sessions WHERE token_hash = ?", Security.sha256(token));
    }

    public static void destroyOtherSessions(Database db, String userId, String keepTokenHash) {
        db.update("DELETE FROM sessions WHERE user_id = ? AND token_hash <> ?",
                userId, keepTokenHash == null ? "" : keepTokenHash);
    }

    public static String sessionCookie(String token, Config config) {
        return Web.cookie(config.sessionCookie, token, config.sessionDays * 24L * 60 * 60, config.https);
    }

    public static String expiredSessionCookie(Config config) {
        return Web.cookie(config.sessionCookie, "", 0, config.https);
    }

    public static AuthUser requireUser(Web.Ctx ctx) {
        if (ctx.user == null) throw Web.unauthorized("请先登录");
        return ctx.user;
    }

    public static AuthUser requireAdmin(Web.Ctx ctx) {
        AuthUser user = requireUser(ctx);
        if (!user.admin) throw Web.forbidden("没有权限执行此操作");
        return user;
    }

    public static AuthUser requirePermission(Web.Ctx ctx, String code) {
        AuthUser user = requireUser(ctx);
        if (!user.can(code)) {
            throw Web.forbidden("没有权限执行此操作（需要 " + code + "）");
        }
        return user;
    }

    public static void assertCsrf(Web.Ctx ctx) {
        String provided = ctx.exchange.getRequestHeaders().getFirst("X-CSRF-Token");
        String expected = ctx.session == null ? "" : ctx.session.csrf;
        if (provided == null) provided = "";
        if (expected.isEmpty() || !MessageDigest.isEqual(
                provided.getBytes(StandardCharsets.UTF_8),
                expected.getBytes(StandardCharsets.UTF_8))) {
            throw Web.forbidden("页面已过期，请刷新页面后重试");
        }
    }

    public static Map<String, Object> sessionPayload(Database db, Config config, Web.Ctx ctx, AuthUser user) {
        CreatedSession session = createSession(db, user.id, config,
                Web.clientIp(ctx.exchange, config.trustProxy),
                ctx.exchange.getRequestHeaders().getFirst("User-Agent"));
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("user", user.toMap());
        payload.put("csrfToken", session.csrf());
        payload.put("cookie", sessionCookie(session.token(), config));
        return payload;
    }

    private static String truncate(String value, int max) {
        if (value == null) return null;
        return value.length() <= max ? value : value.substring(0, max);
    }
}
