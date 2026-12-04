package cn.edu.swust.mc.skin.plugins.timeline;

import cn.edu.swust.mc.skin.Json;
import cn.edu.swust.mc.skin.plugin.PluginContext;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** 插件私有 SQLite 存储。 */
final class TimelineStore implements AutoCloseable {
    private final Connection db;
    private final Path mediaDir;

    TimelineStore(PluginContext context) throws Exception {
        Path dir = context.dataDir();
        Files.createDirectories(dir);
        mediaDir = dir.resolve("media");
        Files.createDirectories(mediaDir);
        Class.forName("org.sqlite.JDBC");
        db = DriverManager.getConnection("jdbc:sqlite:" + dir.resolve("timeline.db").toAbsolutePath());
        init();
    }

    private void init() throws SQLException {
        try (var statement = db.createStatement()) {
            statement.execute("PRAGMA journal_mode = WAL");
            statement.execute("PRAGMA busy_timeout = 5000");
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS timeline_events (
                      id TEXT PRIMARY KEY,
                      title TEXT NOT NULL,
                      summary TEXT NOT NULL DEFAULT '',
                      event_date TEXT NOT NULL,
                      date_label TEXT NOT NULL DEFAULT '',
                      event_type TEXT NOT NULL DEFAULT 'ARTICLE',
                      term_label TEXT NOT NULL DEFAULT '',
                      outgoing_members TEXT NOT NULL DEFAULT '[]',
                      incoming_members TEXT NOT NULL DEFAULT '[]',
                      cover_image TEXT NOT NULL DEFAULT '',
                      images TEXT NOT NULL DEFAULT '[]',
                      detail TEXT NOT NULL DEFAULT '',
                      published INTEGER NOT NULL DEFAULT 0,
                      club_active INTEGER NOT NULL DEFAULT 1,
                      sort INTEGER NOT NULL DEFAULT 0,
                      created_at INTEGER NOT NULL,
                      updated_at INTEGER NOT NULL
                    )
                    """);
            boolean hasClubActive = false;
            try (ResultSet columns = statement.executeQuery("PRAGMA table_info(timeline_events)")) {
                while (columns.next()) {
                    if ("club_active".equals(columns.getString("name"))) {
                        hasClubActive = true;
                        break;
                    }
                }
            }
            if (!hasClubActive) {
                statement.execute("ALTER TABLE timeline_events ADD COLUMN club_active INTEGER NOT NULL DEFAULT 1");
            }
            statement.execute("CREATE INDEX IF NOT EXISTS idx_timeline_order ON timeline_events(event_date DESC, sort DESC, created_at DESC)");
        }
    }

    Path mediaDir() {
        return mediaDir;
    }

    synchronized List<TimelineEvent> listAll() throws SQLException {
        List<TimelineEvent> out = new ArrayList<>();
        try (PreparedStatement statement = db.prepareStatement(
                "SELECT * FROM timeline_events ORDER BY event_date DESC, sort DESC, created_at DESC");
             ResultSet result = statement.executeQuery()) {
            while (result.next()) out.add(TimelineEvent.fromRow(row(result)));
        }
        return out;
    }

    synchronized TimelineEvent find(String id) throws SQLException {
        if (id == null || id.isBlank()) return null;
        try (PreparedStatement statement = db.prepareStatement("SELECT * FROM timeline_events WHERE id = ?")) {
            statement.setString(1, id);
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? TimelineEvent.fromRow(row(result)) : null;
            }
        }
    }

    synchronized void save(TimelineEvent event) throws Exception {
        try (PreparedStatement statement = db.prepareStatement("""
                INSERT OR REPLACE INTO timeline_events
                (id, title, summary, event_date, date_label, event_type, term_label,
                 outgoing_members, incoming_members, cover_image, images, detail,
                 published, club_active, sort, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """)) {
            statement.setString(1, event.id());
            statement.setString(2, event.title());
            statement.setString(3, event.summary());
            statement.setString(4, event.eventDate());
            statement.setString(5, event.dateLabel());
            statement.setString(6, event.eventType());
            statement.setString(7, event.termLabel());
            statement.setString(8, Json.MAPPER.writeValueAsString(event.outgoingMembers()));
            statement.setString(9, Json.MAPPER.writeValueAsString(event.incomingMembers()));
            statement.setString(10, event.coverImage());
            statement.setString(11, Json.MAPPER.writeValueAsString(event.images()));
            statement.setString(12, event.detail());
            statement.setInt(13, event.published() ? 1 : 0);
            statement.setInt(14, event.clubActive() ? 1 : 0);
            statement.setInt(15, event.sort());
            statement.setLong(16, event.createdAt());
            statement.setLong(17, event.updatedAt());
            statement.executeUpdate();
        }
    }

    synchronized void delete(String id) throws SQLException {
        try (PreparedStatement statement = db.prepareStatement("DELETE FROM timeline_events WHERE id = ?")) {
            statement.setString(1, id);
            statement.executeUpdate();
        }
    }

    static String newId() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    private static Map<String, Object> row(ResultSet result) throws SQLException {
        Map<String, Object> row = new LinkedHashMap<>();
        ResultSetMetaData meta = result.getMetaData();
        for (int i = 1; i <= meta.getColumnCount(); i++) row.put(meta.getColumnLabel(i), result.getObject(i));
        return row;
    }

    @Override
    public synchronized void close() {
        try { db.close(); } catch (SQLException ignored) {}
    }
}
