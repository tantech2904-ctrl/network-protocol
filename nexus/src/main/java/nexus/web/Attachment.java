package nexus.web;

import java.util.Map;

/**
 * Metadata describing an uploaded image or general file attached to a message.
 */
public class Attachment {
    private final String fileId;
    private final String url;
    private final String name;
    private final String mimeType;
    private final long size;
    private final boolean isImage;
    private final int ttlSeconds;
    private final long expiresAt;
    private volatile boolean expired;

    public Attachment(
            String fileId,
            String url,
            String name,
            String mimeType,
            long size,
            boolean isImage,
            int ttlSeconds,
            long expiresAt,
            boolean expired) {
        this.fileId = fileId;
        this.url = url;
        this.name = name != null ? name : "file";
        this.mimeType = mimeType != null ? mimeType : "application/octet-stream";
        this.size = size;
        this.isImage = isImage;
        this.ttlSeconds = ttlSeconds;
        this.expiresAt = expiresAt;
        this.expired = expired;
    }

    public String getFileId() {
        return fileId;
    }

    public String getUrl() {
        return url;
    }

    public String getName() {
        return name;
    }

    public String getMimeType() {
        return mimeType;
    }

    public long getSize() {
        return size;
    }

    public boolean isImage() {
        return isImage;
    }

    public int getTtlSeconds() {
        return ttlSeconds;
    }

    public long getExpiresAt() {
        return expiresAt;
    }

    public boolean isExpired() {
        return expired || (expiresAt > 0 && System.currentTimeMillis() >= expiresAt);
    }

    public void markExpired() {
        this.expired = true;
    }

    public String toJson() {
        boolean isNowExpired = isExpired();
        StringBuilder sb = new StringBuilder("{");
        sb.append("\"fileId\":").append(SimpleJson.quote(fileId)).append(",");
        sb.append("\"url\":").append(isNowExpired ? "null" : SimpleJson.quote(url)).append(",");
        sb.append("\"name\":").append(SimpleJson.quote(name)).append(",");
        sb.append("\"mimeType\":").append(SimpleJson.quote(mimeType)).append(",");
        sb.append("\"size\":").append(size).append(",");
        sb.append("\"isImage\":").append(isImage).append(",");
        sb.append("\"ttlSeconds\":").append(ttlSeconds).append(",");
        sb.append("\"expiresAt\":").append(expiresAt).append(",");
        sb.append("\"expired\":").append(isNowExpired);
        sb.append("}");
        return sb.toString();
    }

    public static Attachment fromMap(Map<String, Object> map) {
        if (map == null) {
            return null;
        }
        String fileId = SimpleJson.getString(map, "fileId");
        if (fileId == null || fileId.isEmpty()) {
            return null;
        }
        String url = SimpleJson.getString(map, "url");
        if (url == null || url.isEmpty()) {
            url = "/api/files/" + fileId;
        }
        String name = SimpleJson.getStringOrDefault(map, "name", "file");
        String mimeType = SimpleJson.getStringOrDefault(map, "mimeType", "application/octet-stream");
        long size = SimpleJson.getLong(map, "size", 0);
        boolean isImage = SimpleJson.getBoolean(map, "isImage", mimeType.toLowerCase().startsWith("image/"));
        int ttlSeconds = SimpleJson.getInt(map, "ttlSeconds", 0);
        long expiresAt = SimpleJson.getLong(map, "expiresAt", 0);
        boolean expired = SimpleJson.getBoolean(map, "expired", false);
        return new Attachment(fileId, url, name, mimeType, size, isImage, ttlSeconds, expiresAt, expired);
    }
}
