package cn.edu.swust.mc.skin;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class Settings {
    public static final Map<String, String> DEFAULTS = Map.ofEntries(
            Map.entry("site_name", "西南科技大学 Minecraft 星空社"),
            Map.entry("site_short_name", "星空社"),
            Map.entry("tagline", "让每一块方块，都映出你的星图"),
            Map.entry("announcement", ""),
            Map.entry("footer_text", "西南科技大学 Minecraft 星空社 · 由社团技术组维护"),
            Map.entry("icp_number", ""),
            Map.entry("police_number", ""),
            Map.entry("registration_open", "1"),
            Map.entry("yggdrasil_enabled", "1"),
            Map.entry("home_banner", ""),
            Map.entry("home_banners", "[]"),
            Map.entry("home_hero_background", ""),
            Map.entry("home_hero_background_opacity", "65"),
            Map.entry("home_hero_background_blur", "0"),
            Map.entry("home_hero_background_overlay", "55")
    );

    public static final List<String> PUBLIC_KEYS = List.of(
            "site_name", "site_short_name", "tagline", "announcement", "footer_text",
            "icp_number", "police_number", "registration_open", "yggdrasil_enabled",
            "home_hero_background_opacity", "home_hero_background_blur", "home_hero_background_overlay"
    );

    private Settings() {
    }

    public static void seed(Database db) {
        for (Map.Entry<String, String> entry : DEFAULTS.entrySet()) {
            db.update("INSERT OR IGNORE INTO settings (key, value) VALUES (?, ?)", entry.getKey(), entry.getValue());
        }
    }

    public static Map<String, String> all(Database db) {
        Map<String, String> values = new LinkedHashMap<>(DEFAULTS);
        for (Map<String, Object> row : db.query("SELECT key, value FROM settings")) {
            values.put(Authz.str(row.get("key")), Authz.str(row.get("value")));
        }
        return values;
    }

    public static String get(Database db, String key) {
        Map<String, Object> row = db.one("SELECT value FROM settings WHERE key = ?", key);
        return row == null ? DEFAULTS.get(key) : Authz.str(row.get("value"));
    }

    public static void set(Database db, String key, String value) {
        db.update("""
                INSERT INTO settings (key, value) VALUES (?, ?)
                ON CONFLICT(key) DO UPDATE SET value = excluded.value
                """, key, value);
    }

    public static Map<String, Object> publicMap(Database db) {
        Map<String, String> values = all(db);
        Map<String, Object> map = new LinkedHashMap<>();
        for (String key : PUBLIC_KEYS) map.put(key, values.get(key));
        map.put("registrationOpen", "1".equals(values.get("registration_open")));
        map.put("yggdrasilEnabled", "1".equals(values.get("yggdrasil_enabled")));
        java.util.List<String> banners = Branding.list(db);
        map.put("homeBannerUrls", banners.stream().map(Branding::publicUrl).filter(java.util.Objects::nonNull).toList());
        map.put("homeBannerUrl", banners.isEmpty() ? null : Branding.publicUrl(banners.get(0)));
        map.put("homeHeroBackgroundUrl", Branding.heroBackgroundUrl(db));
        map.put("homeHeroBackgroundOpacity", bounded(values.get("home_hero_background_opacity"), 65, 0, 100));
        map.put("homeHeroBackgroundBlur", bounded(values.get("home_hero_background_blur"), 0, 0, 30));
        map.put("homeHeroBackgroundOverlay", bounded(values.get("home_hero_background_overlay"), 55, 0, 100));
        return map;
    }

    private static int bounded(String value, int fallback, int min, int max) {
        int parsed;
        try {
            parsed = Integer.parseInt(value == null ? "" : value.trim());
        } catch (NumberFormatException e) {
            parsed = fallback;
        }
        return Math.max(min, Math.min(max, parsed));
    }

    public static void update(Database db, Map<String, Object> patch) {
        for (String key : PUBLIC_KEYS) {
            if (!patch.containsKey(key)) continue;
            Object value = patch.get(key);
            String text = value instanceof Boolean b ? (b ? "1" : "0") : String.valueOf(value);
            set(db, key, text);
        }
    }
}
