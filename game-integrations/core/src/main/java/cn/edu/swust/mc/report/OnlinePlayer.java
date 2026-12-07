package cn.edu.swust.mc.report;

public final class OnlinePlayer {
    private final String uuid;
    private final String name;

    public OnlinePlayer(String uuid, String name) {
        this.uuid = uuid;
        this.name = name;
    }

    public String uuid() {
        return uuid;
    }

    public String name() {
        return name;
    }
}
