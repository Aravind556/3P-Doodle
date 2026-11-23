package com._P_Doodle.Backend.Api;

import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class GlobalExceptionHandlerTest {

    @RestController
    static class Failing {
        @GetMapping("/api-error") String api() { throw ApiException.conflict("ROOM_LIMIT", "You already have 5 saved rooms."); }
        @GetMapping("/db-error") String db() { throw new DataAccessResourceFailureException("Connection refused: secret-host:5432"); }
        @GetMapping("/bug") String bug() { throw new IllegalStateException("NPE in com.secret.Internal"); }
        @GetMapping("/param") String param(@RequestParam int n) { return "ok"; }
    }

    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new Failing())
            .setControllerAdvice(new GlobalExceptionHandler()).build();

    @Test
    void expectedErrorsKeepTheirCodeAndSafeMessage() throws Exception {
        mvc.perform(get("/api-error"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("ROOM_LIMIT"))
                .andExpect(jsonPath("$.message").value("You already have 5 saved rooms."));
    }

    @Test
    void databaseFailuresAre503WithRetryAfterAndNoInternals() throws Exception {
        mvc.perform(get("/db-error"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().string("Retry-After", "5"))
                .andExpect(jsonPath("$.error").value("SERVICE_UNAVAILABLE"))
                .andExpect(jsonPath("$.retryAfter").value(5))
                .andExpect(content().string(not(containsString("secret-host"))));
    }

    @Test
    void unexpectedErrorsAreGeneric500WithAnErrorId() throws Exception {
        mvc.perform(get("/bug"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.error").value("INTERNAL_ERROR"))
                .andExpect(jsonPath("$.errorId").exists())
                .andExpect(content().string(not(containsString("secret"))));
    }

    @Test
    void badInputIs400() throws Exception {
        mvc.perform(get("/param").param("n", "abc"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("INVALID_REQUEST"));
    }

    @Test
    void handBuiltJsonEscapesMessages() {
        String json = new ErrorResponse("X", "say \"hi\"\n", 3L, null).toJson();
        org.junit.jupiter.api.Assertions.assertEquals("{\"error\":\"X\",\"message\":\"say \\\"hi\\\"\\n\",\"retryAfter\":3}", json);
    }
}
