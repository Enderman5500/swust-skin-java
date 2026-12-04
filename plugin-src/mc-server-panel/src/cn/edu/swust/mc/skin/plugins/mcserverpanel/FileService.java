package cn.edu.swust.mc.skin.plugins.mcserverpanel;

import cn.edu.swust.mc.skin.Web;
import cn.edu.swust.mc.skin.plugin.PluginRequest;
import cn.edu.swust.mc.skin.plugin.PluginResponse;
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry;
import org.apache.commons.compress.archivers.sevenz.SevenZFile;
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream;
import org.tukaani.xz.XZInputStream;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/** 实例目录文件管理：浏览、上传、编辑、移动、压缩、解压与下载。 */
final class FileService {
    static final long MAX_DOWNLOAD = 512L * 1024 * 1024;
    static final long MAX_WEB_UPLOAD = 300L * 1024 * 1024;
    private static final long MAX_EDIT = 2L * 1024 * 1024;
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
            .withZone(ZoneId.systemDefault());
    private static final Set<String> TEXT_EXTENSIONS = Set.of(
            "txt", "properties", "json", "yml", "yaml", "toml", "conf", "cfg", "ini", "log",
            "md", "html", "css", "js", "mjs", "ts", "sh", "bat", "xml", "csv", "java", "kt",
            "gradle", "mcfunction", "mcmeta", "lang", "json5", "env", "sql");

    private final InstanceStore store;
    private final MinecraftConfig config;
    private final AtomicInteger uploads = new AtomicInteger();

    FileService(InstanceStore store, MinecraftConfig config) {
        this.store = store;
        this.config = config;
    }

    Map<String, Object> list(InstanceStore.Instance instance, String relative) throws IOException {
        Path root = root(instance);
        Path dir = resolve(root, relative, true);
        if (!Files.isDirectory(dir)) throw Web.badRequest("目录不存在");
        List<Map<String, Object>> entries = new ArrayList<>();
        try (var stream = Files.list(dir)) {
            for (Path path : stream.toList()) {
                if (path.getFileName().toString().startsWith(".upload-")) continue;
                entries.add(entry(root, path));
            }
        }
        entries.sort(Comparator
                .comparing((Map<String, Object> item) -> !"dir".equals(item.get("type")))
                .thenComparing(item -> String.valueOf(item.get("name")).toLowerCase(Locale.ROOT)));
        String normalized = root.relativize(dir).toString().replace('\\', '/');
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("path", normalized);
        data.put("parent", normalized.isEmpty() ? null : parent(normalized));
        data.put("entries", entries);
        data.put("root", root.toString());
        data.put("maxDownload", MAX_DOWNLOAD);
        return data;
    }

    Map<String, Object> read(InstanceStore.Instance instance, String relative) throws IOException {
        Path root = root(instance);
        Path file = resolve(root, relative, false);
        if (!Files.isRegularFile(file)) throw Web.badRequest("文件不存在");
        long size = Files.size(file);
        if (size > MAX_EDIT) throw Web.badRequest("文件超过 2 MB，请通过 SFTP 编辑或下载");
        byte[] bytes = Files.readAllBytes(file);
        for (byte value : bytes) {
            if (value == 0) throw Web.badRequest("检测到二进制内容，无法在网页中编辑");
        }
        String content;
        try {
            content = StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString();
        } catch (Exception e) {
            throw Web.badRequest("文件不是 UTF-8 文本，无法在网页中编辑");
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("path", root.relativize(file).toString().replace('\\', '/'));
        data.put("name", file.getFileName().toString());
        data.put("size", size);
        data.put("modified", Files.getLastModifiedTime(file).toMillis());
        data.put("content", content);
        return data;
    }

    Map<String, Object> write(InstanceStore.Instance instance, String relative, String content) throws IOException {
        Path root = root(instance);
        Path file = resolve(root, relative, false);
        if (Files.isDirectory(file)) throw Web.badRequest("目标是一个目录");
        if (content == null) content = "";
        if (content.getBytes(StandardCharsets.UTF_8).length > MAX_EDIT) {
            throw Web.badRequest("编辑内容超过 2 MB");
        }
        Files.createDirectories(file.getParent());
        Path temp = file.resolveSibling(".upload-" + System.nanoTime() + ".tmp");
        Files.writeString(temp, content, StandardCharsets.UTF_8);
        Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
        if (MinecraftConfig.FILE_NAME.equals(file.getFileName().toString())) config.enforcePort(instance);
        return list(instance, parent(root.relativize(file).toString().replace('\\', '/')));
    }

    Map<String, Object> mkdir(InstanceStore.Instance instance, String relative) throws IOException {
        Path root = root(instance);
        Path dir = resolve(root, relative, false);
        if (Files.exists(dir)) throw Web.conflict("目录或文件已存在");
        Files.createDirectories(dir);
        return list(instance, parent(root.relativize(dir).toString().replace('\\', '/')));
    }

    Map<String, Object> delete(InstanceStore.Instance instance, List<String> paths) throws IOException {
        Path root = root(instance);
        if (paths == null || paths.isEmpty()) throw Web.badRequest("请选择要删除的文件");
        for (String relative : paths) {
            Path target = resolve(root, relative, false);
            if (target.equals(root)) throw Web.badRequest("不能删除实例根目录");
            deleteRecursive(target);
        }
        return Map.of("deleted", paths.size());
    }

    Map<String, Object> move(InstanceStore.Instance instance, List<String> paths, String targetText) throws IOException {
        Path root = root(instance);
        if (paths == null || paths.isEmpty()) throw Web.badRequest("请选择要移动的文件");
        String targetDir = cleanRelative(targetText);
        Path target = targetDir.isEmpty() ? root : resolve(root, targetDir, false);
        if (Files.exists(target) && !Files.isDirectory(target)) throw Web.badRequest("目标不是目录");
        Files.createDirectories(target);
        for (String relative : paths) {
            Path source = resolve(root, relative, false);
            if (source.equals(root)) throw Web.badRequest("不能移动实例根目录");
            if (source.equals(target) || target.startsWith(source)) {
                throw Web.badRequest("不能把目录移动到自身内部");
            }
            Path destination = target.resolve(source.getFileName().toString());
            if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) {
                throw Web.conflict("目标已存在：" + root.relativize(destination));
            }
            try {
                Files.move(source, destination, StandardCopyOption.ATOMIC_MOVE);
            } catch (Exception e) {
                Files.move(source, destination);
            }
        }
        return Map.of("moved", paths.size(), "target", targetDir);
    }

    Map<String, Object> compress(InstanceStore.Instance instance, List<String> paths,
                                 String targetText, String name) throws IOException {
        Path root = root(instance);
        if (paths == null || paths.isEmpty()) throw Web.badRequest("请选择要压缩的文件");
        String targetDir = cleanRelative(targetText);
        Path target = targetDir.isEmpty() ? root : resolve(root, targetDir, false);
        if (Files.exists(target) && !Files.isDirectory(target)) throw Web.badRequest("目标不是目录");
        Files.createDirectories(target);
        String zipName = name == null ? "" : name.trim();
        if (zipName.isEmpty()) {
            zipName = paths.size() == 1
                    ? fileName(paths.get(0)) + ".zip"
                    : "archive-" + DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
                    .withZone(ZoneId.systemDefault()).format(Instant.now()) + ".zip";
        }
        if (!zipName.toLowerCase(Locale.ROOT).endsWith(".zip")) zipName += ".zip";
        if (zipName.contains("/") || zipName.contains("\\") || zipName.equals("..")) {
            throw Web.badRequest("压缩包名称不合法");
        }
        Path zipFile = target.resolve(zipName).normalize();
        if (!zipFile.startsWith(root)) throw Web.badRequest("目标路径不合法");
        if (Files.exists(zipFile)) throw Web.conflict("压缩包已存在：" + zipName);
        try (ZipOutputStream zip = new ZipOutputStream(
                new BufferedOutputStream(Files.newOutputStream(zipFile)), StandardCharsets.UTF_8)) {
            for (String relative : paths) {
                Path source = resolve(root, relative, false);
                addZip(zip, root, source);
            }
        } catch (Exception e) {
            Files.deleteIfExists(zipFile);
            throw e;
        }
        return Map.of("file", root.relativize(zipFile).toString().replace('\\', '/'), "name", zipName);
    }

    Map<String, Object> decompress(InstanceStore.Instance instance, String relative,
                                   String targetText) throws IOException {
        Path root = root(instance);
        Path archive = resolve(root, relative, false);
        if (!Files.isRegularFile(archive)) throw Web.badRequest("压缩包不存在");
        String targetDir = cleanRelative(targetText);
        Path target = targetDir.isEmpty() ? archive.getParent() : resolve(root, targetDir, false);
        if (Files.exists(target) && !Files.isDirectory(target)) throw Web.badRequest("目标不是目录");
        Files.createDirectories(target);
        String name = archive.getFileName().toString().toLowerCase(Locale.ROOT);
        int extracted;
        if (name.endsWith(".zip") || name.endsWith(".jar") || name.endsWith(".war")) {
            extracted = unzip(archive, target);
        } else if (name.endsWith(".tar.gz") || name.endsWith(".tgz")) {
            try (InputStream input = new GZIPInputStream(new BufferedInputStream(Files.newInputStream(archive)))) {
                extracted = untar(input, target);
            }
        } else if (name.endsWith(".tar.bz2") || name.endsWith(".tbz2")) {
            try (InputStream input = new BZip2CompressorInputStream(
                    new BufferedInputStream(Files.newInputStream(archive)))) {
                extracted = untar(input, target);
            }
        } else if (name.endsWith(".tar.xz") || name.endsWith(".txz")) {
            try (InputStream input = new XZInputStream(new BufferedInputStream(Files.newInputStream(archive)))) {
                extracted = untar(input, target);
            }
        } else if (name.endsWith(".7z")) {
            extracted = un7z(archive, target);
        } else if (name.endsWith(".tar")) {
            try (InputStream input = new BufferedInputStream(Files.newInputStream(archive))) {
                extracted = untar(input, target);
            }
        } else if (name.endsWith(".gz")) {
            String base = archive.getFileName().toString().substring(0, archive.getFileName().toString().length() - 3);
            Path out = target.resolve(base).normalize();
            if (!out.startsWith(root)) throw Web.badRequest("解压路径不合法");
            try (InputStream input = new GZIPInputStream(new BufferedInputStream(Files.newInputStream(archive)))) {
                Files.copy(input, out, StandardCopyOption.REPLACE_EXISTING);
            }
            extracted = 1;
        } else {
            throw Web.badRequest("暂不支持该压缩格式，支持 zip/jar/tar/tar.gz/tgz/tar.bz2/tar.xz/7z/gz");
        }
        if (Files.isRegularFile(target.resolve(MinecraftConfig.FILE_NAME))) config.enforcePort(instance);
        return Map.of("extracted", extracted, "target", root.relativize(target).toString().replace('\\', '/'));
    }

    PluginResponse download(InstanceStore.Instance instance, String relative) throws IOException {
        Path root = root(instance);
        Path file = resolve(root, relative, false);
        if (!Files.isRegularFile(file)) throw Web.notFound("文件不存在");
        long size = Files.size(file);
        if (size > MAX_DOWNLOAD) {
            throw new Web.HttpError(409, "sftp_required",
                    "文件超过 512 MB，请开通临时 SFTP 令牌后下载");
        }
        String type = Files.probeContentType(file);
        if (type == null || type.isBlank()) type = contentType(file);
        String etag = "\"" + size + "-" + Files.getLastModifiedTime(file).toMillis() + "\"";
        return PluginResponse.file(file, type, etag, "no-store");
    }

    Map<String, Object> upload(InstanceStore.Instance instance, String relativeDir, String name,
                               PluginRequest request, boolean overwrite) throws IOException {
        if (uploads.incrementAndGet() > 5) {
            uploads.decrementAndGet();
            throw Web.conflict("同时最多上传 5 个文件，请等待其他文件完成");
        }
        Path temp = null;
        try {
            String filename = name == null ? "" : name.trim();
            if (filename.isEmpty() || filename.contains("/") || filename.contains("\\")
                    || filename.equals(".") || filename.equals("..") || filename.indexOf('\0') >= 0) {
                throw Web.badRequest("文件名不合法");
            }
            Path root = root(instance);
            Path dir = resolve(root, cleanRelative(relativeDir), true);
            if (!Files.isDirectory(dir)) throw Web.badRequest("上传目录不存在");
            Path target = dir.resolve(filename).normalize();
            if (!target.startsWith(root)) throw Web.badRequest("上传路径不合法");
            if (Files.isDirectory(target)) throw Web.badRequest("同名目录已存在");
            if (Files.exists(target) && !overwrite) throw Web.conflict("文件已存在：" + filename);
            long declared = request.contentLength();
            if (declared > MAX_WEB_UPLOAD) {
                throw new Web.HttpError(413, "payload_too_large",
                        "网页面板上传上限为 300 MB，大文件请使用 SFTP");
            }
            temp = dir.resolve(".upload-" + System.nanoTime() + ".tmp");
            long written = 0;
            try (InputStream input = request.bodyStream();
                 OutputStream output = new BufferedOutputStream(Files.newOutputStream(temp))) {
                byte[] buffer = new byte[64 * 1024];
                int read;
                while ((read = input.read(buffer)) >= 0) {
                    written += read;
                    if (written > MAX_WEB_UPLOAD) {
                        throw new Web.HttpError(413, "payload_too_large",
                                "网页面板上传上限为 300 MB，大文件请使用 SFTP");
                    }
                    output.write(buffer, 0, read);
                }
            }
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            temp = null;
            if (MinecraftConfig.FILE_NAME.equals(filename)) config.enforcePort(instance);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("name", filename);
            data.put("size", Files.size(target));
            data.put("path", root.relativize(target).toString().replace('\\', '/'));
            data.put("target", root.relativize(dir).toString().replace('\\', '/'));
            return data;
        } finally {
            if (temp != null) Files.deleteIfExists(temp);
            uploads.decrementAndGet();
        }
    }

    private Path root(InstanceStore.Instance instance) throws IOException {
        Path root = store.dir(instance);
        Files.createDirectories(root);
        return root.toRealPath();
    }

    private Path resolve(Path root, String relative, boolean allowRoot) throws IOException {
        String clean = cleanRelative(relative);
        Path target = clean.isEmpty() ? root : root.resolve(clean).normalize();
        if (!target.startsWith(root)) throw Web.badRequest("路径越界");
        if (!allowRoot && target.equals(root)) throw Web.badRequest("不能对实例根目录执行此操作");
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            Path real = target.toRealPath();
            if (!real.startsWith(root)) throw Web.badRequest("符号链接指向实例目录外");
            return target;
        }
        Path parent = target.getParent();
        while (parent != null && !Files.exists(parent)) parent = parent.getParent();
        if (parent != null) {
            Path realParent = parent.toRealPath();
            if (!realParent.startsWith(root)) throw Web.badRequest("路径越界");
        }
        return target;
    }

    private Map<String, Object> entry(Path root, Path path) throws IOException {
        BasicFileAttributes attrs = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        String type = attrs.isSymbolicLink() ? "link" : attrs.isDirectory() ? "dir" : "file";
        String name = path.getFileName().toString();
        String ext = extension(name);
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("name", name);
        item.put("path", root.relativize(path).toString().replace('\\', '/'));
        item.put("type", type);
        item.put("size", attrs.isDirectory() ? 0 : attrs.size());
        item.put("modified", attrs.lastModifiedTime().toMillis());
        item.put("modifiedText", DATE.format(Instant.ofEpochMilli(attrs.lastModifiedTime().toMillis())));
        item.put("extension", ext);
        item.put("archive", isArchive(ext));
        item.put("editable", "file".equals(type) && attrs.size() <= MAX_EDIT && isText(ext));
        item.put("downloadable", "file".equals(type));
        item.put("large", attrs.size() > MAX_DOWNLOAD);
        return item;
    }

    private static void addZip(ZipOutputStream zip, Path root, Path source) throws IOException {
        if (Files.isSymbolicLink(source)) return;
        String name = root.relativize(source).toString().replace('\\', '/');
        if (Files.isDirectory(source)) {
            if (!name.endsWith("/")) name += "/";
            zip.putNextEntry(new ZipEntry(name));
            zip.closeEntry();
            try (var stream = Files.list(source)) {
                for (Path child : stream.sorted().toList()) addZip(zip, root, child);
            }
            return;
        }
        ZipEntry entry = new ZipEntry(name);
        entry.setLastModifiedTime(Files.getLastModifiedTime(source));
        zip.putNextEntry(entry);
        Files.copy(source, zip);
        zip.closeEntry();
    }

    private static int unzip(Path archive, Path target) throws IOException {
        int count = 0;
        try (ZipInputStream zip = new ZipInputStream(
                new BufferedInputStream(Files.newInputStream(archive)), StandardCharsets.UTF_8)) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                String entryName = entry.getName().replace('\\', '/');
                if (entryName.isEmpty() || ".".equals(entryName) || "./".equals(entryName)) continue;
                Path destination = safeExtractPath(target, entryName);
                if (entry.isDirectory()) {
                    Files.createDirectories(destination);
                } else {
                    Files.createDirectories(destination.getParent());
                    Files.copy(zip, destination, StandardCopyOption.REPLACE_EXISTING);
                    count++;
                }
            }
        }
        return count;
    }

    private static int un7z(Path archive, Path target) throws IOException {
        int count = 0;
        try (SevenZFile sevenZ = SevenZFile.builder().setPath(archive).get()) {
            SevenZArchiveEntry entry;
            while ((entry = sevenZ.getNextEntry()) != null) {
                String name = entry.getName().replace('\\', '/');
                if (name.isBlank() || ".".equals(name) || "./".equals(name)) continue;
                Path destination = safeExtractPath(target, name);
                if (entry.isDirectory()) {
                    Files.createDirectories(destination);
                    continue;
                }
                Files.createDirectories(destination.getParent());
                try (InputStream input = sevenZ.getInputStream(entry);
                     OutputStream output = new BufferedOutputStream(Files.newOutputStream(destination))) {
                    input.transferTo(output);
                }
                count++;
            }
        }
        return count;
    }

    /** 极简 tar 读取器，支持 GNU longname 与 PAX path，足够处理常见的服务端整合包。 */
    private static int untar(InputStream input, Path target) throws IOException {
        int count = 0;
        byte[] header = new byte[512];
        String paxPath = null;
        String longName = null;
        while (true) {
            int read = readFully(input, header, 0, 512);
            if (read == 0) break;
            if (read < 512) throw new IOException("tar 头不完整");
            boolean empty = true;
            for (byte value : header) {
                if (value != 0) {
                    empty = false;
                    break;
                }
            }
            if (empty) break;
            String name = string(header, 0, 100);
            String prefix = string(header, 345, 155);
            long size = octal(header, 124, 12);
            char type = (char) (header[156] & 0xFF);
            if (type == 'x' || type == 'g') {
                byte[] body = readBody(input, size);
                if (type == 'x') paxPath = paxPath(body);
                continue;
            }
            if (type == 'L') {
                byte[] body = readBody(input, size);
                longName = string(body, 0, body.length).replace("\0", "").trim();
                continue;
            }
            if (type == 'K') {
                readBody(input, size);
                continue;
            }
            String archiveName = longName != null ? longName
                    : paxPath != null ? paxPath
                    : (prefix.isEmpty() ? name : prefix + "/" + name);
            longName = null;
            paxPath = null;
            String normalizedName = archiveName.replace('\\', '/');
            if (normalizedName.isBlank() || ".".equals(normalizedName) || "./".equals(normalizedName)) {
                skip(input, size);
                skipPadding(input, size);
                continue;
            }
            Path destination = safeExtractPath(target, archiveName);
            if (type == '5') {
                Files.createDirectories(destination);
                skip(input, size);
                skipPadding(input, size);
                continue;
            }
            if (type != '0' && type != 0) {
                // 不创建符号链接/硬链接/设备文件，避免越界。
                skip(input, size);
                skipPadding(input, size);
                continue;
            }
            Files.createDirectories(destination.getParent());
            try (OutputStream output = new BufferedOutputStream(Files.newOutputStream(destination))) {
                copyLimited(input, output, size);
            }
            skipPadding(input, size);
            count++;
        }
        return count;
    }

    private static Path safeExtractPath(Path target, String name) throws IOException {
        String path = name.replace('\\', '/');
        while (path.startsWith("/")) path = path.substring(1);
        Path destination = target.resolve(path).normalize();
        if (!destination.startsWith(target) || destination.equals(target)) {
            throw new IOException("压缩包包含越界路径：" + name);
        }
        return destination;
    }

    private static byte[] readBody(InputStream input, long size) throws IOException {
        if (size > 1024 * 1024) throw new IOException("tar 扩展头过大");
        byte[] data = input.readNBytes((int) size);
        skipPadding(input, size);
        return data;
    }

    private static String paxPath(byte[] body) {
        String text = string(body, 0, body.length);
        for (String record : text.split("\n")) {
            if (!record.startsWith("path=")) continue;
            int space = record.indexOf(' ');
            return space > 0 ? record.substring(space + 1) : record.substring(5);
        }
        return null;
    }

    private static void copyLimited(InputStream input, OutputStream output, long size) throws IOException {
        byte[] buffer = new byte[64 * 1024];
        long remaining = size;
        while (remaining > 0) {
            int read = input.read(buffer, 0, (int) Math.min(buffer.length, remaining));
            if (read < 0) throw new IOException("压缩包数据不完整");
            output.write(buffer, 0, read);
            remaining -= read;
        }
    }

    private static void skip(InputStream input, long size) throws IOException {
        long remaining = size;
        while (remaining > 0) {
            long skipped = input.skip(remaining);
            if (skipped > 0) {
                remaining -= skipped;
                continue;
            }
            if (input.read() < 0) return;
            remaining--;
        }
    }

    private static void skipPadding(InputStream input, long size) throws IOException {
        long padding = (512 - (size % 512)) % 512;
        if (padding > 0) skip(input, padding);
    }

    private static int readFully(InputStream input, byte[] buffer, int offset, int length) throws IOException {
        int total = 0;
        while (total < length) {
            int read = input.read(buffer, offset + total, length - total);
            if (read < 0) break;
            total += read;
        }
        return total;
    }

    private static long octal(byte[] data, int offset, int length) {
        String value = string(data, offset, length).trim();
        if (value.isEmpty()) return 0;
        try {
            return Long.parseLong(value, 8);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static String string(byte[] data, int offset, int length) {
        int end = Math.min(data.length, offset + length);
        int start = offset;
        while (start < end && data[start] == 0) start++;
        while (end > start && data[end - 1] == 0) end--;
        return new String(data, start, end - start, StandardCharsets.UTF_8);
    }

    private static void deleteRecursive(Path path) throws IOException {
        if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            try (var stream = Files.list(path)) {
                for (Path child : stream.toList()) deleteRecursive(child);
            }
        }
        Files.deleteIfExists(path);
    }

    private static String cleanRelative(String value) {
        String path = value == null ? "" : value.trim().replace('\\', '/');
        while (path.startsWith("/")) path = path.substring(1);
        if (path.equals(".")) return "";
        if (path.contains("\0")) throw Web.badRequest("路径不合法");
        for (String segment : path.split("/")) {
            if (segment.equals("..")) throw Web.badRequest("路径不能包含 ..");
        }
        return path;
    }

    private static String parent(String path) {
        if (path == null || path.isBlank()) return "";
        int index = path.lastIndexOf('/');
        return index < 0 ? "" : path.substring(0, index);
    }

    private static String fileName(String path) {
        String clean = cleanRelative(path);
        int index = clean.lastIndexOf('/');
        return index < 0 ? clean : clean.substring(index + 1);
    }

    private static String extension(String name) {
        int dot = name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    private static boolean isText(String ext) {
        return TEXT_EXTENSIONS.contains(ext);
    }

    private static boolean isArchive(String ext) {
        return Set.of("zip", "jar", "war", "tar", "gz", "tgz", "7z", "bz2", "tbz2", "xz", "txz").contains(ext);
    }

    private static String contentType(Path file) {
        String ext = extension(file.getFileName().toString());
        return switch (ext) {
            case "zip", "jar" -> "application/zip";
            case "gz", "tgz" -> "application/gzip";
            case "json" -> "application/json";
            case "txt", "properties", "log", "yml", "yaml", "conf", "cfg", "ini", "md" -> "text/plain; charset=utf-8";
            case "html" -> "text/html; charset=utf-8";
            case "css" -> "text/css; charset=utf-8";
            case "js", "mjs" -> "text/javascript; charset=utf-8";
            case "png" -> "image/png";
            case "jpg", "jpeg" -> "image/jpeg";
            default -> "application/octet-stream";
        };
    }
}
