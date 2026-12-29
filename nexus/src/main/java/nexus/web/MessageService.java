package nexus.web;

import nexus.core.DeliveryStatus;
import nexus.core.FileTransferManager;
import nexus.core.NexusEndpoint;
import nexus.core.ProtocolTelemetry;
import nexus.core.Session;
import nexus.protocol.ProtocolConfig;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

public class MessageService {
    private static final long HEARTBEAT_INTERVAL_MS = 20_000L;
    private static final long STALE_SESSION_TIMEOUT_MS = 45_000L;
    private static final int MAX_MESSAGE_CHARS = 2000;

    private final NexusEndpoint nexusEndpoint;
    private final DataStore dataStore;
    private final FileStore fileStore;
    private final UserRegistry userRegistry;
    private final boolean serverMode;
    private final int maxHistoryPerRoom;

    private final Map<String, List<ApplicationMessage>> roomHistories;
    private final Map<String, ApplicationMessage> messagesById;
    private final Map<String, Map<String, Long>> readState; // userId -> (roomId -> lastReadTs)
    private final Set<WebSocketSession> sessions;
    private final Map<String, InetSocketAddress> knownPeers;
    private final Map<String, String> peerColors;
    private final ScheduledExecutorService maintenanceScheduler;
    private Consumer<String> simulationSender;

    public MessageService(NexusEndpoint nexusEndpoint) {
        this(nexusEndpoint, 150, null, null, false);
    }

    public MessageService(NexusEndpoint nexusEndpoint, int maxHistorySize) {
        this(nexusEndpoint, maxHistorySize, null, null, false);
    }

    public MessageService(
            NexusEndpoint nexusEndpoint,
            int maxHistoryPerRoom,
            DataStore dataStore,
            FileStore fileStore,
            boolean serverMode) {
        this.nexusEndpoint = nexusEndpoint;
        this.maxHistoryPerRoom = maxHistoryPerRoom > 0 ? maxHistoryPerRoom : 500;
        this.dataStore = dataStore;
        this.fileStore = fileStore;
        this.serverMode = serverMode;
        this.userRegistry = new UserRegistry(dataStore);
        this.roomHistories = new ConcurrentHashMap<>();
        this.messagesById = new ConcurrentHashMap<>();
        this.readState = dataStore != null ? dataStore.loadReadState() : new ConcurrentHashMap<>();
        this.sessions = Collections.newSetFromMap(new ConcurrentHashMap<>());
        this.knownPeers = new ConcurrentHashMap<>();
        this.peerColors = new ConcurrentHashMap<>();

        if (!serverMode) {
            registerPeer("Alice", new InetSocketAddress("127.0.0.1", 5000), "#AF52DE");
            registerPeer("Bob", new InetSocketAddress("127.0.0.1", 5002), "#34C759");
            registerPeer("Sensor-Alpha", new InetSocketAddress("127.0.0.1", 5003), "#FF9500");
        }

        if (this.dataStore != null) {
            loadPersistedRooms();
        }

        if (this.fileStore != null) {
            this.fileStore.setOnExpiredListener(this::onFileExpired);
        }

        if (this.nexusEndpoint != null) {
            this.nexusEndpoint.setIncomingMessageListener(this::onPeerMessageReceived);
            this.nexusEndpoint.setIncomingFileListener(this::onPeerFileReceived);
            this.nexusEndpoint.setTelemetryListener(this::onTelemetry);
        }

        this.maintenanceScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "Nexus-Gateway-Heartbeat");
            t.setDaemon(true);
            return t;
        });
        this.maintenanceScheduler.scheduleAtFixedRate(
                this::runHeartbeatSweep,
                HEARTBEAT_INTERVAL_MS,
                HEARTBEAT_INTERVAL_MS,
                TimeUnit.MILLISECONDS);
    }

    private void loadPersistedRooms() {
        List<String> storedRooms = dataStore.listStoredRoomIds();
        for (String roomId : storedRooms) {
            try {
                String normalized = RoomIds.normalize(roomId);
                List<ApplicationMessage> loaded = dataStore.loadMessages(normalized, maxHistoryPerRoom);
                List<ApplicationMessage> list = new CopyOnWriteArrayList<>(loaded);
                roomHistories.put(normalized, list);
                for (ApplicationMessage msg : loaded) {
                    messagesById.put(msg.getId(), msg);
                }
            } catch (IllegalArgumentException ignored) {
            }
        }
    }

    private void runHeartbeatSweep() {
        long now = System.currentTimeMillis();
        for (WebSocketSession session : sessions) {
            if (!session.isOpen()) {
                unregisterSession(session);
                continue;
            }
            if (now - session.getLastActivityMs() > STALE_SESSION_TIMEOUT_MS) {
                session.close();
            } else {
                session.sendPing();
            }
        }
    }

    public boolean isServerMode() {
        return serverMode;
    }

    public UserRegistry getUserRegistry() {
        return userRegistry;
    }

    public FileStore getFileStore() {
        return fileStore;
    }

    public DataStore getDataStore() {
        return dataStore;
    }

    public void registerPeer(String name, InetSocketAddress address, String color) {
        knownPeers.put(name.toLowerCase(), address);
        peerColors.put(name.toLowerCase(), color);
    }

    public void setSimulationSender(Consumer<String> sender) {
        this.simulationSender = sender;
    }

    public void updateClientProfile(WebSocketSession session, String senderId, String name, String color) {
        updateClientProfile(session, senderId, name, color, false);
    }

    public void updateClientProfile(WebSocketSession session, String senderId, String name, String color, boolean sendWelcome) {
        ClientProfile profile = userRegistry.registerOrUpdate(session, senderId, name, color);
        if (profile == null) {
            return;
        }
        if (sendWelcome && session != null && session.isOpen()) {
            sendWelcomeTo(session, profile.getId());
        }
        broadcastRoster();
    }

    public void touchSession(WebSocketSession session) {
        userRegistry.touchSession(session);
    }

    public ApplicationMessage submitMessage(String rawContent) throws IOException {
        return submitMessage("local-user", "You", "#007AFF", rawContent);
    }

    public ApplicationMessage submitMessage(
            String senderId,
            String senderName,
            String senderColor,
            String rawContent) throws IOException {
        return submitMessageToRoom(RoomIds.LOBBY, senderId, senderName, senderColor, rawContent, null);
    }

    public ApplicationMessage submitMessageToRoom(
            String rawRoomId,
            String senderId,
            String senderName,
            String senderColor,
            String rawContent,
            Attachment attachment) throws IOException {

        String roomId = RoomIds.normalize(rawRoomId);
        String cleanSenderId = senderId != null && !senderId.trim().isEmpty() ? senderId.trim() : "local-user";
        if (RoomIds.isDm(roomId) && !RoomIds.canAccessRoom(roomId, cleanSenderId)) {
            throw new SecurityException("Sender is not a participant in room " + roomId);
        }

        String trimmed = rawContent != null ? rawContent.trim() : "";
        if (trimmed.isEmpty() && attachment == null) {
            throw new IllegalArgumentException("Message content cannot be empty");
        }

        // Slash commands (text-only)
        if (attachment == null && trimmed.startsWith("/")) {
            if ("/clear".equalsIgnoreCase(trimmed)) {
                clearRoom(roomId, cleanSenderId);
                return new ApplicationMessage("system", "History cleared.");
            }
            if ("/help".equalsIgnoreCase(trimmed)) {
                return sendSystemMessageTo(roomId, cleanSenderId, buildHelpText());
            }
            if ("/stats".equalsIgnoreCase(trimmed)) {
                return sendSystemMessageTo(roomId, cleanSenderId, buildStatsText());
            }
            if (!serverMode && trimmed.startsWith("/image")) {
                return handleLegacyImageCommand(cleanSenderId, senderName, senderColor, trimmed);
            }
            if (!serverMode && trimmed.startsWith("/sim ")) {
                return handleSimCommand(trimmed);
            }
        }

        InetSocketAddress targetPeer = nexusEndpoint != null ? nexusEndpoint.getPeerAddress() : null;
        if (!serverMode && attachment == null && trimmed.startsWith("/peer ")) {
            String[] parts = trimmed.split(" ", 3);
            if (parts.length >= 3) {
                String pName = parts[1].toLowerCase();
                InetSocketAddress customTarget = knownPeers.get(pName);
                if (customTarget != null) {
                    targetPeer = customTarget;
                    trimmed = parts[2].trim();
                }
            }
        }

        if (attachment == null && trimmed.startsWith("/drop ")) {
            trimmed = trimmed.substring(6).trim();
            if (nexusEndpoint != null) {
                nexusEndpoint.simulateDropNext(1);
            }
        } else if (attachment == null && trimmed.startsWith("/fail ")) {
            trimmed = trimmed.substring(6).trim();
            if (nexusEndpoint != null) {
                nexusEndpoint.simulateDropAll(true);
                maintenanceScheduler.schedule(() -> nexusEndpoint.simulateDropAll(false), 4000, TimeUnit.MILLISECONDS);
            }
        }

        if (trimmed.isEmpty() && attachment == null) {
            throw new IllegalArgumentException("Message content cannot be empty");
        }
        if (trimmed.length() > (serverMode ? MAX_MESSAGE_CHARS : 1000)) {
            throw new IllegalArgumentException("Message length exceeds maximum allowed characters");
        }

        // Resolve canonical profile name/color when available
        ClientProfile profile = userRegistry.getUser(cleanSenderId);
        String finalName = (senderName != null && !senderName.trim().isEmpty())
                ? senderName.trim()
                : (profile != null ? profile.getName() : "Guest");
        String finalColor = (senderColor != null && !senderColor.trim().isEmpty())
                ? senderColor.trim()
                : (profile != null ? profile.getColor() : "#007AFF");

        String msgType = "TEXT";
        int ttl = 0;
        if (attachment != null) {
            msgType = attachment.isImage() ? "IMAGE" : "FILE";
            ttl = attachment.getTtlSeconds();
        }

        ApplicationMessage message = new ApplicationMessage(
                UUID.randomUUID().toString(),
                roomId,
                "user",
                cleanSenderId,
                trimmed,
                System.currentTimeMillis(),
                DeliveryStatus.GATEWAY_ACCEPTED,
                0,
                0,
                finalName,
                finalColor,
                msgType,
                null,
                ttl,
                attachment);

        addMessage(message, true);
        markRead(cleanSenderId, roomId, message.getTimestamp());

        deliverToRoom(roomId, "{\"type\":\"MESSAGE_CREATED\",\"roomId\":" + SimpleJson.quote(roomId) + ",\"message\":" + message.toJson() + "}");
        if (!serverMode) {
            // Backward-compatible event alias for legacy clients
            deliverToRoom(roomId, "{\"type\":\"MESSAGE_ACCEPTED\",\"message\":" + message.toJson() + "}");
        }

        // Route packet through the NXUS binary UDP engine (CRC32 + Seq + ACK + Retransmit + Telemetry)
        if (nexusEndpoint != null && nexusEndpoint.isRunning() && targetPeer != null) {
            String wirePayload = buildSafeUdpPayload(message);
            nexusEndpoint.sendMessageTo(targetPeer, wirePayload, status -> onDeliveryStatusChanged(message.getId(), status));
        } else {
            onDeliveryStatusChanged(message.getId(), DeliveryStatus.DELIVERED_TO_APP);
        }

        return message;
    }

    private String buildSafeUdpPayload(ApplicationMessage message) {
        String candidate;
        if (serverMode) {
            candidate = "NX|" + message.getRoomId() + "|" + message.getId() + "|" + message.getMessageType() + "|" + message.getContent();
        } else if (message.getSenderId() != null && !"local-user".equals(message.getSenderId())) {
            candidate = "[" + message.getPeerName() + "|" + message.getPeerColor() + "|" + message.getSenderId() + "]" + message.getContent();
        } else {
            candidate = message.getContent();
        }

        byte[] utf8 = candidate.getBytes(StandardCharsets.UTF_8);
        if (utf8.length <= ProtocolConfig.MAX_PAYLOAD_SIZE) {
            return candidate;
        }
        // Envelope fallback when text + multibyte UTF-8 exceeds single UDP datagram MTU limit
        return "NX|ENV|" + message.getRoomId() + "|" + message.getId() + "|" + message.getMessageType() + "|bytes=" + utf8.length;
    }

    private ApplicationMessage handleLegacyImageCommand(
            String senderId,
            String senderName,
            String senderColor,
            String command) throws IOException {
        short ttl = 15;
        String[] parts = command.split(" ");
        if (parts.length > 1) {
            try {
                ttl = Short.parseShort(parts[1]);
            } catch (NumberFormatException ignored) {
            }
        }

        byte[] sampleImage = SampleImageGenerator.createSampleNexusImage();
        InetSocketAddress target = nexusEndpoint.getPeerAddress();

        ApplicationMessage message = new ApplicationMessage(senderId, senderName, senderColor, "Sent photo (" + sampleImage.length + " bytes over UDP)");
        message.setMessageType("IMAGE");
        message.setMediaData("data:image/png;base64," + java.util.Base64.getEncoder().encodeToString(sampleImage));
        message.setTtlSeconds(ttl);
        addMessage(message, true);

        deliverToRoom(RoomIds.LOBBY, "{\"type\":\"MESSAGE_ACCEPTED\",\"message\":" + message.toJson() + "}");
        nexusEndpoint.sendFileTo(target, sampleImage, "image/png", ttl, status -> onDeliveryStatusChanged(message.getId(), status));
        return message;
    }

    private ApplicationMessage handleSimCommand(String command) {
        String peerTarget = command.substring(5).trim();
        String messageText = "Standard sensor status report";
        int spaceIdx = peerTarget.indexOf(' ');
        if (spaceIdx != -1) {
            messageText = peerTarget.substring(spaceIdx + 1).trim();
            peerTarget = peerTarget.substring(0, spaceIdx).trim();
        }
        if (simulationSender != null) {
            simulationSender.accept(peerTarget + ":" + messageText);
        }
        return sendSystemMessageTo(RoomIds.LOBBY, null, "Simulated transmission requested from: " + peerTarget);
    }

    private String buildHelpText() {
        if (serverMode) {
            return "NEXUS Commands:\n"
                    + "• /drop <text> : Drops 1st internal NXUS UDP packet (shows live retransmission)\n"
                    + "• /fail <text> : Simulates UDP drop until retry exhaustion\n"
                    + "• /stats : Shows online users, sessions, and UDP relay stats\n"
                    + "• /clear : Clears messages in the current room\n"
                    + "• /help : Shows this help text";
        }
        return "NEXUS Slash Commands:\n"
                + "• /drop <text> : Drops 1st UDP packet (shows live retransmission)\n"
                + "• /fail <text> : Drops all packets (shows retry exhaustion)\n"
                + "• /peer <alice|bob|sensor> <text> : Targets specific peer\n"
                + "• /sim <alice|bob|sensor> [msg] : Triggers simulated peer transmission\n"
                + "• /image [ttlSeconds] : Sends chunked image over UDP with ephemeral timer\n"
                + "• /stats : Shows protocol and connection statistics\n"
                + "• /clear : Clears chat history";
    }

    private String buildStatsText() {
        int sessionsCount = nexusEndpoint != null ? nexusEndpoint.getSessionManager().getActiveSessionCount() : 0;
        int totalMsgs = 0;
        for (List<ApplicationMessage> list : roomHistories.values()) {
            totalMsgs += list.size();
        }
        return "NEXUS System Stats:\n"
                + "• Mode: " + (serverMode ? "SERVER (Multi-User)" : "DEMO (Local)") + "\n"
                + "• Online Users: " + userRegistry.getOnlineUserCount() + " / " + userRegistry.getTotalUserCount() + " known\n"
                + "• Connected Tabs: " + sessions.size() + "\n"
                + "• Active UDP Sessions: " + sessionsCount + "\n"
                + "• Loaded Messages: " + totalMsgs + "\n"
                + "• UDP Relay Port: " + (nexusEndpoint != null ? nexusEndpoint.getLocalPort() : 0);
    }

    private ApplicationMessage sendSystemMessageTo(String roomId, String onlyUserId, String text) {
        ApplicationMessage msg = new ApplicationMessage(
                UUID.randomUUID().toString(),
                roomId,
                "system",
                "system",
                text,
                System.currentTimeMillis(),
                DeliveryStatus.DELIVERED_TO_APP,
                0,
                0,
                "NEXUS",
                "#8E8E93",
                "SYSTEM",
                null,
                0,
                null);
        String json = "{\"type\":\"MESSAGE_CREATED\",\"roomId\":" + SimpleJson.quote(roomId) + ",\"message\":" + msg.toJson() + "}";
        if (onlyUserId != null) {
            sendToUser(onlyUserId, json);
        } else {
            deliverToRoom(roomId, json);
        }
        return msg;
    }

    public void clearRoom(String rawRoomId, String requestingUserId) {
        String roomId = RoomIds.normalize(rawRoomId);
        if (RoomIds.isDm(roomId) && !RoomIds.canAccessRoom(roomId, requestingUserId)) {
            return;
        }
        List<ApplicationMessage> removed = roomHistories.remove(roomId);
        if (removed != null) {
            for (ApplicationMessage m : removed) {
                messagesById.remove(m.getId());
            }
        }
        if (dataStore != null) {
            dataStore.clearRoomMessages(roomId);
        }
        deliverToRoom(roomId, "{\"type\":\"CLEAR_HISTORY\",\"roomId\":" + SimpleJson.quote(roomId) + "}");
    }

    public void handleTyping(WebSocketSession session, String rawRoomId, boolean isTyping) {
        String userId = userRegistry.getUserIdForSession(session);
        if (userId == null) {
            return;
        }
        String roomId;
        try {
            roomId = RoomIds.normalize(rawRoomId);
        } catch (IllegalArgumentException e) {
            return;
        }
        if (RoomIds.isDm(roomId) && !RoomIds.canAccessRoom(roomId, userId)) {
            return;
        }
        ClientProfile profile = userRegistry.getUser(userId);
        String name = profile != null ? profile.getName() : "Someone";
        String json = "{\"type\":\"TYPING\",\"roomId\":" + SimpleJson.quote(roomId)
                + ",\"userId\":" + SimpleJson.quote(userId)
                + ",\"name\":" + SimpleJson.quote(name)
                + ",\"isTyping\":" + isTyping + "}";
        deliverToRoom(roomId, json);
    }

    public void markRead(String userId, String rawRoomId, long timestamp) {
        String cleanUserId = RoomIds.sanitizeUserId(userId);
        if (cleanUserId == null) {
            return;
        }
        String roomId;
        try {
            roomId = RoomIds.normalize(rawRoomId);
        } catch (IllegalArgumentException e) {
            return;
        }
        if (RoomIds.isDm(roomId) && !RoomIds.canAccessRoom(roomId, cleanUserId)) {
            return;
        }
        Map<String, Long> userRooms = readState.computeIfAbsent(cleanUserId, k -> new ConcurrentHashMap<>());
        long ts = timestamp > 0 ? timestamp : System.currentTimeMillis();
        userRooms.merge(roomId, ts, Math::max);
        if (dataStore != null) {
            dataStore.saveReadState(readState);
        }
    }

    public String buildUnreadCountsJson(String userId) {
        Map<String, Long> userRooms = readState.getOrDefault(userId, Map.of());
        StringBuilder sb = new StringBuilder("{");
        boolean first = true;
        for (Map.Entry<String, List<ApplicationMessage>> entry : roomHistories.entrySet()) {
            String roomId = entry.getKey();
            if (!RoomIds.canAccessRoom(roomId, userId)) {
                continue;
            }
            long lastRead = userRooms.getOrDefault(roomId, 0L);
            int unread = 0;
            for (ApplicationMessage msg : entry.getValue()) {
                if (msg.getTimestamp() > lastRead && !userId.equals(msg.getSenderId()) && !"system".equals(msg.getSender())) {
                    unread++;
                }
            }
            if (unread > 0) {
                if (!first) {
                    sb.append(",");
                }
                first = false;
                sb.append(SimpleJson.quote(roomId)).append(":").append(unread);
            }
        }
        sb.append("}");
        return sb.toString();
    }

    public void onPeerMessageReceived(Session session, String rawText) {
        // In server mode, internal loopback relay packets only trigger ACKs & telemetry —
        // messages are already persisted and broadcast cleanly once on submit.
        if (serverMode) {
            return;
        }

        String pName = resolvePeerName(session);
        String pColor = resolvePeerColor(session);
        String senderId = session != null ? "udp-" + session.getSessionId() : "udp-unknown";
        String content = rawText;

        if (rawText != null && rawText.startsWith("[")) {
            int closeBracket = rawText.indexOf(']');
            if (closeBracket != -1) {
                String meta = rawText.substring(1, closeBracket);
                String[] parts = meta.split("\\|", 3);
                if (parts.length >= 2) {
                    pName = parts[0];
                    pColor = parts[1];
                    if (parts.length >= 3) {
                        senderId = parts[2];
                    }
                    content = rawText.substring(closeBracket + 1);
                }
            }
        }

        if (session != null) {
            session.setPeerName(pName);
            session.setPeerColor(pColor);
        }

        ApplicationMessage message = new ApplicationMessage(
                UUID.randomUUID().toString(),
                RoomIds.LOBBY,
                "peer",
                senderId,
                content,
                System.currentTimeMillis(),
                DeliveryStatus.DELIVERED_TO_APP,
                0,
                0,
                pName,
                pColor,
                "TEXT",
                null,
                0,
                null);

        addMessage(message, true);
        deliverToRoom(RoomIds.LOBBY, "{\"type\":\"PEER_MESSAGE\",\"message\":" + message.toJson() + "}");
    }

    public void onPeerFileReceived(Session session, FileTransferManager.CompletedFile file) {
        if (serverMode) {
            return;
        }
        String pName = resolvePeerName(session);
        String pColor = resolvePeerColor(session);
        String senderId = session != null ? "udp-" + session.getSessionId() : "udp-unknown";

        if (session != null) {
            session.setPeerName(pName);
            session.setPeerColor(pColor);
        }

        ApplicationMessage message = new ApplicationMessage(
                UUID.randomUUID().toString(),
                RoomIds.LOBBY,
                "peer",
                senderId,
                "Received photo (" + file.getTotalBytes() + " bytes over UDP)",
                System.currentTimeMillis(),
                DeliveryStatus.DELIVERED_TO_APP,
                0,
                0,
                pName,
                pColor,
                "IMAGE",
                file.getDataUri(),
                file.getTtlSeconds(),
                null);

        addMessage(message, true);
        deliverToRoom(RoomIds.LOBBY, "{\"type\":\"PEER_MESSAGE\",\"message\":" + message.toJson() + "}");
    }

    private void onFileExpired(String fileId) {
        for (Map.Entry<String, List<ApplicationMessage>> entry : roomHistories.entrySet()) {
            String roomId = entry.getKey();
            boolean changed = false;
            for (ApplicationMessage msg : entry.getValue()) {
                Attachment att = msg.getAttachment();
                if (att != null && fileId.equals(att.getFileId())) {
                    att.markExpired();
                    changed = true;
                }
            }
            if (changed && dataStore != null) {
                dataStore.rewriteRoomMessages(roomId, entry.getValue());
            }
        }
        broadcast("{\"type\":\"MEDIA_EXPIRED\",\"fileId\":" + SimpleJson.quote(fileId) + "}");
    }

    public void onTelemetry(ProtocolTelemetry telemetry) {
        broadcast("{\"type\":\"TELEMETRY\",\"telemetry\":" + telemetry.toJson() + "}");
    }

    private String resolvePeerName(Session session) {
        if (session == null || session.getRemoteAddress() == null) {
            return "Peer";
        }
        int port = session.getRemoteAddress().getPort();
        if (port == 5000) return "Alice";
        if (port == 5002) return "Bob";
        if (port == 5003) return "Sensor-Alpha";
        return "Peer-" + port;
    }

    private String resolvePeerColor(Session session) {
        if (session == null || session.getRemoteAddress() == null) {
            return "#8E8E93";
        }
        int port = session.getRemoteAddress().getPort();
        if (port == 5000) return "#AF52DE";
        if (port == 5002) return "#34C759";
        if (port == 5003) return "#FF9500";
        return "#007AFF";
    }

    private void onDeliveryStatusChanged(String messageId, DeliveryStatus status) {
        ApplicationMessage message = messagesById.get(messageId);
        if (message != null) {
            message.setStatus(status);
            if (status == DeliveryStatus.RETRANSMITTING) {
                message.incrementRetryCount();
            }
            String json = "{\"type\":\"STATUS_UPDATED\",\"roomId\":" + SimpleJson.quote(message.getRoomId())
                    + ",\"messageId\":" + SimpleJson.quote(messageId)
                    + ",\"status\":" + SimpleJson.quote(status.name())
                    + ",\"retryCount\":" + message.getRetryCount() + "}";
            deliverToRoom(message.getRoomId(), json);
        }
    }

    private void addMessage(ApplicationMessage message, boolean persist) {
        String roomId = message.getRoomId();
        List<ApplicationMessage> list = roomHistories.computeIfAbsent(roomId, k -> new CopyOnWriteArrayList<>());
        messagesById.put(message.getId(), message);
        list.add(message);
        while (list.size() > maxHistoryPerRoom) {
            ApplicationMessage removed = list.remove(0);
            if (removed != null) {
                messagesById.remove(removed.getId());
            }
        }
        if (persist && dataStore != null) {
            dataStore.appendMessage(message);
        }
    }

    public void registerSession(WebSocketSession session) {
        sessions.add(session);
        if (!serverMode) {
            sendHistoryTo(session, RoomIds.LOBBY, 150);
        }
        sendStatusTo(session);
        sendRosterTo(session);
    }

    public void unregisterSession(WebSocketSession session) {
        sessions.remove(session);
        boolean wentOffline = userRegistry.unregisterSession(session);
        if (wentOffline) {
            broadcastRoster();
        }
    }

    public void broadcast(String json) {
        for (WebSocketSession session : sessions) {
            if (session.isOpen()) {
                session.sendText(json);
            }
        }
    }

    private void sendToUser(String userId, String json) {
        for (WebSocketSession session : userRegistry.getSessionsForUser(userId)) {
            if (session.isOpen()) {
                session.sendText(json);
            }
        }
    }

    public void deliverToRoom(String roomId, String json) {
        if (RoomIds.isLobby(roomId)) {
            broadcast(json);
            return;
        }
        String[] participants = RoomIds.getDmParticipants(roomId);
        if (participants == null) {
            return;
        }
        sendToUser(participants[0], json);
        if (!participants[1].equals(participants[0])) {
            sendToUser(participants[1], json);
        }
    }

    public void broadcastRoster() {
        String rosterJson = userRegistry.buildRosterJson();
        broadcast(rosterJson);
    }

    private void sendRosterTo(WebSocketSession session) {
        session.sendText(userRegistry.buildRosterJson());
    }

    private void sendWelcomeTo(WebSocketSession session, String userId) {
        List<ApplicationMessage> lobbyMsgs = getRoomHistory(RoomIds.LOBBY, 150);
        StringBuilder sb = new StringBuilder("{\"type\":\"WELCOME\",");
        sb.append("\"mode\":").append(SimpleJson.quote(serverMode ? "server" : "demo")).append(",");
        sb.append("\"userId\":").append(SimpleJson.quote(userId)).append(",");
        sb.append("\"maxUploadBytes\":").append(FileStore.MAX_UPLOAD_BYTES).append(",");
        sb.append("\"unread\":").append(buildUnreadCountsJson(userId)).append(",");
        sb.append("\"messages\":[");
        for (int i = 0; i < lobbyMsgs.size(); i++) {
            if (i > 0) {
                sb.append(",");
            }
            sb.append(lobbyMsgs.get(i).toJson());
        }
        sb.append("],\"peers\":[");
        List<ClientProfile> sorted = userRegistry.getAllUsersSorted();
        for (int i = 0; i < sorted.size(); i++) {
            if (i > 0) {
                sb.append(",");
            }
            sb.append(sorted.get(i).toJson());
        }
        sb.append("],\"onlineCount\":").append(userRegistry.getOnlineUserCount())
                .append(",\"totalCount\":").append(userRegistry.getTotalUserCount())
                .append("}");
        session.sendText(sb.toString());
    }

    private void sendHistoryTo(WebSocketSession session, String roomId, int limit) {
        List<ApplicationMessage> msgs = getRoomHistory(roomId, limit);
        StringBuilder sb = new StringBuilder("{\"type\":\"HISTORY\",\"roomId\":" + SimpleJson.quote(roomId) + ",\"messages\":[");
        for (int i = 0; i < msgs.size(); i++) {
            if (i > 0) {
                sb.append(",");
            }
            sb.append(msgs.get(i).toJson());
        }
        sb.append("]}");
        session.sendText(sb.toString());
    }

    public void sendStatusTo(WebSocketSession session) {
        String peerAddr = nexusEndpoint != null && nexusEndpoint.getPeerAddress() != null
                ? nexusEndpoint.getPeerAddress().toString()
                : "Internal";
        String statusJson = "{\"type\":\"SYSTEM_STATUS\","
                + "\"mode\":" + SimpleJson.quote(serverMode ? "server" : "demo") + ","
                + "\"endpointRunning\":" + (nexusEndpoint != null && nexusEndpoint.isRunning()) + ","
                + "\"localUdpPort\":" + (nexusEndpoint != null ? nexusEndpoint.getLocalPort() : 0) + ","
                + "\"peerAddress\":" + SimpleJson.quote(peerAddr) + ","
                + "\"activeSessions\":" + (nexusEndpoint != null ? nexusEndpoint.getSessionManager().getActiveSessionCount() : 0) + ","
                + "\"onlineUsers\":" + userRegistry.getOnlineUserCount() + ","
                + "\"totalUsers\":" + userRegistry.getTotalUserCount() + ","
                + "\"maxUploadBytes\":" + FileStore.MAX_UPLOAD_BYTES
                + "}";
        session.sendText(statusJson);
    }

    public List<ApplicationMessage> getHistory() {
        return getRoomHistory(RoomIds.LOBBY, maxHistoryPerRoom);
    }

    public List<ApplicationMessage> getRoomHistory(String rawRoomId, int limit) {
        String roomId = RoomIds.normalize(rawRoomId);
        List<ApplicationMessage> list = roomHistories.get(roomId);
        if (list == null || list.isEmpty()) {
            return new ArrayList<>();
        }
        int size = list.size();
        int max = limit > 0 ? Math.min(limit, size) : size;
        return new ArrayList<>(list.subList(size - max, size));
    }

    public ApplicationMessage getMessage(String id) {
        return messagesById.get(id);
    }

    public int getConnectedClientCount() {
        return sessions.size();
    }

    public void stop() {
        maintenanceScheduler.shutdownNow();
        if (fileStore != null) {
            fileStore.stop();
        }
    }
}
