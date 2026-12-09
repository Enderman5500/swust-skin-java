package cn.edu.swust.mc.skin;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.Map;

/** 找回密码验证码：每个账号每个本地自然日最多申请一次。 */
final class PasswordResetCodes {
    static final int CODE_MINUTES = 10;
    static final int MAX_ATTEMPTS = 5;

    private PasswordResetCodes() {
    }

    static long dailyWaitSeconds(Database db, String userId) {
        ZoneId zone = ZoneId.systemDefault();
        LocalDate today = LocalDate.now(zone);
        Instant start = today.atStartOfDay(zone).toInstant();
        Map<String, Object> row = db.one("""
                SELECT created_at FROM password_reset_requests
                WHERE user_id = ? AND created_at >= ?
                ORDER BY id DESC LIMIT 1
                """, userId, start.toString());
        if (row == null) return 0;
        Instant tomorrow = today.plusDays(1).atStartOfDay(zone).toInstant();
        return Math.max(1, Duration.between(Instant.now(), tomorrow).getSeconds());
    }

    static void store(Database db, String userId, String email, String code, String ip) {
        Instant now = Instant.now();
        db.update("DELETE FROM password_reset_requests WHERE created_at < ?",
                now.minus(30, ChronoUnit.DAYS).toString());
        db.update("""
                INSERT INTO password_reset_requests
                (user_id, email, code_hash, expires_at, attempts, ip, created_at, used_at)
                VALUES (?, ?, ?, ?, 0, ?, ?, NULL)
                """, userId, email, Security.hashPassword(code),
                now.plusSeconds(CODE_MINUTES * 60L).toString(), ip, now.toString());
    }

    /** 邮件发送失败时撤销刚写入的验证码，避免把用户锁到明天。 */
    static void clearUnused(Database db, String userId) {
        db.update("DELETE FROM password_reset_requests WHERE user_id = ? AND used_at IS NULL", userId);
    }

    static boolean verify(Database db, String userId, String email, String code) {
        Map<String, Object> row = db.one("""
                SELECT * FROM password_reset_requests
                WHERE user_id = ? AND email = ? AND used_at IS NULL
                ORDER BY id DESC LIMIT 1
                """, userId, email);
        if (row == null) return false;
        try {
            if (Instant.parse(Authz.str(row.get("expires_at"))).isBefore(Instant.now())) return false;
        } catch (DateTimeParseException e) {
            return false;
        }
        if (Authz.num(row.get("attempts")) >= MAX_ATTEMPTS) return false;
        if (!Security.verifyPassword(code, Authz.str(row.get("code_hash")))) {
            db.update("UPDATE password_reset_requests SET attempts = attempts + 1 WHERE id = ?", row.get("id"));
            return false;
        }
        db.update("UPDATE password_reset_requests SET used_at = ? WHERE id = ?",
                Instant.now().toString(), row.get("id"));
        return true;
    }
}
