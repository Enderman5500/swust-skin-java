package cn.edu.swust.mc.report.fabric;

import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;

/** Fabric API 0.5+ lifecycle events. */
final class FabricModernEvents {
    private FabricModernEvents() {
    }

    static void register(FabricReportMod mod) {
        ServerLifecycleEvents.SERVER_STARTING.register(mod::start);
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> mod.stop());
        ServerTickEvents.END_SERVER_TICK.register(mod::tick);
    }
}
