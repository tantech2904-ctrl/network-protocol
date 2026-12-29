package nexus.web;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class WebGateway {
    private static final int MAX_HEADER_BYTES = 32768;

    private final String bindHost;
    private final int port;
    private final MessageService messageService;
    private ServerSocket serverSocket;
    private ExecutorService connectionPool;
    private Thread acceptThread;
    private volatile boolean running;

    public WebGateway(int port, MessageService messageService) {
        this("0.0.0.0", port, messageService);
    }

    public WebGateway(String bindHost, int port, MessageService messageService) {
        this.bindHost = (bindHost != null && !bindHost.trim().isEmpty()) ? bindHost.trim() : "0.0.0.0";
        this.port = port;
        this.messageService = messageService;
    }

    public synchronized void start() throws IOException {
        if (running) {
            return;
        }
        serverSocket = new ServerSocket();
        serverSocket.setReuseAddress(true);
        serverSocket.bind(new InetSocketAddress(InetAddress.getByName(bindHost), port));

        connectionPool = Executors.newCachedThreadPool(r -> {
            Thread thread = new Thread(r, "Nexus-WebGateway-Worker");
            thread.setDaemon(true);
            return thread;
        });

        running = true;
        acceptThread = new Thread(this::acceptLoop, "Nexus-WebGateway-Acceptor");
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    private void acceptLoop() {
        while (running && serverSocket != null && !serverSocket.isClosed()) {
            try {
                Socket clientSocket = serverSocket.accept();
                connectionPool.execute(() -> handleConnection(clientSocket));
            } catch (IOException e) {
                if (!running) {
                    break;
                }
            }
        }
    }

    private void handleConnection(Socket socket) {
        try {
            socket.setSoTimeout(30_000);
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();

            String headerBlock = readHttpHeaderBlock(in);
            if (headerBlock == null || headerBlock.isEmpty()) {
                socket.close();
                return;
            }

            String[] lines = headerBlock.split("\r\n");
            if (lines.length == 0 || lines[0].isEmpty()) {
                socket.close();
                return;
            }

            String[] parts = lines[0].split(" ");
            if (parts.length < 2) {
                socket.close();
                return;
            }

            String method = parts[0].toUpperCase();
            String rawTarget = parts[1];
            int queryIdx = rawTarget.indexOf('?');
            String path = queryIdx != -1 ? rawTarget.substring(0, queryIdx) : rawTarget;
            String queryString = queryIdx != -1 ? rawTarget.substring(queryIdx + 1) : "";
            Map<String, String> query = parseQueryString(queryString);

            Map<String, String> headers = new HashMap<>();
            for (int i = 1; i < lines.length; i++) {
                String line = lines[i];
                int colon = line.indexOf(':');
                if (colon != -1) {
                    String headerName = line.substring(0, colon).trim().toLowerCase();
                    String headerVal = line.substring(colon + 1).trim();
                    headers.put(headerName, headerVal);
                }
            }

            if ("/ws".equals(path) && "websocket".equalsIgnoreCase(headers.get("upgrade"))) {
                // WebSocket connections live longer; idle eviction is handled by heartbeat pings
                socket.setSoTimeout(0);
                handleWebSocketUpgrade(socket, headers, out);
                return;
            }

            byte[] bodyBytes = readRequestBody(in, headers, out, "/api/upload".equals(path));
            if (bodyBytes == null) {
                socket.close();
                return;
            }

            handleHttpRequestBytes(method, path, query, headers, bodyBytes, out);
            socket.close();

        } catch (Exception ignored) {
            try {
                socket.close();
            } catch (IOException ignored2) {
            }
        }
    }

    private String readHttpHeaderBlock(InputStream in) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(512);
        int state = 0; // tracks \r\n\r\n
        while (baos.size() < MAX_HEADER_BYTES) {
            int b = in.read();
            if (b == -1) {
                return baos.size() == 0 ? null : baos.toString(StandardCharsets.ISO_8859_1);
            }
            baos.write(b);
            if (state == 0 && b == '\r') state = 1;
            else if (state == 1 && b == '\n') state = 2;
            else if (state == 2 && b == '\r') state = 3;
            else if (state == 3 && b == '\n') break;
            else state = (b == '\r') ? 1 : 0;
        }
        String raw = baos.toString(StandardCharsets.ISO_8859_1);
        if (raw.endsWith("\r\n\r\n")) {
            return raw.substring(0, raw.length() - 4);
        }
        return raw;
    }

    private byte[] readRequestBody(InputStream in, Map<String, String> headers, OutputStream out, boolean isUpload) throws IOException {
        String cl = headers.get("content-length");
        if (cl == null || cl.isEmpty()) {
            return new byte[0];
        }
        long length;
        try {
            length = Long.parseLong(cl.trim());
        } catch (NumberFormatException e) {
            sendJson(out, 400, "Bad Request", "{\"error\":\"Invalid Content-Length\"}");
            return null;
        }
        if (length < 0) {
            sendJson(out, 400, "Bad Request", "{\"error\":\"Invalid Content-Length\"}");
            return null;
        }
        long maxAllowed = isUpload ? FileStore.MAX_UPLOAD_BYTES : 262144L;
        if (length > maxAllowed) {
            String msg = isUpload ? "File exceeds maximum allowed size of 5 MB" : "Request body too large";
            sendJson(out, 413, "Payload Too Large", "{\"error\":" + SimpleJson.quote(msg) + "}");
            return null;
        }
        byte[] buf = new byte[(int) length];
        int offset = 0;
        while (offset < buf.length) {
            int n = in.read(buf, offset, buf.length - offset);
            if (n == -1) {
                throw new EOFException("Unexpected end of request body");
            }
            offset += n;
        }
        return buf;
    }

    private void handleWebSocketUpgrade(Socket socket, Map<String, String> headers, OutputStream out) throws IOException {
        String key = headers.get("sec-websocket-key");
        if (key == null) {
            sendHttpResponse(out, 400, "Bad Request", "text/plain", "Missing Sec-WebSocket-Key".getBytes(StandardCharsets.UTF_8));
            socket.close();
            return;
        }

        String accept = createWebSocketAccept(key);
        String response = "HTTP/1.1 101 Switching Protocols\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Accept: " + accept + "\r\n\r\n";
        out.write(response.getBytes(StandardCharsets.UTF_8));
        out.flush();

        String forwardedFor = headers.get("x-forwarded-for");
        String clientIp = (forwardedFor != null && !forwardedFor.isEmpty())
                ? forwardedFor.split(",", 2)[0].trim()
                : null;

        final WebSocketSession[] sessionRef = new WebSocketSession[1];
        WebSocketSession session = new WebSocketSession(
                socket,
                msg -> handleWebSocketMessage(sessionRef[0], msg),
                closedSession -> messageService.unregisterSession(closedSession),
                activeSession -> messageService.touchSession(activeSession),
                clientIp);
        sessionRef[0] = session;

        messageService.registerSession(session);
        session.startReading();
    }

    void handleWebSocketMessage(String rawJson) {
        handleWebSocketMessage(null, rawJson);
    }

    void handleWebSocketMessage(WebSocketSession session, String rawJson) {
        try {
            Map<String, Object> obj = SimpleJson.parseObject(rawJson);
            String action = SimpleJson.getString(obj, "action");
            if (action == null || action.isEmpty()) {
                action = SimpleJson.getString(obj, "type");
            }
            String op = action != null ? action.toUpperCase() : "SEND_MESSAGE";

            switch (op) {
                case "PING":
                    if (session != null && session.isOpen()) {
                        session.sendText("{\"type\":\"PONG\",\"timestamp\":" + System.currentTimeMillis() + "}");
                    }
                    return;

                case "REGISTER": {
                    String senderId = SimpleJson.getString(obj, "senderId");
                    if (senderId == null) {
                        senderId = SimpleJson.getString(obj, "userId");
                    }
                    String name = SimpleJson.getString(obj, "name");
                    String color = SimpleJson.getString(obj, "color");
                    if (session != null && senderId != null) {
                        messageService.updateClientProfile(session, senderId, name, color, true);
                    }
                    return;
                }

                case "SET_PROFILE": {
                    String senderId = SimpleJson.getString(obj, "senderId");
                    if (senderId == null) {
                        senderId = SimpleJson.getString(obj, "userId");
                    }
                    String name = SimpleJson.getString(obj, "name");
                    String color = SimpleJson.getString(obj, "color");
                    if (session != null && senderId != null) {
                        messageService.updateClientProfile(session, senderId, name, color, false);
                    }
                    return;
                }

                case "TYPING": {
                    String roomId = SimpleJson.getStringOrDefault(obj, "roomId", RoomIds.LOBBY);
                    boolean isTyping = SimpleJson.getBoolean(obj, "isTyping", false);
                    messageService.handleTyping(session, roomId, isTyping);
                    return;
                }

                case "MARK_READ": {
                    String roomId = SimpleJson.getStringOrDefault(obj, "roomId", RoomIds.LOBBY);
                    String userId = session != null ? messageService.getUserRegistry().getUserIdForSession(session) : SimpleJson.getString(obj, "userId");
                    long ts = SimpleJson.getLong(obj, "timestamp", System.currentTimeMillis());
                    if (userId != null) {
                        messageService.markRead(userId, roomId, ts);
                    }
                    return;
                }

                case "SEND_MESSAGE":
                default: {
                    String roomId = SimpleJson.getStringOrDefault(obj, "roomId", RoomIds.LOBBY);
                    String content = SimpleJson.getString(obj, "content");
                    if (content == null) {
                        content = SimpleJson.getString(obj, "text");
                    }
                    Attachment attachment = resolveAttachment(SimpleJson.getObject(obj, "attachment"));
                    if ((content == null || content.trim().isEmpty()) && attachment == null) {
                        return;
                    }
                    String senderId = session != null ? messageService.getUserRegistry().getUserIdForSession(session) : null;
                    if (senderId == null || senderId.isEmpty()) {
                        senderId = SimpleJson.getString(obj, "senderId");
                    }
                    String senderName = SimpleJson.getString(obj, "senderName");
                    String senderColor = SimpleJson.getString(obj, "senderColor");

                    if (senderId != null && !senderId.isEmpty()) {
                        messageService.submitMessageToRoom(roomId, senderId, senderName, senderColor, content != null ? content : "", attachment);
                    } else {
                        messageService.submitMessage(content);
                    }
                    return;
                }
            }
        } catch (Exception e) {
            if (session != null && session.isOpen()) {
                session.sendText("{\"type\":\"ERROR\",\"message\":" + SimpleJson.quote(e.getMessage() != null ? e.getMessage() : "Invalid request") + "}");
            }
        }
    }

    private Attachment resolveAttachment(Map<String, Object> rawAttachment) {
        if (rawAttachment == null) {
            return null;
        }
        String fileId = SimpleJson.getString(rawAttachment, "fileId");
        FileStore store = messageService.getFileStore();
        if (store != null && FileStore.isValidFileId(fileId)) {
            FileStore.StoredFile stored = store.getFile(fileId);
            if (stored != null && !stored.getAttachment().isExpired()) {
                return stored.getAttachment();
            }
            throw new IllegalArgumentException("Attachment not found or has expired");
        }
        return Attachment.fromMap(rawAttachment);
    }

    public static String extractJsonField(String json, String field) {
        if (json == null) {
            return null;
        }
        try {
            Map<String, Object> obj = SimpleJson.parseObject(json);
            return SimpleJson.getString(obj, field);
        } catch (Exception e) {
            return null;
        }
    }

    public static String createWebSocketAccept(String key) {
        try {
            String magic = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            byte[] digest = md.digest((key + magic).getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new RuntimeException(e);
        }
    }

    /**
     * Backward-compatible test entry point.
     */
    void handleHttpRequest(
            String method,
            String path,
            Map<String, String> headers,
            BufferedReader reader,
            OutputStream out) throws IOException {
        int queryIdx = path.indexOf('?');
        String cleanPath = queryIdx != -1 ? path.substring(0, queryIdx) : path;
        String qs = queryIdx != -1 ? path.substring(queryIdx + 1) : "";
        byte[] bodyBytes = new byte[0];
        String cl = headers.get("content-length");
        if (cl != null && reader != null) {
            try {
                int len = Integer.parseInt(cl.trim());
                if (len > 0) {
                    char[] chars = new char[len];
                    int read = reader.read(chars, 0, len);
                    if (read > 0) {
                        bodyBytes = new String(chars, 0, read).getBytes(StandardCharsets.UTF_8);
                    }
                }
            } catch (NumberFormatException ignored) {
            }
        }
        handleHttpRequestBytes(method, cleanPath, parseQueryString(qs), headers, bodyBytes, out);
    }

    void handleHttpRequestBytes(
            String method,
            String path,
            Map<String, String> query,
            Map<String, String> headers,
            byte[] bodyBytes,
            OutputStream out) throws IOException {

        if ("OPTIONS".equalsIgnoreCase(method)) {
            sendHttpResponseWithHeaders(out, 204, "No Content", "text/plain", new byte[0],
                    Map.of("Access-Control-Allow-Methods", "GET, POST, OPTIONS",
                            "Access-Control-Allow-Headers", "Content-Type, X-File-Name, X-File-Mime, X-TTL-Seconds, X-Room-Id"));
            return;
        }

        if ("/".equals(path) || "/index.html".equals(path)) {
            sendHttpResponse(out, 200, "OK", "text/html; charset=UTF-8", loadStaticResource("index.html"));
        } else if ("/styles.css".equals(path)) {
            sendHttpResponse(out, 200, "OK", "text/css; charset=UTF-8", loadStaticResource("styles.css"));
        } else if ("/app.js".equals(path)) {
            sendHttpResponse(out, 200, "OK", "application/javascript; charset=UTF-8", loadStaticResource("app.js"));
        } else if ("/api/status".equals(path)) {
            String status = "{"
                    + "\"status\":\"UP\","
                    + "\"mode\":" + SimpleJson.quote(messageService.isServerMode() ? "server" : "demo") + ","
                    + "\"port\":" + getPort() + ","
                    + "\"connectedClients\":" + messageService.getConnectedClientCount() + ","
                    + "\"onlineUsers\":" + messageService.getUserRegistry().getOnlineUserCount() + ","
                    + "\"totalUsers\":" + messageService.getUserRegistry().getTotalUserCount() + ","
                    + "\"maxUploadBytes\":" + FileStore.MAX_UPLOAD_BYTES
                    + "}";
            sendJson(out, 200, "OK", status);
        } else if ("/api/users".equals(path) && "GET".equalsIgnoreCase(method)) {
            sendJson(out, 200, "OK", messageService.getUserRegistry().buildRosterJson());
        } else if ("/api/messages".equals(path) && "GET".equalsIgnoreCase(method)) {
            handleGetMessages(query, out);
        } else if ("/api/messages".equals(path) && "POST".equalsIgnoreCase(method)) {
            handlePostMessage(bodyBytes, out);
        } else if ("/api/upload".equals(path) && "POST".equalsIgnoreCase(method)) {
            handleUpload(headers, bodyBytes, out);
        } else if (path.startsWith("/api/files/") && "GET".equalsIgnoreCase(method)) {
            String fileId = path.substring("/api/files/".length());
            handleGetFile(fileId, out);
        } else {
            byte[] notFound = "<html><body><h1>404 Not Found</h1></body></html>".getBytes(StandardCharsets.UTF_8);
            sendHttpResponse(out, 404, "Not Found", "text/html; charset=UTF-8", notFound);
        }
    }

    private void handleGetMessages(Map<String, String> query, OutputStream out) throws IOException {
        String rawRoomId = query.getOrDefault("roomId", RoomIds.LOBBY);
        String userId = query.get("userId");
        int limit = 150;
        String limitStr = query.get("limit");
        if (limitStr != null) {
            try {
                limit = Math.max(1, Math.min(500, Integer.parseInt(limitStr)));
            } catch (NumberFormatException ignored) {
            }
        }

        String roomId;
        try {
            roomId = RoomIds.normalize(rawRoomId);
        } catch (IllegalArgumentException e) {
            sendJson(out, 400, "Bad Request", "{\"error\":\"Invalid roomId\"}");
            return;
        }

        if (RoomIds.isDm(roomId) && !RoomIds.canAccessRoom(roomId, userId)) {
            sendJson(out, 403, "Forbidden", "{\"error\":\"Access denied to private DM\"}");
            return;
        }

        List<ApplicationMessage> msgs = messageService.getRoomHistory(roomId, limit);
        StringBuilder sb = new StringBuilder("{\"roomId\":" + SimpleJson.quote(roomId) + ",\"messages\":[");
        for (int i = 0; i < msgs.size(); i++) {
            if (i > 0) {
                sb.append(",");
            }
            sb.append(msgs.get(i).toJson());
        }
        sb.append("]}");
        sendJson(out, 200, "OK", sb.toString());
    }

    private void handlePostMessage(byte[] bodyBytes, OutputStream out) throws IOException {
        String body = new String(bodyBytes, StandardCharsets.UTF_8);
        try {
            Map<String, Object> obj = SimpleJson.parseObject(body);
            String content = SimpleJson.getString(obj, "content");
            String roomId = SimpleJson.getStringOrDefault(obj, "roomId", RoomIds.LOBBY);
            String senderId = SimpleJson.getString(obj, "senderId");
            String senderName = SimpleJson.getString(obj, "senderName");
            String senderColor = SimpleJson.getString(obj, "senderColor");
            Attachment att = resolveAttachment(SimpleJson.getObject(obj, "attachment"));

            if ((content == null || content.trim().isEmpty()) && att == null) {
                sendJson(out, 400, "Bad Request", "{\"error\":\"Empty content\"}");
                return;
            }
            ApplicationMessage msg;
            if (senderId != null && !senderId.isEmpty()) {
                msg = messageService.submitMessageToRoom(roomId, senderId, senderName, senderColor, content != null ? content : "", att);
            } else {
                msg = messageService.submitMessage(content);
            }
            sendJson(out, 200, "OK", "{\"result\":\"accepted\",\"message\":" + msg.toJson() + "}");
        } catch (IllegalArgumentException e) {
            sendJson(out, 400, "Bad Request", "{\"error\":" + SimpleJson.quote(e.getMessage()) + "}");
        } catch (SecurityException e) {
            sendJson(out, 403, "Forbidden", "{\"error\":" + SimpleJson.quote(e.getMessage()) + "}");
        }
    }

    private void handleUpload(Map<String, String> headers, byte[] bodyBytes, OutputStream out) throws IOException {
        FileStore store = messageService.getFileStore();
        if (store == null) {
            sendJson(out, 503, "Service Unavailable", "{\"error\":\"File uploads are not enabled on this server\"}");
            return;
        }
        String rawName = headers.getOrDefault("x-file-name", "upload.bin");
        String decodedName;
        try {
            decodedName = URLDecoder.decode(rawName, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            decodedName = rawName;
        }
        String mime = headers.getOrDefault("x-file-mime", headers.getOrDefault("content-type", "application/octet-stream"));
        int ttlSeconds = 0;
        String ttlHeader = headers.get("x-ttl-seconds");
        if (ttlHeader != null && !ttlHeader.isEmpty()) {
            try {
                ttlSeconds = Integer.parseInt(ttlHeader.trim());
            } catch (NumberFormatException ignored) {
            }
        }
        String roomId = headers.getOrDefault("x-room-id", RoomIds.LOBBY);
        try {
            Attachment attachment = store.saveUpload(bodyBytes, decodedName, mime, ttlSeconds, RoomIds.normalize(roomId));
            sendJson(out, 200, "OK", attachment.toJson());
        } catch (IllegalArgumentException e) {
            sendJson(out, 400, "Bad Request", "{\"error\":" + SimpleJson.quote(e.getMessage()) + "}");
        } catch (SecurityException e) {
            sendJson(out, 403, "Forbidden", "{\"error\":" + SimpleJson.quote(e.getMessage()) + "}");
        }
    }

    private void handleGetFile(String fileId, OutputStream out) throws IOException {
        FileStore store = messageService.getFileStore();
        if (store == null || !FileStore.isValidFileId(fileId)) {
            sendJson(out, 404, "Not Found", "{\"error\":\"File not found\"}");
            return;
        }
        FileStore.StoredFile stored = store.getFile(fileId);
        if (stored == null) {
            sendJson(out, 404, "Not Found", "{\"error\":\"File not found\"}");
            return;
        }
        Attachment att = stored.getAttachment();
        if (att.isExpired()) {
            sendJson(out, 410, "Gone", "{\"error\":\"This ephemeral file has expired and been deleted\"}");
            return;
        }
        byte[] data = store.readFileBytes(stored);
        if (data == null) {
            sendJson(out, 404, "Not Found", "{\"error\":\"File missing on disk\"}");
            return;
        }

        Map<String, String> extraHeaders = new HashMap<>();
        extraHeaders.put("X-Content-Type-Options", "nosniff");
        extraHeaders.put("Cache-Control", att.getTtlSeconds() > 0 ? "no-store" : "private, max-age=86400");
        String safeDispositionName = att.getName().replace("\"", "_").replace("\r", "").replace("\n", "");
        if (att.isImage()) {
            extraHeaders.put("Content-Disposition", "inline; filename=\"" + safeDispositionName + "\"");
        } else {
            extraHeaders.put("Content-Disposition", "attachment; filename=\"" + safeDispositionName + "\"");
        }
        sendHttpResponseWithHeaders(out, 200, "OK", att.getMimeType(), data, extraHeaders);
    }

    private static Map<String, String> parseQueryString(String qs) {
        Map<String, String> map = new HashMap<>();
        if (qs == null || qs.isEmpty()) {
            return map;
        }
        String[] pairs = qs.split("&");
        for (String pair : pairs) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                try {
                    String k = URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8);
                    String v = URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
                    map.put(k, v);
                } catch (IllegalArgumentException ignored) {
                }
            }
        }
        return map;
    }

    private void sendJson(OutputStream out, int code, String statusMessage, String json) throws IOException {
        sendHttpResponse(out, code, statusMessage, "application/json; charset=UTF-8", json.getBytes(StandardCharsets.UTF_8));
    }

    private void sendHttpResponse(
            OutputStream out,
            int statusCode,
            String statusMessage,
            String contentType,
            byte[] body) throws IOException {
        sendHttpResponseWithHeaders(out, statusCode, statusMessage, contentType, body, Map.of());
    }

    private void sendHttpResponseWithHeaders(
            OutputStream out,
            int statusCode,
            String statusMessage,
            String contentType,
            byte[] body,
            Map<String, String> extraHeaders) throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("HTTP/1.1 ").append(statusCode).append(" ").append(statusMessage).append("\r\n");
        sb.append("Content-Type: ").append(contentType).append("\r\n");
        sb.append("Content-Length: ").append(body != null ? body.length : 0).append("\r\n");
        sb.append("Connection: close\r\n");
        sb.append("Access-Control-Allow-Origin: *\r\n");
        for (Map.Entry<String, String> h : extraHeaders.entrySet()) {
            sb.append(h.getKey()).append(": ").append(h.getValue()).append("\r\n");
        }
        sb.append("\r\n");
        out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
        if (body != null && body.length > 0) {
            out.write(body);
        }
        out.flush();
    }

    public byte[] loadStaticResource(String resourceName) throws IOException {
        InputStream is = getClass().getResourceAsStream("/static/" + resourceName);
        if (is != null) {
            try (is) {
                return readAllBytes(is);
            }
        }

        File file = new File("nexus/src/main/resources/static/" + resourceName);
        if (file.exists()) {
            try (FileInputStream fis = new FileInputStream(file)) {
                return readAllBytes(fis);
            }
        }

        File fileDirect = new File("src/main/resources/static/" + resourceName);
        if (fileDirect.exists()) {
            try (FileInputStream fis = new FileInputStream(fileDirect)) {
                return readAllBytes(fis);
            }
        }

        return ("Resource " + resourceName + " not found").getBytes(StandardCharsets.UTF_8);
    }

    private byte[] readAllBytes(InputStream is) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] data = new byte[4096];
        int nRead;
        while ((nRead = is.read(data, 0, data.length)) != -1) {
            buffer.write(data, 0, nRead);
        }
        return buffer.toByteArray();
    }

    public int getPort() {
        return serverSocket != null ? serverSocket.getLocalPort() : port;
    }

    public boolean isRunning() {
        return running;
    }

    public synchronized void stop() {
        running = false;
        if (serverSocket != null && !serverSocket.isClosed()) {
            try {
                serverSocket.close();
            } catch (IOException ignored) {
            }
        }
        if (connectionPool != null) {
            connectionPool.shutdownNow();
        }
    }
}
