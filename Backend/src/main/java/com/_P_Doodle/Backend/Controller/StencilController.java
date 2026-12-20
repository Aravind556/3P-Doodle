package com._P_Doodle.Backend.Controller;

import com._P_Doodle.Backend.Service.StencilService;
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

import java.util.List;
import java.util.UUID;

/** The signed-in user's saved stencils. Errors are handled as in RoomController. */
@RestController
@RequestMapping("/stencils")
public class StencilController {

    private final StencilService stencilService;
    private final UserService userService;

    public StencilController(StencilService stencilService, UserService userService) {
        this.stencilService = stencilService;
        this.userService = userService;
    }

    public record SaveRequest(double width, double height, List<StencilService.Line> strokes,
                              String mask, String preview) {}

    @GetMapping
    public StencilService.StencilList list(@AuthenticationPrincipal Jwt jwt) {
        return stencilService.list(jwt.getSubject());
    }

    @GetMapping("/{id}")
    public StencilService.StencilDetail get(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
        return stencilService.get(jwt.getSubject(), id);
    }

    @PostMapping
    public StencilService.StencilItem save(@AuthenticationPrincipal Jwt jwt, @RequestBody SaveRequest request) {
        userService.getOrCreateUser(jwt);
        return stencilService.save(jwt.getSubject(),
                new StencilService.Sketch(request.width(), request.height(), request.strokes()), request.mask(), request.preview());
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> delete(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
        stencilService.delete(jwt.getSubject(), id);
        return ResponseEntity.noContent().build();
    }
}
