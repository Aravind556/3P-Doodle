package com._P_Doodle.Backend.Service;

import com._P_Doodle.Backend.Api.ApiException;
import com._P_Doodle.Backend.Model.Room;
import com._P_Doodle.Backend.Model.RoomStatusEvent;
import com._P_Doodle.Backend.Model.User;
import com._P_Doodle.Backend.Repository.RoomRepository;
import com._P_Doodle.Backend.Repository.UserRepository;
import com._P_Doodle.Backend.Repository.WhiteboardSnapshotRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Saved rooms. A user keeps up to {@code app.rooms.max-saved} rooms (created or joined) and can
 * reopen any of them later. Deleting removes the room from that user's list only; the room and
 * its board are deleted from the database once no member has it any more.
 */
@Service
public class RoomService {

    private static final Logger log = LoggerFactory.getLogger(RoomService.class);
    private static final String CODE_CHARS = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"; // no 0/O, 1/I
    private static final int CODE_LENGTH = 6;
    static final long JOIN_WINDOW_MINUTES = 10;
    // SecureRandom, not Math.random: a room code is a join credential, so it must not be predictable.
    private static final SecureRandom RANDOM = new SecureRandom();

    public record RoomSummary(
            String code,
            String status,          // WAITING (no partner yet) or PAIRED
            String partner,
            String partnerEmail,
            boolean partnerLeft,    // the partner removed this room from their list
            boolean owner,          // true for the member who created it
            long createdAt,         // epoch millis
            Long joinExpiresAt) {   // epoch millis, WAITING rooms only
    }

    public record RoomList(List<RoomSummary> rooms, int max) {}

    private final RoomRepository roomRepository;
    private final UserRepository userRepository;
    private final WhiteboardSnapshotRepository snapshotRepository;
    private final RoomRealtimeBroadcaster roomRealtimeBroadcaster;
    private final RoomMembershipCache membershipCache;
    private final WhiteboardStateService whiteboardStateService;
    private final RoomPresenceTracker presenceTracker;
    private final int maxSavedRooms;

    public RoomService(RoomRepository roomRepository, UserRepository userRepository,
                       WhiteboardSnapshotRepository snapshotRepository,
                       RoomRealtimeBroadcaster roomRealtimeBroadcaster,
                       RoomMembershipCache membershipCache,
                       WhiteboardStateService whiteboardStateService,
                       RoomPresenceTracker presenceTracker,
                       @Value("${app.rooms.max-saved:5}") int maxSavedRooms) {
        this.roomRepository = roomRepository;
        this.userRepository = userRepository;
        this.snapshotRepository = snapshotRepository;
        this.roomRealtimeBroadcaster = roomRealtimeBroadcaster;
        this.membershipCache = membershipCache;
        this.whiteboardStateService = whiteboardStateService;
        this.presenceTracker = presenceTracker;
        this.maxSavedRooms = maxSavedRooms;
    }

    public static boolean isValidCode(String code) {
        if (code == null || code.length() != CODE_LENGTH) return false;
        for (char c : code.toCharArray()) {
            if (CODE_CHARS.indexOf(c) < 0) return false;
        }
        return true;
    }

    // ---------- queries ----------

    @Transactional
    public RoomList listRooms(String userId) {
        UUID user = UUID.fromString(userId);
        deleteExpiredWaitingRooms(user);
        List<RoomSummary> rooms = roomRepository.findSavedRooms(user).stream()
                .map(r -> summarize(r, user))
                .toList();
        return new RoomList(rooms, maxSavedRooms);
    }

    @Transactional
    public RoomSummary getRoom(String userId, String code) {
        UUID user = UUID.fromString(userId);
        deleteExpiredWaitingRooms(user);
        Room room = findActiveRoom(code, user, false);
        return summarize(room, user);
    }

    // ---------- create / join ----------

    @Transactional
    public RoomSummary createRoom(String userId) {
        UUID user = UUID.fromString(userId);
        lockUser(userId);
        deleteExpiredWaitingRooms(user);
        requireFreeSlot(user, "create a new room");

        String code;
        do {
            code = generateRoomCode();
        } while (roomRepository.existsByRoomCode(code));

        Room room = new Room();
        room.setRoomCode(code);
        room.setUser1Id(user);
        room.setIsLocked(false);
        room.setCreatedAt(LocalDateTime.now());
        roomRepository.save(room);
        log.info("createRoom: user {} created room {}", userId, code);
        return summarize(room, user);
    }

    @Transactional
    public RoomSummary joinRoom(String userId, String code) {
        UUID user = UUID.fromString(userId);
        if (!isValidCode(code)) {
            throw ApiException.badRequest("INVALID_CODE", "Room codes are 6 letters and numbers.");
        }
        lockUser(userId);
        Room room = roomRepository.findByRoomCodeForUpdate(code)
                .orElseThrow(() -> ApiException.notFound("ROOM_NOT_FOUND", "No room with that code. Check the code and try again."));

        if (room.isActiveMember(user)) {
            return summarize(room, user); // already in my list: just reopen it
        }
        if (room.isMember(user)) {
            // I removed it earlier but my partner kept it: rejoining takes a slot again.
            requireFreeSlot(user, "rejoin this room");
            room.setRemoved(user, false);
            roomRepository.save(room);
            afterCommit(() -> membershipCache.invalidate(code));
            return summarize(room, user);
        }
        if (room.getUser2Id() != null) {
            throw ApiException.conflict("ROOM_FULL", "This room already has two members.");
        }
        if (isExpired(room)) {
            throw ApiException.gone("ROOM_EXPIRED", "This room code has expired. Ask your friend for a new one.");
        }
        requireFreeSlot(user, "join another room");

        room.setUser2Id(user);
        room.setIsLocked(true);
        roomRepository.save(room);
        log.info("joinRoom: user {} joined room {}", userId, code);

        String joinerName = userRepository.findById(userId).map(User::getName).orElse("Your partner");
        String joinerEmail = userRepository.findById(userId).map(User::getEmail).orElse("");
        afterCommit(() -> {
            membershipCache.invalidate(code);
            broadcast(code, "PAIRED", joinerName, joinerEmail, "Partner joined room");
        });
        return summarize(room, user);
    }

    // ---------- delete ----------

    /**
     * Removes the room from this user's list. If no member has it any more, the room, its saved
     * board and its in-memory state are deleted.
     */
    @Transactional
    public void deleteRoom(String userId, String code) {
        UUID user = UUID.fromString(userId);
        Room room = findActiveRoom(code, user, true);
        room.setRemoved(user, true);

        if (room.activeMemberCount() == 0) {
            deleteCompletely(room);
            log.info("deleteRoom: user {} deleted room {} (no members left)", userId, code);
        } else {
            roomRepository.save(room);
            log.info("deleteRoom: user {} removed room {} from their list (partner keeps it)", userId, code);
            afterCommit(() -> {
                membershipCache.invalidate(code);
                broadcast(code, "PARTNER_LEFT", null, null, "Your partner removed this room from their list.");
            });
        }
    }

    // ---------- helpers ----------

    private void deleteCompletely(Room room) {
        String code = room.getRoomCode();
        snapshotRepository.deleteByRoomCode(code);
        roomRepository.delete(room);
        afterCommit(() -> {
            whiteboardStateService.discardRoom(code);
            presenceTracker.forget(code);
            membershipCache.invalidate(code);
            broadcast(code, "NO_ROOM", null, null, "Room deleted");
        });
    }

    /** A never-joined room past its join window only holds a slot, so it is cleaned up. */
    private void deleteExpiredWaitingRooms(UUID user) {
        for (Room room : roomRepository.findSavedRooms(user)) {
            if (user.equals(room.getUser1Id()) && isExpired(room)) {
                log.info("Deleting expired, never-joined room {}", room.getRoomCode());
                deleteCompletely(room);
            }
        }
    }

    private Room findActiveRoom(String code, UUID user, boolean forUpdate) {
        if (!isValidCode(code)) {
            throw ApiException.notFound("ROOM_NOT_FOUND", "This room doesn't exist or you are no longer a member.");
        }
        Optional<Room> room = forUpdate ? roomRepository.findByRoomCodeForUpdate(code) : roomRepository.findByRoomCode(code);
        return room.filter(r -> r.isActiveMember(user))
                .orElseThrow(() -> ApiException.notFound("ROOM_NOT_FOUND", "This room doesn't exist or you are no longer a member."));
    }

    private void requireFreeSlot(UUID user, String action) {
        if (roomRepository.countSavedRooms(user) >= maxSavedRooms) {
            throw ApiException.conflict("ROOM_LIMIT", "You already have " + maxSavedRooms
                    + " saved rooms. Delete one to " + action + ".");
        }
    }

    private void lockUser(String userId) {
        userRepository.findByIdForUpdate(userId)
                .orElseThrow(() -> ApiException.notFound("USER_NOT_FOUND", "Your account was not found. Please sign in again."));
    }

    private boolean isExpired(Room room) {
        return room.getUser2Id() == null
                && room.getCreatedAt().plusMinutes(JOIN_WINDOW_MINUTES).isBefore(LocalDateTime.now());
    }

    private RoomSummary summarize(Room room, UUID user) {
        UUID partnerId = room.partnerOf(user);
        String partner = null;
        String partnerEmail = null;
        if (partnerId != null) {
            Optional<User> p = userRepository.findById(partnerId.toString());
            partner = p.map(User::getName).orElse("Partner");
            partnerEmail = p.map(User::getEmail).orElse("");
        }
        long created = toMillis(room.getCreatedAt());
        boolean waiting = room.getUser2Id() == null;
        return new RoomSummary(
                room.getRoomCode(),
                waiting ? "WAITING" : "PAIRED",
                partner,
                partnerEmail,
                partnerId != null && room.partnerRemoved(user),
                user.equals(room.getUser1Id()),
                created,
                waiting ? created + JOIN_WINDOW_MINUTES * 60_000 : null);
    }

    private static long toMillis(LocalDateTime t) {
        return t.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
    }

    private String generateRoomCode() {
        StringBuilder code = new StringBuilder(CODE_LENGTH);
        for (int i = 0; i < CODE_LENGTH; i++) {
            code.append(CODE_CHARS.charAt(RANDOM.nextInt(CODE_CHARS.length())));
        }
        return code.toString();
    }

    private void broadcast(String code, String status, String partner, String partnerEmail, String message) {
        // A realtime notification failure must never undo a committed change.
        try {
            roomRealtimeBroadcaster.broadcast(code, new RoomStatusEvent(code, status, partner, partnerEmail, message));
        } catch (Exception e) {
            log.warn("Failed to publish {} room status for room {}: {}", status, code, e.getMessage());
        }
    }

    /** Runs after the transaction commits (or immediately outside one), so side effects never precede a rollback. */
    private static void afterCommit(Runnable action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    action.run();
                }
            });
        } else {
            action.run();
        }
    }
}
