package com._P_Doodle.Backend.Controller;

import com._P_Doodle.Backend.Model.DrawEvent;
import com._P_Doodle.Backend.Model.StrokeSnapshot;
import com._P_Doodle.Backend.Service.ClientErrorNotifier;
import com._P_Doodle.Backend.Service.RoomPresenceTracker;
import com._P_Doodle.Backend.Service.WhiteboardRealtimeBroadcaster;
import com._P_Doodle.Backend.Service.WhiteboardStateService;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class DrawControllerTest {

    private final WhiteboardStateService state = mock(WhiteboardStateService.class);
    private final DrawController controller = new DrawController(state, mock(WhiteboardRealtimeBroadcaster.class),
            mock(ClientErrorNotifier.class), mock(RoomPresenceTracker.class));

    @Test
    void onlyStencilBatchesMayCarryAStrokeList() {
        when(state.applyEvent(any())).thenAnswer(call -> call.getArgument(0));

        for (String type : List.of("START", "MOVE", "END", "CLEAR", "UNDO")) {
            DrawEvent event = eventWithStrokes(type);
            controller.handleDrawEvent(event, () -> "user-1");
            assertNull(event.getStrokes(), type);
        }

        DrawEvent batch = eventWithStrokes("STROKES");
        controller.handleDrawEvent(batch, () -> "user-1");
        assertEquals(1, batch.getStrokes().size());
        assertEquals("user-1", batch.getUserId());
    }

    private DrawEvent eventWithStrokes(String type) {
        DrawEvent event = new DrawEvent();
        event.setRoomCode("ABC123");
        event.setEventType(type);
        event.setUserId("spoofed");
        event.setStrokes(List.of(new StrokeSnapshot()));
        return event;
    }
}
