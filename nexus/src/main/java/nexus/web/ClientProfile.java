package nexus.web;

public class ClientProfile {
    private final String id;
    private volatile String name;
    private volatile String color;
    private volatile long lastSeen;
    private volatile boolean online;

    public ClientProfile(String id, String name, String color) {
        this(id, name, color, System.currentTimeMillis(), true);
    }

    public ClientProfile(String id, String name, String color, long lastSeen, boolean online) {
        this.id = id;
        this.name = cleanName(name);
        this.color = cleanColor(color);
        this.lastSeen = lastSeen;
        this.online = online;
    }

    private static String cleanName(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return "Guest";
        }
        String trimmed = raw.trim();
        return trimmed.length() > 32 ? trimmed.substring(0, 32) : trimmed;
    }

    private static String cleanColor(String raw) {
        if (raw == null) {
            return "#007AFF";
        }
        String trimmed = raw.trim();
        if (trimmed.matches("^#[0-9a-fA-F]{6}$")) {
            return trimmed;
        }
        return "#007AFF";
    }

    public String getId() {
        return id;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = cleanName(name);
        this.lastSeen = System.currentTimeMillis();
    }

    public String getColor() {
        return color;
    }

    public void setColor(String color) {
        this.color = cleanColor(color);
        this.lastSeen = System.currentTimeMillis();
    }

    public long getLastSeen() {
        return lastSeen;
    }

    public void setLastSeen(long lastSeen) {
        this.lastSeen = lastSeen;
    }

    public boolean isOnline() {
        return online;
    }

    public void setOnline(boolean online) {
        this.online = online;
        this.lastSeen = System.currentTimeMillis();
    }

    public void touch() {
        this.lastSeen = System.currentTimeMillis();
    }

    public String toJson() {
        return "{"
                + "\"id\":" + SimpleJson.quote(id) + ","
                + "\"name\":" + SimpleJson.quote(name) + ","
                + "\"color\":" + SimpleJson.quote(color) + ","
                + "\"online\":" + online + ","
                + "\"lastSeen\":" + lastSeen
                + "}";
    }
}
