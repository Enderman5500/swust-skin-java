package cn.edu.swust.mc.skin.plugins.timeline;

import cn.edu.swust.mc.skin.plugin.PluginResponse;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;

/** 插件图片存储与公开访问。 */
final class TimelineMedia {
    static final int MAX_BYTES = 256 * 1024 * 1024;
    private static final Pattern NAME = Pattern.compile("^[a-f0-9]{32}\\.(png|jpg|gif|webp)$");

    private final Path dir;

    TimelineMedia(Path dir) throws IOException {
        this.dir = dir;
        Files.createDirectories(dir);
    }

    String upload(byte[] bytes) throws IOException {
        if (bytes == null || bytes.length == 0) throw new IllegalArgumentException("请选择图片");
        if (bytes.length > MAX_BYTES) throw new IllegalArgumentException("图片不能超过 256MB");
        String ext = extension(bytes);
        if (ext == null) throw new IllegalArgumentException("仅支持 PNG / JPG / WebP / GIF 图片");
        String name = UUID.randomUUID().toString().replace("-", "") + "." + ext;
        Path target = dir.resolve(name).normalize();
        if (!target.startsWith(dir)) throw new IllegalArgumentException("文件名不合法");
        Files.write(target, bytes, StandardOpenOption.CREATE_NEW);
        return "/api/plugins/timeline/media?file=" + name;
    }

    PluginResponse serve(String name) throws IOException {
        if (name == null || !NAME.matcher(name).matches()) throw new IllegalArgumentException("图片不存在");
        Path file = dir.resolve(name).normalize();
        if (!file.startsWith(dir) || !Files.isRegularFile(file)) throw new IllegalArgumentException("图片不存在");
        return PluginResponse.file(file, contentType(name), "\"" + name + "\"");
    }

    private static String extension(byte[] b) {
        if (b.length >= 8 && (b[0] & 0xff) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G') return "png";
        if (b.length >= 3 && (b[0] & 0xff) == 0xff && (b[1] & 0xff) == 0xd8 && (b[2] & 0xff) == 0xff) return "jpg";
        if (b.length >= 6 && b[0] == 'G' && b[1] == 'I' && b[2] == 'F' && b[3] == '8') return "gif";
        if (b.length >= 12 && b[0] == 'R' && b[1] == 'I' && b[2] == 'F' && b[3] == 'F'
                && b[8] == 'W' && b[9] == 'E' && b[10] == 'B' && b[11] == 'P') return "webp";
        return null;
    }

    private static String contentType(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".jpg")) return "image/jpeg";
        if (lower.endsWith(".gif")) return "image/gif";
        return "image/webp";
    }
}
