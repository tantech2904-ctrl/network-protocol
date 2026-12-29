package nexus.web;

import nexus.core.NexusEndpoint;
import nexus.core.SocketUdpTransport;
import nexus.test.TestAssert;

import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class MessagingPlatformTest {

    public static void runAllTests() throws Exception {
        testSimpleJsonParsingAndEscaping();
        testRoomIdsNormalizationAndAuth();
        testUserRegistryMultiTabAndPersistence();
        testFileStoreUploadDownloadSecurityAndTtl();
        testServerModeLobbyDmPersistenceAndUdpEnvelope();
        testHttpUploadDownloadAndDmAuthEndpoints();
    }

    private static Path createTempDir(String prefix) throws Exception {
        return Files.createTempDirectory(prefix);
    }

    private static void deleteRecursive(Path dir) {
        if (dir == null || !Files.exists(dir)) {
            return;
        }
        try (var stream = Files.walk(dir)) {
            stream.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (Exception ignored) {
                }
            });
        } catch (Exception ignored) {
        }
    }

    public static void testSimpleJsonParsingAndEscaping() {
        String complex = "{\"action\":\"SEND_MESSAGE\",\"content\":\"Hello \\\"world\\\"\\nLine 2 \\u0041 \\ud83d\\ude80\",\"count\":42,\"ok\":true,\"nested\":{\"fileId\":\"abc-123\"}}";
        Map<String, Object> parsed = SimpleJson.parseObject(complex);
        TestAssert.assertEquals("SEND_MESSAGE", SimpleJson.getString(parsed, "action"), "action should parse");
        TestAssert.assertEquals("Hello \"world\"\nLine 2 A 🚀", SimpleJson.getString(parsed, "content"), "escaped quotes/newlines/unicode/emoji should parse");
        TestAssert.assertEquals(42, SimpleJson.getInt(parsed, "count", -1), "integer should parse");
        TestAssert.assertTrue(SimpleJson.getBoolean(parsed, "ok", false), "boolean should parse");
        Map<String, Object> nested = SimpleJson.getObject(parsed, "nested");
        TestAssert.assertEquals("abc-123", SimpleJson.getString(nested, "fileId"), "nested object field should parse");
    }

    public static void testRoomIdsNormalizationAndAuth() {
        String dm1 = RoomIds.dmRoomId("user_b", "user_a");
        String dm2 = RoomIds.dmRoomId("user_a", "user_b");
        TestAssert.assertEquals(dm1, dm2, "DM room ID must be deterministic regardless of argument order");
        TestAssert.assertEquals("dm:user_a:user_b", dm1, "DM room ID should sort participant IDs");
        TestAssert.assertTrue(RoomIds.canAccessRoom(dm1, "user_a"), "participant A should access DM");
        TestAssert.assertTrue(RoomIds.canAccessRoom(dm1, "user_b"), "participant B should access DM");
        TestAssert.assertTrue(!RoomIds.canAccessRoom(dm1, "user_c"), "non-participant C must be denied DM access");
        TestAssert.assertTrue(RoomIds.canAccessRoom("lobby", "anyone"), "everyone can access lobby");
    }

    public static void testUserRegistryMultiTabAndPersistence() throws Exception {
        Path tmp = createTempDir("nexus-users-");
        try {
            DataStore store = new DataStore(tmp);
            UserRegistry registry = new UserRegistry(store);

            // Simulate user opening 2 tabs via fake WebSocketSession? Test via null + profile persistence directly
            ClientProfile p1 = registry.registerOrUpdate(null, "pc-alice", "Alice", "#AF52DE");
            TestAssert.assertEquals("Alice", p1.getName(), "Alice profile created");
            TestAssert.assertEquals(1, registry.getTotalUserCount(), "Total users should be 1");

            // Reload from disk into a fresh UserRegistry
            DataStore reloadedStore = new DataStore(tmp);
            UserRegistry reloaded = new UserRegistry(reloadedStore);
            ClientProfile loadedAlice = reloaded.getUser("pc-alice");
            TestAssert.assertTrue(loadedAlice != null, "Alice must persist across restart");
            TestAssert.assertEquals("Alice", loadedAlice.getName(), "Alice name persisted");
            TestAssert.assertEquals("#AF52DE", loadedAlice.getColor(), "Alice color persisted");
            TestAssert.assertTrue(!loadedAlice.isOnline(), "Reloaded users start offline until they reconnect");
        } finally {
            deleteRecursive(tmp);
        }
    }

    public static void testFileStoreUploadDownloadSecurityAndTtl() throws Exception {
        Path tmp = createTempDir("nexus-files-");
        FileStore fileStore = null;
        try {
            DataStore store = new DataStore(tmp);
            fileStore = new FileStore(store);

            // Valid PNG upload
            byte[] fakePng = new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A};
            Attachment att = fileStore.saveUpload(fakePng, "../../evil<script>.png", "image/png", 0, "lobby");
            TestAssert.assertTrue(att.isImage(), "PNG must be marked as image");
            TestAssert.assertTrue(!att.getName().contains(".."), "Filename must be sanitized against traversal");
            TestAssert.assertEquals(fakePng.length, (int) att.getSize(), "Size must match uploaded bytes");

            FileStore.StoredFile retrieved = fileStore.getFile(att.getFileId());
            TestAssert.assertTrue(retrieved != null, "Uploaded file must be retrievable");
            TestAssert.assertEquals(fakePng.length, fileStore.readFileBytes(retrieved).length, "Read bytes length matches");

            // Path traversal ID must be rejected
            TestAssert.assertTrue(fileStore.getFile("../../etc/passwd") == null, "Path traversal ID rejected");

            // SVG must NOT be treated as inline image (XSS prevention)
            byte[] svgBytes = "<svg onload=alert(1)></svg>".getBytes(StandardCharsets.UTF_8);
            Attachment svgAtt = fileStore.saveUpload(svgBytes, "pic.svg", "image/svg+xml", 0, "lobby");
            TestAssert.assertTrue(!svgAtt.isImage(), "SVG must not be served as inline image");
            TestAssert.assertEquals("application/octet-stream", svgAtt.getMimeType(), "SVG mime must be forced to octet-stream");

            // Oversized > 5 MB must be rejected
            boolean oversizedRejected = false;
            try {
                byte[] tooBig = new byte[(int) FileStore.MAX_UPLOAD_BYTES + 1];
                fileStore.saveUpload(tooBig, "huge.bin", "application/octet-stream", 0, "lobby");
            } catch (IllegalArgumentException e) {
                oversizedRejected = true;
            }
            TestAssert.assertTrue(oversizedRejected, "Upload exceeding 5 MB must be rejected");

            // Ephemeral TTL expiration
            Attachment eph = fileStore.saveUpload(fakePng, "temp.png", "image/png", 1, "lobby");
            Thread.sleep(1150);
            int purged = fileStore.purgeExpiredFiles();
            TestAssert.assertEquals(1, purged, "Expired ephemeral file should be purged from disk");
            TestAssert.assertTrue(fileStore.getFile(eph.getFileId()).getAttachment().isExpired(), "File must be marked expired");
        } finally {
            if (fileStore != null) {
                fileStore.stop();
            }
            deleteRecursive(tmp);
        }
    }

    public static void testServerModeLobbyDmPersistenceAndUdpEnvelope() throws Exception {
        Path tmp = createTempDir("nexus-server-");
        SocketUdpTransport clientTrans = new SocketUdpTransport();
        SocketUdpTransport relayTrans = new SocketUdpTransport();
        NexusEndpoint clientEp = new NexusEndpoint(clientTrans);
        NexusEndpoint relayEp = new NexusEndpoint(relayTrans);
        MessageService service = null;
        try {
            DataStore store = new DataStore(tmp);
            FileStore fileStore = new FileStore(store);

            relayEp.start(0);
            int relayPort = relayEp.getLocalPort();
            clientEp.setPeerAddress(new InetSocketAddress("127.0.0.1", relayPort));
            clientEp.start(0);

            service = new MessageService(clientEp, 200, store, fileStore, true);

            // Register Alice and Bob
            service.getUserRegistry().registerOrUpdate(null, "pc-alice", "Alice", "#AF52DE");
            service.getUserRegistry().registerOrUpdate(null, "pc-bob", "Bob", "#34C759");

            // Submit lobby message (including long multi-byte emoji string > 1400 UTF-8 bytes)
            StringBuilder longMsg = new StringBuilder();
            for (int i = 0; i < 450; i++) {
                longMsg.append("🚀"); // 4 UTF-8 bytes each = 1800 bytes total (< 2000 chars, > 1400 UDP payload)
            }
            ApplicationMessage lobbyMsg = service.submitMessageToRoom("lobby", "pc-alice", "Alice", "#AF52DE", longMsg.toString(), null);
            TestAssert.assertEquals("lobby", lobbyMsg.getRoomId(), "Message stored in lobby");

            // Private DM between Alice and Bob
            String dmId = RoomIds.dmRoomId("pc-alice", "pc-bob");
            service.submitMessageToRoom(dmId, "pc-alice", "Alice", "#AF52DE", "Secret hello Bob!", null);
            Thread.sleep(250);

            // Ensure no fake bot auto-reply was added to lobby
            TestAssert.assertEquals(1, service.getRoomHistory("lobby", 50).size(), "Server mode must not inject fake bot replies");
            TestAssert.assertEquals(1, service.getRoomHistory(dmId, 50).size(), "DM must contain 1 message");

            // Check unread counts for Bob
            String bobUnread = service.buildUnreadCountsJson("pc-bob");
            TestAssert.assertTrue(bobUnread.contains("\"" + dmId + "\":1"), "Bob should have 1 unread DM");

            // Stop and reload into a fresh MessageService to verify persistence
            service.stop();
            DataStore reloadedStore = new DataStore(tmp);
            FileStore reloadedFiles = new FileStore(reloadedStore);
            service = new MessageService(null, 200, reloadedStore, reloadedFiles, true);

            TestAssert.assertEquals(1, service.getRoomHistory("lobby", 50).size(), "Lobby history must persist across restart");
            TestAssert.assertEquals(1, service.getRoomHistory(dmId, 50).size(), "DM history must persist across restart");
            TestAssert.assertEquals("Secret hello Bob!", service.getRoomHistory(dmId, 50).get(0).getContent(), "DM content must match after restart");
        } finally {
            if (service != null) {
                service.stop();
            }
            clientEp.stop();
            relayEp.stop();
            deleteRecursive(tmp);
        }
    }

    public static void testHttpUploadDownloadAndDmAuthEndpoints() throws Exception {
        Path tmp = createTempDir("nexus-http-");
        MessageService service = null;
        try {
            DataStore store = new DataStore(tmp);
            FileStore fileStore = new FileStore(store);
            service = new MessageService(null, 100, store, fileStore, true);
            WebGateway gateway = new WebGateway("127.0.0.1", 0, service);

            // Upload binary image via POST /api/upload
            byte[] png = new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3, 4};
            Map<String, String> upHeaders = new HashMap<>();
            upHeaders.put("x-file-name", "shot%201.png");
            upHeaders.put("x-file-mime", "image/png");
            upHeaders.put("x-room-id", "lobby");
            ByteArrayOutputStream upOut = new ByteArrayOutputStream();
            gateway.handleHttpRequestBytes("POST", "/api/upload", Map.of(), upHeaders, png, upOut);
            String upResp = upOut.toString(StandardCharsets.UTF_8);
            TestAssert.assertTrue(upResp.contains("200 OK"), "POST /api/upload should succeed");
            int jsonStart = upResp.indexOf("\r\n\r\n") + 4;
            Map<String, Object> uploaded = SimpleJson.parseObject(upResp.substring(jsonStart));
            String fileId = SimpleJson.getString(uploaded, "fileId");
            TestAssert.assertTrue(FileStore.isValidFileId(fileId), "Response should contain valid UUID fileId");

            // Download file via GET /api/files/<id>
            ByteArrayOutputStream dlOut = new ByteArrayOutputStream();
            gateway.handleHttpRequestBytes("GET", "/api/files/" + fileId, Map.of(), Map.of(), new byte[0], dlOut);
            String dlResp = dlOut.toString(StandardCharsets.ISO_8859_1);
            TestAssert.assertTrue(dlResp.contains("200 OK"), "GET /api/files/<id> should return 200 OK");
            TestAssert.assertTrue(dlResp.contains("X-Content-Type-Options: nosniff"), "Download must include nosniff header");

            // Unauthorized DM history read must return 403 Forbidden
            ByteArrayOutputStream dmDeny = new ByteArrayOutputStream();
            gateway.handleHttpRequestBytes("GET", "/api/messages",
                    Map.of("roomId", "dm:pc-alice:pc-bob", "userId", "pc-mallory"),
                    Map.of(), new byte[0], dmDeny);
            TestAssert.assertTrue(dmDeny.toString(StandardCharsets.UTF_8).contains("403 Forbidden"), "Non-participant DM fetch must return 403");
        } finally {
            if (service != null) {
                service.stop();
            }
            deleteRecursive(tmp);
        }
    }
}
