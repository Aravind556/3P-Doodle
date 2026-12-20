package com._P_Doodle.Backend.Service;

import com._P_Doodle.Backend.Model.DrawEvent;
import com._P_Doodle.Backend.Model.Room;
import com._P_Doodle.Backend.Model.SnapshotMessage;
import com._P_Doodle.Backend.Model.StrokePoint;
import com._P_Doodle.Backend.Model.StrokeSnapshot;
import com._P_Doodle.Backend.Model.WhiteboardSnapshot;
import com._P_Doodle.Backend.Model.WhiteboardStateResponse;
import com._P_Doodle.Backend.Repository.RoomRepository;
import com._P_Doodle.Backend.Repository.WhiteboardSnapshotRepository;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.amqp.AmqpConnectException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.ArgumentMatchers.anyLong;

@ExtendWith(MockitoExtension.class)
class WhiteboardStateServiceTest {

    @Mock
    private RoomRepository roomRepository;

    @Mock
    private WhiteboardSnapshotRepository snapshotRepository;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private WhiteboardStateService whiteboardStateService;

    private final String roomCode = "ABC123";
    private final String userId = "11111111-1111-1111-1111-111111111111";
    private final String otherUserId = "22222222-2222-2222-2222-222222222222";

    @BeforeEach
    void setUp() {
        // Direct executor: snapshots are persisted synchronously so tests can verify them.
        whiteboardStateService = new WhiteboardStateService(
                new RoomMembershipCache(roomRepository), roomRepository, snapshotRepository, objectMapper, Runnable::run);

        Room room = new Room();
        room.setRoomCode(roomCode);
        room.setUser1Id(UUID.fromString(userId));
        room.setUser2Id(UUID.fromString(otherUserId));

        lenient().when(roomRepository.findByRoomCode(roomCode)).thenReturn(Optional.of(room));
        // Not every test reaches the snapshot lookup (e.g. tests that fail room
        // membership validation before state loading happens), so this stub is
        // lenient to avoid Mockito's strict "unnecessary stubbing" check.
        lenient().when(snapshotRepository.findByRoomCode(roomCode)).thenReturn(Optional.empty());
        // Snapshots are only inserted for rooms that still exist.
        lenient().when(roomRepository.existsByRoomCode(roomCode)).thenReturn(true);
    }

    @Test
    void shouldPersistCompletedStrokeOnEnd() throws Exception {
        whiteboardStateService.applyEvent(drawEvent("START", userId, 10.0, 10.0, "stroke-1"));
        DrawEvent endEvent = whiteboardStateService.applyEvent(drawEvent("END", userId, 20.0, 20.0, "stroke-1"));

        assertEquals(2L, endEvent.getVersion());

        ArgumentCaptor<WhiteboardSnapshot> captor = ArgumentCaptor.forClass(WhiteboardSnapshot.class);
        verify(snapshotRepository).save(captor.capture());

        WhiteboardSnapshot snapshot = captor.getValue();
        assertEquals(roomCode, snapshot.getRoomCode());
        assertEquals(2L, snapshot.getVersion());

        List<StrokeSnapshot> strokes = objectMapper.readValue(snapshot.getSnapshotJson(), new TypeReference<List<StrokeSnapshot>>() {});
        assertEquals(1, strokes.size());
        assertEquals("stroke-1", strokes.get(0).getStrokeId());
        assertEquals(2, strokes.get(0).getPoints().size());
    }

    @Test
    void shouldUndoOnlyUsersOwnStroke() {
        whiteboardStateService.applyEvent(drawEvent("START", userId, 1.0, 1.0, "mine"));
        whiteboardStateService.applyEvent(drawEvent("END", userId, 2.0, 2.0, "mine"));

        whiteboardStateService.applyEvent(drawEvent("START", otherUserId, 5.0, 5.0, "theirs"));
        whiteboardStateService.applyEvent(drawEvent("END", otherUserId, 6.0, 6.0, "theirs"));

        DrawEvent undo = new DrawEvent();
        undo.setRoomCode(roomCode);
        undo.setUserId(userId);
        undo.setEventType("UNDO");
        whiteboardStateService.applyEvent(undo);

        WhiteboardStateResponse state = whiteboardStateService.getState(roomCode, userId);
        assertEquals(1, state.getStrokes().size());
        assertEquals("theirs", state.getStrokes().get(0).getStrokeId());
    }

    @Test
    void shouldCoalesceQueuedSnapshotsIntoLatestState() throws Exception {
        List<Runnable> queued = new ArrayList<>();
        WhiteboardStateService service = new WhiteboardStateService(
                new RoomMembershipCache(roomRepository), roomRepository, snapshotRepository, objectMapper, queued::add);

        service.applyEvent(drawEvent("START", userId, 1.0, 1.0, "s1"));
        service.applyEvent(drawEvent("END", userId, 2.0, 2.0, "s1"));
        service.applyEvent(drawEvent("START", userId, 3.0, 3.0, "s2"));
        service.applyEvent(drawEvent("END", userId, 4.0, 4.0, "s2"));

        // Two END events while the writer had not yet run: one task, one save.
        assertEquals(1, queued.size());
        verify(snapshotRepository, never()).save(any());
        queued.get(0).run();

        ArgumentCaptor<WhiteboardSnapshot> captor = ArgumentCaptor.forClass(WhiteboardSnapshot.class);
        verify(snapshotRepository, times(1)).save(captor.capture());
        assertEquals(4L, captor.getValue().getVersion());
        List<StrokeSnapshot> strokes = objectMapper.readValue(captor.getValue().getSnapshotJson(), new TypeReference<List<StrokeSnapshot>>() {});
        assertEquals(2, strokes.size());
    }

    @Test
    void shouldPublishToRabbitInsteadOfSavingWhenEnabled() {
        SnapshotPublisher publisher = mock(SnapshotPublisher.class);
        whiteboardStateService.setSnapshotPublisher(publisher);

        whiteboardStateService.applyEvent(drawEvent("START", userId, 1.0, 1.0, "s1"));
        whiteboardStateService.applyEvent(drawEvent("END", userId, 2.0, 2.0, "s1"));

        ArgumentCaptor<SnapshotMessage> captor = ArgumentCaptor.forClass(SnapshotMessage.class);
        verify(publisher).publish(captor.capture());
        assertEquals(roomCode, captor.getValue().roomCode());
        assertEquals(2L, captor.getValue().version());
        verify(snapshotRepository, never()).save(any());
    }

    @Test
    void shouldFallBackToDirectSaveWhenRabbitIsDown() {
        SnapshotPublisher publisher = mock(SnapshotPublisher.class);
        doThrow(new AmqpConnectException(new java.net.ConnectException("refused"))).when(publisher).publish(any());
        whiteboardStateService.setSnapshotPublisher(publisher);

        whiteboardStateService.applyEvent(drawEvent("START", userId, 1.0, 1.0, "s1"));
        whiteboardStateService.applyEvent(drawEvent("END", userId, 2.0, 2.0, "s1"));

        verify(snapshotRepository).save(any());
    }

    @Test
    void shouldSkipStaleSnapshot() {
        when(snapshotRepository.updateIfNewer(eq(roomCode), eq(3L), anyString(), any())).thenReturn(0);
        when(snapshotRepository.existsByRoomCode(roomCode)).thenReturn(true);

        whiteboardStateService.saveSnapshotIfNewer(new SnapshotMessage(roomCode, 3L, "[]"));

        verify(snapshotRepository, never()).save(any());
    }

    @Test
    void shouldUpdateExistingSnapshotAtomically() {
        when(snapshotRepository.updateIfNewer(eq(roomCode), eq(5L), anyString(), any())).thenReturn(1);

        whiteboardStateService.saveSnapshotIfNewer(new SnapshotMessage(roomCode, 5L, "[]"));

        verify(snapshotRepository, never()).existsByRoomCode(any());
        verify(snapshotRepository, never()).save(any());
    }

    @Test
    void shouldHandleEndWithOnlyBatchPointsAndNoStart() {
        DrawEvent end = drawEvent("END", userId, 0, 0, "orphan");
        end.setX(null);
        end.setY(null);
        end.setPoints(List.of(new StrokePoint(5.0, 5.0), new StrokePoint(6.0, 6.0)));

        whiteboardStateService.applyEvent(end);

        WhiteboardStateResponse state = whiteboardStateService.getState(roomCode, userId);
        assertEquals(1, state.getStrokes().size());
        assertEquals(2, state.getStrokes().get(0).getPoints().size());
    }

    @Test
    void shouldRejectOversizedEventFields() {
        DrawEvent longId = drawEvent("START", userId, 1.0, 1.0, "x".repeat(WhiteboardStateService.MAX_STROKE_ID_LENGTH + 1));
        assertThrows(IllegalArgumentException.class, () -> whiteboardStateService.applyEvent(longId));

        DrawEvent bigThickness = drawEvent("START", userId, 1.0, 1.0, "s1");
        bigThickness.setThickness(WhiteboardStateService.MAX_THICKNESS + 1);
        assertThrows(IllegalArgumentException.class, () -> whiteboardStateService.applyEvent(bigThickness));

        DrawEvent manyPoints = drawEvent("MOVE", userId, 1.0, 1.0, "s1");
        manyPoints.setPoints(java.util.Collections.nCopies(WhiteboardStateService.MAX_POINTS_PER_EVENT + 1, new StrokePoint(1.0, 1.0)));
        assertThrows(IllegalArgumentException.class, () -> whiteboardStateService.applyEvent(manyPoints));
    }

    @Test
    void shouldStopGrowingAStrokeAtThePointCap() {
        whiteboardStateService.applyEvent(drawEvent("START", userId, 0.0, 0.0, "big"));
        int events = WhiteboardStateService.MAX_POINTS_PER_STROKE / WhiteboardStateService.MAX_POINTS_PER_EVENT + 5;
        for (int e = 0; e < events; e++) {
            DrawEvent move = drawEvent("MOVE", userId, 0.0, 0.0, "big");
            List<StrokePoint> pts = new ArrayList<>();
            for (int i = 0; i < WhiteboardStateService.MAX_POINTS_PER_EVENT; i++) {
                pts.add(new StrokePoint(e * 10_000.0 + i, 1.0));
            }
            move.setPoints(pts);
            whiteboardStateService.applyEvent(move);
        }
        whiteboardStateService.applyEvent(drawEvent("END", userId, 99999.0, 1.0, "big"));

        WhiteboardStateResponse state = whiteboardStateService.getState(roomCode, userId);
        assertEquals(WhiteboardStateService.MAX_POINTS_PER_STROKE, state.getStrokes().get(0).getPoints().size());
    }

    @Test
    void closeRoomSavesTheBoardThenFreesMemory() {
        whiteboardStateService.applyEvent(drawEvent("START", userId, 1.0, 1.0, "s1"));
        whiteboardStateService.applyEvent(drawEvent("MOVE", userId, 2.0, 2.0, "s1")); // in progress, not END'd
        clearInvocations(snapshotRepository);

        assertTrue(whiteboardStateService.closeRoom(roomCode));

        ArgumentCaptor<WhiteboardSnapshot> captor = ArgumentCaptor.forClass(WhiteboardSnapshot.class);
        verify(snapshotRepository).save(captor.capture());
        assertEquals(2L, captor.getValue().getVersion());
        assertTrue(captor.getValue().getSnapshotJson().contains("s1"), "the in-progress stroke is saved too");
        assertFalse(whiteboardStateService.isLoaded(roomCode), "memory is freed after the save");
    }

    @Test
    void closeRoomKeepsTheBoardInMemoryWhenTheSaveFails() {
        whiteboardStateService.applyEvent(drawEvent("START", userId, 1.0, 1.0, "s1"));
        when(snapshotRepository.updateIfNewer(any(), anyLong(), any(), any()))
                .thenThrow(new org.springframework.dao.DataAccessResourceFailureException("db down"));

        assertFalse(whiteboardStateService.closeRoom(roomCode));
        assertTrue(whiteboardStateService.isLoaded(roomCode), "nothing is lost: the board stays until a save succeeds");
    }

    @Test
    void closeRoomWithoutChangesFreesWithoutWriting() {
        whiteboardStateService.getState(roomCode, userId); // loads the (empty) board
        assertTrue(whiteboardStateService.closeRoom(roomCode));
        verify(snapshotRepository, never()).save(any());
        verify(snapshotRepository, never()).updateIfNewer(any(), anyLong(), any(), any());
        assertFalse(whiteboardStateService.isLoaded(roomCode));
    }

    @Test
    void aClosedRoomReloadsFromTheDatabaseOnTheNextEvent() {
        whiteboardStateService.applyEvent(drawEvent("START", userId, 1.0, 1.0, "s1"));
        whiteboardStateService.applyEvent(drawEvent("END", userId, 2.0, 2.0, "s1"));
        assertTrue(whiteboardStateService.closeRoom(roomCode));

        whiteboardStateService.applyEvent(drawEvent("START", userId, 3.0, 3.0, "s2"));
        assertTrue(whiteboardStateService.isLoaded(roomCode));
        verify(snapshotRepository, atLeast(2)).findByRoomCode(roomCode); // loaded again after the close
    }

    @Test
    void discardRoomDropsTheBoardWithoutSaving() {
        whiteboardStateService.applyEvent(drawEvent("START", userId, 1.0, 1.0, "s1"));
        clearInvocations(snapshotRepository);

        whiteboardStateService.discardRoom(roomCode);

        assertFalse(whiteboardStateService.isLoaded(roomCode));
        verify(snapshotRepository, never()).save(any());
    }

    @Test
    void aDatabaseFailureWhileLoadingIsNotCachedAsAnEmptyBoard() {
        when(snapshotRepository.findByRoomCode(roomCode))
                .thenThrow(new org.springframework.dao.DataAccessResourceFailureException("db down"))
                .thenReturn(Optional.empty());

        assertThrows(org.springframework.dao.DataAccessException.class,
                () -> whiteboardStateService.applyEvent(drawEvent("START", userId, 1.0, 1.0, "s1")));
        assertFalse(whiteboardStateService.isLoaded(roomCode), "a failed load must not leave an empty board behind");

        whiteboardStateService.applyEvent(drawEvent("START", userId, 1.0, 1.0, "s1")); // DB back: works
        assertTrue(whiteboardStateService.isLoaded(roomCode));
    }

    @Test
    void snapshotsAreNotCreatedForADeletedRoom() {
        when(roomRepository.existsByRoomCode(roomCode)).thenReturn(false);
        whiteboardStateService.saveSnapshotIfNewer(new SnapshotMessage(roomCode, 7L, "[]"));
        verify(snapshotRepository, never()).save(any());
    }

    @Test
    void getStateForANonMemberIsNotFound() {
        com._P_Doodle.Backend.Api.ApiException e = assertThrows(com._P_Doodle.Backend.Api.ApiException.class,
                () -> whiteboardStateService.getState(roomCode, "33333333-3333-3333-3333-333333333333"));
        assertEquals("ROOM_NOT_FOUND", e.getCode());
    }

    @Test
    void shouldRejectUserOutsideRoom() {
        DrawEvent event = drawEvent("START", "33333333-3333-3333-3333-333333333333", 1.0, 1.0, "stroke-2");

        assertThrows(IllegalArgumentException.class, () -> whiteboardStateService.applyEvent(event));
        verify(snapshotRepository, never()).save(any());
    }

    // ---------- stencils (STROKES batches) ----------

    @Test
    void aStencilIsSavedOnceAfterItsLastBatch() throws Exception {
        for (int i = 0; i < 5; i++) {
            whiteboardStateService.applyEvent(stencilBatch("st-1", i * 10, 10, false));
        }
        verifyNothingSaved();

        whiteboardStateService.applyEvent(stencilBatch("st-1", 50, 10, true));

        ArgumentCaptor<WhiteboardSnapshot> captor = ArgumentCaptor.forClass(WhiteboardSnapshot.class);
        verify(snapshotRepository, times(1)).save(captor.capture());
        List<StrokeSnapshot> saved = objectMapper.readValue(captor.getValue().getSnapshotJson(), new TypeReference<List<StrokeSnapshot>>() {});
        assertEquals(60, saved.size());
        assertEquals("st-1:0", saved.get(0).getStrokeId());
        assertEquals(userId, saved.get(0).getUserId());
    }

    @Test
    void strokesFinishedWhileAStencilArrivesAreSavedWithIt() {
        whiteboardStateService.applyEvent(stencilBatch("st-1", 0, 1, false));
        whiteboardStateService.applyEvent(drawEvent("END", otherUserId, 1.0, 1.0, "theirs"));
        verifyNothingSaved();

        whiteboardStateService.applyEvent(stencilBatch("st-1", 1, 1, true));
        verify(snapshotRepository, times(1)).save(any());
    }

    @Test
    void savingWaitsForEveryStencilThatIsStillArriving() {
        whiteboardStateService.applyEvent(stencilBatch("st-1", 0, 1, false));
        whiteboardStateService.applyEvent(stencilBatch("st-2", 0, 1, false));
        whiteboardStateService.applyEvent(stencilBatch("st-1", 1, 1, true));
        verifyNothingSaved();

        whiteboardStateService.applyEvent(stencilBatch("st-2", 1, 1, true));
        verify(snapshotRepository, times(1)).save(any());
    }

    @Test
    void savingResumesWhenAStencilNeverFinishes() {
        long[] now = {0};
        whiteboardStateService.clockMillis = () -> now[0];
        whiteboardStateService.applyEvent(stencilBatch("st-1", 0, 1, false));

        now[0] = WhiteboardStateService.STENCIL_SAVE_HOLD_MILLIS - 1;
        whiteboardStateService.applyEvent(drawEvent("END", otherUserId, 1.0, 1.0, "a"));
        verifyNothingSaved();

        now[0] = WhiteboardStateService.STENCIL_SAVE_HOLD_MILLIS;
        whiteboardStateService.applyEvent(drawEvent("END", otherUserId, 1.0, 1.0, "b"));
        verify(snapshotRepository, times(1)).save(any());
    }

    @Test
    void closingTheRoomSavesAnUnfinishedStencil() {
        whiteboardStateService.applyEvent(stencilBatch("st-1", 0, 3, false));
        verifyNothingSaved();

        assertTrue(whiteboardStateService.closeRoom(roomCode));
        verify(snapshotRepository, times(1)).save(any());
    }

    @Test
    void resendingABatchAddsNothingAndKeepsTheOrder() {
        whiteboardStateService.applyEvent(stencilBatch("st-1", 0, 2, false));
        whiteboardStateService.applyEvent(drawEvent("END", userId, 1.0, 1.0, "after"));
        whiteboardStateService.applyEvent(stencilBatch("st-1", 0, 2, false));

        assertEquals(List.of("st-1:0", "st-1:1", "after"), strokeIds());
    }

    @Test
    void undoRemovesTheUsersWholeStencilWithOneSave() {
        whiteboardStateService.applyEvent(stencilBatch("st-1", 0, 10, false));
        whiteboardStateService.applyEvent(stencilBatch("st-1", 10, 10, true));
        whiteboardStateService.applyEvent(stencilBatch("st-12", 0, 1, true)); // similar id, must survive
        clearInvocations(snapshotRepository);

        DrawEvent notMine = undoStencil("st-1", otherUserId);
        whiteboardStateService.applyEvent(notMine);
        assertEquals(21, strokeIds().size());
        clearInvocations(snapshotRepository);

        whiteboardStateService.applyEvent(undoStencil("st-1", userId));
        assertEquals(List.of("st-12:0"), strokeIds());
        verify(snapshotRepository, times(1)).save(any());
    }

    @Test
    void undoWhileTheStencilIsStillArrivingEndsTheWait() {
        whiteboardStateService.applyEvent(stencilBatch("st-1", 0, 1, false));
        whiteboardStateService.applyEvent(undoStencil("st-1", userId));
        assertTrue(strokeIds().isEmpty());
        verify(snapshotRepository, times(1)).save(any());
    }

    @Test
    void invalidBatchesAreRejected() {
        DrawEvent tooManyStrokes = stencilBatch("st-1", 0, WhiteboardStateService.MAX_STROKES_PER_BATCH + 1, false);

        DrawEvent tooManyPoints = stencilBatch("st-1", 0, 2, false);
        List<StrokePoint> many = new ArrayList<>();
        for (int i = 0; i < WhiteboardStateService.MAX_POINTS_PER_EVENT; i++) many.add(new StrokePoint(i, i));
        tooManyPoints.getStrokes().get(0).setPoints(many);

        DrawEvent foreignId = stencilBatch("st-1", 0, 1, false);
        foreignId.getStrokes().get(0).setStrokeId("someone-elses-stroke");

        DrawEvent noStencilId = stencilBatch("st-1", 0, 1, false);
        noStencilId.setStencilId(null);

        DrawEvent zeroThickness = stencilBatch("st-1", 0, 1, false);
        zeroThickness.getStrokes().get(0).setThickness(0);

        DrawEvent empty = stencilBatch("st-1", 0, 0, false);

        for (DrawEvent bad : List.of(tooManyStrokes, tooManyPoints, foreignId, noStencilId, zeroThickness, empty)) {
            assertThrows(IllegalArgumentException.class, () -> whiteboardStateService.applyEvent(bad));
        }
        assertTrue(strokeIds().isEmpty());
    }

    private void verifyNothingSaved() {
        verify(snapshotRepository, never()).save(any());
        verify(snapshotRepository, never()).updateIfNewer(anyString(), anyLong(), anyString(), any());
    }

    private List<String> strokeIds() {
        return whiteboardStateService.getState(roomCode, userId).getStrokes().stream().map(StrokeSnapshot::getStrokeId).toList();
    }

    private DrawEvent undoStencil(String stencilId, String eventUserId) {
        DrawEvent event = new DrawEvent();
        event.setRoomCode(roomCode);
        event.setUserId(eventUserId);
        event.setEventType("UNDO");
        event.setStencilId(stencilId);
        return event;
    }

    private DrawEvent stencilBatch(String stencilId, int firstStroke, int strokes, boolean last) {
        List<StrokeSnapshot> list = new ArrayList<>();
        for (int i = firstStroke; i < firstStroke + strokes; i++) {
            StrokeSnapshot s = new StrokeSnapshot();
            s.setStrokeId(stencilId + ":" + i);
            s.setColor("rgba(0,0,0,0.9)");
            s.setThickness(2);
            s.setTool("pen");
            s.setPoints(new ArrayList<>(List.of(new StrokePoint(i, 0), new StrokePoint(i, 5))));
            list.add(s);
        }
        DrawEvent event = new DrawEvent();
        event.setRoomCode(roomCode);
        event.setUserId(userId);
        event.setEventType("STROKES");
        event.setStencilId(stencilId);
        event.setLast(last);
        event.setStrokes(list);
        return event;
    }

    private DrawEvent drawEvent(String type, String eventUserId, double x, double y, String strokeId) {
        DrawEvent event = new DrawEvent();
        event.setRoomCode(roomCode);
        event.setUserId(eventUserId);
        event.setEventType(type);
        event.setStrokeId(strokeId);
        event.setX(x);
        event.setY(y);
        event.setColor("#000000");
        event.setThickness(3);
        event.setTool("pen");
        return event;
    }
}
