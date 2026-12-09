package cn.edu.swust.mc.skin.plugins.mcserverpanel;

import cn.edu.swust.mc.skin.Web;
import cn.edu.swust.mc.skin.plugin.PluginContext;
import cn.edu.swust.mc.skin.plugin.PluginRequest;
import cn.edu.swust.mc.skin.plugin.SkinPlugin;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** 皮肤站管理后台的 Minecraft 服务器实例面板。 */
public final class McServerPanelPlugin implements SkinPlugin {
    private PluginContext context;
    private InstanceStore store;
    private MinecraftConfig config;
    private JavaManager java;
    private ProcessManager processes;
    private AddonService addons;
    private FileService files;
    private SftpService sftp;
    private PortRegistry ports;
    private DomainChecker domains;
    private BackupService backups;

    @Override
    public void activate(PluginContext context) throws Exception {
        this.context = context;
        this.store = new InstanceStore(context);
        this.config = new MinecraftConfig(store);
        this.java = new JavaManager(context);
        this.processes = new ProcessManager(context, store, config, java);
        this.processes.adoptExisting();
        this.addons = new AddonService(store, processes);
        this.files = new FileService(store, config);
        this.sftp = new SftpService(context, store);
        this.ports = new PortRegistry(context);
        this.domains = new DomainChecker();
        this.backups = new BackupService(context, store);
        this.backups.start();

        admin("GET", "/admin/instances", this::list);
        admin("POST", "/admin/instances", this::create);
        admin("GET", "/admin/instance", this::detail);
        admin("DELETE", "/admin/instance", this::delete);
        admin("POST", "/admin/instance/start", request -> action(request, "start"));
        admin("POST", "/admin/instance/stop", request -> action(request, "stop"));
        admin("POST", "/admin/instance/restart", request -> action(request, "restart"));
        admin("POST", "/admin/instance/kill", request -> action(request, "kill"));
        admin("GET", "/admin/console", this::console);
        admin("POST", "/admin/console", this::command);
        admin("PUT", "/admin/instance/settings", this::settings);
        admin("PUT", "/admin/instance/ports", this::instancePorts);
        admin("PUT", "/admin/instance/domain", this::domain);
        admin("GET", "/admin/instance/domain/check", this::domainCheck);
        admin("GET", "/admin/config", this::configView);
        admin("PUT", "/admin/config", this::configSave);
        admin("POST", "/admin/config/create", this::configCreate);
        admin("GET", "/admin/addons", this::addonList);
        admin("POST", "/admin/addons/toggle", this::addonToggle);
        admin("POST", "/admin/addons/delete", this::addonDelete);
        admin("GET", "/admin/files", this::fileList);
        admin("GET", "/admin/files/read", this::fileRead);
        admin("PUT", "/admin/files/write", this::fileWrite);
        admin("POST", "/admin/files/mkdir", this::fileMkdir);
        admin("POST", "/admin/files/delete", this::fileDelete);
        admin("POST", "/admin/files/move", this::fileMove);
        admin("POST", "/admin/files/compress", this::fileCompress);
        admin("POST", "/admin/files/decompress", this::fileDecompress);
        admin("POST", "/admin/files/upload", this::fileUpload);
        admin("GET", "/admin/files/download", this::fileDownload);
        admin("GET", "/admin/backups", this::backupList);
        admin("PUT", "/admin/backup/settings", this::backupSettings);
        admin("POST", "/admin/backup/run", this::backupRun);
        admin("GET", "/admin/backup/download", this::backupDownload);
        admin("GET", "/admin/java", this::javaOverview);
        admin("POST", "/admin/java/manual", this::javaManual);
        admin("DELETE", "/admin/java/manual", this::javaRemoveManual);
        admin("POST", "/admin/java/download", this::javaDownload);
        admin("GET", "/admin/java/job", this::javaJob);
        admin("GET", "/admin/sftp", this::sftpSettings);
        admin("PUT", "/admin/sftp/settings", this::sftpUpdateSettings);
        admin("POST", "/admin/sftp/token", this::sftpToken);
        admin("GET", "/admin/sftp/tokens", this::sftpTokens);
        admin("DELETE", "/admin/sftp/token", this::sftpRevoke);
        admin("GET", "/admin/ports", this::portOptions);
        context.info("Minecraft 服务器面板已就绪");
    }

    @Override
    public void deactivate() {
        if (processes != null) processes.shutdownAll();
        if (sftp != null) sftp.shutdown();
        if (backups != null) backups.shutdown();
        processes = null;
        sftp = null;
        backups = null;
        store = null;
        context = null;
    }

    private Object list(PluginRequest request) {
        List<InstanceStore.Instance> instances = store.list();
        List<Map<String, Object>> items = new ArrayList<>();
        int running = 0;
        int players = 0;
        double cpu = 0;
        long memory = 0;
        for (InstanceStore.Instance instance : instances) {
            Map<String, Object> view = view(instance);
            items.add(view);
            Map<?, ?> runtime = view.get("runtime") instanceof Map<?, ?> map ? map : Map.of();
            if (Boolean.TRUE.equals(runtime.get("running"))) running++;
            players += number(runtime.get("playerCount"), 0);
            cpu += runtime.get("cpu") instanceof Number value ? value.doubleValue() : 0;
            memory += runtime.get("memory") instanceof Number value ? value.longValue() : 0;
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("items", items);
        data.put("summary", Map.of(
                "total", instances.size(),
                "running", running,
                "players", players,
                "cpu", Math.round(cpu * 10.0) / 10.0,
                "memory", memory
        ));
        data.put("defaultJava", java.defaultPath());
        data.put("sftpPort", sftp.settings().get("port"));
        return data;
    }

    private Object create(PluginRequest request) throws IOException {
        Map<String, Object> body = request.json();
        synchronized (this) {
            List<InstanceStore.Instance> instances = store.list();
            int port = ports.allocate(instances);
            if (port < 0) {
                throw Web.conflict("没有可用于 Minecraft 主端口的 TCP 端口，请先在「端口管理」开放 TCP 端口并勾选“可用于 MC”");
            }
            String name = text(body.get("name"), 64);
            if (name.isEmpty()) throw Web.badRequest("请填写服务器名称");
            String startup = text(body.get("startup"), 1000);
            int cpuCores = Math.max(1, Math.min(availableCpus(), number(body.get("cpuCores"), 1)));
            int maxMemory = Math.max(256, Math.min(65536, number(body.get("maxMemoryMb"), 1024)));
            InstanceStore.Instance instance = store.create(name, port, startup, cpuCores, maxMemory);
            config.enforcePort(instance);
            // 创建后后台准备与实例 Java 版本匹配的基础镜像；首次启动前也会再次校验。
            Thread.ofVirtual().name("mc-image-" + instance.id()).start(() -> {
                try {
                    processes.prepareContainerImage(instance);
                } catch (Exception e) {
                    context.warn("实例基础镜像准备失败：" + e.getMessage());
                }
            });
            return Map.of("instance", detailView(instance), "allocatedPort", port);
        }
    }

    private Object detail(PluginRequest request) {
        InstanceStore.Instance instance = instance(request);
        return detailView(instance);
    }

    private Object delete(PluginRequest request) throws IOException {
        InstanceStore.Instance instance = instance(request);
        processes.remove(instance.id());
        backups.deleteAll(instance.id());
        store.delete(instance);
        return Map.of("deleted", true);
    }

    private Object action(PluginRequest request, String action) throws IOException {
        InstanceStore.Instance instance = instance(request, request.json());
        return switch (action) {
            case "start" -> Map.of("runtime", processes.start(instance), "instance", view(instance));
            case "stop" -> Map.of("runtime", processes.stop(instance.id()), "instance", view(instance));
            case "restart" -> Map.of("runtime", processes.restart(instance), "instance", view(instance));
            case "kill" -> Map.of("runtime", processes.kill(instance.id()), "instance", view(instance));
            default -> throw Web.badRequest("未知操作");
        };
    }

    private Object console(PluginRequest request) {
        InstanceStore.Instance instance = instance(request);
        long after = number(request.query("after"), 0);
        boolean players = !"0".equals(request.query("players"));
        return processes.console(instance.id(), after, players);
    }

    private Object command(PluginRequest request) throws IOException {
        Map<String, Object> body = request.json();
        InstanceStore.Instance instance = instance(request, body);
        return processes.send(instance.id(), text(body.get("command"), 500));
    }

    private Object settings(PluginRequest request) throws IOException {
        Map<String, Object> body = request.json();
        InstanceStore.Instance instance = instance(request, body);
        boolean changedPortSensitive = false;
        if (body.containsKey("name")) {
            String name = text(body.get("name"), 64);
            if (name.isEmpty()) throw Web.badRequest("实例名称不能为空");
            instance.name = name;
        }
        if (body.containsKey("startup")) {
            String startup = text(body.get("startup"), 1000);
            if (startup.isEmpty()) throw Web.badRequest("启动命令不能为空");
            instance.startup = startup;
            changedPortSensitive = true;
        }
        if (body.containsKey("cpuCores")) {
            int cores = number(body.get("cpuCores"), instance.cpuCores);
            if (cores < 1 || cores > availableCpus()) {
                throw Web.badRequest("CPU 核心数需在 1–" + availableCpus() + " 之间");
            }
            instance.cpuCores = cores;
        }
        if (body.containsKey("maxMemoryMb")) {
            int memory = number(body.get("maxMemoryMb"), instance.maxMemoryMb);
            if (memory < 256 || memory > 65536) throw Web.badRequest("最大内存需在 256–65536 MB 之间");
            instance.maxMemoryMb = memory;
            changedPortSensitive = true;
        }
        if (body.containsKey("javaPath")) {
            String path = text(body.get("javaPath"), 500);
            if (!path.isEmpty()) {
                Path file = Path.of(path);
                if (!Files.isRegularFile(file) || !Files.isExecutable(file)) {
                    throw Web.badRequest("Java 路径不存在或不可执行");
                }
            }
            instance.javaPath = path;
            changedPortSensitive = true;
        }
        if (changedPortSensitive && processes.isRunning(instance.id())) {
            // 设置可以保存，下一次启动时生效；不强行重启正在运行的服务器。
            context.info("实例 " + instance.name() + " 的启动参数已更新，将在下次启动时生效");
        }
        store.save(instance);
        return detailView(instance);
    }

    private Object instancePorts(PluginRequest request) throws IOException {
        Map<String, Object> body = request.json();
        InstanceStore.Instance instance = instance(request, body);
        if (processes.isRunning(instance.id())) {
            throw Web.conflict("请先停止服务器再修改端口");
        }
        int port = number(body.get("port"), instance.port);
        List<InstanceStore.PortBinding> extra = new ArrayList<>();
        if (body.get("extraPorts") instanceof List<?> list) {
            for (Object item : list) {
                InstanceStore.PortBinding binding = InstanceStore.PortBinding.from(item);
                if (binding != null && !extra.contains(binding)) extra.add(binding);
            }
        } else {
            extra.addAll(instance.extraPorts);
        }
        if (extra.size() > 16) throw Web.badRequest("附加端口最多 16 个");
        List<InstanceStore.Instance> all = store.list();
        Set<String> used = new LinkedHashSet<>();
        used.add(PortRegistry.bindingKey(port, "tcp"));
        for (InstanceStore.PortBinding binding : extra) {
            if (!used.add(binding.key())) {
                throw Web.badRequest("端口 " + binding.port() + " 的 "
                        + binding.protocol().toUpperCase(Locale.ROOT) + " 不能重复");
            }
            ports.validate(binding.port(), binding.protocol(), all, instance.id(), false, false);
        }
        ports.validate(port, "tcp", all, instance.id(), true, true);
        instance.port = port;
        instance.extraPorts = extra;
        store.save(instance);
        config.enforcePort(instance);
        return detailView(instance);
    }

    private Object domain(PluginRequest request) throws IOException {
        Map<String, Object> body = request.json();
        InstanceStore.Instance instance = instance(request, body);
        String domain = text(body.get("domain"), 253);
        if (!domain.isEmpty() && !domain.matches("^[0-9A-Za-z.:_-]+$")) {
            throw Web.badRequest("域名或 IP 格式不正确");
        }
        instance.domain = domain;
        store.save(instance);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("domain", domain);
        data.put("check", domains.check(domain));
        data.put("instance", detailView(instance));
        return data;
    }

    private Object domainCheck(PluginRequest request) {
        InstanceStore.Instance instance = null;
        String instanceId = request.query("instance");
        if (instanceId != null && !instanceId.isBlank()) {
            instance = instance(request);
        }
        String domain = text(request.query("domain"), 253);
        if (domain.isEmpty() && instance != null) domain = instance.domain;
        return domains.check(domain);
    }

    private Object configView(PluginRequest request) {
        return config.view(instance(request));
    }

    private Object configSave(PluginRequest request) throws IOException {
        Map<String, Object> body = request.json();
        InstanceStore.Instance instance = instance(request, body);
        @SuppressWarnings("unchecked")
        Map<String, Object> values = body.get("values") instanceof Map<?, ?> map
                ? (Map<String, Object>) map : Map.of();
        return config.save(instance, values);
    }

    private Object configCreate(PluginRequest request) throws IOException {
        InstanceStore.Instance instance = instance(request, request.json());
        return config.create(instance);
    }

    private Object addonList(PluginRequest request) {
        return addons.list(instance(request));
    }

    private Object addonToggle(PluginRequest request) throws IOException {
        Map<String, Object> body = request.json();
        InstanceStore.Instance instance = instance(request, body);
        return addons.toggle(instance, text(body.get("type"), 20), text(body.get("file"), 255),
                Boolean.parseBoolean(String.valueOf(body.get("enabled"))));
    }

    private Object addonDelete(PluginRequest request) throws IOException {
        Map<String, Object> body = request.json();
        InstanceStore.Instance instance = instance(request, body);
        return addons.delete(instance, text(body.get("type"), 20), text(body.get("file"), 255));
    }

    private Object fileList(PluginRequest request) throws IOException {
        InstanceStore.Instance instance = instance(request);
        return files.list(instance, request.query("path"));
    }

    private Object fileRead(PluginRequest request) throws IOException {
        return files.read(instance(request), request.query("path"));
    }

    private Object fileWrite(PluginRequest request) throws IOException {
        Map<String, Object> body = request.json();
        InstanceStore.Instance instance = instance(request, body);
        String content = body.get("content") == null ? "" : String.valueOf(body.get("content"));
        return files.write(instance, text(body.get("path"), 1000), content);
    }

    private Object fileMkdir(PluginRequest request) throws IOException {
        Map<String, Object> body = request.json();
        return files.mkdir(instance(request, body), text(body.get("path"), 1000));
    }

    private Object fileDelete(PluginRequest request) throws IOException {
        Map<String, Object> body = request.json();
        return files.delete(instance(request, body), strings(body.get("paths")));
    }

    private Object fileMove(PluginRequest request) throws IOException {
        Map<String, Object> body = request.json();
        return files.move(instance(request, body), strings(body.get("paths")), text(body.get("target"), 1000));
    }

    private Object fileCompress(PluginRequest request) throws IOException {
        Map<String, Object> body = request.json();
        return files.compress(instance(request, body), strings(body.get("paths")),
                text(body.get("target"), 1000), text(body.get("name"), 200));
    }

    private Object fileDecompress(PluginRequest request) throws IOException {
        Map<String, Object> body = request.json();
        return files.decompress(instance(request, body), text(body.get("path"), 1000),
                text(body.get("target"), 1000));
    }

    private Object fileUpload(PluginRequest request) throws IOException {
        InstanceStore.Instance instance = instance(request);
        boolean overwrite = "1".equals(request.query("overwrite"));
        return files.upload(instance, request.query("path"), request.query("name"), request, overwrite);
    }

    private Object fileDownload(PluginRequest request) throws IOException {
        return files.download(instance(request), request.query("path"));
    }

    private Object backupList(PluginRequest request) {
        return backups.view(instance(request));
    }

    private Object backupSettings(PluginRequest request) throws IOException {
        Map<String, Object> body = request.json();
        InstanceStore.Instance instance = instance(request, body);
        return backups.update(instance, body);
    }

    private Object backupRun(PluginRequest request) throws IOException {
        Map<String, Object> body = request.json();
        InstanceStore.Instance instance = instance(request, body);
        Map<String, Object> created = backups.run(instance);
        Map<String, Object> data = new LinkedHashMap<>(backups.view(instance));
        data.put("created", created);
        return data;
    }

    private Object backupDownload(PluginRequest request) throws IOException {
        return backups.download(instance(request), request.query("name"));
    }

    private Object javaOverview(PluginRequest request) {
        return java.overview();
    }

    private Object javaManual(PluginRequest request) throws IOException {
        Map<String, Object> body = request.json();
        return java.addManual(text(body.get("path"), 1000));
    }

    private Object javaRemoveManual(PluginRequest request) throws IOException {
        java.removeManual(request.query("path"));
        return java.overview();
    }

    private Object javaDownload(PluginRequest request) throws IOException {
        Map<String, Object> body = request.json();
        return java.startDownload(String.valueOf(body.get("version")));
    }

    private Object javaJob(PluginRequest request) {
        return java.job(request.query("id"));
    }

    private Object sftpSettings(PluginRequest request) {
        return sftp.settings();
    }

    private Object sftpUpdateSettings(PluginRequest request) throws IOException {
        return sftp.updateSettings(request.json());
    }

    private Object sftpToken(PluginRequest request) throws IOException {
        Map<String, Object> body = request.json();
        InstanceStore.Instance instance = instance(request, body);
        int minutes = number(body.get("minutes"), 30);
        return sftp.open(instance.id(), minutes, request.header("Host"));
    }

    private Object sftpTokens(PluginRequest request) {
        return Map.of("items", sftp.list());
    }

    private Object sftpRevoke(PluginRequest request) {
        sftp.revoke(request.query("id"));
        return Map.of("items", sftp.list());
    }

    private Object portOptions(PluginRequest request) {
        InstanceStore.Instance current = null;
        String id = request.query("instance");
        if (id != null && !id.isBlank()) current = store.find(id);
        List<InstanceStore.Instance> instances = store.list();
        return Map.of("items", ports.options(instances, current == null ? null : current.id()));
    }

    private Map<String, Object> detailView(InstanceStore.Instance instance) {
        Map<String, Object> data = view(instance);
        data.put("availablePorts", ports.options(store.list(), instance.id()));
        data.put("java", java.overview());
        data.put("tokens", sftp.list());
        data.put("sftp", sftp.settings());
        data.put("backup", backups.view(instance));
        data.put("directory", store.dir(instance).toString());
        return data;
    }

    private Map<String, Object> view(InstanceStore.Instance instance) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("id", instance.id());
        data.put("name", instance.name());
        data.put("port", instance.port());
        data.put("extraPorts", instance.extraPorts.stream()
                .map(InstanceStore.PortBinding::toMap).toList());
        data.put("startup", instance.startup);
        data.put("cpuCores", instance.cpuCores());
        data.put("maxMemoryMb", instance.maxMemoryMb());
        data.put("domain", instance.domain);
        data.put("javaPath", instance.javaPath);
        data.put("javaEffective", instance.javaPath == null || instance.javaPath.isBlank()
                ? java.defaultPath() : instance.javaPath);
        data.put("configExists", Files.isRegularFile(config.file(instance)));
        data.put("createdAt", instance.createdAt);
        data.put("runtime", processes.status(instance.id()));
        return data;
    }

    private InstanceStore.Instance instance(PluginRequest request) {
        return instance(request, null);
    }

    private InstanceStore.Instance instance(PluginRequest request, Map<String, Object> body) {
        String id = body == null ? request.query("instance") : text(body.get("instance"), 100);
        if ((id == null || id.isBlank()) && body != null && body.get("id") != null) {
            id = text(body.get("id"), 100);
        }
        if (id == null || id.isBlank()) throw Web.badRequest("缺少实例 ID");
        InstanceStore.Instance instance = store.find(id);
        if (instance == null) throw Web.notFound("实例不存在");
        return instance;
    }

    private void admin(String method, String path, Action action) {
        context.registerAdminRoute(method, path, request -> {
            try {
                return action.handle(request);
            } catch (Web.HttpError e) {
                throw e;
            } catch (IllegalArgumentException e) {
                throw Web.badRequest(e.getMessage());
            } catch (IllegalStateException e) {
                throw Web.conflict(e.getMessage());
            } catch (IOException e) {
                context.error("服务器面板文件/网络操作失败", e);
                throw new Web.HttpError(500, "panel_io_error", "服务器面板执行失败：" + e.getMessage());
            }
        });
    }

    private static int availableCpus() {
        return Math.max(1, Runtime.getRuntime().availableProcessors());
    }

    private static int number(Object value, int fallback) {
        if (value instanceof Number number) return number.intValue();
        try {
            return Integer.parseInt(String.valueOf(value));
        } catch (Exception e) {
            return fallback;
        }
    }

    private static String text(Object value, int max) {
        String text = value == null ? "" : String.valueOf(value);
        if (text.length() > max) text = text.substring(0, max);
        return text.trim();
    }

    private static List<String> strings(Object value) {
        List<String> result = new ArrayList<>();
        if (value instanceof List<?> list) {
            for (Object item : list) {
                String text = item == null ? "" : String.valueOf(item).trim();
                if (!text.isEmpty()) result.add(text);
            }
        }
        return result;
    }

    private interface Action {
        Object handle(PluginRequest request) throws Exception;
    }
}
