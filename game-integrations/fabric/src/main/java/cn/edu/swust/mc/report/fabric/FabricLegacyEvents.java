package cn.edu.swust.mc.report.fabric;

import net.minecraft.server.MinecraftServer;

import java.lang.reflect.Proxy;
import java.util.function.Consumer;

/**
 * Fabric API v0 lifecycle events, used by 1.14/1.15 and early 1.16 releases.
 * Kept reflective so the same jar also compiles against modern API versions
 * that no longer ship the v0 module.
 */
final class FabricLegacyEvents {
    private FabricLegacyEvents() {
    }

    static void register(FabricReportMod mod) throws Exception {
        registerCallback("ServerStartCallback", "onStartServer", mod::start);
        registerCallback("ServerStopCallback", "onStopServer", server -> mod.stop());
        registerCallback("ServerTickCallback", "tick", mod::tick);
    }

    private static void registerCallback(String simpleName, String method, Consumer<MinecraftServer> handler) throws Exception {
        Class<?> type = Class.forName("net.fabricmc.fabric.api.event.server." + simpleName);
        Object callback = Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (proxy, invoked, args) -> {
            if (invoked.getName().equals(method) && args != null && args.length == 1) {
                handler.accept((MinecraftServer) args[0]);
            }
            return null;
        });
        Object event = type.getField("EVENT").get(null);
        Class<?> eventType = Class.forName("net.fabricmc.fabric.api.event.Event");
        eventType.getMethod("register", Object.class).invoke(event, callback);
    }
}
