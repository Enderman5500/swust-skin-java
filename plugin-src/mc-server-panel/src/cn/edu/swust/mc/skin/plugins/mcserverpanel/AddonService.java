package cn.edu.swust.mc.skin.plugins.mcserverpanel;

import cn.edu.swust.mc.skin.Json;
import cn.edu.swust.mc.skin.Web;
import com.fasterxml.jackson.databind.JsonNode;

import javax.imageio.ImageIO;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 读取、启停和删除实例 plugins/mods 目录中的附加内容。 */
final class AddonService {
    private static final int MAX_META_BYTES = 256 * 1024;
    private static final int MAX_ICON_BYTES = 512 * 1024;
    private static final Pattern TOML_VALUE = Pattern.compile(
            "^\\s*([A-Za-z0-9_.-]+)\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)')");
    private static final Pattern TOML_TRIPLE = Pattern.compile(
            "(?s)([A-Za-z0-9_.-]+)\\s*=\\s*(?:\"\"\"|''')(.*?)(?:\"\"\"|''')");

    private final InstanceStore store;
    private final ProcessManager processes;
    private final Map<String, Map<String, Object>> cache = new ConcurrentHashMap<>();

    AddonService(InstanceStore store, ProcessManager processes) {
        this.store = store;
        this.processes = processes;
    }

    Map<String, Object> list(InstanceStore.Instance instance) {
        Path root = store.dir(instance);
        List<Map<String, Object>> plugins = listDirectory(root.resolve("plugins"), "plugin");
        List<Map<String, Object>> mods = listDirectory(root.resolve("mods"), "mod");
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("plugins", plugins);
        data.put("mods", mods);
        data.put("counts", Map.of("plugins", plugins.size(), "mods", mods.size()));
        data.put("size", totalSize(plugins) + totalSize(mods));
        return data;
    }

    Map<String, Object> toggle(InstanceStore.Instance instance, String type, String file, boolean enabled)
            throws IOException {
        Path dir = typeDirectory(instance, type);
        Path source = resolve(dir, file);
        String name = source.getFileName().toString();
        boolean disabled = name.toLowerCase(Locale.ROOT).endsWith(".disabled");
        if (disabled == !enabled) {
            return Map.of("file", name, "enabled", !disabled,
                    "restartRequired", processes.isRunning(instance.id()));
        }
        String targetName = enabled
                ? name.substring(0, name.length() - ".disabled".length())
                : name + ".disabled";
        Path target = path(dir, targetName);
        if (Files.exists(target)) throw Web.conflict("目标文件已存在：" + targetName);
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE);
        } catch (Exception atomicFailed) {
            try {
                Files.move(source, target);
            } catch (IOException e) {
                throw Web.conflict("修改失败，文件可能正被服务器占用：" + e.getMessage());
            }
        }
        cache.clear();
        return Map.of("file", targetName, "enabled", enabled,
                "restartRequired", processes.isRunning(instance.id()));
    }

    Map<String, Object> delete(InstanceStore.Instance instance, String type, String file) throws IOException {
        Path dir = typeDirectory(instance, type);
        Path target = resolve(dir, file);
        try {
            Files.delete(target);
        } catch (IOException e) {
            throw Web.conflict("删除失败，文件可能正被服务器占用：" + e.getMessage());
        }
        cache.clear();
        return Map.of("file", target.getFileName().toString(),
                "restartRequired", processes.isRunning(instance.id()));
    }

    private List<Map<String, Object>> listDirectory(Path dir, String type) {
        if (!Files.isDirectory(dir)) return List.of();
        List<Path> paths;
        try (var stream = Files.list(dir)) {
            paths = stream.filter(Files::isRegularFile)
                    .filter(path -> isAddon(path.getFileName().toString()))
                    .sorted(Comparator.comparing(path -> path.getFileName().toString().toLowerCase(Locale.ROOT)))
                    .toList();
        } catch (IOException e) {
            return List.of();
        }
        if (cache.size() > 512) cache.clear();
        List<Map<String, Object>> result = new ArrayList<>();
        for (Path path : paths) {
            try {
                long size = Files.size(path);
                long modified = Files.getLastModifiedTime(path).toMillis();
                String key = path.toAbsolutePath() + "|" + size + "|" + modified;
                Map<String, Object> item = cache.get(key);
                if (item == null) {
                    item = metadata(path, type, size, modified);
                    cache.put(key, item);
                }
                result.add(new LinkedHashMap<>(item));
            } catch (IOException ignored) {
            }
        }
        return result;
    }

    private Map<String, Object> metadata(Path path, String type, long size, long modified) {
        String fileName = path.getFileName().toString();
        String baseName = stripExtension(fileName);
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("file", fileName);
        item.put("name", baseName);
        item.put("displayName", baseName);
        item.put("version", "");
        item.put("description", "");
        item.put("authors", "");
        item.put("loader", "plugin".equals(type) ? "Bukkit / Paper" : "Mod");
        item.put("icon", null);
        item.put("path", ("plugin".equals(type) ? "plugins/" : "mods/") + fileName);
        item.put("type", type);
        item.put("enabled", !fileName.toLowerCase(Locale.ROOT).endsWith(".disabled"));
        item.put("size", size);
        item.put("modified", Instant.ofEpochMilli(modified).toString());
        try (JarFile jar = new JarFile(path.toFile())) {
            readJarMetadata(jar, item, type);
            if (item.get("icon") == null) readFallbackIcon(jar, item);
        } catch (Exception ignored) {
        }
        return item;
    }

    private void readJarMetadata(JarFile jar, Map<String, Object> item, String type) {
        if ("plugin".equals(type)) {
            boolean paper = false;
            byte[] bytes = entry(jar, "paper-plugin.yml");
            if (bytes != null) paper = true;
            if (bytes == null) bytes = entry(jar, "plugin.yml");
            if (bytes != null) {
                Map<String, String> yaml = yaml(bytes);
                put(item, "displayName", first(yaml.get("name"), yaml.get("prefix")));
                put(item, "version", yaml.get("version"));
                put(item, "description", yaml.get("description"));
                put(item, "authors", first(yaml.get("authors"), yaml.get("author")));
                item.put("loader", paper ? "Paper" : "Bukkit");
            }
        }
        byte[] fabric = entry(jar, "fabric.mod.json");
        if (fabric != null) applyFabric(jar, item, fabric);
        byte[] quilt = entry(jar, "quilt.mod.json");
        if (quilt != null) applyQuilt(jar, item, quilt);
        boolean neoForge = jar.getJarEntry("META-INF/neoforge.mods.toml") != null;
        byte[] forge = entry(jar, "META-INF/neoforge.mods.toml");
        if (forge == null) forge = entry(jar, "META-INF/mods.toml");
        if (forge != null) applyForge(jar, item, forge, neoForge);
        byte[] legacy = entry(jar, "mcmod.info");
        if (legacy != null) applyLegacy(jar, item, legacy);

        try {
            Attributes attributes = jar.getManifest() == null ? null : jar.getManifest().getMainAttributes();
            if (attributes != null && String.valueOf(item.get("version")).isBlank()) {
                // 很多 Forge jar 的 Implementation-Title 只是 "forge" 或 "jar"，不能拿来当模组名。
                put(item, "version", attributes.getValue("Implementation-Version"));
            }
        } catch (Exception ignored) {
        }
    }

    private void applyFabric(JarFile jar, Map<String, Object> item, byte[] bytes) {
        try {
            JsonNode root = Json.MAPPER.readTree(bytes);
            if (root == null || !root.isObject()) return;
            put(item, "displayName", text(root, "name"));
            put(item, "version", text(root, "version"));
            put(item, "description", text(root, "description"));
            put(item, "authors", jsonAuthors(root.get("authors")));
            item.put("loader", "Fabric");
            String icon = iconPath(root.get("icon"));
            if (icon != null) readIcon(jar, item, icon);
        } catch (Exception ignored) {
        }
    }

    private void applyQuilt(JarFile jar, Map<String, Object> item, byte[] bytes) {
        try {
            JsonNode root = Json.MAPPER.readTree(bytes);
            if (root == null || !root.isObject()) return;
            JsonNode loader = root.path("quilt_loader");
            JsonNode meta = loader.path("metadata");
            put(item, "displayName", first(text(meta, "name"), text(root, "name")));
            put(item, "version", first(text(meta, "version"), text(loader, "version"), text(root, "version")));
            put(item, "description", first(text(meta, "description"), text(root, "description")));
            put(item, "authors", jsonAuthors(meta.get("contributors")));
            item.put("loader", "Quilt");
            String icon = iconPath(meta.get("icon"));
            if (icon == null) icon = iconPath(root.get("icon"));
            if (icon != null) readIcon(jar, item, icon);
        } catch (Exception ignored) {
        }
    }

    private void applyForge(JarFile jar, Map<String, Object> item, byte[] bytes, boolean neoForge) {
        try {
            String text = new String(bytes, StandardCharsets.UTF_8);
            Map<String, String> values = tomlModValues(text);
            String version = values.get("version");
            if (version != null && version.contains("${")) version = null;
            put(item, "displayName", first(values.get("displayName"), values.get("modId")));
            put(item, "version", first(version, attributes(jar, "Implementation-Version")));
            put(item, "description", values.get("description"));
            put(item, "authors", values.get("authors"));
            item.put("loader", neoForge ? "NeoForge" : "Forge");
            String icon = values.get("logoFile");
            if (icon != null && !icon.isBlank()) readIcon(jar, item, icon);
        } catch (Exception ignored) {
        }
    }

    private Map<String, String> tomlModValues(String text) {
        String scope = text;
        int start = text.indexOf("[[mods]]");
        if (start >= 0) {
            int end = text.indexOf("\n[[", start + "[[mods]]".length());
            scope = end > start ? text.substring(start, end) : text.substring(start);
        }
        Map<String, String> values = new LinkedHashMap<>();
        Matcher triple = TOML_TRIPLE.matcher(scope);
        StringBuffer rest = new StringBuffer();
        while (triple.find()) {
            values.putIfAbsent(triple.group(1), triple.group(2).replaceAll("\\s+", " ").trim());
            triple.appendReplacement(rest, "");
        }
        triple.appendTail(rest);
        for (String line : rest.toString().split("\\R")) {
            Matcher matcher = TOML_VALUE.matcher(line);
            if (!matcher.find()) continue;
            String value = matcher.group(2) != null ? matcher.group(2) : matcher.group(3);
            values.putIfAbsent(matcher.group(1), value);
        }
        return values;
    }

    private void applyLegacy(JarFile jar, Map<String, Object> item, byte[] bytes) {
        try {
            JsonNode root = Json.MAPPER.readTree(bytes);
            if (root == null) return;
            JsonNode node = root.isArray() && !root.isEmpty() ? root.get(0) : root;
            if (!node.isObject()) return;
            put(item, "displayName", first(text(node, "name"), text(node, "modid")));
            put(item, "version", text(node, "version"));
            put(item, "description", text(node, "description"));
            put(item, "authors", first(jsonAuthors(node.get("authorList")), text(node, "author")));
            String icon = text(node, "logoFile");
            if (icon != null && !icon.isBlank()) readIcon(jar, item, icon);
        } catch (Exception ignored) {
        }
    }

    private void readFallbackIcon(JarFile jar, Map<String, Object> item) {
        for (String candidate : List.of("icon.png", "logo.png", "assets/icon.png")) {
            if (jar.getJarEntry(candidate) != null) {
                readIcon(jar, item, candidate);
                return;
            }
        }
        JarEntry found = jar.stream()
                .filter(entry -> !entry.isDirectory())
                .filter(entry -> entry.getName().toLowerCase(Locale.ROOT).endsWith("/icon.png"))
                .findFirst()
                .orElse(null);
        if (found != null) readIcon(jar, item, found.getName());
    }

    private void readIcon(JarFile jar, Map<String, Object> item, String path) {
        if (path == null || path.isBlank() || item.get("icon") != null) return;
        String clean = path.startsWith("/") ? path.substring(1) : path;
        JarEntry entry = jar.getJarEntry(clean);
        if (entry == null || entry.isDirectory() || entry.getSize() > MAX_ICON_BYTES) return;
        try (InputStream input = jar.getInputStream(entry)) {
            byte[] bytes = input.readNBytes(MAX_ICON_BYTES);
            if (bytes.length == 0) return;
            String mime = mime(clean);
            if (!"image/svg+xml".equals(mime)) {
                byte[] thumbnail = thumbnail(bytes);
                if (thumbnail != null) {
                    bytes = thumbnail;
                    mime = "image/png";
                }
            }
            item.put("icon", "data:" + mime + ";base64," + Base64.getEncoder().encodeToString(bytes));
        } catch (IOException ignored) {
        }
    }

    private byte[] thumbnail(byte[] bytes) {
        try {
            BufferedImage source = ImageIO.read(new ByteArrayInputStream(bytes));
            if (source == null || (source.getWidth() <= 64 && source.getHeight() <= 64)) return null;
            double scale = Math.min(64.0 / source.getWidth(), 64.0 / source.getHeight());
            int width = Math.max(1, (int) Math.round(source.getWidth() * scale));
            int height = Math.max(1, (int) Math.round(source.getHeight() * scale));
            BufferedImage target = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
            Graphics2D graphics = target.createGraphics();
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            graphics.drawImage(source, 0, 0, width, height, null);
            graphics.dispose();
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            ImageIO.write(target, "png", output);
            return output.toByteArray();
        } catch (Exception e) {
            return null;
        }
    }

    private byte[] entry(JarFile jar, String name) {
        JarEntry entry = jar.getJarEntry(name);
        if (entry == null || entry.isDirectory() || entry.getSize() > MAX_META_BYTES) return null;
        try (InputStream input = jar.getInputStream(entry)) {
            byte[] bytes = input.readNBytes(MAX_META_BYTES);
            return bytes.length == 0 ? null : bytes;
        } catch (IOException e) {
            return null;
        }
    }

    private Map<String, String> yaml(byte[] bytes) {
        Map<String, String> values = new LinkedHashMap<>();
        String text = new String(bytes, StandardCharsets.UTF_8);
        for (String line : text.split("\\R")) {
            if (line.isBlank() || line.startsWith(" ") || line.startsWith("\t") || line.startsWith("#")) continue;
            int colon = line.indexOf(':');
            if (colon <= 0) continue;
            String key = line.substring(0, colon).trim();
            String value = line.substring(colon + 1).trim();
            if (value.isEmpty() || value.equals("|") || value.equals(">")) continue;
            if ((value.startsWith("\"") && value.endsWith("\""))
                    || (value.startsWith("'") && value.endsWith("'"))) {
                value = value.substring(1, value.length() - 1);
            }
            if (value.startsWith("[") && value.endsWith("]")) {
                value = value.substring(1, value.length() - 1).replace("\"", "").replace("'", "");
            }
            values.putIfAbsent(key, value);
        }
        return values;
    }

    private String iconPath(JsonNode node) {
        if (node == null || node.isNull()) return null;
        if (node.isTextual()) return node.asText();
        if (node.isArray() && !node.isEmpty()) return iconPath(node.get(0));
        if (!node.isObject()) return null;
        String selected = null;
        int best = -1;
        Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> field = fields.next();
            String path = iconPath(field.getValue());
            if (path == null) continue;
            int score = 0;
            try {
                score = Integer.parseInt(field.getKey());
            } catch (NumberFormatException ignored) {
            }
            if (score > best) {
                best = score;
                selected = path;
            }
        }
        return selected;
    }

    private String jsonAuthors(JsonNode node) {
        if (node == null || node.isNull()) return null;
        if (node.isTextual()) return node.asText();
        if (!node.isArray()) return null;
        List<String> names = new ArrayList<>();
        for (JsonNode entry : node) names.add(entry.asText());
        return String.join(", ", names);
    }

    private String text(JsonNode node, String field) {
        if (node == null || !node.hasNonNull(field)) return null;
        JsonNode value = node.get(field);
        return value.isValueNode() ? value.asText() : null;
    }

    private String attributes(JarFile jar, String name) {
        try {
            Attributes attributes = jar.getManifest() == null ? null : jar.getManifest().getMainAttributes();
            return attributes == null ? null : attributes.getValue(name);
        } catch (IOException e) {
            return null;
        }
    }

    private String first(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) return value;
        }
        return null;
    }

    private void put(Map<String, Object> item, String key, String value) {
        if (value == null || value.isBlank()) return;
        String clean = value.replaceAll("§.", "").trim();
        if (clean.isEmpty()) return;
        int limit = "description".equals(key) ? 500 : "authors".equals(key) ? 200 : 160;
        if (clean.length() > limit) clean = clean.substring(0, limit) + "…";
        item.put(key, clean);
    }

    private String mime(String path) {
        String lower = path.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg";
        if (lower.endsWith(".gif")) return "image/gif";
        if (lower.endsWith(".webp")) return "image/webp";
        if (lower.endsWith(".svg")) return "image/svg+xml";
        if (lower.endsWith(".ico")) return "image/x-icon";
        return "image/png";
    }

    private boolean isAddon(String fileName) {
        String lower = fileName.toLowerCase(Locale.ROOT);
        return lower.endsWith(".jar") || lower.endsWith(".jar.disabled")
                || lower.endsWith(".litemod") || lower.endsWith(".litemod.disabled");
    }

    private String stripExtension(String fileName) {
        String name = fileName;
        if (name.toLowerCase(Locale.ROOT).endsWith(".disabled")) {
            name = name.substring(0, name.length() - ".disabled".length());
        }
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".jar")) name = name.substring(0, name.length() - 4);
        else if (lower.endsWith(".litemod")) name = name.substring(0, name.length() - 8);
        return name;
    }

    private long totalSize(List<Map<String, Object>> items) {
        long total = 0;
        for (Map<String, Object> item : items) {
            if (item.get("size") instanceof Number value) total += value.longValue();
        }
        return total;
    }

    private Path typeDirectory(InstanceStore.Instance instance, String type) {
        Path root = store.dir(instance);
        if ("plugin".equals(type)) return root.resolve("plugins");
        if ("mod".equals(type)) return root.resolve("mods");
        throw Web.badRequest("类型必须是 plugin 或 mod");
    }

    private Path path(Path dir, String file) {
        String name = file == null ? "" : file.trim();
        if (name.isEmpty() || name.contains("/") || name.contains("\\") || name.contains("\0")
                || name.equals(".") || name.equals("..") || !isAddon(name)) {
            throw Web.badRequest("文件名不合法");
        }
        Path normalized = dir.resolve(name).normalize();
        Path parent = dir.normalize();
        if (!parent.equals(normalized.getParent())) throw Web.badRequest("文件名不合法");
        return normalized;
    }

    private Path resolve(Path dir, String file) {
        Path normalized = path(dir, file);
        if (!Files.isRegularFile(normalized)) throw Web.badRequest("文件不存在：" + normalized.getFileName());
        return normalized;
    }
}
