package nexus.web;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * Disk-backed store for real image and file uploads (up to 5 MB) with optional ephemeral TTL expiry.
 */
public class FileStore {
    public static final long MAX_UPLOAD_BYTES = 5L * 1024L * 1024L; // 5 MB
    private static final Pattern UUID_PATTERN = Pattern.compile(
            "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");
    private static final Set<String> SAFE_INLINE_IMAGE_MIMES = Set.of(
            "image/png", "image/jpeg", "image/jpg", "image/webp", "image/gif");

    public static class StoredFile {
        private final Attachment attachment;
        private final String storedFilename;
        private final String roomId;

        public StoredFile(Attachment attachment, String storedFilename, String roomId) {
            this.attachment = attachment;
            this.storedFilename = storedFilename;
            this.roomId = roomId;
        }

        public Attachment getAttachment() {
            return attachment;
        }

        public String getStoredFilename() {
            return storedFilename;
        }

        public String getRoomId() {
            return roomId;
        }
    }

    private final DataStore dataStore;
    private final Path uploadsDir;
    private final Map<String, StoredFile> files = new ConcurrentHashMap<>();
    private final ScheduledExecutorService cleanupScheduler;
    private volatile Consumer<String> onExpiredListener;

    public FileStore(DataStore dataStore) throws IOException {
        this.dataStore = dataStore;
        this.uploadsDir = dataStore.getUploadsDir();
        Files.createDirectories(uploadsDir);
        loadMetadata();
        this.cleanupScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "Nexus-FileStore-Cleanup");
            t.setDaemon(true);
            return t;
        });
        this.cleanupScheduler.scheduleAtFixedRate(this::purgeExpiredFiles, 10, 10, TimeUnit.SECONDS);
    }

    public void setOnExpiredListener(Consumer<String> listener) {
        this.onExpiredListener = listener;
    }

    public Attachment saveUpload(byte[] bytes, String originalName, String rawMime, int ttlSeconds, String roomId) throws IOException {
        if (bytes == null || bytes.length == 0) {
            throw new IllegalArgumentException("Empty file upload");
        }
        if (bytes.length > MAX_UPLOAD_BYTES) {
            throw new IllegalArgumentException("File exceeds maximum allowed size of 5 MB");
        }

        String safeName = sanitizeFilename(originalName);
        String mime = normalizeMimeType(rawMime, safeName);
        boolean isImage = SAFE_INLINE_IMAGE_MIMES.contains(mime);
        if ("image/jpg".equals(mime)) {
            mime = "image/jpeg";
        }
        // Never serve SVG inline to avoid script execution XSS
        if ("image/svg+xml".equalsIgnoreCase(mime)) {
            isImage = false;
            mime = "application/octet-stream";
        }

        int clampedTtl = isImage && ttlSeconds > 0 ? Math.min(ttlSeconds, 86400) : 0;
        long expiresAt = clampedTtl > 0 ? System.currentTimeMillis() + (clampedTtl * 1000L) : 0L;

        String fileId = UUID.randomUUID().toString();
        String ext = extractSafeExtension(safeName, mime);
        String storedFilename = fileId + ext;

        Path dest = uploadsDir.resolve(storedFilename).normalize();
        if (!dest.startsWith(uploadsDir.normalize())) {
            throw new SecurityException("Invalid file destination");
        }
        Files.write(dest, bytes);

        String url = "/api/files/" + fileId;
        Attachment attachment = new Attachment(
                fileId, url, safeName, mime, bytes.length, isImage, clampedTtl, expiresAt, false);
        files.put(fileId, new StoredFile(attachment, storedFilename, roomId != null ? roomId : RoomIds.LOBBY));
        persistMetadata();
        return attachment;
    }

    public StoredFile getFile(String fileId) {
        if (!isValidFileId(fileId)) {
            return null;
        }
        StoredFile stored = files.get(fileId);
        if (stored == null) {
            return null;
        }
        if (stored.getAttachment().isExpired()) {
            expireSingleFile(fileId, stored);
            return stored;
        }
        return stored;
    }

    public byte[] readFileBytes(StoredFile stored) throws IOException {
        if (stored == null || stored.getAttachment().isExpired()) {
            return null;
        }
        Path target = uploadsDir.resolve(stored.getStoredFilename()).normalize();
        if (!target.startsWith(uploadsDir.normalize()) || !Files.exists(target)) {
            return null;
        }
        return Files.readAllBytes(target);
    }

    public int purgeExpiredFiles() {
        int purged = 0;
        for (Map.Entry<String, StoredFile> entry : files.entrySet()) {
            StoredFile stored = entry.getValue();
            Attachment att = stored.getAttachment();
            if (!att.isExpired()) {
                continue;
            }
            if (expireSingleFile(entry.getKey(), stored)) {
                purged++;
            }
        }
        return purged;
    }

    private boolean expireSingleFile(String fileId, StoredFile stored) {
        boolean hadFile = false;
        Path target = uploadsDir.resolve(stored.getStoredFilename()).normalize();
        if (target.startsWith(uploadsDir.normalize())) {
            try {
                hadFile = Files.deleteIfExists(target);
            } catch (IOException ignored) {
            }
        }
        if (!stored.getAttachment().isExpired()) {
            stored.getAttachment().markExpired();
            persistMetadata();
        } else {
            stored.getAttachment().markExpired();
            if (hadFile) {
                persistMetadata();
            }
        }
        if (hadFile && onExpiredListener != null) {
            onExpiredListener.accept(fileId);
        }
        return hadFile;
    }

    public void stop() {
        cleanupScheduler.shutdownNow();
    }

    public static boolean isValidFileId(String fileId) {
        return fileId != null && UUID_PATTERN.matcher(fileId).matches();
    }

    public static String sanitizeFilename(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return "file";
        }
        String base = raw.replace('\\', '/');
        int slash = base.lastIndexOf('/');
        if (slash != -1) {
            base = base.substring(slash + 1);
        }
        String cleaned = base.replaceAll("[^a-zA-Z0-9._ -]", "_").trim();
        while (cleaned.contains("..")) {
            cleaned = cleaned.replace("..", ".");
        }
        if (cleaned.isEmpty()) {
            return "file";
        }
        if (cleaned.length() > 100) {
            cleaned = cleaned.substring(cleaned.length() - 100);
        }
        return cleaned;
    }

    private static String normalizeMimeType(String rawMime, String filename) {
        if (rawMime != null && !rawMime.trim().isEmpty()) {
            String base = rawMime.split(";", 2)[0].trim().toLowerCase();
            if (base.contains("/")) {
                return base;
            }
        }
        String lower = filename.toLowerCase();
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg";
        if (lower.endsWith(".gif")) return "image/gif";
        if (lower.endsWith(".webp")) return "image/webp";
        if (lower.endsWith(".pdf")) return "application/pdf";
        if (lower.endsWith(".txt") || lower.endsWith(".md") || lower.endsWith(".log")) return "text/plain";
        if (lower.endsWith(".json")) return "application/json";
        if (lower.endsWith(".csv")) return "text/csv";
        if (lower.endsWith(".zip")) return "application/zip";
        return "application/octet-stream";
    }

    private static String extractSafeExtension(String filename, String mime) {
        int dot = filename.lastIndexOf('.');
        if (dot > 0 && dot < filename.length() - 1) {
            String ext = filename.substring(dot).toLowerCase().replaceAll("[^.a-z0-9]", "");
            if (ext.length() >= 2 && ext.length() <= 10) {
                return ext;
            }
        }
        switch (mime) {
            case "image/png": return ".png";
            case "image/jpeg": return ".jpg";
            case "image/gif": return ".gif";
            case "image/webp": return ".webp";
            case "application/pdf": return ".pdf";
            case "text/plain": return ".txt";
            case "application/zip": return ".zip";
            default: return ".bin";
        }
    }

    private void loadMetadata() {
        List<Map<String, Object>> list = dataStore.loadFileMetadata();
        for (Map<String, Object> m : list) {
            String fileId = SimpleJson.getString(m, "fileId");
            String storedFilename = SimpleJson.getString(m, "storedFilename");
            String roomId = SimpleJson.getStringOrDefault(m, "roomId", RoomIds.LOBBY);
            Attachment att = Attachment.fromMap(m);
            if (att != null && isValidFileId(fileId) && storedFilename != null && !storedFilename.contains("/") && !storedFilename.contains("\\")) {
                files.put(fileId, new StoredFile(att, storedFilename, roomId));
            }
        }
    }

    private void persistMetadata() {
        StringBuilder sb = new StringBuilder("[");
        boolean first = true;
        for (StoredFile sf : files.values()) {
            if (!first) {
                sb.append(",");
            }
            first = false;
            Attachment a = sf.getAttachment();
            sb.append("{\"fileId\":").append(SimpleJson.quote(a.getFileId()))
                    .append(",\"url\":").append(SimpleJson.quote(a.getUrl()))
                    .append(",\"name\":").append(SimpleJson.quote(a.getName()))
                    .append(",\"mimeType\":").append(SimpleJson.quote(a.getMimeType()))
                    .append(",\"size\":").append(a.getSize())
                    .append(",\"isImage\":").append(a.isImage())
                    .append(",\"ttlSeconds\":").append(a.getTtlSeconds())
                    .append(",\"expiresAt\":").append(a.getExpiresAt())
                    .append(",\"expired\":").append(a.isExpired())
                    .append(",\"storedFilename\":").append(SimpleJson.quote(sf.getStoredFilename()))
                    .append(",\"roomId\":").append(SimpleJson.quote(sf.getRoomId()))
                    .append("}");
        }
        sb.append("]");
        dataStore.saveFileMetadata(sb.toString());
    }
}
