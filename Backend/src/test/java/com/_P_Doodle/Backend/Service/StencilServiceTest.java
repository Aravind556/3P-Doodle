package com._P_Doodle.Backend.Service;

import com._P_Doodle.Backend.Api.ApiException;
import com._P_Doodle.Backend.Model.SavedStencil;
import com._P_Doodle.Backend.Model.StrokePoint;
import com._P_Doodle.Backend.Model.User;
import com._P_Doodle.Backend.Repository.SavedStencilRepository;
import com._P_Doodle.Backend.Repository.UserRepository;
import com._P_Doodle.Backend.Service.StencilService.Line;
import com._P_Doodle.Backend.Service.StencilService.Sketch;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class StencilServiceTest {

    private static final String ME = "11111111-1111-1111-1111-111111111111";
    private static final UUID MY_ID = UUID.fromString(ME);
    private static final String MASK = "data:image/png;base64,AAAA";
    private static final String PREVIEW = "data:image/png;base64,iVBORw0KGgo=";

    @Mock SavedStencilRepository stencils;
    @Mock UserRepository users;

    private StencilService service;

    @BeforeEach
    void setUp() {
        service = new StencilService(stencils, users, new ObjectMapper(), 3);
        when(users.findByIdForUpdate(ME)).thenReturn(Optional.of(new User()));
        when(stencils.save(any())).thenAnswer(inv -> inv.getArgument(0));
    }

    private static Line line(int points) {
        return new Line(Collections.nCopies(points, new StrokePoint(1.5, 2)), 3, 0.9);
    }

    private static Sketch sketch(Line... lines) {
        return new Sketch(640, 480, List.of(lines));
    }

    private void assertRefused(Sketch sketch, String mask, String preview) {
        ApiException e = assertThrows(ApiException.class, () -> service.save(ME, sketch, mask, preview));
        assertEquals("INVALID_STENCIL", e.getCode());
        verify(stencils, never()).save(any());
    }

    @Test
    void savesTheLinesInTheFormatTheFrontendReads() {
        service.save(ME, sketch(line(2)), MASK, PREVIEW);
        ArgumentCaptor<SavedStencil> saved = ArgumentCaptor.forClass(SavedStencil.class);
        verify(stencils).save(saved.capture());
        assertEquals(MY_ID, saved.getValue().getUserId());
        assertEquals("{\"width\":640.0,\"height\":480.0,\"strokes\":[{\"points\":[{\"x\":1.5,\"y\":2.0},{\"x\":1.5,\"y\":2.0}],"
                + "\"thickness\":3.0,\"opacity\":0.9}]}", saved.getValue().getSketchJson());
        assertEquals(MASK, saved.getValue().getMask());
    }

    @Test
    void savingIsRefusedAtTheLimitAndLocksTheUserBeforeCounting() {
        when(stencils.countByUserId(MY_ID)).thenReturn(3L);
        ApiException e = assertThrows(ApiException.class, () -> service.save(ME, sketch(line(2)), MASK, PREVIEW));
        assertEquals("STENCIL_LIMIT", e.getCode());
        assertEquals(409, e.getStatus().value());
        InOrder order = inOrder(users, stencils);
        order.verify(users).findByIdForUpdate(ME);
        order.verify(stencils).countByUserId(MY_ID);
        verify(stencils, never()).save(any());
    }

    @Test
    void refusesWhatTheBoardCouldNotHold() {
        assertRefused(sketch(), MASK, PREVIEW);
        assertRefused(new Sketch(640, 480, null), MASK, PREVIEW);
        assertRefused(new Sketch(640, 480, Collections.nCopies(StencilService.MAX_STROKES + 1, line(2))), MASK, PREVIEW);
        assertRefused(sketch(line(StencilService.MAX_POINTS), line(1)), MASK, PREVIEW);
        assertRefused(sketch(line(0)), MASK, PREVIEW);
        assertRefused(sketch(new Line(null, 3, 1)), MASK, PREVIEW);
        assertRefused(new Sketch(0, 480, List.of(line(2))), MASK, PREVIEW);
    }

    @Test
    void refusesNumbersThatAreOutOfRangeOrNotNumbers() {
        assertRefused(sketch(new Line(List.of(new StrokePoint(Double.NaN, 1)), 3, 1)), MASK, PREVIEW);
        assertRefused(sketch(new Line(List.of(new StrokePoint(1, 1e300)), 3, 1)), MASK, PREVIEW);
        assertRefused(sketch(new Line(List.of(new StrokePoint(1, 1)), Double.NaN, 1)), MASK, PREVIEW);
        assertRefused(sketch(new Line(List.of(new StrokePoint(1, 1)), 3, 1.1)), MASK, PREVIEW);
    }

    @Test
    void thePicturesMustBeSmallPngs() {
        String tooLong = "data:image/png;base64," + "A".repeat(StencilService.MAX_MASK_LENGTH);
        for (String bad : new String[]{null, "https://example.com/a.png", "data:image/svg+xml;base64,AAAA",
                "data:image/png;base64,\"onerror=", tooLong}) {
            assertRefused(sketch(line(2)), MASK, bad);
            assertRefused(sketch(line(2)), bad, PREVIEW);
        }
    }

    @Test
    void theStoredLinesAndMaskAreSentTogether() throws Exception {
        UUID id = UUID.randomUUID();
        when(stencils.findByIdAndUserId(id, MY_ID))
                .thenReturn(Optional.of(new SavedStencil(MY_ID, "{\"width\":1.0}", MASK, PREVIEW, Instant.now())));
        assertEquals("{\"sketch\":{\"width\":1.0},\"mask\":\"" + MASK + "\"}",
                new ObjectMapper().writeValueAsString(service.get(ME, id)));
    }

    @Test
    void anotherUsersStencilLooksLikeAMissingOne() {
        UUID id = UUID.randomUUID();
        when(stencils.findByIdAndUserId(id, MY_ID)).thenReturn(Optional.empty());
        when(stencils.deleteOwned(id, MY_ID)).thenReturn(0);
        assertEquals(404, assertThrows(ApiException.class, () -> service.get(ME, id)).getStatus().value());
        assertEquals(404, assertThrows(ApiException.class, () -> service.delete(ME, id)).getStatus().value());
    }
}
