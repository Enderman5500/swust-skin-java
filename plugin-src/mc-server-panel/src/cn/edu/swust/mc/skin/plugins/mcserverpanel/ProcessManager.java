package cn.edu.swust.mc.skin.plugins.mcserverpanel;

import cn.edu.swust.mc.skin.plugin.PluginContext;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Minecraft Java 服务端进程控制、日志与资源采样。 */
final class ProcessManager {
    private static final int LOG_LIMIT = 3000;
    private static final String DEFAULT_CONTAINER_IMAGE = "swust-mc-jre:25";
    private static final String CONTAINER_IMAGE_PREFIX = "swust-mc-jre:";
    private static final String TEMURIN_IMAGE_PREFIX = "docker.m.daocloud.io/library/eclipse-temurin:";
    private static final String CONTAINER_LABEL = "swust.mc.managed";
    private static final Pattern JOINED = Pattern.compile(":?\\s*([A-Za-z0-9_]{1,16}) joined the game");
    private static final Pattern LEFT = Pattern.compile(":?\\s*([A-Za-z0-9_]{1,16}) (?:left the game|lost connection)");
    private static final Pattern LIST = Pattern.compile(
            "There are (\\d+) of a max of (\\d+) players online:?\\s*(.*)", Pattern.CASE_INSENSITIVE);

    private final PluginContext context;
    private final InstanceStore store;
    private final MinecraftConfig config;
    private final JavaManager java;
    private final Map<String, Runtime> runtimes = new ConcurrentHashMap<>();
    private volatile Boolean dockerReady;
    private volatile long dockerReadyAt;

    ProcessManager(PluginContext context, InstanceStore store, MinecraftConfig config, JavaManager java) {
        this.context = context;
        this.store = store;
        this.config = config;
        this.java = java;
    }

    /** 站点重启后接管仍在运行的容器，避免出现面板看不到但端口仍被占用的情况。 */
    synchronized void adoptExisting() {
        if (!dockerAvailable()) return;
        for (InstanceStore.Instance instance : store.list()) {
            Runtime runtime = runtimes.get(instance.id());
            if (runtime != null && runtime.isAlive()) continue;
            String name = containerName(instance);
            if (!dockerRunning(name)) continue;
            try {
                Runtime adopted = adopt(instance, name);
                runtimes.put(instance.id(), adopted);
                context.info("已接管运行中的容器：" + name);
            } catch (Exception e) {
                context.error("接管容器失败：" + name, e);
            }
        }
    }

    synchronized Map<String, Object> start(InstanceStore.Instance instance) throws IOException {
        Runtime existing = runtimes.get(instance.id());
        if (existing != null && existing.isAlive()) {
            throw new IllegalStateException("实例已经在运行");
        }
        config.enforcePort(instance);
        Path dir = store.dir(instance);
        Files.createDirectories(dir);
        if (dockerAvailable()) {
            Runtime adopted = adoptIfRunning(instance);
            if (adopted != null) {
                throw new IllegalStateException("实例容器已经在运行，请刷新状态");
            }
            return startDocker(instance, dir);
        }
        List<String> args = splitCommand(instance.startup);
        if (args.isEmpty()) throw new IllegalArgumentException("启动命令不能为空");
        String selectedJava = instance.javaPath == null || instance.javaPath.isBlank()
                ? java.defaultPath()
                : instance.javaPath;
        boolean javaCommand = isJava(args.get(0));
        if (javaCommand && selectedJava != null && !selectedJava.isBlank()) {
            args.set(0, selectedJava);
        }
        if (javaCommand) args = applyMemory(args, instance.maxMemoryMb);
        List<String> command = new ArrayList<>();
        List<String> cpus = affinityCpus(instance.cpuCores);
        if (!cpus.isEmpty() && Files.isExecutable(Path.of("/usr/bin/taskset"))) {
            command.add("/usr/bin/taskset");
            command.add("-c");
            command.add(String.join(",", cpus));
        }
        for (String arg : args) {
            command.add(arg.replace("${PORT}", String.valueOf(instance.port()))
                    .replace("${INSTANCE_DIR}", dir.toString())
                    .replace("${MEMORY}", String.valueOf(instance.maxMemoryMb)));
        }
        ProcessBuilder builder = new ProcessBuilder(command);
        builder.directory(dir.toFile());
        builder.redirectErrorStream(true);
        if (javaCommand && selectedJava != null && !selectedJava.isBlank()) {
            Path parent = Path.of(selectedJava).getParent();
            Path home = parent == null ? null : parent.getParent();
            Path homeJava = home == null ? null : home.resolve("bin")
                    .resolve(System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")
                            ? "java.exe" : "java");
            if (homeJava != null && Files.isExecutable(homeJava)) {
                builder.environment().put("JAVA_HOME", home.toString());
            }
        }
        builder.environment().put("MC_INSTANCE_ID", instance.id());
        builder.environment().put("MC_INSTANCE_NAME", instance.name());
        builder.environment().put("MC_PORT", String.valueOf(instance.port()));
        Runtime runtime = new Runtime(instance, builder.start());
        runtimes.put(instance.id(), runtime);
        runtime.begin();
        context.info("实例 " + instance.name() + " 已启动，PID " + runtime.pid());
        return runtime.status();
    }

    Map<String, Object> stop(String instanceId) {
        Runtime runtime = requireRuntime(instanceId);
        if (!runtime.isAlive()) return runtime.status();
        stopGracefully(runtime);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (System.nanoTime() < deadline && runtime.isAlive()) {
            try {
                Thread.sleep(250);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        Map<String, Object> status = runtime.status();
        status.put("stopping", runtime.isAlive());
        return status;
    }

    /**
     * Docker 的 attach 客户端在面板重启后可能已经关闭 stdin（容器内部的输入流）。
     * 此时写入 stop 会报 Stream closed，改用 docker stop 发送 SIGTERM，仍可优雅停服。
     */
    private void stopGracefully(Runtime runtime) {
        try {
            runtime.command("stop");
        } catch (IllegalStateException e) {
            if (runtime.containerName == null) throw e;
            context.warn("控制台输入已关闭，改用 Docker 停止容器：" + runtime.containerName);
            dockerOutput("stop", "--time", "30", runtime.containerName);
        }
    }

    Map<String, Object> restart(InstanceStore.Instance instance) throws IOException {
        Runtime runtime = runtimes.get(instance.id());
        if (runtime != null && runtime.isAlive()) {
            stopGracefully(runtime);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (System.nanoTime() < deadline && runtime.isAlive()) {
                try {
                    Thread.sleep(250);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            if (runtime.isAlive()) {
                throw new IllegalStateException("服务器未在 20 秒内停止，请使用强杀后再启动");
            }
        }
        return start(instance);
    }

    Map<String, Object> kill(String instanceId) {
        Runtime runtime = requireRuntime(instanceId);
        if (!runtime.isAlive()) return runtime.status();
        runtime.kill();
        return runtime.status();
    }

    Map<String, Object> send(String instanceId, String command) {
        Runtime runtime = requireRuntime(instanceId);
        if (!runtime.isAlive()) throw new IllegalStateException("实例未运行");
        String line = command == null ? "" : command.replace("\r", "").replace("\n", " ").trim();
        if (line.isEmpty()) throw new IllegalArgumentException("指令不能为空");
        if (line.length() > 500) throw new IllegalArgumentException("指令过长");
        runtime.command(line);
        runtime.append("> " + line, true);
        return Map.of("sent", true, "command", line);
    }

    Map<String, Object> console(String instanceId, long after, boolean requestPlayers) {
        Runtime runtime = runtimes.get(instanceId);
        Map<String, Object> result = new LinkedHashMap<>();
        if (runtime == null) {
            result.put("lines", List.of());
            result.put("next", 0);
            result.put("running", false);
            result.put("players", List.of());
            result.put("playerCount", 0);
            result.put("maxPlayers", 0);
            result.put("truncated", false);
            return result;
        }
        LogSlice slice = runtime.logs(after);
        result.put("lines", slice.lines);
        result.put("next", slice.next);
        result.put("running", runtime.isAlive());
        result.put("pid", runtime.pid());
        result.put("players", List.copyOf(runtime.players));
        result.put("playerCount", runtime.players.size());
        result.put("maxPlayers", runtime.maxPlayers);
        result.put("truncated", slice.truncated);
        result.put("status", runtime.status());
        return result;
    }

    Map<String, Object> status(String instanceId) {
        Runtime runtime = runtimes.get(instanceId);
        if (runtime == null) {
            Map<String, Object> empty = new LinkedHashMap<>();
            empty.put("running", false);
            empty.put("pid", 0);
            empty.put("uptimeMs", 0);
            empty.put("cpu", 0);
            empty.put("memory", 0);
            empty.put("players", List.of());
            empty.put("playerCount", 0);
            empty.put("maxPlayers", 0);
            return empty;
        }
        return runtime.status();
    }

    boolean isRunning(String instanceId) {
        Runtime runtime = runtimes.get(instanceId);
        return runtime != null && runtime.isAlive();
    }

    void remove(String instanceId) {
        Runtime runtime = runtimes.get(instanceId);
        if (runtime != null && runtime.isAlive()) {
            throw new IllegalStateException("实例正在运行，请先停止或强杀");
        }
        if (dockerAvailable()) {
            InstanceStore.Instance instance = store.find(instanceId);
            if (instance != null) {
                String name = containerName(instance);
                if (dockerRunning(name)) throw new IllegalStateException("实例容器正在运行，请先停止或强杀");
                if (dockerExists(name)) dockerOutput("rm", "-f", name);
            }
        }
        runtimes.remove(instanceId);
    }

    synchronized void shutdownAll() {
        // Docker 实例不随皮肤站停止：容器由 Docker daemon 托管，站点重启后 adoptExisting() 会重新接管。
        // 仅对宿主机进程模式执行优雅 stop，因为子进程会随 systemd 服务一起结束。
        List<Runtime> hostRuntimes = runtimes.values().stream()
                .filter(runtime -> runtime.containerName == null && runtime.isAlive())
                .toList();
        long keptContainers = runtimes.values().stream()
                .filter(runtime -> runtime.containerName != null && runtime.isAlive())
                .count();
        for (Runtime runtime : hostRuntimes) {
            try {
                runtime.command("stop");
            } catch (Exception ignored) {
            }
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (System.nanoTime() < deadline) {
            if (hostRuntimes.stream().noneMatch(Runtime::isAlive)) break;
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        for (Runtime runtime : hostRuntimes) {
            if (runtime.isAlive()) runtime.kill();
        }
        for (Runtime runtime : runtimes.values()) {
            if (runtime.containerName != null) runtime.detach();
        }
        if (keptContainers > 0) {
            context.info("站点停止：保留 " + keptContainers + " 个运行中的 Docker 实例，重启后自动接管");
        }
    }

    private Map<String, Object> startDocker(InstanceStore.Instance instance, Path dir) throws IOException {
        String name = containerName(instance);
        if (dockerExists(name)) {
            if (dockerRunning(name)) throw new IllegalStateException("实例容器已经在运行");
            dockerOutput("rm", "-f", name);
        }
        List<String> args = splitCommand(instance.startup);
        if (args.isEmpty()) throw new IllegalArgumentException("启动命令不能为空");
        Path javaHome = javaHome(instance);
        String containerImage = ensureContainerImage(javaHome);
        Path javaConfig = javaConfigDir(javaHome);
        Path javaTrustStore = javaTrustStoreDir(javaHome);
        boolean javaCommand = isJava(args.get(0));
        if (javaCommand) {
            args.set(0, javaHome == null ? "java" : "/opt/java/bin/java");
            args = applyMemory(args, instance.maxMemoryMb);
        }
        for (int i = 0; i < args.size(); i++) {
            args.set(i, args.get(i)
                    .replace("${PORT}", String.valueOf(instance.port()))
                    .replace("${INSTANCE_DIR}", "/server")
                    .replace("${MEMORY}", String.valueOf(instance.maxMemoryMb)));
        }

        int uid = 0;
        int gid = 0;
        try {
            uid = ((Number) Files.getAttribute(dir, "unix:uid")).intValue();
            gid = ((Number) Files.getAttribute(dir, "unix:gid")).intValue();
        } catch (Exception ignored) {
        }

        List<String> command = new ArrayList<>();
        command.add(dockerBinary());
        command.add("run");
        command.add("--rm");
        command.add("-i");
        // 站点服务被 systemd 停止时不要把它收到的 SIGTERM 转发给 Minecraft 容器。
        command.add("--sig-proxy=false");
        command.add("--name");
        command.add(name);
        command.add("--hostname");
        command.add(instance.id());
        command.add("--label");
        command.add(CONTAINER_LABEL + "=true");
        command.add("--label");
        command.add("swust.mc.instance=" + instance.id());
        command.add("--workdir");
        command.add("/server");
        if (uid > 0) {
            command.add("--user");
            command.add(uid + ":" + gid);
        }
        command.add("--cpus");
        command.add(String.valueOf(Math.max(1, instance.cpuCores)));
        int containerMemory = instance.maxMemoryMb + Math.max(256, instance.maxMemoryMb / 5);
        command.add("--memory");
        command.add(containerMemory + "m");
        command.add("--memory-swap");
        command.add(containerMemory + "m");
        command.add("--pids-limit");
        command.add("1024");
        command.add("--security-opt");
        command.add("no-new-privileges");
        command.add("--cap-drop");
        command.add("ALL");
        command.add("--stop-timeout");
        command.add("30");
        command.add("-v");
        command.add(dir.toAbsolutePath().normalize() + ":/server");
        if (javaHome != null) {
            command.add("-v");
            command.add(javaHome.toAbsolutePath().normalize() + ":/opt/java:ro");
        }
        if (javaConfig != null) {
            // Ubuntu 系统 Java 的 conf/security 是指向 /etc/java-<major>-openjdk 的软链。
            command.add("-v");
            command.add(javaConfig + ":" + javaConfig + ":ro");
        }
        if (javaTrustStore != null) {
            // 系统 Java 的 lib/security/cacerts 指向 /etc/ssl/certs/java/cacerts。
            command.add("-v");
            command.add(javaTrustStore + ":" + javaTrustStore + ":ro");
        }
        command.add("-e");
        command.add("HOME=/server");
        command.add("-e");
        command.add("TMPDIR=/tmp");
        command.add("-e");
        command.add("LANG=C.UTF-8");
        command.add("-e");
        command.add("MC_INSTANCE_ID=" + instance.id());
        command.add("-e");
        command.add("MC_INSTANCE_NAME=" + instance.name());
        command.add("-e");
        command.add("MC_PORT=" + instance.port());
        if (javaHome != null) {
            command.add("-e");
            command.add("JAVA_HOME=/opt/java");
            command.add("-e");
            command.add("PATH=/opt/java/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin");
        }
        for (InstanceStore.PortBinding binding : instance.bindings()) {
            command.add("-p");
            command.add(binding.port() + ":" + binding.port() + "/" + binding.protocol());
        }
        command.add(containerImage);
        command.addAll(args);

        ProcessBuilder builder = new ProcessBuilder(command);
        builder.redirectErrorStream(true);
        Process process = builder.start();
        Runtime runtime = new Runtime(instance, process, name, false, System.currentTimeMillis());
        runtimes.put(instance.id(), runtime);
        runtime.begin();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
        while (!runtime.isAlive() && System.nanoTime() < deadline) {
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        context.info("实例 " + instance.name() + " 已启动，Docker 容器 " + name);
        return runtime.status();
    }

    private Runtime adoptIfRunning(InstanceStore.Instance instance) {
        String name = containerName(instance);
        if (!dockerRunning(name)) return null;
        try {
            Runtime adopted = adopt(instance, name);
            runtimes.put(instance.id(), adopted);
            return adopted;
        } catch (IOException e) {
            throw new IllegalStateException("实例容器已在运行，但接入控制台失败：" + e.getMessage(), e);
        }
    }

    private Runtime adopt(InstanceStore.Instance instance, String name) throws IOException {
        long startedAt = System.currentTimeMillis();
        String started = dockerOutput("inspect", "--format", "{{.State.StartedAt}}", name);
        if (!started.isBlank()) {
            try {
                startedAt = Instant.parse(started).toEpochMilli();
            } catch (Exception ignored) {
            }
        }
        Process attach = new ProcessBuilder(dockerBinary(), "attach", "--sig-proxy=false", "-i", name)
                .redirectErrorStream(true)
                .start();
        Runtime runtime = new Runtime(instance, attach, name, true, startedAt);
        String history = dockerOutput("logs", "--tail", "200", name);
        if (!history.isBlank()) {
            for (String line : history.split("\\R")) runtime.append(line, false);
        }
        runtime.loadPlayerHistory();
        runtime.begin();
        return runtime;
    }

    private boolean dockerAvailable() {
        long now = System.currentTimeMillis();
        Boolean cached = dockerReady;
        // Docker Desktop 可能比站点晚启动；不可用时短暂缓存，避免整个站点生命周期都回退到宿主机模式。
        if (cached != null && now - dockerReadyAt < (cached ? 10_000 : 5_000)) return cached;
        String output = dockerOutput("version", "--format", "{{.Server.Version}}");
        boolean ready = !output.isBlank();
        dockerReady = ready;
        dockerReadyAt = now;
        if (!ready && !Boolean.FALSE.equals(cached)) {
            context.warn("Docker 不可用，实例将回退为宿主机进程模式");
        }
        return ready;
    }

    private boolean dockerRunning(String name) {
        return "true".equalsIgnoreCase(dockerOutput("inspect", "--format", "{{.State.Running}}", name));
    }

    private boolean dockerExists(String name) {
        return !dockerOutput("inspect", "--format", "{{.Id}}", name).isBlank();
    }

    private long dockerPid(String name) {
        try {
            return Long.parseLong(dockerOutput("inspect", "--format", "{{.State.Pid}}", name).trim());
        } catch (Exception e) {
            return 0;
        }
    }

    private String containerName(InstanceStore.Instance instance) {
        return "swust-" + instance.id();
    }

    private Path javaHome(InstanceStore.Instance instance) {
        String selected = instance.javaPath == null || instance.javaPath.isBlank()
                ? java.defaultPath()
                : instance.javaPath;
        if (selected == null || selected.isBlank()) return null;
        try {
            Path bin = Path.of(selected).toRealPath();
            Path home = bin.getParent() == null ? null : bin.getParent().getParent();
            Path homeBin = home == null ? null : home.resolve("bin").resolve("java");
            return homeBin != null && Files.isExecutable(homeBin) ? home : null;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Ubuntu 系统 Java 的 conf/security 指向 /etc/java-<major>-openjdk。
     * 容器只挂载 Java home 时软链会失效，因此把系统配置目录也只读挂载进去。
     */
    private Path javaConfigDir(Path javaHome) {
        if (javaHome == null) return null;
        Path jvmRoot = Path.of("/usr/lib/jvm");
        if (!javaHome.startsWith(jvmRoot)) return null;
        int major = java.majorFor(javaHome);
        if (major <= 0) return null;
        Path config = Path.of("/etc/java-" + major + "-openjdk");
        return Files.isDirectory(config) ? config : null;
    }

    /** 系统 Java 的 cacerts 通常软链到 /etc/ssl/certs/java，需要把这个目录挂进容器。 */
    private Path javaTrustStoreDir(Path javaHome) {
        if (javaHome == null) return null;
        Path jvmRoot = Path.of("/usr/lib/jvm");
        if (!javaHome.startsWith(jvmRoot)) return null;
        try {
            Path real = javaHome.resolve("lib/security/cacerts").toRealPath();
            Path parent = real.getParent();
            return parent != null && parent.startsWith("/etc/ssl") ? parent : null;
        } catch (Exception e) {
            return null;
        }
    }

    private String dockerBinary() {
        return Files.isExecutable(Path.of("/usr/bin/docker")) ? "/usr/bin/docker" : "docker";
    }

    private String dockerOutput(String... args) {
        List<String> command = new ArrayList<>();
        command.add(dockerBinary());
        command.addAll(List.of(args));
        try {
            ProcessBuilder builder = new ProcessBuilder(command);
            builder.redirectErrorStream(true);
            Process process = builder.start();
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
            if (!process.waitFor(10, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return "";
            }
            return process.exitValue() == 0 ? output : "";
        } catch (Exception e) {
            return "";
        }
    }

    private boolean dockerSucceeds(long timeoutSeconds, String... args) {
        List<String> command = new ArrayList<>();
        command.add(dockerBinary());
        command.addAll(List.of(args));
        try {
            ProcessBuilder builder = new ProcessBuilder(command);
            builder.redirectErrorStream(true);
            builder.redirectOutput(ProcessBuilder.Redirect.DISCARD);
            Process process = builder.start();
            if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return false;
            }
            return process.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private boolean dockerImageExists(String image) {
        return !dockerOutput("image", "inspect", "--format", "{{.Id}}", image).isBlank();
    }

    private boolean dockerTag(String source, String target) {
        return dockerSucceeds(20, "tag", source, target);
    }

    /**
     * 按实例 Java 主版本选择容器基础镜像。Java 本身始终从宿主机挂载，
     * 镜像只提供 rootfs；因此优先复用本地同版本镜像，再回退到任意已有基础镜像。
     */
    private synchronized String ensureContainerImage(Path javaHome) {
        int major = javaHome == null ? 0 : java.majorFor(javaHome);
        List<String> candidates = new ArrayList<>();
        if (major > 0) candidates.add(CONTAINER_IMAGE_PREFIX + major);
        candidates.add(DEFAULT_CONTAINER_IMAGE);
        candidates.add(CONTAINER_IMAGE_PREFIX + "21");
        for (String candidate : new LinkedHashSet<>(candidates)) {
            if (dockerImageExists(candidate)) return candidate;
        }

        if (major > 0) {
            String target = CONTAINER_IMAGE_PREFIX + major;
            String temurin = TEMURIN_IMAGE_PREFIX + major + "-jre";
            if (dockerImageExists(temurin) && dockerTag(temurin, target)) {
                context.info("已使用本地 Temurin 镜像准备 " + target);
                return target;
            }
            String shortName = "eclipse-temurin:" + major + "-jre";
            if (dockerImageExists(shortName) && dockerTag(shortName, target)) {
                context.info("已使用本地 Temurin 镜像准备 " + target);
                return target;
            }
            context.info("本地缺少 Java " + major + " 基础镜像，正在拉取 " + temurin);
            if (dockerSucceeds(180, "pull", temurin) && dockerTag(temurin, target)) {
                context.info("已拉取并准备 " + target);
                return target;
            }
            context.warn("拉取 " + temurin + " 失败，将尝试复用其他基础镜像");
        }

        // Java 始终以只读卷挂载到 /opt/java；基础镜像的 Java 版本不影响实际运行版本。
        String images = dockerOutput("images", "--format", "{{.Repository}}:{{.Tag}}", "swust-mc-jre");
        for (String image : images.split("\\R")) {
            String value = image.trim();
            if (value.isEmpty() || value.contains("<none>")) continue;
            context.warn("未找到 Java " + major + " 专用镜像，复用基础镜像 " + value);
            return value;
        }
        throw new IllegalStateException("缺少 Docker 基础镜像，请安装 " + DEFAULT_CONTAINER_IMAGE
                + " 或对应 Java " + major + " 的镜像");
    }

    /** 创建实例时提前准备默认 Java 对应的基础镜像，失败只记录日志，不阻塞实例创建。 */
    void prepareContainerImage(InstanceStore.Instance instance) {
        if (!dockerAvailable()) return;
        ensureContainerImage(javaHome(instance));
    }

    private Runtime requireRuntime(String instanceId) {
        Runtime runtime = runtimes.get(instanceId);
        if (runtime == null) throw new IllegalStateException("实例尚未启动");
        return runtime;
    }

    private static boolean isJava(String executable) {
        String name = Path.of(executable).getFileName().toString().toLowerCase(Locale.ROOT);
        return "java".equals(name) || "java.exe".equals(name) || "javaw".equals(name) || "javaw.exe".equals(name);
    }

    private static List<String> applyMemory(List<String> args, int maxMemoryMb) {
        List<String> result = new ArrayList<>(args);
        String xmx = "-Xmx" + Math.max(256, maxMemoryMb) + "M";
        for (int i = 1; i < result.size(); i++) {
            if (result.get(i).startsWith("-Xmx")) {
                result.set(i, xmx);
                return result;
            }
        }
        result.add(1, xmx);
        return result;
    }

    private static List<String> affinityCpus(int count) {
        if (count < 1 || System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")) {
            return List.of();
        }
        try {
            String status = Files.readString(Path.of("/proc/self/status"));
            String allowed = null;
            for (String line : status.split("\n")) {
                if (line.startsWith("Cpus_allowed_list:")) {
                    allowed = line.substring(line.indexOf(':') + 1).trim();
                    break;
                }
            }
            if (allowed == null || allowed.isBlank()) return List.of();
            List<Integer> cpus = new ArrayList<>();
            for (String part : allowed.split(",")) {
                String value = part.trim();
                int dash = value.indexOf('-');
                if (dash > 0) {
                    int start = Integer.parseInt(value.substring(0, dash));
                    int end = Integer.parseInt(value.substring(dash + 1));
                    for (int cpu = start; cpu <= end && cpus.size() < count; cpu++) cpus.add(cpu);
                } else if (!value.isEmpty() && cpus.size() < count) {
                    cpus.add(Integer.parseInt(value));
                }
                if (cpus.size() >= count) break;
            }
            return cpus.stream().map(String::valueOf).toList();
        } catch (Exception e) {
            return List.of();
        }
    }

    private static List<String> splitCommand(String command) {
        List<String> result = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean single = false;
        boolean doubleQuote = false;
        boolean escaped = false;
        for (int i = 0; i < command.length(); i++) {
            char ch = command.charAt(i);
            if (escaped) {
                current.append(ch);
                escaped = false;
                continue;
            }
            if (ch == '\\' && !single) {
                escaped = true;
                continue;
            }
            if (ch == '\'' && !doubleQuote) {
                single = !single;
                continue;
            }
            if (ch == '"' && !single) {
                doubleQuote = !doubleQuote;
                continue;
            }
            if (Character.isWhitespace(ch) && !single && !doubleQuote) {
                if (!current.isEmpty()) {
                    result.add(current.toString());
                    current.setLength(0);
                }
                continue;
            }
            current.append(ch);
        }
        if (!current.isEmpty()) result.add(current.toString());
        return result;
    }

    private final class Runtime {
        final InstanceStore.Instance instance;
        final String containerName;
        final boolean adopted;
        final long startedAt;
        final Deque<Map<String, Object>> lines = new ArrayDeque<>();
        final AtomicLong sequence = new AtomicLong();
        final AtomicBoolean begun = new AtomicBoolean();
        final AtomicBoolean stopLogged = new AtomicBoolean();
        final Set<String> players = ConcurrentHashMap.newKeySet();
        Process process;
        volatile int maxPlayers;
        BufferedWriter stdin;
        volatile long lastCpuTicks = -1;
        volatile long lastCpuAt;
        volatile double cpu;
        volatile long memory;
        volatile long memorySampledAt;
        volatile boolean memorySampling;
        volatile long dockerSampledAt;
        volatile boolean dockerSampling;

        Runtime(InstanceStore.Instance instance, Process process) {
            this(instance, process, null, false, System.currentTimeMillis());
        }

        Runtime(InstanceStore.Instance instance, Process process, String containerName,
                boolean adopted, long startedAt) {
            this.instance = instance;
            this.process = process;
            this.containerName = containerName;
            this.adopted = adopted;
            this.startedAt = startedAt;
        }

        void begin() {
            if (!begun.compareAndSet(false, true)) return;
            stdin = new BufferedWriter(new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8));
            Thread.ofVirtual().name("mc-console-" + instance.id()).start(this::readLoop);
            if (containerName != null) {
                Thread.ofVirtual().name("mc-container-watch-" + instance.id()).start(() -> {
                    try {
                        // 容器从 docker run 到进入 running 有一小段启动窗口。
                        Thread.sleep(1500);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    while (isAlive()) {
                        try {
                            Thread.sleep(1000);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            return;
                        }
                    }
                    if (stopLogged.compareAndSet(false, true)) {
                        append("[面板] Docker 容器已停止", true);
                    }
                    players.clear();
                });
            } else {
                Thread.ofVirtual().name("mc-wait-" + instance.id()).start(() -> {
                    int code = 127;
                    try {
                        code = process.waitFor();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    append("[面板] 进程已退出，退出码 " + code, true);
                    players.clear();
                });
            }
        }

        void readLoop() {
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    append(line, false);
                    parsePlayers(line);
                }
            } catch (IOException e) {
                if (isAlive()) append("[面板] 读取控制台失败：" + e.getMessage(), true);
            }
        }

        void append(String text, boolean system) {
            String clean = text == null ? "" : text;
            if (clean.length() > 8000) clean = clean.substring(0, 8000) + "…";
            Map<String, Object> line = new LinkedHashMap<>();
            line.put("seq", sequence.getAndIncrement());
            line.put("time", System.currentTimeMillis());
            line.put("text", clean);
            line.put("system", system);
            synchronized (lines) {
                lines.addLast(line);
                while (lines.size() > LOG_LIMIT) lines.removeFirst();
            }
        }

        void loadPlayerHistory() {
            Path log = ProcessManager.this.store.dir(instance).resolve("logs").resolve("latest.log");
            if (!Files.isRegularFile(log)) return;
            try (BufferedReader reader = Files.newBufferedReader(log, StandardCharsets.UTF_8)) {
                List<String> session = new ArrayList<>();
                boolean started = false;
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.contains("Done (") || line.contains("For help, type")) {
                        session.clear();
                        started = true;
                    } else if (started) {
                        session.add(line);
                    }
                }
                if (!started) return;
                players.clear();
                for (String entry : session) parsePlayers(entry);
            } catch (IOException ignored) {
            }
        }

        void parsePlayers(String line) {
            if (line == null) return;
            Matcher joined = JOINED.matcher(line);
            if (joined.find()) {
                players.add(joined.group(1));
                return;
            }
            Matcher left = LEFT.matcher(line);
            if (left.find()) {
                players.remove(left.group(1));
                return;
            }
            Matcher list = LIST.matcher(line);
            if (list.find()) {
                maxPlayers = Integer.parseInt(list.group(2));
                players.clear();
                String names = list.group(3).strip();
                if (!names.isEmpty()) {
                    for (String name : names.split(",")) {
                        String clean = name.replaceAll("§.", "").trim();
                        if (!clean.isEmpty()) players.add(clean);
                    }
                }
            }
        }

        void command(String command) {
            try {
                if (stdin == null) throw new IOException("控制台尚未就绪");
                stdin.write(command);
                stdin.newLine();
                stdin.flush();
            } catch (IOException e) {
                throw new IllegalStateException("写入服务器控制台失败：" + e.getMessage());
            }
        }

        /** 只断开面板与容器的连接，不停止容器本身；供站点重启/插件重载使用。 */
        void detach() {
            if (containerName == null) return;
            Process client = process;
            if (client == null) return;
            client.destroy();
            try {
                if (!client.waitFor(2, TimeUnit.SECONDS)) client.destroyForcibly();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                client.destroyForcibly();
            }
        }

        void kill() {
            if (containerName != null) {
                dockerOutput("kill", containerName);
                dockerOutput("rm", "-f", containerName);
                if (process != null) process.destroyForcibly();
                append("[面板] 已强制结束 Docker 容器", true);
                players.clear();
                return;
            }
            try {
                process.descendants().sorted(Comparator.reverseOrder()).forEach(ProcessHandle::destroyForcibly);
            } catch (Exception ignored) {
            }
            process.destroyForcibly();
            try {
                process.waitFor(3, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            append("[面板] 已强制结束进程", true);
            players.clear();
        }

        boolean isAlive() {
            if (containerName != null) return dockerRunning(containerName);
            return process.isAlive();
        }

        long pid() {
            if (containerName != null) return dockerPid(containerName);
            return process.pid();
        }

        LogSlice logs(long after) {
            List<Map<String, Object>> result = new ArrayList<>();
            long first;
            long next;
            synchronized (lines) {
                first = lines.isEmpty() ? sequence.get() : (long) lines.getFirst().get("seq");
                next = sequence.get();
                for (Map<String, Object> line : lines) {
                    if ((long) line.get("seq") >= after) result.add(line);
                }
            }
            return new LogSlice(result, next, after < first && after > 0);
        }

        Map<String, Object> status() {
            boolean alive = isAlive();
            sample();
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("running", alive);
            map.put("pid", alive ? pid() : 0);
            if (containerName != null) {
                map.put("runtime", "docker");
                map.put("container", containerName);
            } else {
                map.put("runtime", "host");
            }
            map.put("startedAt", Instant.ofEpochMilli(startedAt).toString());
            map.put("uptimeMs", alive ? System.currentTimeMillis() - startedAt : 0);
            map.put("cpu", Math.round(cpu * 10.0) / 10.0);
            map.put("memory", alive ? memory : 0);
            map.put("maxMemory", (long) instance.maxMemoryMb * 1024 * 1024);
            map.put("players", List.copyOf(players));
            map.put("playerCount", players.size());
            map.put("maxPlayers", maxPlayers);
            return map;
        }

        private void sample() {
            if (!isAlive()) {
                cpu = 0;
                memory = 0;
                return;
            }
            long now = System.currentTimeMillis();
            try {
                Path proc = Path.of("/proc", String.valueOf(pid()));
                if (Files.isDirectory(proc)) {
                    List<String> statLines = Files.readAllLines(proc.resolve("stat"), StandardCharsets.UTF_8);
                    if (!statLines.isEmpty()) {
                        String stat = statLines.get(0);
                        int close = stat.lastIndexOf(')');
                        if (close > 0) {
                            String[] fields = stat.substring(close + 2).trim().split("\\s+");
                            if (fields.length > 12) {
                                long ticks = Long.parseLong(fields[11]) + Long.parseLong(fields[12]);
                                if (lastCpuTicks >= 0 && lastCpuAt > 0 && now > lastCpuAt) {
                                    long deltaTicks = Math.max(0, ticks - lastCpuTicks);
                                    double seconds = (now - lastCpuAt) / 1000.0;
                                    cpu = deltaTicks / 100.0 / seconds * 100.0;
                                }
                                lastCpuTicks = ticks;
                                lastCpuAt = now;
                            }
                        }
                    }
                    for (String line : Files.readAllLines(proc.resolve("status"), StandardCharsets.UTF_8)) {
                        if (line.startsWith("VmRSS:")) {
                            String[] parts = line.trim().split("\\s+");
                            if (parts.length >= 2) memory = Long.parseLong(parts[1]) * 1024;
                            break;
                        }
                    }
                } else if (containerName != null) {
                    // Docker Desktop 的容器 PID 在 Windows 宿主机不可见，只能从 docker stats 读取。
                    sampleDockerStats();
                } else if (process != null) {
                    // Windows 的 javapath\java.exe 会再启动一个真正的 JVM，必须把整棵进程树一起统计。
                    ProcessHandle root = process.toHandle();
                    long total = treeCpuMillis(root);
                    if (lastCpuTicks >= 0 && lastCpuAt > 0 && now > lastCpuAt) {
                        cpu = Math.max(0, total - lastCpuTicks) / (double) (now - lastCpuAt) * 100.0;
                    }
                    lastCpuTicks = total;
                    lastCpuAt = now;
                    sampleTreeMemory(root);
                }
            } catch (Exception ignored) {
            }
        }

        private long treeCpuMillis(ProcessHandle root) {
            long total = root.info().totalCpuDuration().orElse(Duration.ZERO).toMillis();
            for (ProcessHandle child : root.descendants().toList()) {
                total += child.info().totalCpuDuration().orElse(Duration.ZERO).toMillis();
            }
            return total;
        }

        private synchronized void sampleDockerStats() {
            long now = System.currentTimeMillis();
            if (dockerSampling || now - dockerSampledAt < 3000) return;
            dockerSampling = true;
            dockerSampledAt = now;
            Thread.ofVirtual().name("mc-docker-stats-" + instance.id()).start(() -> {
                Process query = null;
                try {
                    query = new ProcessBuilder(dockerBinary(), "stats", "--no-stream",
                            "--format", "{{.CPUPerc}}|{{.MemUsage}}", containerName).start();
                    if (!query.waitFor(8, TimeUnit.SECONDS)) {
                        query.destroyForcibly();
                        return;
                    }
                    String output = new String(query.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
                    String[] fields = output.split("\\|", 2);
                    if (fields.length == 2) {
                        String percent = fields[0].replace("%", "").trim();
                        if (percent.matches("\\d+(?:\\.\\d+)?")) cpu = Double.parseDouble(percent);
                        memory = dockerMemoryBytes(fields[1].split("/", 2)[0].trim());
                    }
                } catch (Exception ignored) {
                } finally {
                    if (query != null) query.destroy();
                    dockerSampling = false;
                }
            });
        }

        private long dockerMemoryBytes(String text) {
            Matcher matcher = Pattern.compile("([0-9]+(?:\\.[0-9]+)?)\\s*([KMGTP]?i?B)",
                    Pattern.CASE_INSENSITIVE).matcher(text);
            if (!matcher.find()) return 0;
            double value = Double.parseDouble(matcher.group(1));
            String unit = matcher.group(2).toUpperCase(Locale.ROOT);
            long factor = switch (unit) {
                case "KB", "KIB" -> 1024L;
                case "MB", "MIB" -> 1024L * 1024;
                case "GB", "GIB" -> 1024L * 1024 * 1024;
                case "TB", "TIB" -> 1024L * 1024 * 1024 * 1024;
                case "PB", "PIB" -> 1024L * 1024 * 1024 * 1024 * 1024;
                default -> 1L;
            };
            return (long) (value * factor);
        }

        private synchronized void sampleTreeMemory(ProcessHandle root) {
            if (!System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")) return;
            long now = System.currentTimeMillis();
            if (memorySampling || now - memorySampledAt < 5000) return;
            memorySampling = true;
            memorySampledAt = now;
            StringBuilder ids = new StringBuilder().append(root.pid());
            root.descendants().forEach(child -> ids.append(',').append(child.pid()));
            Thread.ofVirtual().name("mc-memory-" + instance.id()).start(() -> {
                Process query = null;
                try {
                    // Java 标准库不提供其它进程的 RSS，Windows 本机模式用 PowerShell 读取进程树工作集。
                    String script = "Get-Process -Id " + ids
                            + " -ErrorAction SilentlyContinue | Measure-Object WorkingSet64 -Sum"
                            + " | ForEach-Object { [int64]$_.Sum }";
                    query = new ProcessBuilder("powershell.exe", "-NoProfile", "-NonInteractive", "-Command", script)
                            .start();
                    if (!query.waitFor(6, TimeUnit.SECONDS)) {
                        query.destroyForcibly();
                        return;
                    }
                    String output = new String(query.getInputStream().readAllBytes(), StandardCharsets.UTF_8)
                            .replace(",", "").trim();
                    if (output.matches("\\d+")) memory = Long.parseLong(output);
                } catch (Exception ignored) {
                } finally {
                    if (query != null) query.destroy();
                    memorySampling = false;
                }
            });
        }
    }

    private record LogSlice(List<Map<String, Object>> lines, long next, boolean truncated) {
    }
}
