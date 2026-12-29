package nexus.web;

import nexus.core.DeliveryStatus;

import java.util.Map;
import java.util.UUID;

public class ApplicationMessage {
    private final String id;
    private final String roomId;
    private final String sender;
    private final String senderId;
    private final String content;
    private final long timestamp;
    private volatile DeliveryStatus status;
    private volatile int sequenceNumber;
    private volatile int retryCount;
    private volatile String peerName;
    private volatile String peerColor;
    private volatile String messageType;
    private volatile String mediaData;
    private volatile int ttlSeconds;
    private volatile Attachment attachment;

    public ApplicationMessage(String sender, String content) {
        this(UUID.randomUUID().toString(), RoomIds.LOBBY, sender,
                "user".equals(sender) ? "local-user" : "peer-node", content,
                System.currentTimeMillis(), DeliveryStatus.GATEWAY_ACCEPTED, 0, 0,
                "user".equals(sender) ? "You" : "Peer",
                "user".equals(sender) ? "#007AFF" : "#8E8E93",
                "TEXT", null, 0, null);
    }

    public ApplicationMessage(String senderId, String senderName, String senderColor, String content) {
        this(UUID.randomUUID().toString(), RoomIds.LOBBY, "user", senderId, content,
                System.currentTimeMillis(), DeliveryStatus.GATEWAY_ACCEPTED, 0, 0,
                senderName, senderColor, "TEXT", null, 0, null);
    }

    public ApplicationMessage(
            String id,
            String sender,
            String senderId,
            String content,
            long timestamp,
            DeliveryStatus status,
            int sequenceNumber,
            int retryCount,
            String peerName,
            String peerColor,
            String messageType,
            String mediaData,
            int ttlSeconds) {
        this(id, RoomIds.LOBBY, sender, senderId, content, timestamp, status,
                sequenceNumber, retryCount, peerName, peerColor, messageType, mediaData, ttlSeconds, null);
    }

    public ApplicationMessage(
            String id,
            String roomId,
            String sender,
            String senderId,
            String content,
            long timestamp,
            DeliveryStatus status,
            int sequenceNumber,
            int retryCount,
            String peerName,
            String peerColor,
            String messageType,
            String mediaData,
            int ttlSeconds,
            Attachment attachment) {
        this.id = id != null ? id : UUID.randomUUID().toString();
        this.roomId = roomId != null && !roomId.isEmpty() ? roomId : RoomIds.LOBBY;
        this.sender = sender != null ? sender : "user";
        this.senderId = senderId != null ? senderId : "unknown";
        this.content = content != null ? content : "";
        this.timestamp = timestamp;
        this.status = status != null ? status : DeliveryStatus.GATEWAY_ACCEPTED;
        this.sequenceNumber = sequenceNumber;
        this.retryCount = retryCount;
        this.peerName = peerName != null ? peerName : ("user".equals(this.sender) ? "You" : "Peer");
        this.peerColor = peerColor != null ? peerColor : ("user".equals(this.sender) ? "#007AFF" : "#8E8E93");
        this.messageType = messageType != null ? messageType : "TEXT";
        this.mediaData = mediaData;
        this.ttlSeconds = ttlSeconds;
        this.attachment = attachment;
    }

    public String getId() {
        return id;
    }

    public String getRoomId() {
        return roomId;
    }

    public String getSender() {
        return sender;
    }

    public String getSenderId() {
        return senderId;
    }

    public String getContent() {
        return content;
    }

    public long getTimestamp() {
        return timestamp;
    }

    public DeliveryStatus getStatus() {
        return status;
    }

    public void setStatus(DeliveryStatus status) {
        this.status = status;
    }

    public int getSequenceNumber() {
        return sequenceNumber;
    }

    public void setSequenceNumber(int sequenceNumber) {
        this.sequenceNumber = sequenceNumber;
    }

    public int getRetryCount() {
        return retryCount;
    }

    public void incrementRetryCount() {
        this.retryCount++;
    }

    public void setRetryCount(int retryCount) {
        this.retryCount = retryCount;
    }

    public String getPeerName() {
        return peerName;
    }

    public void setPeerName(String peerName) {
        this.peerName = peerName;
    }

    public String getPeerColor() {
        return peerColor;
    }

    public void setPeerColor(String peerColor) {
        this.peerColor = peerColor;
    }

    public String getMessageType() {
        return messageType;
    }

    public void setMessageType(String messageType) {
        this.messageType = messageType;
    }

    public String getMediaData() {
        return mediaData;
    }

    public void setMediaData(String mediaData) {
        this.mediaData = mediaData;
    }

    public int getTtlSeconds() {
        return ttlSeconds;
    }

    public void setTtlSeconds(int ttlSeconds) {
        this.ttlSeconds = ttlSeconds;
    }

    public Attachment getAttachment() {
        return attachment;
    }

    public void setAttachment(Attachment attachment) {
        this.attachment = attachment;
    }

    public String toJson() {
        StringBuilder sb = new StringBuilder("{");
        sb.append("\"id\":").append(SimpleJson.quote(id)).append(",");
        sb.append("\"roomId\":").append(SimpleJson.quote(roomId)).append(",");
        sb.append("\"sender\":").append(SimpleJson.quote(sender)).append(",");
        sb.append("\"senderId\":").append(SimpleJson.quote(senderId)).append(",");
        sb.append("\"content\":").append(SimpleJson.quote(content)).append(",");
        sb.append("\"timestamp\":").append(timestamp).append(",");
        sb.append("\"status\":").append(SimpleJson.quote(status.name())).append(",");
        sb.append("\"sequenceNumber\":").append(sequenceNumber).append(",");
        sb.append("\"retryCount\":").append(retryCount).append(",");
        sb.append("\"peerName\":").append(SimpleJson.quote(peerName)).append(",");
        sb.append("\"peerColor\":").append(SimpleJson.quote(peerColor)).append(",");
        sb.append("\"messageType\":").append(SimpleJson.quote(messageType)).append(",");
        sb.append("\"ttlSeconds\":").append(ttlSeconds);
        if (mediaData != null) {
            sb.append(",\"mediaData\":").append(SimpleJson.quote(mediaData));
        }
        if (attachment != null) {
            sb.append(",\"attachment\":").append(attachment.toJson());
        }
        sb.append("}");
        return sb.toString();
    }

    public static ApplicationMessage fromMap(Map<String, Object> map) {
        if (map == null) {
            return null;
        }
        String id = SimpleJson.getString(map, "id");
        String roomId = SimpleJson.getStringOrDefault(map, "roomId", RoomIds.LOBBY);
        String sender = SimpleJson.getStringOrDefault(map, "sender", "user");
        String senderId = SimpleJson.getStringOrDefault(map, "senderId", "unknown");
        String content = SimpleJson.getStringOrDefault(map, "content", "");
        long timestamp = SimpleJson.getLong(map, "timestamp", System.currentTimeMillis());
        String statusStr = SimpleJson.getStringOrDefault(map, "status", DeliveryStatus.DELIVERED_TO_APP.name());
        DeliveryStatus status;
        try {
            status = DeliveryStatus.valueOf(statusStr);
        } catch (IllegalArgumentException e) {
            status = DeliveryStatus.DELIVERED_TO_APP;
        }
        int seq = SimpleJson.getInt(map, "sequenceNumber", 0);
        int retries = SimpleJson.getInt(map, "retryCount", 0);
        String peerName = SimpleJson.getStringOrDefault(map, "peerName", "Peer");
        String peerColor = SimpleJson.getStringOrDefault(map, "peerColor", "#8E8E93");
        String messageType = SimpleJson.getStringOrDefault(map, "messageType", "TEXT");
        String mediaData = SimpleJson.getString(map, "mediaData");
        int ttlSeconds = SimpleJson.getInt(map, "ttlSeconds", 0);
        Attachment attachment = Attachment.fromMap(SimpleJson.getObject(map, "attachment"));
        return new ApplicationMessage(
                id, roomId, sender, senderId, content, timestamp, status,
                seq, retries, peerName, peerColor, messageType, mediaData, ttlSeconds, attachment);
    }

    public static String escapeJson(String s) {
        return SimpleJson.escape(s);
    }
}
