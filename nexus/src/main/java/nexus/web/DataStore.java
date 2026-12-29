package nexus.web;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Zero-dependency disk persistence for users, room message logs (NDJSON), and read markers.
 */
public class DataStore {
    private final Path rootDir;
    private final Path usersFile;
    private final Path readStateFile;
    private final Path messagesDir;
    private final Path uploadsDir;
    private final Path filesMetaFile;
    private final Object usersLock = new Object();
    private final Object readStateLock = new Object();
    private final Object filesMetaLock = new Object();
    private final Map<String, Object> roomLocks = new ConcurrentHashMap<>();

    public DataStore(Path rootDir) throws IOException {
        this.rootDir = rootDir;
        this.messagesDir = rootDir.resolve("messages");
        this.uploadsDir = rootDir.resolve("uploads");
        this.usersFile = rootDir.resolve("users.json");
        this.readStateFile = rootDir.resolve("read_state.json");
        this.filesMetaFile = rootDir.resolve("files.json");

        Files.createDirectories(rootDir);
        Files.createDirectories(messagesDir);
        Files.createDirectories(uploadsDir);
    }

    public Path getRootDir() {
        return rootDir;
    }

    public Path getUploadsDir() {
        return uploadsDir;
    }

    public Map<String, ClientProfile> loadUsers() {
        Map<String, ClientProfile> result = new LinkedHashMap<>();
        synchronized (usersLock) {
            if (!Files.exists(usersFile)) {
                return result;
            }
            try {
                String raw = Files.readString(usersFile, StandardCharsets.UTF_8).trim();
                if (raw.isEmpty()) {
                    return result;
                }
                List<Object> arr = SimpleJson.parseArray(raw);
                for (Object item : arr) {
                    if (item instanceof Map) {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> m = (Map<String, Object>) item;
                        String id = RoomIds.sanitizeUserId(SimpleJson.getString(m, "id"));
                        if (id == null) {
                            continue;
                        }
                        String name = SimpleJson.getStringOrDefault(m, "name", "Guest");
                        String color = SimpleJson.getStringOrDefault(m, "color", "#007AFF");
                        long lastSeen = SimpleJson.getLong(m, "lastSeen", System.currentTimeMillis());
                        result.put(id, new ClientProfile(id, name, color, lastSeen, false));
                    }
                }
            } catch (Exception ignored) {
            }
        }
        return result;
    }

    public void saveUsers(Collection<ClientProfile> users) {
        synchronized (usersLock) {
            StringBuilder sb = new StringBuilder("[");
            boolean first = true;
            for (ClientProfile p : users) {
                if (!first) {
                    sb.append(",");
                }
                first = false;
                sb.append("{\"id\":").append(SimpleJson.quote(p.getId()))
                        .append(",\"name\":").append(SimpleJson.quote(p.getName()))
                        .append(",\"color\":").append(SimpleJson.quote(p.getColor()))
                        .append(",\"lastSeen\":").append(p.getLastSeen())
                        .append("}");
            }
            sb.append("]");
            atomicWrite(usersFile, sb.toString());
        }
    }

    public void appendMessage(ApplicationMessage message) {
        String storageKey = RoomIds.toStorageKey(message.getRoomId());
        Path logFile = messagesDir.resolve(storageKey + ".ndjson");
        Object lock = roomLocks.computeIfAbsent(storageKey, k -> new Object());
        synchronized (lock) {
            try (BufferedWriter writer = Files.newBufferedWriter(
                    logFile,
                    StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND)) {
                writer.write(message.toJson());
                writer.newLine();
            } catch (IOException ignored) {
            }
        }
    }

    public List<ApplicationMessage> loadMessages(String roomId, int maxCount) {
        String storageKey = RoomIds.toStorageKey(roomId);
        Path logFile = messagesDir.resolve(storageKey + ".ndjson");
        Object lock = roomLocks.computeIfAbsent(storageKey, k -> new Object());
        List<ApplicationMessage> messages = new ArrayList<>();
        synchronized (lock) {
            if (!Files.exists(logFile)) {
                return messages;
            }
            try (BufferedReader reader = Files.newBufferedReader(logFile, StandardCharsets.UTF_8)) {
                String line;
                while ((line = reader.readLine()) != null) {
                    String trimmed = line.trim();
                    if (trimmed.isEmpty()) {
                        continue;
                    }
                    try {
                        Map<String, Object> map = SimpleJson.parseObject(trimmed);
                        ApplicationMessage msg = ApplicationMessage.fromMap(map);
                        if (msg != null) {
                            messages.add(msg);
                            if (maxCount > 0 && messages.size() > maxCount) {
                                messages.remove(0);
                            }
                        }
                    } catch (Exception ignored) {
                    }
                }
            } catch (IOException ignored) {
            }
        }
        return messages;
    }

    public void rewriteRoomMessages(String roomId, List<ApplicationMessage> messages) {
        String storageKey = RoomIds.toStorageKey(roomId);
        Path logFile = messagesDir.resolve(storageKey + ".ndjson");
        Object lock = roomLocks.computeIfAbsent(storageKey, k -> new Object());
        synchronized (lock) {
            StringBuilder sb = new StringBuilder();
            for (ApplicationMessage msg : messages) {
                sb.append(msg.toJson()).append("\n");
            }
            atomicWrite(logFile, sb.toString());
        }
    }

    public void clearRoomMessages(String roomId) {
        String storageKey = RoomIds.toStorageKey(roomId);
        Path logFile = messagesDir.resolve(storageKey + ".ndjson");
        Object lock = roomLocks.computeIfAbsent(storageKey, k -> new Object());
        synchronized (lock) {
            try {
                Files.deleteIfExists(logFile);
            } catch (IOException ignored) {
            }
        }
    }

    public List<String> listStoredRoomIds() {
        List<String> rooms = new ArrayList<>();
        File[] files = messagesDir.toFile().listFiles((dir, name) -> name.endsWith(".ndjson"));
        if (files == null) {
            return rooms;
        }
        for (File file : files) {
            String name = file.getName();
            String key = name.substring(0, name.length() - ".ndjson".length());
            if (RoomIds.LOBBY.equals(key)) {
                rooms.add(RoomIds.LOBBY);
            } else if (key.startsWith("dm_")) {
                String rest = key.substring(3);
                int idx = rest.indexOf('_');
                // Recover roomId from first line of file when user IDs may contain underscores
                List<ApplicationMessage> sample = loadFirstMessage(file.toPath());
                if (!sample.isEmpty()) {
                    rooms.add(sample.get(0).getRoomId());
                } else if (idx > 0) {
                    rooms.add(RoomIds.DM_PREFIX + rest.substring(0, idx) + ":" + rest.substring(idx + 1));
                }
            }
        }
        return rooms;
    }

    private List<ApplicationMessage> loadFirstMessage(Path file) {
        List<ApplicationMessage> list = new ArrayList<>(1);
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line = reader.readLine();
            if (line != null && !line.trim().isEmpty()) {
                ApplicationMessage msg = ApplicationMessage.fromMap(SimpleJson.parseObject(line.trim()));
                if (msg != null) {
                    list.add(msg);
                }
            }
        } catch (Exception ignored) {
        }
        return list;
    }

    public Map<String, Map<String, Long>> loadReadState() {
        Map<String, Map<String, Long>> result = new ConcurrentHashMap<>();
        synchronized (readStateLock) {
            if (!Files.exists(readStateFile)) {
                return result;
            }
            try {
                String raw = Files.readString(readStateFile, StandardCharsets.UTF_8).trim();
                if (raw.isEmpty()) {
                    return result;
                }
                Map<String, Object> outer = SimpleJson.parseObject(raw);
                for (Map.Entry<String, Object> entry : outer.entrySet()) {
                    if (entry.getValue() instanceof Map) {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> inner = (Map<String, Object>) entry.getValue();
                        Map<String, Long> roomTimes = new ConcurrentHashMap<>();
                        for (Map.Entry<String, Object> rEntry : inner.entrySet()) {
                            if (rEntry.getValue() instanceof Number) {
                                roomTimes.put(rEntry.getKey(), ((Number) rEntry.getValue()).longValue());
                            }
                        }
                        result.put(entry.getKey(), roomTimes);
                    }
                }
            } catch (Exception ignored) {
            }
        }
        return result;
    }

    public void saveReadState(Map<String, Map<String, Long>> readState) {
        synchronized (readStateLock) {
            StringBuilder sb = new StringBuilder("{");
            boolean firstUser = true;
            for (Map.Entry<String, Map<String, Long>> uEntry : readState.entrySet()) {
                if (!firstUser) {
                    sb.append(",");
                }
                firstUser = false;
                sb.append(SimpleJson.quote(uEntry.getKey())).append(":{");
                boolean firstRoom = true;
                for (Map.Entry<String, Long> rEntry : uEntry.getValue().entrySet()) {
                    if (!firstRoom) {
                        sb.append(",");
                    }
                    firstRoom = false;
                    sb.append(SimpleJson.quote(rEntry.getKey())).append(":").append(rEntry.getValue());
                }
                sb.append("}");
            }
            sb.append("}");
            atomicWrite(readStateFile, sb.toString());
        }
    }

    public List<Map<String, Object>> loadFileMetadata() {
        List<Map<String, Object>> result = new ArrayList<>();
        synchronized (filesMetaLock) {
            if (!Files.exists(filesMetaFile)) {
                return result;
            }
            try {
                String raw = Files.readString(filesMetaFile, StandardCharsets.UTF_8).trim();
                if (raw.isEmpty()) {
                    return result;
                }
                List<Object> arr = SimpleJson.parseArray(raw);
                for (Object item : arr) {
                    if (item instanceof Map) {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> m = (Map<String, Object>) item;
                        result.add(m);
                    }
                }
            } catch (Exception ignored) {
            }
        }
        return result;
    }

    public void saveFileMetadata(String jsonArray) {
        synchronized (filesMetaLock) {
            atomicWrite(filesMetaFile, jsonArray);
        }
    }

    private void atomicWrite(Path target, String content) {
        Path tmp = target.resolveSibling(target.getFileName().toString() + ".tmp");
        try {
            Files.writeString(tmp, content, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
            try {
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException ignored) {
        }
    }
}
