package com._P_Doodle.Backend.Service;

import com._P_Doodle.Backend.Model.Room;
import com._P_Doodle.Backend.Repository.RoomRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RoomMembershipCacheTest {

    private static final String ROOM = "ABC123";
    private static final String USER1 = "11111111-1111-1111-1111-111111111111";
    private static final String USER2 = "22222222-2222-2222-2222-222222222222";

    @Mock
    private RoomRepository roomRepository;

    private Room room(String user1, String user2) {
        Room r = new Room();
        r.setRoomCode(ROOM);
        r.setUser1Id(UUID.fromString(user1));
        r.setUser2Id(user2 == null ? null : UUID.fromString(user2));
        return r;
    }

    @Test
    void cachesPositiveLookups() {
        when(roomRepository.findByRoomCode(ROOM)).thenReturn(Optional.of(room(USER1, USER2)));
        RoomMembershipCache cache = new RoomMembershipCache(roomRepository);

        for (int i = 0; i < 100; i++) {
            assertTrue(cache.isMember(ROOM, USER1));
            assertTrue(cache.isMember(ROOM, USER2));
        }
        verify(roomRepository, times(1)).findByRoomCode(ROOM);
    }

    @Test
    void staleEntryDoesNotRejectNewlyJoinedUser() {
        when(roomRepository.findByRoomCode(ROOM))
                .thenReturn(Optional.of(room(USER1, null)))
                .thenReturn(Optional.of(room(USER1, USER2)));
        RoomMembershipCache cache = new RoomMembershipCache(roomRepository);

        assertTrue(cache.isMember(ROOM, USER1));
        // No invalidation yet: the miss must fall through to the DB.
        assertTrue(cache.isMember(ROOM, USER2));
    }

    @Test
    void invalidateDropsMembersOfDeletedRoom() {
        when(roomRepository.findByRoomCode(ROOM))
                .thenReturn(Optional.of(room(USER1, USER2)))
                .thenReturn(Optional.empty());
        RoomMembershipCache cache = new RoomMembershipCache(roomRepository);

        assertTrue(cache.isMember(ROOM, USER1));
        cache.invalidate(ROOM);
        assertFalse(cache.isMember(ROOM, USER1));
    }

    @Test
    void rejectsMalformedUserId() {
        RoomMembershipCache cache = new RoomMembershipCache(roomRepository);
        assertThrows(IllegalArgumentException.class, () -> cache.isMember(ROOM, "not-a-uuid"));
    }
}
