package cn.edu.swust.mc.skin;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.Map;

public final class AuthRoutes {
    private static final Map<String, Integer> PROFILE_FIELDS = Map.of(
            "school", 80,
            "college", 80,
            "major", 80,
            "className", 80,
            "realName", 40,
            "studentId", 40);

    private AuthRoutes() {
    }

    public static void register(App app) {
        Web.Router router = app.router;

        router.post("/api/auth/email-code", ctx -> {
            if (!app.mail.enabled()) {
                throw new Web.HttpError(503, "mail_disabled", "邮件服务暂未启用，请联系管理员");
            }
            Map<String, Object> body = ctx.json();
            String email = Authz.str(body.get("email")).trim().toLowerCase();
            if (!Security.validEmail(email)) {
                throw new Web.HttpError(400, "invalid_email", "请输入有效的邮箱地址");
            }
            if (app.db.one("SELECT id FROM users WHERE email = ? COLLATE NOCASE", email) != null) {
                throw Web.conflict("该邮箱已被注册");
            }

            String ip = Web.clientIp(ctx.exchange, app.config.trustProxy);
            app.rateLimiter.hit("email-code-ip:" + ip, 20, 10 * 60 * 1000,
                    "验证码发送过于频繁，请稍后再试");
            app.rateLimiter.hit("email-code-email:" + email, 5, 10 * 60 * 1000,
                    "该邮箱验证码发送过于频繁，请稍后再试");

            long retryAfter = EmailCodes.cooldownRemaining(app.db, email);
            if (retryAfter > 0) {
                throw new Web.HttpError(429, "too_many_requests",
                        "请 " + retryAfter + " 秒后再发送验证码", Map.of("retryAfter", retryAfter));
            }

            LocalDate today = LocalDate.now(ZoneId.systemDefault());
            long untilMidnight = Math.max(1000L,
                    today.plusDays(1).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
                            - Instant.now().toEpochMilli());
            app.rateLimiter.hit("email-code-ip-day:" + ip + ":" + today, 5, untilMidnight,
                    "该 IP 今日验证码发送次数已达上限（5 次），请明天再试");

            String code = EmailCodes.generate();
            EmailCodes.store(app.db, email, code, ip);
            try {
                app.mail.sendVerificationCode(email, code, EmailCodes.CODE_MINUTES,
                        Settings.get(app.db, "site_name"), Settings.get(app.db, "site_short_name"));
            } catch (Exception e) {
                EmailCodes.clear(app.db, email);
                Log.error("发送邮箱验证码失败：" + e.getMessage());
                throw new Web.HttpError(502, "mail_send_failed", "验证码发送失败，请稍后再试");
            }

            ctx.ok(Map.of(
                    "ok", true,
                    "cooldown", EmailCodes.COOLDOWN_SECONDS,
                    "expiresIn", EmailCodes.CODE_MINUTES * 60
            ));
        });

        router.post("/api/auth/register", ctx -> {
            if (!"1".equals(Settings.get(app.db, "registration_open"))) {
                throw Web.forbidden("社团暂时关闭了注册，请联系管理员");
            }
            Map<String, Object> body = ctx.json();
            String username = Authz.str(body.get("username")).trim();
            String nickname = Authz.str(body.getOrDefault("nickname", username)).trim();
            if (nickname.length() > 64) nickname = nickname.substring(0, 64);
            String email = Authz.str(body.get("email")).trim().toLowerCase();
            String password = Authz.str(body.get("password"));
            String code = Authz.str(body.get("code")).trim();
            if (!Security.validUsername(username)) {
                throw new Web.HttpError(400, "invalid_username", "用户名需为 3–16 位字母、数字或下划线");
            }
            if (!Security.validEmail(email)) {
                throw new Web.HttpError(400, "invalid_email", "请输入有效的邮箱地址");
            }
            String passwordError = Security.validatePassword(password);
            if (passwordError != null) throw new Web.HttpError(400, "invalid_password", passwordError);

            Map<String, Object> duplicate = app.db.one("""
                    SELECT id FROM users WHERE email = ? COLLATE NOCASE
                    """, email);
            if (duplicate != null) {
                throw Web.conflict("该邮箱已被注册");
            }
            if (!code.matches("\\d{6}") || !EmailCodes.verify(app.db, email, code)) {
                throw new Web.HttpError(400, "invalid_code", "邮箱验证码错误或已过期");
            }
            String now = Security.isoNow();
            String userId = Security.nextId(app.config.snowflakeDataCenter, app.config.snowflakeMachine);
            app.db.update("""
                    INSERT INTO users
                    (id, username, nickname, email, phone, qq, password, avatar_file_id, email_verified, status,
                     tags, fields, version, create_time, update_time, last_login_time)
                    VALUES (?, ?, ?, ?, NULL, NULL, ?, NULL, 1, 'ACTIVE', '[]', '{}', 0, ?, ?, ?)
                    """, userId, username, nickname.isEmpty() ? username : nickname, email,
                    Security.hashPassword(password), now, now, now);
            app.db.update("INSERT INTO user_roles (user_id, role_id) VALUES (?, ?)", userId, Authz.USER_ID);
            app.db.update("INSERT INTO user_depts (user_id, dept_id, is_default) VALUES (?, ?, 1)",
                    userId, Authz.ROOT_DEPT);

            AuthUser user = Authz.authUser(app.db, app.db.one("SELECT * FROM users WHERE id = ?", userId));
            Map<String, Object> session = Auth.sessionPayload(app.db, app.config, ctx, user);
            app.plugins.emit("user.registered", Map.of("user", user.toMap()));
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("user", user.toMap());
            data.put("csrfToken", session.get("csrfToken"));
            ctx.ok(data, 201, Map.of("Set-Cookie", Authz.str(session.get("cookie"))));
        });

        router.post("/api/auth/login", ctx -> {
            Map<String, Object> body = ctx.json();
            String identifier = Authz.str(body.get("identifier")).trim();
            String password = Authz.str(body.get("password"));
            if (identifier.isEmpty() || password.isEmpty()) {
                throw new Web.HttpError(400, "missing_credentials", "请输入用户名/邮箱和密码");
            }
            String ip = Web.clientIp(ctx.exchange, app.config.trustProxy);
            String limitKey = "login:" + ip + ":" + identifier.toLowerCase();
            app.rateLimiter.hit(limitKey, 10, 10 * 60 * 1000);
            app.rateLimiter.hit("login-ip:" + ip, 40, 10 * 60 * 1000);

            Auth.LoginResult login = Auth.login(app.db, identifier, password);
            if (login.ambiguous()) {
                throw new Web.HttpError(409, "username_ambiguous", "该用户名对应多个账号，请使用邮箱登录");
            }
            Auth.Credentials credentials = login.credentials();
            if (credentials == null) {
                throw new Web.HttpError(401, "invalid_credentials", "用户名/邮箱或密码错误");
            }
            app.rateLimiter.reset(limitKey);
            String now = Security.isoNow();
            Map<String, Object> row = credentials.row();
            if (credentials.needsRehash()) {
                app.db.update("UPDATE users SET password = ?, password_changed_time = ? WHERE id = ?",
                        Security.hashPassword(password), now, Authz.str(row.get("id")));
            }
            app.db.update("UPDATE users SET last_login_time = ? WHERE id = ?", now, Authz.str(row.get("id")));
            AuthUser user = Authz.authUser(app.db,
                    app.db.one("SELECT * FROM users WHERE id = ?", Authz.str(row.get("id"))));
            Map<String, Object> session = Auth.sessionPayload(app.db, app.config, ctx, user);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("user", user.toMap());
            data.put("csrfToken", session.get("csrfToken"));
            ctx.ok(data, 200, Map.of("Set-Cookie", Authz.str(session.get("cookie"))));
        });

        router.post("/api/auth/forgot-password/code", ctx -> {
            if (!app.mail.enabled()) {
                throw new Web.HttpError(503, "mail_disabled", "邮件服务暂未启用，请联系管理员");
            }
            Map<String, Object> body = ctx.json();
            String email = Authz.str(body.get("email")).trim().toLowerCase();
            if (!Security.validEmail(email)) {
                throw new Web.HttpError(400, "invalid_email", "请输入有效的邮箱地址");
            }
            String ip = Web.clientIp(ctx.exchange, app.config.trustProxy);
            LocalDate today = LocalDate.now(ZoneId.systemDefault());
            long untilMidnight = Math.max(1000L,
                    today.plusDays(1).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
                            - Instant.now().toEpochMilli());
            app.rateLimiter.hit("forgot-password-ip:" + ip + ":" + today, 30, untilMidnight,
                    "该 IP 今日找回密码请求次数已达上限，请明天再试");

            Map<String, Object> user = app.db.one("""
                    SELECT id FROM users
                    WHERE email = ? COLLATE NOCASE AND status = 'ACTIVE'
                    LIMIT 1
                    """, email);
            // 不暴露邮箱是否注册：未注册邮箱也返回同样的成功提示。
            if (user == null) {
                ctx.ok(Map.of("ok", true, "expiresIn", PasswordResetCodes.CODE_MINUTES * 60));
                return;
            }
            String userId = Authz.str(user.get("id"));
            long wait = PasswordResetCodes.dailyWaitSeconds(app.db, userId);
            if (wait > 0) {
                throw new Web.HttpError(429, "password_reset_daily_limit",
                        "该账号今天已经申请过密码重置，请明天再试", Map.of("retryAfter", wait));
            }
            String code = EmailCodes.generate();
            PasswordResetCodes.store(app.db, userId, email, code, ip);
            try {
                app.mail.sendVerificationCode(email, code, PasswordResetCodes.CODE_MINUTES,
                        Settings.get(app.db, "site_name"), Settings.get(app.db, "site_short_name"));
            } catch (Exception e) {
                PasswordResetCodes.clearUnused(app.db, userId);
                Log.error("发送找回密码验证码失败：" + e.getMessage());
                throw new Web.HttpError(502, "mail_send_failed", "验证码发送失败，请稍后再试");
            }
            ctx.ok(Map.of("ok", true, "expiresIn", PasswordResetCodes.CODE_MINUTES * 60));
        });

        router.post("/api/auth/forgot-password", ctx -> {
            Map<String, Object> body = ctx.json();
            String email = Authz.str(body.get("email")).trim().toLowerCase();
            String code = Authz.str(body.get("code")).trim();
            String next = Authz.str(body.get("newPassword"));
            String confirm = Authz.str(body.get("confirmPassword"));
            if (!Security.validEmail(email)) {
                throw new Web.HttpError(400, "invalid_email", "请输入有效的邮箱地址");
            }
            if (!next.equals(confirm)) {
                throw new Web.HttpError(400, "invalid_password", "两次输入的新密码不一致");
            }
            String passwordError = Security.validatePassword(next);
            if (passwordError != null) throw new Web.HttpError(400, "invalid_password", passwordError);

            Map<String, Object> user = app.db.one("""
                    SELECT * FROM users
                    WHERE email = ? COLLATE NOCASE AND status = 'ACTIVE'
                    LIMIT 1
                    """, email);
            if (user == null) {
                throw new Web.HttpError(400, "invalid_code", "验证码错误或已过期");
            }
            String userId = Authz.str(user.get("id"));
            if (!PasswordResetCodes.verify(app.db, userId, email, code)) {
                throw new Web.HttpError(400, "invalid_code", "验证码错误或已过期");
            }
            String now = Security.isoNow();
            app.db.update("""
                    UPDATE users SET password = ?, password_changed_time = ?, must_change_password = 0,
                      email_verified = 1, update_time = ?, version = version + 1 WHERE id = ?
                    """, Security.hashPassword(next), now, now, userId);
            // 密码已变更：让网页会话和所有启动器令牌立即失效。
            Auth.destroyOtherSessions(app.db, userId, null);
            app.db.update("DELETE FROM yggdrasil_tokens WHERE user_id = ?", userId);
            ctx.ok(Map.of("ok", true));
        });

        router.post("/api/auth/change-initial-password/code", ctx -> {
            AuthUser user = Auth.requireUser(ctx);
            if (ctx.session == null) throw Web.forbidden("请使用登录会话修改密码");
            if (!user.mustChangePassword) throw new Web.HttpError(400, "password_change_not_required", "当前账号无需修改初始密码");
            if (!app.mail.enabled()) throw new Web.HttpError(503, "mail_disabled", "邮件服务暂未启用，请联系管理员");
            String email = String.valueOf(user.email == null ? "" : user.email).trim().toLowerCase();
            if (!Security.validEmail(email)) throw new Web.HttpError(400, "invalid_email", "账号缺少可用邮箱，请联系管理员");
            String ip = Web.clientIp(ctx.exchange, app.config.trustProxy);
            app.rateLimiter.hit("initial-password-code-ip:" + ip, 20, 10 * 60 * 1000,
                    "验证码发送过于频繁，请稍后再试");
            app.rateLimiter.hit("initial-password-code-email:" + email, 5, 10 * 60 * 1000,
                    "该邮箱验证码发送过于频繁，请稍后再试");
            long retryAfter = EmailCodes.cooldownRemaining(app.db, email);
            if (retryAfter > 0) {
                throw new Web.HttpError(429, "too_many_requests",
                        "请 " + retryAfter + " 秒后再发送验证码", Map.of("retryAfter", retryAfter));
            }
            LocalDate today = LocalDate.now(ZoneId.systemDefault());
            long untilMidnight = Math.max(1000L,
                    today.plusDays(1).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
                            - Instant.now().toEpochMilli());
            app.rateLimiter.hit("initial-password-code-ip-day:" + ip + ":" + today, 5, untilMidnight,
                    "该 IP 今日验证码发送次数已达上限（5 次），请明天再试");
            String code = EmailCodes.generate();
            EmailCodes.store(app.db, email, code, ip);
            try {
                app.mail.sendVerificationCode(email, code, EmailCodes.CODE_MINUTES,
                        Settings.get(app.db, "site_name"), Settings.get(app.db, "site_short_name"));
            } catch (Exception e) {
                EmailCodes.clear(app.db, email);
                throw new Web.HttpError(502, "mail_send_failed", "验证码发送失败，请稍后再试");
            }
            ctx.ok(Map.of("ok", true, "cooldown", EmailCodes.COOLDOWN_SECONDS,
                    "expiresIn", EmailCodes.CODE_MINUTES * 60));
        });

        router.post("/api/auth/change-initial-password", ctx -> {
            AuthUser user = Auth.requireUser(ctx);
            if (ctx.session == null) throw Web.forbidden("请使用登录会话修改密码");
            if (!user.mustChangePassword) throw new Web.HttpError(400, "password_change_not_required", "当前账号无需修改初始密码");
            Map<String, Object> body = ctx.json();
            String next = Authz.str(body.get("newPassword"));
            String confirm = Authz.str(body.get("confirmPassword"));
            String code = Authz.str(body.get("code")).trim();
            if (!next.equals(confirm)) throw new Web.HttpError(400, "invalid_password", "两次输入的新密码不一致");
            String passwordError = Security.validatePassword(next);
            if (passwordError != null) throw new Web.HttpError(400, "invalid_password", passwordError);
            Map<String, Object> row = app.db.one("SELECT password FROM users WHERE id = ?", user.id);
            if (row == null) throw Web.notFound("用户不存在");
            if (Security.verifyPassword(next, Authz.str(row.get("password")))) {
                throw new Web.HttpError(400, "invalid_password", "新密码不能与初始密码相同");
            }
            String email = String.valueOf(user.email == null ? "" : user.email).trim().toLowerCase();
            if (!code.matches("\\d{6}") || !EmailCodes.verify(app.db, email, code)) {
                throw new Web.HttpError(400, "invalid_code", "邮箱验证码错误或已过期");
            }
            String now = Security.isoNow();
            app.db.update("""
                    UPDATE users SET password = ?, password_changed_time = ?, must_change_password = 0,
                      update_time = ?, version = version + 1 WHERE id = ?
                    """, Security.hashPassword(next), now, now, user.id);
            Auth.destroyOtherSessions(app.db, user.id, ctx.session.tokenHash);
            AuthUser updated = Authz.authUser(app.db, app.db.one("SELECT * FROM users WHERE id = ?", user.id));
            ctx.ok(Map.of("user", updated.toMap()));
        });

        router.post("/api/auth/logout", ctx -> {
            if (ctx.token != null) Auth.destroySession(app.db, ctx.token);
            ctx.ok(Map.of("ok", true), 200, Map.of("Set-Cookie", Auth.expiredSessionCookie(app.config)));
        });

        router.get("/api/auth/me", ctx -> {
            if (ctx.user == null) {
                Map<String, Object> data = new LinkedHashMap<>();
                data.put("user", null);
                data.put("csrfToken", null);
                ctx.ok(data);
                return;
            }
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("user", ctx.user.toMap());
            data.put("csrfToken", ctx.session == null ? null : ctx.session.csrf);
            data.put("counts", counts(app.db, ctx.user.id));
            ctx.ok(data);
        });

        router.patch("/api/account", ctx -> {
            AuthUser user = Auth.requireUser(ctx);
            if (user.mustChangePassword) {
                throw new Web.HttpError(428, "password_change_required", "请先重置初始密码后再编辑资料");
            }
            Map<String, Object> body = ctx.json();
            if (body.containsKey("email")) {
                throw new Web.HttpError(400, "email_change_required", "修改邮箱请使用邮箱验证流程");
            }
            boolean hasNickname = body.containsKey("nickname");
            boolean hasFields = body.containsKey("fields");
            if (!hasNickname && !hasFields) {
                throw Web.badRequest("没有需要更新的资料");
            }

            String nickname = user.nickname;
            if (hasNickname) {
                nickname = Security.sanitize(Authz.str(body.get("nickname")), 64);
                if (nickname.isEmpty()) nickname = user.username;
            }

            Map<String, Object> fields = new LinkedHashMap<>();
            if (user.fields instanceof Map<?, ?> existing) {
                for (Map.Entry<?, ?> entry : existing.entrySet()) {
                    fields.put(String.valueOf(entry.getKey()), entry.getValue());
                }
            }
            if (hasFields) {
                if (!(body.get("fields") instanceof Map<?, ?> patchFields)) {
                    throw Web.badRequest("资料字段格式不正确");
                }
                for (Map.Entry<String, Integer> entry : PROFILE_FIELDS.entrySet()) {
                    if (!patchFields.containsKey(entry.getKey())) continue;
                    String value = Security.sanitize(Authz.str(patchFields.get(entry.getKey())), entry.getValue()).trim();
                    if (value.isEmpty()) fields.remove(entry.getKey());
                    else fields.put(entry.getKey(), value);
                }
            }

            app.db.update("""
                    UPDATE users SET nickname = ?, fields = ?, update_time = ?, version = version + 1
                    WHERE id = ?
                    """, nickname, Json.stringify(fields), Security.isoNow(), user.id);
            AuthUser updated = Authz.authUser(app.db, app.db.one("SELECT * FROM users WHERE id = ?", user.id));
            ctx.ok(Map.of("user", updated.toMap()));
        });

        router.post("/api/account/avatar", ctx -> {
            AuthUser user = Auth.requireUser(ctx);
            if (user.mustChangePassword) {
                throw new Web.HttpError(428, "password_change_required", "请先重置初始密码后再编辑资料");
            }
            String filename = Avatars.save(app.config, ctx.body((int) Avatars.MAX_BYTES));
            app.db.update("""
                    UPDATE users SET avatar_file_id = ?, update_time = ?, version = version + 1
                    WHERE id = ?
                    """, filename, Security.isoNow(), user.id);
            AuthUser updated = Authz.authUser(app.db, app.db.one("SELECT * FROM users WHERE id = ?", user.id));
            ctx.ok(Map.of("user", updated.toMap()));
        });

        router.post("/api/account/password", ctx -> {
            AuthUser user = Auth.requireUser(ctx);
            Map<String, Object> body = ctx.json();
            String current = Authz.str(body.get("currentPassword"));
            String next = Authz.str(body.get("newPassword"));
            Map<String, Object> row = app.db.one("SELECT * FROM users WHERE id = ?", user.id);
            if (row == null || !Security.verifyPassword(current, Authz.str(row.get("password")))) {
                throw new Web.HttpError(400, "invalid_password", "当前密码不正确");
            }
            String passwordError = Security.validatePassword(next);
            if (passwordError != null) throw new Web.HttpError(400, "invalid_password", passwordError);
            if (current.equals(next)) {
                throw new Web.HttpError(400, "invalid_password", "新密码不能与当前密码相同");
            }
            String now = Security.isoNow();
            app.db.update("""
                    UPDATE users SET password = ?, password_changed_time = ?, update_time = ?,
                      version = version + 1 WHERE id = ?
                    """, Security.hashPassword(next), now, now, user.id);
            Auth.destroyOtherSessions(app.db, user.id, ctx.session.tokenHash);
            ctx.ok(Map.of("ok", true));
        });

        router.post("/api/account/email/request", ctx -> {
            AuthUser user = Auth.requireUser(ctx);
            if (ctx.session == null) throw Web.forbidden("请使用登录会话修改邮箱");
            Map<String, Object> body = ctx.json();
            String password = Authz.str(body.get("password"));
            String newEmail = Authz.str(body.get("email")).trim().toLowerCase();
            Map<String, Object> row = app.db.one("SELECT * FROM users WHERE id = ?", user.id);
            if (row == null || !Security.verifyPassword(password, Authz.str(row.get("password")))) {
                throw new Web.HttpError(400, "invalid_password", "当前密码不正确");
            }
            if (!Security.validEmail(newEmail)) {
                throw new Web.HttpError(400, "invalid_email", "请输入有效的邮箱地址");
            }
            if (newEmail.equalsIgnoreCase(user.email)) {
                throw new Web.HttpError(400, "same_email", "新邮箱不能与当前邮箱相同");
            }
            if (app.db.one("SELECT id FROM users WHERE email = ? COLLATE NOCASE AND id <> ?", newEmail, user.id) != null) {
                throw Web.conflict("该邮箱已被其他账号使用");
            }

            String ip = Web.clientIp(ctx.exchange, app.config.trustProxy);
            app.rateLimiter.hit("email-change-password:" + user.id, 10, 10 * 60 * 1000,
                    "密码尝试过于频繁，请稍后再试");
            long cooldown = emailChangeCooldownSeconds(app.db, ip);
            if (cooldown > 0) {
                throw new Web.HttpError(429, "too_many_requests",
                        "该 IP 72 小时内已修改过邮箱，请 " + formatWait(cooldown) + "后再试",
                        Map.of("retryAfter", cooldown));
            }

            Map<String, Object> pending = app.db.one("""
                    SELECT * FROM email_change_requests WHERE user_id = ? ORDER BY id DESC LIMIT 1
                    """, user.id);
            if (pending != null) {
                try {
                    if (Instant.parse(Authz.str(pending.get("expires_at"))).isAfter(Instant.now())) {
                        throw new Web.HttpError(429, "code_already_sent",
                                "验证码已发送，请使用已收到的验证码；验证码只发送一次");
                    }
                } catch (Web.HttpError e) {
                    throw e;
                } catch (Exception ignored) {
                }
                app.db.update("DELETE FROM email_change_requests WHERE user_id = ?", user.id);
            }

            app.rateLimiter.hit("email-change-ip:" + ip, 10, 24 * 60 * 60 * 1000,
                    "该 IP 今日修改邮箱请求过于频繁");

            String code = EmailCodes.generate();
            String now = Security.isoNow();
            String expiresAt = Instant.now().plusSeconds(EmailCodes.CODE_MINUTES * 60L).toString();
            app.db.update("""
                    INSERT INTO email_change_requests
                    (user_id, new_email, code_hash, ip, attempts, created_at, expires_at)
                    VALUES (?, ?, ?, ?, 0, ?, ?)
                    """, user.id, newEmail, Security.hashPassword(code), ip, now, expiresAt);
            try {
                app.mail.sendVerificationCode(newEmail, code, EmailCodes.CODE_MINUTES,
                        Settings.get(app.db, "site_name"), Settings.get(app.db, "site_short_name"));
            } catch (Exception e) {
                app.db.update("DELETE FROM email_change_requests WHERE user_id = ?", user.id);
                throw new Web.HttpError(502, "mail_send_failed", "验证码发送失败，请稍后再试");
            }
            ctx.ok(Map.of("ok", true, "expiresIn", EmailCodes.CODE_MINUTES * 60));
        });

        router.post("/api/account/email/confirm", ctx -> {
            AuthUser user = Auth.requireUser(ctx);
            if (ctx.session == null) throw Web.forbidden("请使用登录会话修改邮箱");
            Map<String, Object> body = ctx.json();
            String code = Authz.str(body.get("code")).trim();
            if (!code.matches("\\d{6}")) throw new Web.HttpError(400, "invalid_code", "请输入 6 位验证码");
            Map<String, Object> pending = app.db.one("""
                    SELECT * FROM email_change_requests WHERE user_id = ? ORDER BY id DESC LIMIT 1
                    """, user.id);
            if (pending == null) throw new Web.HttpError(400, "no_pending_email", "请先申请修改邮箱");
            String requestId = Authz.str(pending.get("id"));
            try {
                if (Instant.parse(Authz.str(pending.get("expires_at"))).isBefore(Instant.now())) {
                    app.db.update("DELETE FROM email_change_requests WHERE id = ?", requestId);
                    throw new Web.HttpError(400, "invalid_code", "验证码已过期，请重新申请");
                }
            } catch (Web.HttpError e) {
                throw e;
            } catch (Exception ignored) {
            }
            if (Authz.num(pending.get("attempts")) >= EmailCodes.MAX_ATTEMPTS) {
                app.db.update("DELETE FROM email_change_requests WHERE id = ?", requestId);
                throw new Web.HttpError(400, "invalid_code", "验证码尝试次数过多，请重新申请");
            }
            if (!Security.verifyPassword(code, Authz.str(pending.get("code_hash")))) {
                app.db.update("UPDATE email_change_requests SET attempts = attempts + 1 WHERE id = ?", requestId);
                throw new Web.HttpError(400, "invalid_code", "验证码错误或已过期");
            }

            String newEmail = Authz.str(pending.get("new_email"));
            if (app.db.one("SELECT id FROM users WHERE email = ? COLLATE NOCASE AND id <> ?", newEmail, user.id) != null) {
                app.db.update("DELETE FROM email_change_requests WHERE id = ?", requestId);
                throw Web.conflict("该邮箱已被其他账号使用");
            }
            String ip = Web.clientIp(ctx.exchange, app.config.trustProxy);
            long cooldown = emailChangeCooldownSeconds(app.db, ip);
            if (cooldown > 0) {
                throw new Web.HttpError(429, "too_many_requests",
                        "该 IP 72 小时内已修改过邮箱，请 " + formatWait(cooldown) + "后再试",
                        Map.of("retryAfter", cooldown));
            }

            String oldEmail = user.email;
            String now = Security.isoNow();
            app.db.exec("BEGIN IMMEDIATE");
            try {
                app.db.update("""
                        UPDATE users SET email = ?, email_verified = 1, update_time = ?, version = version + 1
                        WHERE id = ?
                        """, newEmail, now, user.id);
                app.db.update("""
                        INSERT INTO email_change_log (user_id, old_email, new_email, ip, changed_at)
                        VALUES (?, ?, ?, ?, ?)
                        """, user.id, oldEmail, newEmail, ip, now);
                app.db.update("DELETE FROM email_change_requests WHERE user_id = ?", user.id);
                app.db.exec("COMMIT");
            } catch (RuntimeException e) {
                try { app.db.exec("ROLLBACK"); } catch (RuntimeException ignored) {}
                throw e;
            }
            Auth.destroyOtherSessions(app.db, user.id, ctx.session.tokenHash);
            AuthUser updated = Authz.authUser(app.db, app.db.one("SELECT * FROM users WHERE id = ?", user.id));
            ctx.ok(Map.of("user", updated.toMap()));
        });
    }

    private static long emailChangeCooldownSeconds(Database db, String ip) {
        if (ip == null || ip.isBlank()) return 0;
        Map<String, Object> row = db.one("""
                SELECT changed_at FROM email_change_log WHERE ip = ? ORDER BY changed_at DESC LIMIT 1
                """, ip);
        if (row == null) return 0;
        try {
            long elapsed = Duration.between(Instant.parse(Authz.str(row.get("changed_at"))), Instant.now()).getSeconds();
            return Math.max(0, 72 * 60 * 60 - elapsed);
        } catch (Exception e) {
            return 0;
        }
    }

    private static String formatWait(long seconds) {
        long hours = Math.max(1, (seconds + 3599) / 3600);
        return hours + " 小时";
    }

    private static Map<String, Object> counts(Database db, String userId) {
        Map<String, Object> counts = new LinkedHashMap<>();
        counts.put("players", scalar(db, "SELECT COUNT(*) AS count FROM players WHERE user_id = ?", userId));
        counts.put("textures", scalar(db, "SELECT COUNT(*) AS count FROM textures WHERE uploaded_by = ?", userId));
        counts.put("closet", scalar(db, "SELECT COUNT(*) AS count FROM closet_items WHERE user_id = ?", userId));
        return counts;
    }

    private static int scalar(Database db, String sql, Object... params) {
        Map<String, Object> row = db.one(sql, params);
        return row == null ? 0 : Authz.num(row.get("count"));
    }
}
