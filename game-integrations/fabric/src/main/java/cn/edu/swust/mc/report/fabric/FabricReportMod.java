package cn.edu.swust.mc.report.fabric;

import cn.edu.swust.mc.report.OnlinePlayer;
import cn.edu.swust.mc.report.PlaytimeLedger;
import cn.edu.swust.mc.report.ReportConfig;
import cn.edu.swust.mc.report.Reporter;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.util.math.Vec3d;
import java.util.logging.Level;
import java.util.logging.Logger;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public final class FabricReportMod implements ModInitializer {
    private static final Logger LOGGER = Logger.getLogger("minecraft-server-report");
    private static final Map<String, OnlinePlayer> ONLINE = new ConcurrentHashMap<>();
    private static final Map<UUID, Look> LOOKS = new ConcurrentHashMap<>();

    private PlaytimeLedger ledger;
    private Reporter reporter;

    @Override
    public void onInitialize() {
        try {
            // Fabric API before ~0.5 only had the v0 lifecycle callbacks. Modern
            // releases have v1; loading the adapter reflectively keeps either
            // class out of the verifier path on the other API generation.
            boolean modern = classExists("net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents");
            String adapter = modern
                    ? "cn.edu.swust.mc.report.fabric.FabricModernEvents"
                    : "cn.edu.swust.mc.report.fabric.FabricLegacyEvents";
            Class<?> adapterClass = Class.forName(adapter);
            java.lang.reflect.Method register = adapterClass.getDeclaredMethod("register", FabricReportMod.class);
            register.setAccessible(true);
            register.invoke(null, this);
        } catch (Throwable e) {
            LOGGER.log(Level.SEVERE, "注册 Fabric 事件失败", e);
        }
    }

    private static boolean classExists(String name) {
        try {
            Class.forName(name, false, FabricReportMod.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException e) {
            return false;
        }
    }

    void start(MinecraftServer server) {
        try {
            Path dir = FabricLoader.getInstance().getConfigDir().resolve("minecraft-server-report");
            ReportConfig config = ReportConfig.load(dir.resolve("config.properties"));
            ledger = new PlaytimeLedger(dir.resolve("playtime.properties"), config.afkTimeoutMillis());
            String version = FabricLoader.getInstance().getModContainer("minecraft")
                    .map(container -> container.getMetadata().getVersion().getFriendlyString())
                    .orElse("unknown");
            reporter = new Reporter(config, ledger, () -> ONLINE.values().stream().collect(Collectors.toList()),
                    () -> server.getPlayerManager().getMaxPlayerCount(), version, "fabric");
            reporter.start();
            if (!config.valid()) {
                LOGGER.warning("请先填写 config/minecraft-server-report/config.properties 中的 server-id 和 api-key");
            }
            LOGGER.info("Minecraft 服务器上报已启动（Fabric " + version + "）");
        } catch (Exception e) {
            LOGGER.log(Level.SEVERE, "启动上报失败", e);
        }
    }

    void tick(MinecraftServer server) {
        if (ledger == null) return;
        long now = System.currentTimeMillis();
        Set<String> current = new HashSet<>();
        for (ServerPlayerEntity player : server.getPlayerManager().getPlayerList()) {
            String key = key(player);
            current.add(key);
            if (!ONLINE.containsKey(key)) {
                ONLINE.put(key, new OnlinePlayer(key, player.getName().getString()));
                ledger.join(key, player.getName().getString(), now);
                if (reporter != null) reporter.requestReport();
            }
            Look previous = LOOKS.get(player.getUuid());
            Look look = new Look(player.getPos(), yaw(player), pitch(player));
            if (previous == null || previous.changed(look)) {
                ledger.markActivity(key, player.getName().getString(), now);
            }
            LOOKS.put(player.getUuid(), look);
        }
        for (String key : new ArrayList<>(ONLINE.keySet())) {
            if (current.contains(key)) continue;
            OnlinePlayer player = ONLINE.remove(key);
            for (UUID uuid : new ArrayList<>(LOOKS.keySet())) {
                if (uuid.toString().replace("-", "").equalsIgnoreCase(key)) LOOKS.remove(uuid);
            }
            if (player != null) {
                ledger.leave(key, player.name(), now);
                if (reporter != null) reporter.requestReport();
            }
        }
    }

    void stop() {
        if (reporter != null) reporter.stop();
        reporter = null;
        ledger = null;
        ONLINE.clear();
        LOOKS.clear();
    }

    private static String key(ServerPlayerEntity player) {
        return player.getUuidAsString().replace("-", "").toLowerCase();
    }

    // 1.14–1.16 expose yaw/pitch as fields; 1.17+ expose no-arg getters.
    private static float yaw(ServerPlayerEntity player) {
        try {
            return ((Number) player.getClass().getMethod("getYaw").invoke(player)).floatValue();
        } catch (Exception ignored) {
        }
        try {
            return player.getClass().getField("yaw").getFloat(player);
        } catch (Exception ignored) {
            return 0f;
        }
    }

    private static float pitch(ServerPlayerEntity player) {
        try {
            return ((Number) player.getClass().getMethod("getPitch").invoke(player)).floatValue();
        } catch (Exception ignored) {
        }
        try {
            return player.getClass().getField("pitch").getFloat(player);
        } catch (Exception ignored) {
            return 0f;
        }
    }

    private static final class Look {
        final Vec3d position;
        final float yaw;
        final float pitch;

        Look(Vec3d position, float yaw, float pitch) {
            this.position = position;
            this.yaw = yaw;
            this.pitch = pitch;
        }

        boolean changed(Look other) {
            return position.squaredDistanceTo(other.position) > 0.0001
                    || Math.abs(yaw - other.yaw) > 0.5
                    || Math.abs(pitch - other.pitch) > 0.5;
        }
    }
}
