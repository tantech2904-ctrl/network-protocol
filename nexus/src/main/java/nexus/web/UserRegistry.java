package nexus.web;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Tracks all known users (online and offline with lastSeen timestamps) across multiple tabs per device.
 */
public class UserRegistry {
    private final DataStore dataStore;
    private final Map<String, ClientProfile> users = new ConcurrentHashMap<>();
    private final Map<String, Set<WebSocketSession>> userSessions = new ConcurrentHashMap<>();
    private final Map<WebSocketSession, String> sessionUsers = new ConcurrentHashMap<>();

    public UserRegistry(DataStore dataStore) {
        this.dataStore = dataStore;
        if (this.dataStore != null) {
            Map<String, ClientProfile> loaded = dataStore.loadUsers();
            users.putAll(loaded);
        }
    }

    public ClientProfile registerOrUpdate(WebSocketSession session, String rawUserId, String name, String color) {
        String userId = RoomIds.sanitizeUserId(rawUserId);
        if (userId == null) {
            return null;
        }

        if (session != null) {
            String previousUserId = sessionUsers.put(session, userId);
            if (previousUserId != null && !previousUserId.equals(userId)) {
                detachSessionFromUser(session, previousUserId);
            }
            userSessions.computeIfAbsent(userId, k -> ConcurrentHashMap.newKeySet()).add(session);
        }

        ClientProfile profile = users.compute(userId, (id, existing) -> {
            if (existing == null) {
                return new ClientProfile(id, name, color, System.currentTimeMillis(), session != null);
            }
            if (name != null && !name.trim().isEmpty()) {
                existing.setName(name);
            }
            if (color != null && !color.trim().isEmpty()) {
                existing.setColor(color);
            }
            if (session != null) {
                existing.setOnline(true);
            } else {
                existing.touch();
            }
            return existing;
        });

        persist();
        return profile;
    }

    public boolean unregisterSession(WebSocketSession session) {
        if (session == null) {
            return false;
        }
        String userId = sessionUsers.remove(session);
        if (userId == null) {
            return false;
        }
        return detachSessionFromUser(session, userId);
    }

    private boolean detachSessionFromUser(WebSocketSession session, String userId) {
        Set<WebSocketSession> set = userSessions.get(userId);
        if (set != null) {
            set.remove(session);
            if (set.isEmpty()) {
                userSessions.remove(userId);
                ClientProfile profile = users.get(userId);
                if (profile != null) {
                    profile.setOnline(false);
                    persist();
                    return true;
                }
            }
        }
        return false;
    }

    public void touchSession(WebSocketSession session) {
        String userId = sessionUsers.get(session);
        if (userId != null) {
            ClientProfile profile = users.get(userId);
            if (profile != null) {
                profile.touch();
            }
        }
    }

    public String getUserIdForSession(WebSocketSession session) {
        return session != null ? sessionUsers.get(session) : null;
    }

    public Set<WebSocketSession> getSessionsForUser(String userId) {
        Set<WebSocketSession> set = userSessions.get(userId);
        if (set == null) {
            return Set.of();
        }
        return set;
    }

    public ClientProfile getUser(String userId) {
        return userId != null ? users.get(userId) : null;
    }

    public boolean isOnline(String userId) {
        ClientProfile profile = users.get(userId);
        return profile != null && profile.isOnline();
    }

    public int getOnlineUserCount() {
        int count = 0;
        for (ClientProfile p : users.values()) {
            if (p.isOnline()) {
                count++;
            }
        }
        return count;
    }

    public int getTotalUserCount() {
        return users.size();
    }

    public List<ClientProfile> getAllUsersSorted() {
        List<ClientProfile> list = new ArrayList<>(users.values());
        list.sort(Comparator
                .comparing(ClientProfile::isOnline).reversed()
                .thenComparing(ClientProfile::getLastSeen, Comparator.reverseOrder())
                .thenComparing(ClientProfile::getName, String.CASE_INSENSITIVE_ORDER));
        return list;
    }

    public String buildRosterJson() {
        StringBuilder sb = new StringBuilder("{\"type\":\"ROSTER_UPDATED\",\"peers\":[");
        List<ClientProfile> sorted = getAllUsersSorted();
        for (int i = 0; i < sorted.size(); i++) {
            if (i > 0) {
                sb.append(",");
            }
            sb.append(sorted.get(i).toJson());
        }
        sb.append("],\"onlineCount\":").append(getOnlineUserCount())
                .append(",\"totalCount\":").append(getTotalUserCount())
                .append("}");
        return sb.toString();
    }

    private void persist() {
        if (dataStore != null) {
            dataStore.saveUsers(users.values());
        }
    }
}
