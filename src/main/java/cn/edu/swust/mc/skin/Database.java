package cn.edu.swust.mc.skin;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class Database implements AutoCloseable {
    private final Connection connection;
    private final Config config;

    public Database(Config config) {
        this.config = config;
        try {
            Class.forName("org.sqlite.JDBC");
            Path file = config.dataDir.resolve("swustmc.db");
            Files.createDirectories(file.getParent());
            connection = DriverManager.getConnection("jdbc:sqlite:" + file.toAbsolutePath());
            exec("PRAGMA journal_mode = WAL");
            exec("PRAGMA foreign_keys = ON");
            exec("PRAGMA busy_timeout = 5000");
            exec("PRAGMA synchronous = NORMAL");
            try (InputStream input = getClass().getClassLoader().getResourceAsStream("schema.sql")) {
                if (input == null) throw new IllegalStateException("缺少 schema.sql");
                exec(new String(input.readAllBytes(), StandardCharsets.UTF_8));
            }
            migrateUsersTable();
            migrateTexturesTable();
            ensureColumn("users", "player_limit", "INTEGER NOT NULL DEFAULT 3");
            ensureColumn("users", "must_change_password", "INTEGER NOT NULL DEFAULT 0");
            exec("PRAGMA user_version = 4");
        } catch (Exception e) {
            throw new IllegalStateException("数据库初始化失败", e);
        }
    }

    public synchronized void exec(String sql) {
        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate(sql);
        } catch (SQLException e) {
            throw new IllegalStateException("SQL 执行失败: " + sql, e);
        }
    }

    private void ensureColumn(String table, String column, String definition) {
        for (Map<String, Object> info : query("PRAGMA table_info(" + table + ")")) {
            if (column.equalsIgnoreCase(Authz.str(info.get("name")))) return;
        }
        exec("ALTER TABLE " + table + " ADD COLUMN " + column + " " + definition);
    }

    /**
     * 旧库的 username 是 UNIQUE，无法直接 ALTER 删除；这里重建 users 表，
     * 改为用户名可重复、邮箱仍唯一，并补上首次登录改密标记。
     */
    private void migrateUsersTable() {
        ensureColumn("users", "must_change_password", "INTEGER NOT NULL DEFAULT 0");
        boolean usernameUnique = false;
        for (Map<String, Object> index : query("PRAGMA index_list('users')")) {
            if (Authz.num(index.get("unique")) == 0) continue;
            String name = Authz.str(index.get("name"));
            for (Map<String, Object> column : query("PRAGMA index_info('" + name.replace("'", "''") + "')")) {
                if ("username".equalsIgnoreCase(Authz.str(column.get("name")))) {
                    usernameUnique = true;
                    break;
                }
            }
            if (usernameUnique) break;
        }
        if (!usernameUnique) return;

        exec("PRAGMA foreign_keys = OFF");
        try {
            exec("BEGIN IMMEDIATE");
            exec("DROP TABLE IF EXISTS users_new");
            exec("""
                    CREATE TABLE users_new (
                      id TEXT PRIMARY KEY,
                      username TEXT NOT NULL,
                      nickname TEXT,
                      email TEXT UNIQUE,
                      phone TEXT,
                      qq TEXT,
                      password TEXT NOT NULL,
                      avatar_file_id TEXT,
                      email_verified INTEGER NOT NULL DEFAULT 0,
                      status TEXT NOT NULL DEFAULT 'ACTIVE',
                      player_limit INTEGER NOT NULL DEFAULT 3,
                      must_change_password INTEGER NOT NULL DEFAULT 0,
                      tags TEXT NOT NULL DEFAULT '[]',
                      fields TEXT NOT NULL DEFAULT '{}',
                      version INTEGER NOT NULL DEFAULT 0,
                      create_time TEXT NOT NULL,
                      update_time TEXT NOT NULL,
                      last_login_time TEXT,
                      password_changed_time TEXT
                    )
                    """);
            exec("""
                    INSERT INTO users_new
                    (id, username, nickname, email, phone, qq, password, avatar_file_id, email_verified,
                     status, player_limit, must_change_password, tags, fields, version, create_time,
                     update_time, last_login_time, password_changed_time)
                    SELECT id, username, nickname, email, phone, qq, password, avatar_file_id, email_verified,
                           status, player_limit, must_change_password, tags, fields, version, create_time,
                           update_time, last_login_time, password_changed_time
                    FROM users
                    """);
            exec("DROP TABLE users");
            exec("ALTER TABLE users_new RENAME TO users");
            exec("CREATE INDEX IF NOT EXISTS idx_users_status ON users(status)");
            exec("CREATE INDEX IF NOT EXISTS idx_users_create_time ON users(create_time)");
            exec("CREATE INDEX IF NOT EXISTS idx_users_username ON users(username COLLATE NOCASE)");
            exec("COMMIT");
            Log.info("已迁移 users 表：用户名允许重复，邮箱保持唯一");
        } catch (RuntimeException e) {
            try { exec("ROLLBACK"); } catch (RuntimeException ignored) {}
            throw e;
        } finally {
            exec("PRAGMA foreign_keys = ON");
        }
    }

    /**
     * 旧库的 textures.hash 是全局 UNIQUE，导致不同账号无法各自上传同一张材质。
     * 重建为 (hash, uploaded_by) 唯一，文件仍按 hash 共享。
     */
    private void migrateTexturesTable() {
        boolean hashOnlyUnique = false;
        for (Map<String, Object> index : query("PRAGMA index_list('textures')")) {
            if (Authz.num(index.get("unique")) == 0) continue;
            String name = Authz.str(index.get("name"));
            List<Map<String, Object>> columns = query(
                    "PRAGMA index_info('" + name.replace("'", "''") + "')");
            if (columns.size() == 1 && "hash".equalsIgnoreCase(Authz.str(columns.get(0).get("name")))) {
                hashOnlyUnique = true;
                break;
            }
        }
        if (hashOnlyUnique) {
            exec("PRAGMA foreign_keys = OFF");
            try {
                exec("BEGIN IMMEDIATE");
                exec("DROP TABLE IF EXISTS textures_new");
                exec("""
                        CREATE TABLE textures_new (
                          id INTEGER PRIMARY KEY AUTOINCREMENT,
                          hash TEXT NOT NULL,
                          type TEXT NOT NULL,
                          model TEXT NOT NULL DEFAULT 'classic',
                          name TEXT NOT NULL,
                          width INTEGER NOT NULL,
                          height INTEGER NOT NULL,
                          is_public INTEGER NOT NULL DEFAULT 1,
                          uploaded_by TEXT,
                          created_at TEXT NOT NULL,
                          downloads INTEGER NOT NULL DEFAULT 0
                        )
                        """);
                exec("""
                        INSERT INTO textures_new
                        (id, hash, type, model, name, width, height, is_public, uploaded_by, created_at, downloads)
                        SELECT id, hash, type, model, name, width, height, is_public, uploaded_by, created_at, downloads
                        FROM textures
                        """);
                exec("DROP TABLE textures");
                exec("ALTER TABLE textures_new RENAME TO textures");
                exec("CREATE INDEX IF NOT EXISTS idx_textures_public ON textures(is_public, created_at DESC)");
                exec("CREATE INDEX IF NOT EXISTS idx_textures_owner ON textures(uploaded_by)");
                exec("CREATE INDEX IF NOT EXISTS idx_textures_type ON textures(type, is_public)");
                exec("CREATE UNIQUE INDEX IF NOT EXISTS idx_textures_owner_hash ON textures(hash, uploaded_by)");
                exec("COMMIT");
                Log.info("已迁移 textures 表：允许不同账号上传同一材质文件");
            } catch (RuntimeException e) {
                try { exec("ROLLBACK"); } catch (RuntimeException ignored) {}
                throw e;
            } finally {
                exec("PRAGMA foreign_keys = ON");
            }
        } else {
            exec("CREATE UNIQUE INDEX IF NOT EXISTS idx_textures_owner_hash ON textures(hash, uploaded_by)");
        }
    }

    public synchronized int update(String sql, Object... params) {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            bind(statement, params);
            return statement.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("SQL 执行失败: " + sql, e);
        }
    }

    public synchronized long insert(String sql, Object... params) {
        update(sql, params);
        Map<String, Object> row = one("SELECT last_insert_rowid() AS id");
        return row == null ? 0 : ((Number) row.get("id")).longValue();
    }

    public synchronized List<Map<String, Object>> query(String sql, Object... params) {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            bind(statement, params);
            try (ResultSet result = statement.executeQuery()) {
                List<Map<String, Object>> rows = new ArrayList<>();
                ResultSetMetaData meta = result.getMetaData();
                while (result.next()) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    for (int i = 1; i <= meta.getColumnCount(); i++) {
                        row.put(meta.getColumnLabel(i), result.getObject(i));
                    }
                    rows.add(row);
                }
                return rows;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("SQL 查询失败: " + sql, e);
        }
    }

    public synchronized Map<String, Object> one(String sql, Object... params) {
        List<Map<String, Object>> rows = query(sql, params);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private static void bind(PreparedStatement statement, Object... params) throws SQLException {
        for (int i = 0; i < params.length; i++) {
            statement.setObject(i + 1, params[i]);
        }
    }

    public void bootstrap() {
        Settings.seed(this);
        Authz.seed(this, config);
        ensureAdmin();
        migratePlayerUuids();
    }

    private void ensureAdmin() {
        if (Authz.activeAdminCount(this, null) > 0) return;
        Map<String, Object> admin = one("""
                SELECT * FROM users WHERE username = ? COLLATE NOCASE OR email = ? COLLATE NOCASE
                """, config.adminUsername, config.adminEmail);
        if (admin == null) {
            String now = Security.isoNow();
            String id = Security.nextId(config.snowflakeDataCenter, config.snowflakeMachine);
            update("""
                    INSERT INTO users
                    (id, username, nickname, email, phone, qq, password, avatar_file_id, email_verified, status,
                     tags, fields, version, create_time, update_time)
                    VALUES (?, ?, ?, ?, NULL, NULL, ?, NULL, 1, 'ACTIVE', '[]', '{}', 0, ?, ?)
                    """, id, config.adminUsername, "管理员", config.adminEmail,
                    Security.hashPassword(config.adminPassword), now, now);
            admin = one("SELECT * FROM users WHERE id = ?", id);
            Log.info("已创建初始管理员：" + config.adminUsername);
        }
        String id = Authz.str(admin.get("id"));
        update("INSERT OR IGNORE INTO user_roles (user_id, role_id) VALUES (?, ?)", id, Authz.SUPER_ADMIN_ID);
        Authz.ensureUserDept(this, id, Authz.ROOT_DEPT, true);
        Authz.ensureUserDept(this, id, Authz.ADMIN_DEPT, false);
        update("UPDATE users SET status = 'ACTIVE', update_time = ? WHERE id = ?", Security.isoNow(), id);
    }

    private void migratePlayerUuids() {
        String current = "swust-1";
        String stored = Settings.get(this, "player_uuid_version");
        if (current.equals(stored)) return;
        List<Map<String, Object>> players = query("SELECT id, name FROM players");
        for (Map<String, Object> player : players) {
            update("UPDATE players SET uuid = ? WHERE id = ?",
                    Security.playerUuid(Authz.str(player.get("name"))), player.get("id"));
        }
        update("DELETE FROM yggdrasil_tokens");
        update("DELETE FROM yggdrasil_joins");
        Settings.set(this, "player_uuid_version", current);
        if (!players.isEmpty()) Log.info("已更新 " + players.size() + " 个角色的 UUID 命名空间");
    }

    public Config config() {
        return config;
    }

    @Override
    public synchronized void close() {
        try {
            connection.close();
        } catch (SQLException ignored) {
        }
    }
}
