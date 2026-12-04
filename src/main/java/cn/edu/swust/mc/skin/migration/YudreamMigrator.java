package cn.edu.swust.mc.skin.migration;

import cn.edu.swust.mc.skin.Json;
import cn.edu.swust.mc.skin.Security;
import cn.edu.swust.mc.skin.Textures;

import javax.imageio.ImageIO;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * 独立 YuDream 导出包迁移器。
 *
 * 不依赖 data-migration 插件，直接读写站点 SQLite。默认 dry-run，只有传 --apply 才写库。
 * 规则：
 * - 跳过没有邮箱的用户，且不导入其角色/衣柜；
 * - 邮箱匹配现有账号，保留现有密码/角色/昵称；
 * - 新账号初始密码 swustmc123456，must_change_password=1，只授予普通用户；
 * - 每个用户最多 3 个角色；
 * - 现有账号同名角色更新 UUID，不同名角色在名额内新建；
 * - 材质按 SHA-256 去重，披风放宽到 2048×1024 / 20MB，超出时缩放；
 * - 钱包不迁移。
 */
public final class YudreamMigrator {
    private static final String INITIAL_PASSWORD = "swustmc123456";
    private static final int MAX_PLAYERS_PER_USER = 3;
    private static final int MAX_CAPE_WIDTH = 2048;
    private static final int MAX_CAPE_HEIGHT = 1024;
    private static final long MAX_CAPE_BYTES = 20L * 1024 * 1024;
    private static final int USER_ROLE_FALLBACK = 3599307;

    private YudreamMigrator() {
    }

    public static void main(String[] args) throws Exception {
        Map<String, String> opts = parseArgs(args);
        String zipArg = opts.get("zip");
        String dbArg = opts.get("db");
        if (zipArg == null || dbArg == null) {
            System.err.println("用法: YudreamMigrator --zip <export.zip> --db <swustmc.db> --textures <data/textures> [--apply] [--report report.json]");
            System.exit(1);
        }
        Path zipPath = Path.of(zipArg).toAbsolutePath();
        Path dbPath = Path.of(dbArg).toAbsolutePath();
        Path textureDir = Path.of(opts.getOrDefault("textures", dbPath.getParent().resolve("textures").toString()));
        boolean apply = opts.containsKey("apply");
        Path reportPath = opts.containsKey("report") ? Path.of(opts.get("report")).toAbsolutePath() : null;

        Map<String, Object> report = run(zipPath, dbPath, textureDir, apply);
        String json = Json.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(report);
        if (reportPath != null) {
            Files.writeString(reportPath, json);
            System.out.println("报告已写入 " + reportPath);
            System.out.println("dryRun=" + report.get("dryRun")
                    + " sourceUsers=" + report.get("sourceUsers")
                    + " skippedNoEmail=" + report.get("skippedNoEmailCount")
                    + " matchedExisting=" + report.get("matchedExisting")
                    + " createdUsers=" + report.get("createdUsers"));
            System.out.println("textures=" + report.get("textures"));
            System.out.println("players=" + report.get("players"));
            System.out.println("closet=" + report.get("closet"));
        } else {
            System.out.println(json);
        }
    }

    private static Map<String, String> parseArgs(String[] args) {
        Map<String, String> out = new LinkedHashMap<>();
        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            if (!arg.startsWith("--")) continue;
            String key = arg.substring(2);
            if (key.equals("apply") || key.equals("dry-run")) {
                out.put(key, "1");
            } else if (i + 1 < args.length) {
                out.put(key, args[++i]);
            }
        }
        return out;
    }

    private static Map<String, Object> run(Path zipPath, Path dbPath, Path textureDir, boolean apply) throws Exception {
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("dryRun", !apply);
        report.put("zip", zipPath.toString());
        report.put("db", dbPath.toString());
        List<String> warnings = new ArrayList<>();
        report.put("warnings", warnings);

        Class.forName("org.sqlite.JDBC");
        try (Connection db = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath());
             ZipFile zip = new ZipFile(zipPath.toFile())) {
            db.createStatement().execute("PRAGMA foreign_keys = ON");
            db.createStatement().execute("PRAGMA busy_timeout = 5000");
            if (columnNames(db, "users").stream().noneMatch("must_change_password"::equals)) {
                throw new IllegalStateException("目标库尚未执行 schema 迁移：缺少 users.must_change_password");
            }

            Map<String, Object> usersDoc = json(zip, "users.json");
            Map<String, Object> skinsDoc = json(zip, "skins.json");
            Map<String, Object> manifest = json(zip, "manifest.json");
            List<Map<String, Object>> exportUsers = maps(usersDoc.get("users"));
            List<Map<String, Object>> skinUsers = maps(skinsDoc.get("users"));
            List<Map<String, Object>> textureList = maps(skinsDoc.get("textures"));
            String exportTime = Instant.ofEpochMilli(num(manifest.get("createdAt"))).toString();

            Map<String, List<Map<String, Object>>> playersByUser = new HashMap<>();
            Map<String, List<Map<String, Object>>> closetByUser = new HashMap<>();
            for (Map<String, Object> item : skinUsers) {
                String userId = str(item.get("userId"));
                playersByUser.put(userId, maps(item.get("players")));
                closetByUser.put(userId, maps(item.get("closet")));
            }

            Map<String, Map<String, Object>> existingByEmail = new HashMap<>();
            for (Map<String, Object> row : query(db, "SELECT id, username, nickname, email FROM users")) {
                String email = str(row.get("email")).toLowerCase(Locale.ROOT);
                if (!email.isEmpty()) existingByEmail.putIfAbsent(email, row);
            }

            Set<String> localUserIds = new HashSet<>();
            Set<String> localUsernames = new HashSet<>();
            for (Map<String, Object> row : query(db, "SELECT id, username FROM users")) {
                localUserIds.add(str(row.get("id")));
                localUsernames.add(str(row.get("username")).toLowerCase(Locale.ROOT));
            }
            String userRoleId = roleId(db, "user");
            if (userRoleId.isEmpty()) userRoleId = String.valueOf(USER_ROLE_FALLBACK);

            Map<String, String> sourceToLocalUser = new HashMap<>();
            Map<String, String> sourceNicknames = new HashMap<>();
            List<String> skippedNoEmail = new ArrayList<>();
            List<String> createdUsers = new ArrayList<>();
            List<String> matchedEmails = new ArrayList<>();
            int duplicateEmailSkipped = 0;

            db.setAutoCommit(false);
            try {
                Map<String, String> deptIds = ensureDepartments(db, exportUsers, apply, warnings);
                report.put("departments", deptIds);

                for (Map<String, Object> user : exportUsers) {
                    String email = str(user.get("email")).trim().toLowerCase(Locale.ROOT);
                    if (email.isEmpty()) {
                        skippedNoEmail.add(str(user.get("username")));
                        continue;
                    }
                    String sourceId = str(user.get("userId"));
                    sourceNicknames.put(sourceId, str(user.get("nickname")));
                    Map<String, Object> existing = existingByEmail.get(email);
                    String localId;
                    if (existing != null) {
                        localId = str(existing.get("id"));
                        matchedEmails.add(email);
                        // 合并账号不覆盖密码、角色、昵称；只补空手机号/QQ。
                        String phone = str(user.get("phone")).trim();
                        String qq = str(user.get("qq")).trim();
                        if (apply) {
                            update(db, """
                                    UPDATE users SET
                                      phone = CASE WHEN phone IS NULL OR phone = '' THEN NULLIF(?, '') ELSE phone END,
                                      qq = CASE WHEN qq IS NULL OR qq = '' THEN NULLIF(?, '') ELSE qq END,
                                      update_time = ?, version = version + 1
                                    WHERE id = ?
                                    """, phone, qq, Security.isoNow(), localId);
                        }
                    } else {
                        if (existingByEmail.containsKey(email)) {
                            duplicateEmailSkipped++;
                            continue;
                        }
                        localId = sourceId.isEmpty() || localUserIds.contains(sourceId)
                                ? Security.nextId(1, 1) : sourceId;
                        localUserIds.add(localId);
                        List<Map<String, Object>> selected = selectPlayers(
                                playersByUser.getOrDefault(sourceId, List.of()), str(user.get("nickname")));
                        String nickname = selected.isEmpty() ? str(user.get("nickname")) : str(selected.get(0).get("name"));
                        if (nickname.isEmpty()) nickname = str(user.get("username"));
                        nickname = Security.sanitize(nickname, 64);
                        Map<String, Object> fields = new LinkedHashMap<>();
                        fields.put("legacyUserId", sourceId);
                        fields.put("legacyUsername", str(user.get("username")));
                        fields.put("migration", "yudream");
                        createdUsers.add(str(user.get("username")));
                        if (apply) {
                            insert(db, """
                                    INSERT INTO users
                                    (id, username, nickname, email, phone, qq, password, avatar_file_id,
                                     email_verified, status, player_limit, must_change_password, tags, fields,
                                     version, create_time, update_time, last_login_time, password_changed_time)
                                    VALUES (?, ?, ?, ?, ?, ?, ?, NULL, 0, 'ACTIVE', ?, 1, '[]', ?, 0, ?, ?, NULL, NULL)
                                    """, localId, str(user.get("username")), nickname, email,
                                    emptyToNull(str(user.get("phone"))), emptyToNull(str(user.get("qq"))),
                                    Security.hashPassword(INITIAL_PASSWORD), MAX_PLAYERS_PER_USER,
                                    Json.MAPPER.writeValueAsString(fields), exportTime, Security.isoNow());
                            insert(db, "INSERT OR IGNORE INTO user_roles (user_id, role_id) VALUES (?, ?)",
                                    localId, userRoleId);
                        }
                    }
                    sourceToLocalUser.put(sourceId, localId);

                    if (apply) {
                        for (Map<String, Object> dept : maps(user.get("departments"))) {
                            String sourceDept = str(dept.get("deptId"));
                            String localDept = deptIds.get(sourceDept);
                            if (localDept == null) continue;
                            insert(db, "INSERT OR IGNORE INTO user_depts (user_id, dept_id, is_default) VALUES (?, ?, ?)",
                                    localId, localDept, bool(dept.get("default")) ? 1 : 0);
                        }
                    }
                }

                Map<String, Integer> textureStats = new LinkedHashMap<>();
                Map<String, Integer> textureIdBySourceHash = importTextures(
                        db, zip, textureList, textureDir, apply, exportTime, sourceToLocalUser, textureStats, warnings);
                report.put("textures", textureStats);

                Map<String, Integer> playerStats = new LinkedHashMap<>();
                playerStats.put("created", 0);
                playerStats.put("uuidUpdated", 0);
                playerStats.put("skipped", 0);
                playerStats.put("capDropped", 0);
                List<String> playerSkipped = new ArrayList<>();
                importPlayers(db, playersByUser, sourceToLocalUser, sourceNicknames, textureIdBySourceHash,
                        apply, exportTime, playerStats, playerSkipped, warnings);
                report.put("players", playerStats);
                report.put("playerSkipped", playerSkipped);

                Map<String, Integer> closetStats = new LinkedHashMap<>();
                closetStats.put("imported", 0);
                closetStats.put("skipped", 0);
                importCloset(db, closetByUser, sourceToLocalUser, textureIdBySourceHash,
                        apply, closetStats, warnings);
                report.put("closet", closetStats);

                if (apply) db.commit();
                else db.rollback();
            } catch (Exception e) {
                try { db.rollback(); } catch (SQLException ignored) {}
                throw e;
            } finally {
                db.setAutoCommit(true);
            }

            report.put("sourceUsers", exportUsers.size());
            report.put("skippedNoEmailCount", skippedNoEmail.size());
            report.put("skippedNoEmail", skippedNoEmail);
            report.put("matchedExisting", matchedEmails.size());
            report.put("createdUsers", createdUsers.size());
            report.put("createdUsernames", createdUsers);
            report.put("duplicateEmailSkipped", duplicateEmailSkipped);
            report.put("initialPassword", apply ? INITIAL_PASSWORD : "(dry-run)");
            return report;
        }
    }

    private static Map<String, Integer> importTextures(Connection db, ZipFile zip,
                                                       List<Map<String, Object>> textureList, Path textureDir,
                                                       boolean apply, String exportTime,
                                                       Map<String, String> sourceToLocalUser,
                                                       Map<String, Integer> stats, List<String> warnings) throws Exception {
        stats.put("source", textureList.size());
        stats.put("existing", 0);
        stats.put("imported", 0);
        stats.put("scaled", 0);
        stats.put("converted", 0);
        stats.put("skipped", 0);
        Map<String, Integer> idBySourceHash = new HashMap<>();
        if (apply) Files.createDirectories(textureDir);
        for (Map<String, Object> meta : textureList) {
            String sourceHash = str(meta.get("hash")).toLowerCase(Locale.ROOT);
            String type = str(meta.get("type"));
            String file = str(meta.get("file"));
            if (sourceHash.isEmpty()) continue;
            Map<String, Object> existing = one(db, "SELECT id FROM textures WHERE hash = ?", sourceHash);
            if (existing != null) {
                idBySourceHash.put(sourceHash, numInt(existing.get("id")));
                stats.put("existing", stats.get("existing") + 1);
                continue;
            }
            ZipEntry entry = zip.getEntry(file);
            if (entry == null) {
                warnings.add("材质文件缺失: " + file);
                stats.put("skipped", stats.get("skipped") + 1);
                continue;
            }
            byte[] bytes = zip.getInputStream(entry).readAllBytes();
            String model = "slim".equals(str(meta.get("model"))) ? "slim" : "classic";
            String name = Security.sanitize(str(meta.get("name")), 48);
            if (name.isEmpty()) name = sourceHash.substring(0, 12);
            int isPublic = bool(meta.get("publicAccess")) ? 1 : 0;
            try {
                try {
                    Textures.readPngInfo(bytes);
                } catch (Exception unsupported) {
                    bytes = normalizePng(bytes);
                    stats.put("converted", stats.get("converted") + 1);
                }
                Textures.PngInfo info = Textures.readPngInfo(bytes);
                if ("cape".equals(type) && (info.width() > MAX_CAPE_WIDTH || info.height() > MAX_CAPE_HEIGHT || bytes.length > MAX_CAPE_BYTES)) {
                    bytes = resizeCape(bytes, info.width(), info.height());
                    info = Textures.readPngInfo(bytes);
                    stats.put("scaled", stats.get("scaled") + 1);
                }
                Textures.inspect(bytes, type);
                String hash = Security.sha256(bytes);
                Map<String, Object> byHash = one(db, "SELECT id FROM textures WHERE hash = ?", hash);
                int textureId;
                if (byHash != null) {
                    textureId = numInt(byHash.get("id"));
                    stats.put("existing", stats.get("existing") + 1);
                } else {
                    if (apply) {
                        Path filePath = textureDir.resolve(hash + ".png");
                        if (!Files.exists(filePath)) {
                            Files.write(filePath, bytes, StandardOpenOption.CREATE_NEW);
                        }
                        String uploader = null;
                        for (Object uid : list(meta.get("referencedByUserIds"))) {
                            String local = sourceToLocalUser.get(str(uid));
                            if (local != null) { uploader = local; break; }
                        }
                        textureId = (int) insert(db, """
                                INSERT INTO textures
                                (hash, type, model, name, width, height, is_public, uploaded_by, created_at, downloads)
                                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 0)
                                """, hash, type, "cape".equals(type) ? "classic" : model, name,
                                info.width(), info.height(), isPublic, uploader, exportTime);
                        stats.put("imported", stats.get("imported") + 1);
                    } else {
                        textureId = -1;
                        stats.put("imported", stats.get("imported") + 1);
                    }
                }
                idBySourceHash.put(sourceHash, textureId);
            } catch (Exception e) {
                warnings.add("材质跳过 " + type + " " + sourceHash.substring(0, 12) + ": " + e.getMessage());
                stats.put("skipped", stats.get("skipped") + 1);
            }
        }
        return idBySourceHash;
    }

    private static byte[] normalizePng(byte[] bytes) throws Exception {
        BufferedImage source = ImageIO.read(new ByteArrayInputStream(bytes));
        if (source == null) throw new IllegalArgumentException("无法读取 PNG 图片");
        BufferedImage target = new BufferedImage(source.getWidth(), source.getHeight(), BufferedImage.TYPE_INT_ARGB);
        Graphics2D graphics = target.createGraphics();
        graphics.drawImage(source, 0, 0, null);
        graphics.dispose();
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        ImageIO.write(target, "png", output);
        return output.toByteArray();
    }

    private static byte[] resizeCape(byte[] bytes, int width, int height) throws Exception {
        BufferedImage source = ImageIO.read(new ByteArrayInputStream(bytes));
        if (source == null) throw new IllegalArgumentException("无法读取披风图片");
        double scale = Math.min(1.0, Math.min((double) MAX_CAPE_WIDTH / width, (double) MAX_CAPE_HEIGHT / height));
        int targetWidth = Math.max(1, (int) Math.round(width * scale));
        int targetHeight = Math.max(1, (int) Math.round(height * scale));
        BufferedImage target = new BufferedImage(targetWidth, targetHeight, BufferedImage.TYPE_INT_ARGB);
        Graphics2D graphics = target.createGraphics();
        graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR);
        graphics.drawImage(source, 0, 0, targetWidth, targetHeight, null);
        graphics.dispose();
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        ImageIO.write(target, "png", output);
        return output.toByteArray();
    }

    private static void importPlayers(Connection db, Map<String, List<Map<String, Object>>> playersByUser,
                                      Map<String, String> sourceToLocalUser, Map<String, String> nicknames,
                                      Map<String, Integer> textureIdBySourceHash,
                                      boolean apply, String exportTime, Map<String, Integer> stats,
                                      List<String> skipped, List<String> warnings) throws Exception {
        Map<String, List<Map<String, Object>>> existingByUser = new HashMap<>();
        for (Map<String, Object> row : query(db, "SELECT * FROM players")) {
            String userId = str(row.get("user_id"));
            existingByUser.computeIfAbsent(userId, k -> new ArrayList<>()).add(row);
        }
        Set<String> allUuids = new HashSet<>();
        Set<String> allNames = new HashSet<>();
        for (Map<String, Object> row : query(db, "SELECT uuid, name FROM players")) {
            allUuids.add(str(row.get("uuid")).toLowerCase(Locale.ROOT));
            allNames.add(str(row.get("name")).toLowerCase(Locale.ROOT));
        }

        for (Map.Entry<String, List<Map<String, Object>>> entry : playersByUser.entrySet()) {
            String sourceUserId = entry.getKey();
            String localUserId = sourceToLocalUser.get(sourceUserId);
            if (localUserId == null) continue;
            List<Map<String, Object>> all = new ArrayList<>(entry.getValue());
            List<Map<String, Object>> selected = selectPlayers(all, nicknames.getOrDefault(sourceUserId, ""));
            if (all.size() > selected.size()) stats.put("capDropped", stats.get("capDropped") + all.size() - selected.size());
            List<Map<String, Object>> existing = existingByUser.getOrDefault(localUserId, List.of());
            Map<String, Map<String, Object>> existingByName = new HashMap<>();
            for (Map<String, Object> row : existing) {
                existingByName.put(str(row.get("name")).toLowerCase(Locale.ROOT), row);
            }
            int added = 0;
            for (Map<String, Object> player : selected) {
                String name = str(player.get("name"));
                String uuid = str(player.get("uuid")).toLowerCase(Locale.ROOT);
                String model = "slim".equals(str(player.get("model"))) ? "slim" : "classic";
                Integer skinId = textureId(player.get("skin"), textureIdBySourceHash);
                Integer capeId = textureId(player.get("cape"), textureIdBySourceHash);
                String createdAt = time(player.get("lastModified"), exportTime);
                Map<String, Object> same = existingByName.get(name.toLowerCase(Locale.ROOT));
                if (same != null) {
                    if (!apply) continue;
                    int playerId = numInt(same.get("id"));
                    Map<String, Object> uuidConflict = one(db, "SELECT id FROM players WHERE uuid = ? AND id <> ?", uuid, playerId);
                    if (uuidConflict != null) {
                        skipped.add(name + " (UUID 冲突)");
                        stats.put("skipped", stats.get("skipped") + 1);
                        continue;
                    }
                    update(db, """
                            UPDATE players SET uuid = ?, name = ?, model = ?,
                              skin_texture_id = COALESCE(skin_texture_id, ?),
                              cape_texture_id = COALESCE(cape_texture_id, ?),
                              created_at = ?
                            WHERE id = ?
                            """, uuid, name, model, skinId, capeId, createdAt, playerId);
                    stats.put("uuidUpdated", stats.get("uuidUpdated") + 1);
                    continue;
                }
                if (existing.size() + added >= MAX_PLAYERS_PER_USER) {
                    skipped.add(name + " (超过 3 个角色)");
                    stats.put("skipped", stats.get("skipped") + 1);
                    continue;
                }
                if (allUuids.contains(uuid) || allNames.contains(name.toLowerCase(Locale.ROOT))) {
                    skipped.add(name + " (角色 UUID/名称已存在)");
                    stats.put("skipped", stats.get("skipped") + 1);
                    continue;
                }
                if (apply) {
                    insert(db, """
                            INSERT INTO players
                            (user_id, name, uuid, model, skin_texture_id, cape_texture_id, created_at)
                            VALUES (?, ?, ?, ?, ?, ?, ?)
                            """, localUserId, name, uuid, model, skinId, capeId, createdAt);
                }
                allUuids.add(uuid);
                allNames.add(name.toLowerCase(Locale.ROOT));
                added++;
                stats.put("created", stats.get("created") + 1);
            }
        }
    }

    private static void importCloset(Connection db, Map<String, List<Map<String, Object>>> closetByUser,
                                     Map<String, String> sourceToLocalUser, Map<String, Integer> textureIdBySourceHash,
                                     boolean apply, Map<String, Integer> stats, List<String> warnings) throws Exception {
        for (Map.Entry<String, List<Map<String, Object>>> entry : closetByUser.entrySet()) {
            String localUserId = sourceToLocalUser.get(entry.getKey());
            if (localUserId == null) continue;
            for (Map<String, Object> item : entry.getValue()) {
                String hash = str(item.get("textureHash")).toLowerCase(Locale.ROOT);
                Integer textureId = textureIdBySourceHash.get(hash);
                if (textureId == null) {
                    stats.put("skipped", stats.get("skipped") + 1);
                    warnings.add("衣柜跳过: 材质 " + hash.substring(0, Math.min(12, hash.length())) + " 未导入");
                    continue;
                }
                if (apply) {
                    insert(db, "INSERT OR IGNORE INTO closet_items (user_id, texture_id, name, created_at) VALUES (?, ?, ?, ?)",
                            localUserId, textureId, Security.sanitize(str(item.get("itemName")), 48),
                            time(item.get("createdAt"), Security.isoNow()));
                }
                stats.put("imported", stats.get("imported") + 1);
            }
        }
    }

    private static Map<String, String> ensureDepartments(Connection db, List<Map<String, Object>> users,
                                                         boolean apply, List<String> warnings) throws Exception {
        Map<String, String> byId = new LinkedHashMap<>();
        Map<String, String> byName = new HashMap<>();
        for (Map<String, Object> row : query(db, "SELECT id, name FROM departments")) {
            byId.put(str(row.get("id")), str(row.get("id")));
            byName.put(str(row.get("name")).toLowerCase(Locale.ROOT), str(row.get("id")));
        }
        for (Map<String, Object> user : users) {
            if (str(user.get("email")).trim().isEmpty()) continue;
            for (Map<String, Object> dept : maps(user.get("departments"))) {
                String sourceId = str(dept.get("deptId"));
                String name = str(dept.get("name"));
                if (sourceId.isEmpty() || byId.containsKey(sourceId)) continue;
                String localId = byName.get(name.toLowerCase(Locale.ROOT));
                if (localId == null) {
                    localId = sourceId;
                    if (apply) {
                        insert(db, """
                                INSERT OR IGNORE INTO departments
                                (id, name, description, leader_id, phone, avatar_file_id, color, parent_id,
                                 sort_order, dept_type, status, version, create_time, update_time)
                                VALUES (?, ?, NULL, NULL, NULL, NULL, NULL, '2', 0, 'NORMAL', 'ACTIVE', 0, ?, ?)
                                """, localId, name, Security.isoNow(), Security.isoNow());
                    }
                }
                byId.put(sourceId, localId);
                byName.putIfAbsent(name.toLowerCase(Locale.ROOT), localId);
            }
        }
        return byId;
    }

    private static List<Map<String, Object>> selectPlayers(List<Map<String, Object>> players, String nickname) {
        if (players.size() <= MAX_PLAYERS_PER_USER) return new ArrayList<>(players);
        Map<String, Object> def = null;
        if (nickname != null && !nickname.isBlank()) {
            for (Map<String, Object> player : players) {
                if (nickname.equalsIgnoreCase(str(player.get("name")))) { def = player; break; }
            }
        }
        if (def == null) def = players.get(0);
        Map<String, Object> finalDef = def;
        List<Map<String, Object>> rest = new ArrayList<>(players);
        rest.remove(finalDef);
        rest.sort(Comparator.comparingLong((Map<String, Object> p) -> num(p.get("lastModified"))).reversed());
        List<Map<String, Object>> out = new ArrayList<>();
        out.add(finalDef);
        for (Map<String, Object> player : rest) {
            if (out.size() >= MAX_PLAYERS_PER_USER) break;
            out.add(player);
        }
        return out;
    }

    private static Integer textureId(Object texture, Map<String, Integer> ids) {
        if (!(texture instanceof Map<?, ?> map)) return null;
        String hash = str(map.get("hash")).toLowerCase(Locale.ROOT);
        return ids.get(hash);
    }

    private static String time(Object millis, String fallback) {
        long value = num(millis);
        return value > 0 ? Instant.ofEpochMilli(value).toString() : fallback;
    }

    private static String roleId(Connection db, String code) throws SQLException {
        Map<String, Object> row = one(db, "SELECT id FROM roles WHERE code = ?", code);
        return row == null ? "" : str(row.get("id"));
    }

    private static List<String> columnNames(Connection db, String table) throws SQLException {
        List<String> names = new ArrayList<>();
        for (Map<String, Object> row : query(db, "PRAGMA table_info(" + table + ")")) names.add(str(row.get("name")));
        return names;
    }

    private static Map<String, Object> json(ZipFile zip, String name) throws Exception {
        ZipEntry entry = zip.getEntry(name);
        if (entry == null) throw new IllegalStateException("缺少 " + name);
        return Json.MAPPER.readValue(zip.getInputStream(entry).readAllBytes(), Map.class);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        return value instanceof Map<?, ?> item ? (Map<String, Object>) item : Map.of();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> maps(Object value) {
        if (!(value instanceof List<?> list)) return List.of();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object item : list) if (item instanceof Map<?, ?> map) out.add((Map<String, Object>) map);
        return out;
    }

    @SuppressWarnings("unchecked")
    private static List<Object> list(Object value) {
        return value instanceof List<?> items ? (List<Object>) items : List.of();
    }

    private static String str(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static long num(Object value) {
        if (value instanceof Number number) return number.longValue();
        try { return Long.parseLong(str(value)); } catch (Exception e) { return 0; }
    }

    private static int numInt(Object value) {
        return (int) num(value);
    }

    private static boolean bool(Object value) {
        return value instanceof Boolean b ? b : "true".equalsIgnoreCase(str(value)) || "1".equals(str(value));
    }

    private static String emptyToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static List<Map<String, Object>> query(Connection db, String sql, Object... params) throws SQLException {
        try (PreparedStatement statement = db.prepareStatement(sql)) {
            bind(statement, params);
            try (ResultSet result = statement.executeQuery()) {
                List<Map<String, Object>> rows = new ArrayList<>();
                ResultSetMetaData meta = result.getMetaData();
                while (result.next()) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    for (int i = 1; i <= meta.getColumnCount(); i++) row.put(meta.getColumnLabel(i), result.getObject(i));
                    rows.add(row);
                }
                return rows;
            }
        }
    }

    private static Map<String, Object> one(Connection db, String sql, Object... params) throws SQLException {
        List<Map<String, Object>> rows = query(db, sql, params);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private static int update(Connection db, String sql, Object... params) throws SQLException {
        try (PreparedStatement statement = db.prepareStatement(sql)) {
            bind(statement, params);
            return statement.executeUpdate();
        }
    }

    private static long insert(Connection db, String sql, Object... params) throws SQLException {
        update(db, sql, params);
        Map<String, Object> row = one(db, "SELECT last_insert_rowid() AS id");
        return row == null ? 0 : num(row.get("id"));
    }

    private static void bind(PreparedStatement statement, Object... params) throws SQLException {
        for (int i = 0; i < params.length; i++) statement.setObject(i + 1, params[i]);
    }
}
