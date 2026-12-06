package cn.edu.swust.mc.report;

public final class PlayerTime {
    private final String uuid;
    private final String name;
    private final long totalMillis;
    private final long afkMillis;
    private final boolean online;
    private final boolean afk;
    private final String sessionStartedAt;
    private final String lastSeenAt;

    public PlayerTime(String uuid, String name, long totalMillis, long afkMillis,
                      boolean online, boolean afk, String sessionStartedAt, String lastSeenAt) {
        this.uuid = uuid;
        this.name = name;
        this.totalMillis = totalMillis;
        this.afkMillis = afkMillis;
        this.online = online;
        this.afk = afk;
        this.sessionStartedAt = sessionStartedAt;
        this.lastSeenAt = lastSeenAt;
    }

    public String uuid() {
        return uuid;
    }

    public String name() {
        return name;
    }

    public long totalMillis() {
        return totalMillis;
    }

    public long afkMillis() {
        return afkMillis;
    }

    public boolean online() {
        return online;
    }

    public boolean afk() {
        return afk;
    }

    public String sessionStartedAt() {
        return sessionStartedAt;
    }

    public String lastSeenAt() {
        return lastSeenAt;
    }
}
