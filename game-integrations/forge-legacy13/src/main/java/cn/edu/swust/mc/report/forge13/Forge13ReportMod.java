package cn.edu.swust.mc.report.forge13;

import cn.edu.swust.mc.report.LegacyReflect;
import cn.edu.swust.mc.report.OnlinePlayer;
import cn.edu.swust.mc.report.PlaytimeLedger;
import cn.edu.swust.mc.report.ReportConfig;
import cn.edu.swust.mc.report.Reporter;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.event.server.FMLServerStartedEvent;
import net.minecraftforge.fml.event.server.FMLServerStoppingEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** Forge 1.13–1.17 adapter using reflection for Minecraft's changing mappings. */
@Mod("minecraft_server_report")
public final class Forge13ReportMod {
    private static final Map<String, OnlinePlayer> ONLINE = new ConcurrentHashMap<>();
    private static final Map<String, Look> LOOKS = new ConcurrentHashMap<>();

    private Object server;
    private PlaytimeLedger ledger;
    private Reporter reporter;
    private ScheduledExecutorService ticker;

    public Forge13ReportMod() {
        MinecraftForge.EVENT_BUS.register(this);
    }

    @SubscribeEvent
    public void onServerStarted(FMLServerStartedEvent event) {
        server = LegacyReflect.serverFromEvent(event);
        if (server == null) return;
        try {
            Path dir = new java.io.File("config", "minecraft-server-report").toPath();
            ReportConfig config = ReportConfig.load(dir.resolve("config.properties"));
            ledger = new PlaytimeLedger(dir.resolve("playtime.properties"), config.afkTimeoutMillis());
            reporter = new Reporter(config, ledger, () -> new ArrayList<>(ONLINE.values()),
                    () -> LegacyReflect.maxPlayers(server), LegacyReflect.minecraftVersion(), "forge");
            reporter.start();
            ticker = Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, "minecraft-server-report-activity");
                thread.setDaemon(true);
                return thread;
            });
            ticker.scheduleAtFixedRate(this::poll, 1, 1, TimeUnit.SECONDS);
        } catch (Exception ignored) {
        }
    }

    @SubscribeEvent
    public void onServerStopping(FMLServerStoppingEvent event) {
        if (ticker != null) {
            ticker.shutdownNow();
            ticker = null;
        }
        if (reporter != null) reporter.stop();
        reporter = null;
        ledger = null;
        server = null;
        ONLINE.clear();
        LOOKS.clear();
    }

    private void poll() {
        Object currentServer = server;
        if (ledger == null || currentServer == null) return;
        long now = System.currentTimeMillis();
        Set<String> current = new LinkedHashSet<>();
        for (Object player : LegacyReflect.players(currentServer)) {
            String key = key(player);
            if (key.isEmpty()) continue;
            String name = LegacyReflect.name(player);
            current.add(key);
            if (!ONLINE.containsKey(key)) {
                ONLINE.put(key, new OnlinePlayer(key, name));
                ledger.join(key, name, now);
            }
            double[] pos = LegacyReflect.position(player);
            Look look = new Look(pos[0], pos[1], pos[2], LegacyReflect.yaw(player), LegacyReflect.pitch(player));
            Look previous = LOOKS.put(key, look);
            if (previous == null || previous.changed(look)) {
                ledger.markActivity(key, name, now);
            }
        }
        for (String key : new ArrayList<>(ONLINE.keySet())) {
            if (current.contains(key)) continue;
            OnlinePlayer player = ONLINE.remove(key);
            LOOKS.remove(key);
            if (player != null) ledger.leave(key, player.name(), now);
        }
    }

    private static String key(Object player) {
        String uuid = LegacyReflect.uuid(player);
        return uuid.isEmpty() ? "name:" + LegacyReflect.name(player).toLowerCase() : uuid;
    }

    private static final class Look {
        final double x, y, z;
        final float yaw, pitch;

        Look(double x, double y, double z, float yaw, float pitch) {
            this.x = x;
            this.y = y;
            this.z = z;
            this.yaw = yaw;
            this.pitch = pitch;
        }

        boolean changed(Look other) {
            return Math.abs(x - other.x) > 0.0001 || Math.abs(y - other.y) > 0.0001
                    || Math.abs(z - other.z) > 0.0001
                    || Math.abs(yaw - other.yaw) > 0.5 || Math.abs(pitch - other.pitch) > 0.5;
        }
    }
}
