package com._P_Doodle.Backend.Service;

import com._P_Doodle.Backend.Repository.RoomRepository;
import org.springframework.stereotype.Component;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * In-memory cache of room membership (roomCode -> member user ids).
 *
 * Membership is checked on every draw event and every room-topic SUBSCRIBE, so
 * hitting the database each time made the DB pool the throughput ceiling. A
 * room's membership changes only on join/leave/expiry, so it is cached here and
 * invalidated explicitly by RoomService (and, across instances, by the Redis
 * room-status subscriber). The TTL is a safety net for any change that is not
 * broadcast, e.g. the cleanup of an expired, never-joined room.
 *
 * A lookup that misses the cached member set falls through to the database
 * before rejecting, so a stale entry can never deny a user who just joined;
 * only negative answers cost a query, and those are rare (they are rejections).
 */
@Component
public class RoomMembershipCache {

    private static final long TTL_NANOS = TimeUnit.SECONDS.toNanos(30);
    private static final int SWEEP_THRESHOLD = 10_000;

    private final RoomRepository roomRepository;
    private final Map<String, Entry> entries = new ConcurrentHashMap<>();

    public RoomMembershipCache(RoomRepository roomRepository) {
        this.roomRepository = roomRepository;
    }

    /**
     * @throws IllegalArgumentException if userId is not a UUID
     */
    public boolean isMember(String roomCode, String userId) {
        String normalizedUser = UUID.fromString(userId).toString();

        Entry entry = entries.get(roomCode);
        if (entry != null && !entry.isExpired() && entry.members.contains(normalizedUser)) {
            return true;
        }

        Entry fresh = load(roomCode);
        if (fresh == null) {
            entries.remove(roomCode);
            return false;
        }
        if (entries.size() >= SWEEP_THRESHOLD) {
            entries.values().removeIf(Entry::isExpired);
        }
        entries.put(roomCode, fresh);
        return fresh.members.contains(normalizedUser);
    }

    public void invalidate(String roomCode) {
        if (roomCode != null) {
            entries.remove(roomCode);
        }
    }

    private Entry load(String roomCode) {
        return roomRepository.findByRoomCode(roomCode)
                .map(room -> {
                    Set<String> members = new HashSet<>(2);
                    // A member who removed the room from their list no longer has access to it.
                    if (room.getUser1Id() != null && !Boolean.TRUE.equals(room.getUser1Removed())) members.add(room.getUser1Id().toString());
                    if (room.getUser2Id() != null && !Boolean.TRUE.equals(room.getUser2Removed())) members.add(room.getUser2Id().toString());
                    return new Entry(Set.copyOf(members), System.nanoTime() + TTL_NANOS);
                })
                .orElse(null);
    }

    private record Entry(Set<String> members, long expiresAtNanos) {
        boolean isExpired() {
            return System.nanoTime() - expiresAtNanos > 0;
        }
    }
}
