package cn.edu.swust.mc.report.forge12;

import cn.edu.swust.mc.report.LegacyReflect;
import cn.edu.swust.mc.report.OnlinePlayer;
import cn.edu.swust.mc.report.PlaytimeLedger;
import cn.edu.swust.mc.report.ReportConfig;
import cn.edu.swust.mc.report.Reporter;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.common.FMLCommonHandler;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.common.event.FMLServerStartedEvent;
import net.minecraftforge.fml.common.event.FMLServerStoppingEvent;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.PlayerEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;

import java.io.File;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Forge 1.8–1.12 adapter using reflection for Minecraft's changing mappings. */
@Mod(modid = "minecraft_server_report", name = "Minecraft Server Report",
        version = "1.0.0", acceptedMinecraftVersions = "[1.8,1.13)",
        serverSideOnly = true, acceptableRemoteVersions = "*")
public final class Forge12ReportMod {
    private static final Map<String, OnlinePlayer> ONLINE = new ConcurrentHashMap<>();
    private static final Map<String, Look> LOOKS = new ConcurrentHashMap<>();

    private Object server;
    private PlaytimeLedger ledger;
    private Reporter reporter;
    private int tickCounter;

    public Forge12ReportMod() {
        MinecraftForge.EVENT_BUS.register(this);
    }

    @Mod.EventHandler
    public void onServerStarted(FMLServerStartedEvent event) {
        server = FMLCommonHandler.instance().getMinecraftServerInstance();
        if (server == null) return;
        try {
            Path dir = new File("config", "minecraft-server-report").toPath();
            ReportConfig config = ReportConfig.load(dir.resolve("config.properties"));
            ledger = new PlaytimeLedger(dir.resolve("playtime.properties"), config.afkTimeoutMillis());
            reporter = new Reporter(config, ledger, () -> new ArrayList<>(ONLINE.values()),
                    () -> LegacyReflect.maxPlayers(server), LegacyReflect.minecraftVersion(), "forge");
            reporter.start();
        } catch (Exception ignored) {
        }
    }

    @Mod.EventHandler
    public void onServerStopping(FMLServerStoppingEvent event) {
        if (reporter != null) reporter.stop();
        reporter = null;
        ledger = null;
        server = null;
        ONLINE.clear();
        LOOKS.clear();
    }

    @SubscribeEvent
    public void onJoin(PlayerEvent.PlayerLoggedInEvent event) {
        if (ledger == null) return;
        Object player = LegacyReflect.playerFromEvent(event);
        String key = key(player);
        if (key.isEmpty()) return;
        String name = LegacyReflect.name(player);
        ONLINE.put(key, new OnlinePlayer(key, name));
        ledger.join(key, name, System.currentTimeMillis());
        if (reporter != null) reporter.requestReport();
    }

    @SubscribeEvent
    public void onQuit(PlayerEvent.PlayerLoggedOutEvent event) {
        Object player = LegacyReflect.playerFromEvent(event);
        String key = key(player);
        if (key.isEmpty()) return;
        if (ledger != null) ledger.leave(key, LegacyReflect.name(player), System.currentTimeMillis());
        ONLINE.remove(key);
        LOOKS.remove(key);
        if (reporter != null) reporter.requestReport();
    }

    @SubscribeEvent
    public void onTick(TickEvent.ServerTickEvent event) {
        if (event.phase != TickEvent.Phase.END || ledger == null || server == null) return;
        if (++tickCounter < 20) return;
        tickCounter = 0;
        long now = System.currentTimeMillis();
        Set<String> current = new LinkedHashSet<>();
        for (Object player : LegacyReflect.players(server)) {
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
