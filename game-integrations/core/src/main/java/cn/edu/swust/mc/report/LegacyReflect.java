package cn.edu.swust.mc.report;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/** 兼容 Forge 1.8–1.17 不同映射名称的反射辅助。 */
public final class LegacyReflect {
    private LegacyReflect() {
    }

    public static Object serverFromEvent(Object event) {
        Object value = invoke(event, "getServer");
        return value != null ? value : field(event, "server");
    }

    public static Object playerFromEvent(Object event) {
        Object value = invoke(event, "getPlayer", "getEntity");
        return value != null ? value : field(event, "player", "entity");
    }

    @SuppressWarnings("unchecked")
    public static List<Object> players(Object server) {
        if (server == null) return Collections.emptyList();
        Object list = invoke(server, "getPlayerList", "getConfigurationManager");
        if (list == null) list = field(server, "playerList", "playerEntityList");
        if (list instanceof Collection<?>) {
            return (List<Object>) new java.util.ArrayList<Object>((Collection<?>) list);
        }
        Object players = invoke(list, "getPlayers", "getPlayerList", "getPlayersOnline");
        if (players == null) players = field(list, "playerEntityList", "players", "onlinePlayers");
        if (players instanceof Collection<?>) {
            return (List<Object>) new java.util.ArrayList<Object>((Collection<?>) players);
        }
        return Collections.emptyList();
    }

    public static String name(Object player) {
        Object value = invoke(player, "getName");
        if (value == null) {
            Object profile = invoke(player, "getGameProfile");
            value = invoke(profile, "getName");
        }
        if (value == null) value = field(player, "name");
        if (value == null) return "Player";
        String name = String.valueOf(value);
        return name.length() > 64 ? name.substring(0, 64) : name;
    }

    public static String uuid(Object player) {
        Object value = invoke(player, "getUniqueID", "getUUID", "getUuid");
        if (value == null) value = field(player, "uniqueId", "uuid");
        return value == null ? "" : String.valueOf(value).replace("-", "").toLowerCase(Locale.ROOT);
    }

    public static double[] position(Object player) {
        Object x = invoke(player, "getPosX", "getX");
        Object y = invoke(player, "getPosY", "getY");
        Object z = invoke(player, "getPosZ", "getZ");
        if (x == null) x = field(player, "posX");
        if (y == null) y = field(player, "posY");
        if (z == null) z = field(player, "posZ");
        if (x == null || y == null || z == null) {
            Object position = invoke(player, "getPosition", "position");
            if (position != null) {
                if (x == null) x = field(position, "x");
                if (y == null) y = field(position, "y");
                if (z == null) z = field(position, "z");
            }
        }
        return new double[]{number(x), number(y), number(z)};
    }

    public static float yaw(Object player) {
        Object value = invoke(player, "getYaw", "getRotationYaw");
        if (value == null) value = field(player, "rotationYaw", "yaw");
        return (float) number(value);
    }

    public static float pitch(Object player) {
        Object value = invoke(player, "getPitch", "getRotationPitch");
        if (value == null) value = field(player, "rotationPitch", "pitch");
        return (float) number(value);
    }

    public static int maxPlayers(Object server) {
        Object value = invoke(server, "getMaxPlayers");
        return (int) number(value);
    }

    public static String minecraftVersion() {
        try {
            Class<?> minecraftForge = Class.forName("net.minecraftforge.common.MinecraftForge");
            Object value = minecraftForge.getField("MC_VERSION").get(null);
            return value == null ? "unknown" : String.valueOf(value);
        } catch (Exception ignored) {
            return "unknown";
        }
    }

    private static Object invoke(Object target, String... names) {
        if (target == null) return null;
        for (String name : names) {
            try {
                Method method = target.getClass().getMethod(name);
                if (method.getParameterCount() == 0) return method.invoke(target);
            } catch (Exception ignored) {
            }
            try {
                Method method = findMethod(target.getClass(), name);
                if (method != null) return method.invoke(target);
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    private static Method findMethod(Class<?> type, String name) {
        for (Class<?> current = type; current != null; current = current.getSuperclass()) {
            for (Method method : current.getDeclaredMethods()) {
                if (method.getName().equals(name) && method.getParameterCount() == 0) {
                    method.setAccessible(true);
                    return method;
                }
            }
        }
        return null;
    }

    private static Object field(Object target, String... names) {
        if (target == null) return null;
        for (String name : names) {
            for (Class<?> current = target.getClass(); current != null; current = current.getSuperclass()) {
                try {
                    Field field = current.getDeclaredField(name);
                    field.setAccessible(true);
                    return field.get(target);
                } catch (Exception ignored) {
                }
            }
        }
        return null;
    }

    private static double number(Object value) {
        return value instanceof Number ? ((Number) value).doubleValue() : 0d;
    }
}
