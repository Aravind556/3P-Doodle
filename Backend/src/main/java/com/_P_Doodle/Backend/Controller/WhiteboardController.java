package com._P_Doodle.Backend.Controller;

import com._P_Doodle.Backend.Model.WhiteboardStateResponse;
import com._P_Doodle.Backend.Service.RoomPresenceTracker;
import com._P_Doodle.Backend.Service.WhiteboardStateService;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/whiteboard")
public class WhiteboardController {

    private final WhiteboardStateService whiteboardStateService;
    private final RoomPresenceTracker presenceTracker;

    public WhiteboardController(WhiteboardStateService whiteboardStateService, RoomPresenceTracker presenceTracker) {
        this.whiteboardStateService = whiteboardStateService;
        this.presenceTracker = presenceTracker;
    }

    @GetMapping("/state")
    public WhiteboardStateResponse getState(@RequestParam String roomCode, @AuthenticationPrincipal Jwt jwt) {
        WhiteboardStateResponse response = whiteboardStateService.getState(roomCode, jwt.getSubject());
        // Reading the board loads it into memory; make sure it is freed if nobody subscribes.
        presenceTracker.ensureCloseScheduled(roomCode);
        return response;
    }
}
