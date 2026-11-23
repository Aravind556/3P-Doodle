package com._P_Doodle.Backend.Service;

import com._P_Doodle.Backend.Api.ApiException;
import com._P_Doodle.Backend.Model.Room;
import com._P_Doodle.Backend.Model.User;
import com._P_Doodle.Backend.Repository.RoomRepository;
import com._P_Doodle.Backend.Repository.UserRepository;
import com._P_Doodle.Backend.Repository.WhiteboardSnapshotRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class RoomServiceTest {

    private static final String ME = "11111111-1111-1111-1111-111111111111";
    private static final String PARTNER = "22222222-2222-2222-2222-222222222222";
    private static final String CODE = "ABCDEF";

    @Mock RoomRepository rooms;
    @Mock UserRepository users;
    @Mock WhiteboardSnapshotRepository snapshots;
    @Mock RoomRealtimeBroadcaster broadcaster;
    @Mock RoomMembershipCache cache;
    @Mock WhiteboardStateService whiteboard;
    @Mock RoomPresenceTracker presence;

    private RoomService service;

    @BeforeEach
    void setUp() {
        service = new RoomService(rooms, users, snapshots, broadcaster, cache, whiteboard, presence, 5);
        when(users.findByIdForUpdate(any())).thenAnswer(inv -> Optional.of(user(inv.getArgument(0))));
        when(users.findById(any())).thenAnswer(inv -> Optional.of(user(inv.getArgument(0))));
        when(rooms.findSavedRooms(any())).thenReturn(List.of());
    }

    private static User user(String id) {
        User u = new User();
        u.setId(id);
        u.setName("name-" + id.substring(0, 4));
        return u;
    }

    private static Room room(String owner, String partner, LocalDateTime created) {
        Room r = new Room();
        r.setRoomCode(CODE);
        r.setUser1Id(UUID.fromString(owner));
        if (partner != null) {
            r.setUser2Id(UUID.fromString(partner));
            r.setIsLocked(true);
        }
        r.setCreatedAt(created);
        return r;
    }

    @Test
    void createIsRefusedAtTheLimit() {
        when(rooms.countSavedRooms(UUID.fromString(ME))).thenReturn(5L);
        ApiException e = assertThrows(ApiException.class, () -> service.createRoom(ME));
        assertEquals("ROOM_LIMIT", e.getCode());
        assertEquals(409, e.getStatus().value());
        verify(rooms, never()).save(any());
    }

    @Test
    void createWorksBelowTheLimitAndLocksTheUserFirst() {
        when(rooms.countSavedRooms(UUID.fromString(ME))).thenReturn(4L);
        RoomService.RoomSummary s = service.createRoom(ME);
        assertEquals("WAITING", s.status());
        assertTrue(RoomService.isValidCode(s.code()));
        verify(users).findByIdForUpdate(ME);
        verify(rooms).save(any(Room.class));
    }

    @Test
    void joinIsRefusedAtTheLimit() {
        when(rooms.findByRoomCodeForUpdate(CODE)).thenReturn(Optional.of(room(PARTNER, null, LocalDateTime.now())));
        when(rooms.countSavedRooms(UUID.fromString(ME))).thenReturn(5L);
        assertEquals("ROOM_LIMIT", assertThrows(ApiException.class, () -> service.joinRoom(ME, CODE)).getCode());
    }

    @Test
    void joinReportsMissingFullAndExpiredRooms() {
        when(rooms.findByRoomCodeForUpdate(CODE)).thenReturn(Optional.empty());
        assertEquals("ROOM_NOT_FOUND", assertThrows(ApiException.class, () -> service.joinRoom(ME, CODE)).getCode());

        when(rooms.findByRoomCodeForUpdate(CODE)).thenReturn(Optional.of(room(PARTNER, "33333333-3333-3333-3333-333333333333", LocalDateTime.now())));
        assertEquals("ROOM_FULL", assertThrows(ApiException.class, () -> service.joinRoom(ME, CODE)).getCode());

        when(rooms.findByRoomCodeForUpdate(CODE)).thenReturn(Optional.of(room(PARTNER, null, LocalDateTime.now().minusMinutes(11))));
        assertEquals("ROOM_EXPIRED", assertThrows(ApiException.class, () -> service.joinRoom(ME, CODE)).getCode());

        assertEquals("INVALID_CODE", assertThrows(ApiException.class, () -> service.joinRoom(ME, "bad")).getCode());
    }

    @Test
    void joiningARoomIAmAlreadyInJustReopensIt() {
        when(rooms.findByRoomCodeForUpdate(CODE)).thenReturn(Optional.of(room(PARTNER, ME, LocalDateTime.now())));
        RoomService.RoomSummary s = service.joinRoom(ME, CODE);
        assertEquals("PAIRED", s.status());
        verify(rooms, never()).countSavedRooms(any());
        verify(rooms, never()).save(any());
    }

    @Test
    void joiningPairsAndBroadcasts() {
        Room r = room(PARTNER, null, LocalDateTime.now());
        when(rooms.findByRoomCodeForUpdate(CODE)).thenReturn(Optional.of(r));
        when(rooms.countSavedRooms(UUID.fromString(ME))).thenReturn(1L);

        assertEquals("PAIRED", service.joinRoom(ME, CODE).status());
        assertEquals(UUID.fromString(ME), r.getUser2Id());
        verify(cache).invalidate(CODE);
        verify(broadcaster).broadcast(eq(CODE), any());
    }

    @Test
    void deleteKeepsTheRoomForThePartner() {
        Room r = room(ME, PARTNER, LocalDateTime.now());
        when(rooms.findByRoomCodeForUpdate(CODE)).thenReturn(Optional.of(r));

        service.deleteRoom(ME, CODE);

        assertFalse(r.isActiveMember(UUID.fromString(ME)));
        assertTrue(r.isActiveMember(UUID.fromString(PARTNER)));
        verify(rooms).save(r);
        verify(rooms, never()).delete(any());
        verify(snapshots, never()).deleteByRoomCode(any());
        verify(whiteboard, never()).discardRoom(any());
        verify(cache).invalidate(CODE);
    }

    @Test
    void deleteByTheLastMemberDeletesRoomBoardAndMemory() {
        Room r = room(ME, PARTNER, LocalDateTime.now());
        r.setUser2Removed(true); // partner already removed it
        when(rooms.findByRoomCodeForUpdate(CODE)).thenReturn(Optional.of(r));

        service.deleteRoom(ME, CODE);

        verify(snapshots).deleteByRoomCode(CODE);
        verify(rooms).delete(r);
        verify(whiteboard).discardRoom(CODE);
        verify(presence).forget(CODE);
    }

    @Test
    void aRemovedMemberCanNoLongerSeeOrDeleteTheRoom() {
        Room r = room(ME, PARTNER, LocalDateTime.now());
        r.setUser1Removed(true);
        when(rooms.findByRoomCode(CODE)).thenReturn(Optional.of(r));
        when(rooms.findByRoomCodeForUpdate(CODE)).thenReturn(Optional.of(r));

        assertEquals("ROOM_NOT_FOUND", assertThrows(ApiException.class, () -> service.getRoom(ME, CODE)).getCode());
        assertEquals("ROOM_NOT_FOUND", assertThrows(ApiException.class, () -> service.deleteRoom(ME, CODE)).getCode());
    }

    @Test
    void rejoiningARoomIRemovedNeedsAFreeSlot() {
        Room r = room(ME, PARTNER, LocalDateTime.now());
        r.setUser1Removed(true);
        when(rooms.findByRoomCodeForUpdate(CODE)).thenReturn(Optional.of(r));
        when(rooms.countSavedRooms(UUID.fromString(ME))).thenReturn(5L);
        assertEquals("ROOM_LIMIT", assertThrows(ApiException.class, () -> service.joinRoom(ME, CODE)).getCode());

        when(rooms.countSavedRooms(UUID.fromString(ME))).thenReturn(2L);
        service.joinRoom(ME, CODE);
        assertTrue(r.isActiveMember(UUID.fromString(ME)));
    }

    @Test
    void expiredNeverJoinedRoomsAreCleanedUpAndFreeTheirSlot() {
        Room expired = room(ME, null, LocalDateTime.now().minusMinutes(30));
        when(rooms.findSavedRooms(UUID.fromString(ME))).thenReturn(List.of(expired));

        service.listRooms(ME);

        verify(rooms).delete(expired);
        verify(snapshots).deleteByRoomCode(CODE);
    }
}
