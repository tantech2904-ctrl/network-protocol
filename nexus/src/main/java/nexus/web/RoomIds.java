package nexus.web;

import java.util.regex.Pattern;

/**
 * Helpers for normalizing and authorizing global lobby and deterministic 1-on-1 DM room IDs.
 */
public final class RoomIds {
    public static final String LOBBY = "lobby";
    public static final String DM_PREFIX = "dm:";
    private static final Pattern SAFE_ID_PATTERN = Pattern.compile("^[a-zA-Z0-9_-]{1,64}$");

    private RoomIds() {
    }

    public static String sanitizeUserId(String userId) {
        if (userId == null) {
            return null;
        }
        String trimmed = userId.trim();
        if (trimmed.isEmpty() || !SAFE_ID_PATTERN.matcher(trimmed).matches()) {
            return null;
        }
        return trimmed;
    }

    public static String dmRoomId(String userA, String userB) {
        String a = sanitizeUserId(userA);
        String b = sanitizeUserId(userB);
        if (a == null || b == null) {
            throw new IllegalArgumentException("Invalid user IDs for DM room");
        }
        if (a.compareTo(b) <= 0) {
            return DM_PREFIX + a + ":" + b;
        }
        return DM_PREFIX + b + ":" + a;
    }

    public static boolean isLobby(String roomId) {
        return roomId == null || roomId.isEmpty() || LOBBY.equals(roomId);
    }

    public static boolean isDm(String roomId) {
        return roomId != null && roomId.startsWith(DM_PREFIX);
    }

    public static String normalize(String roomId) {
        if (isLobby(roomId)) {
            return LOBBY;
        }
        String[] participants = getDmParticipants(roomId);
        if (participants == null) {
            throw new IllegalArgumentException("Invalid roomId: " + roomId);
        }
        return dmRoomId(participants[0], participants[1]);
    }

    public static String[] getDmParticipants(String roomId) {
        if (!isDm(roomId)) {
            return null;
        }
        String rest = roomId.substring(DM_PREFIX.length());
        String[] parts = rest.split(":", -1);
        if (parts.length != 2) {
            return null;
        }
        String a = sanitizeUserId(parts[0]);
        String b = sanitizeUserId(parts[1]);
        if (a == null || b == null) {
            return null;
        }
        return new String[]{a, b};
    }

    public static boolean canAccessRoom(String roomId, String userId) {
        if (isLobby(roomId)) {
            return true;
        }
        if (userId == null || userId.isEmpty()) {
            return false;
        }
        String[] participants = getDmParticipants(roomId);
        if (participants == null) {
            return false;
        }
        return userId.equals(participants[0]) || userId.equals(participants[1]);
    }

    public static String toStorageKey(String roomId) {
        String normalized = normalize(roomId);
        if (LOBBY.equals(normalized)) {
            return LOBBY;
        }
        String[] participants = getDmParticipants(normalized);
        return "dm_" + participants[0] + "_" + participants[1];
    }
}
