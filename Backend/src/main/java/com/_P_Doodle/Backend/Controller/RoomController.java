package com._P_Doodle.Backend.Controller;

import com._P_Doodle.Backend.Service.RoomService;
import com._P_Doodle.Backend.Service.UserService;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Locale;

/**
 * Saved rooms. Errors are not caught here: RoomService throws ApiException for expected cases
 * and GlobalExceptionHandler turns everything into the standard JSON error body.
 */
@RestController
@RequestMapping("/room")
public class RoomController {

    private final RoomService roomService;
    private final UserService userService;

    public RoomController(RoomService roomService, UserService userService) {
        this.roomService = roomService;
        this.userService = userService;
    }

    public record JoinRequest(String code) {}

    @GetMapping("/list")
    public RoomService.RoomList list(@AuthenticationPrincipal Jwt jwt) {
        return roomService.listRooms(jwt.getSubject());
    }

    @PostMapping("/create")
    public RoomService.RoomSummary create(@AuthenticationPrincipal Jwt jwt) {
        userService.getOrCreateUser(jwt);
        return roomService.createRoom(jwt.getSubject());
    }

    @PostMapping("/join")
    public RoomService.RoomSummary join(@AuthenticationPrincipal Jwt jwt, @RequestBody JoinRequest request) {
        userService.getOrCreateUser(jwt);
        String code = request == null || request.code() == null ? "" : request.code().trim().toUpperCase(Locale.ROOT);
        return roomService.joinRoom(jwt.getSubject(), code);
    }

    @GetMapping("/{code}")
    public RoomService.RoomSummary get(@AuthenticationPrincipal Jwt jwt, @PathVariable String code) {
        return roomService.getRoom(jwt.getSubject(), code.toUpperCase(Locale.ROOT));
    }

    @DeleteMapping("/{code}")
    public ResponseEntity<Void> delete(@AuthenticationPrincipal Jwt jwt, @PathVariable String code) {
        roomService.deleteRoom(jwt.getSubject(), code.toUpperCase(Locale.ROOT));
        return ResponseEntity.noContent().build();
    }
}
