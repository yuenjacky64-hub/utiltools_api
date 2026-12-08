package com.example.utiltools.common;

import com.example.utiltools.jobs.JobQueueFullException;
import com.example.utiltools.resilience.CircuitBreakerOpenException;
import com.example.utiltools.resilience.CircuitState;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.time.Instant;
import java.util.concurrent.RejectedExecutionException;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest
@ContextConfiguration(classes = {GlobalExceptionHandlerTest.TestConfig.class, GlobalExceptionHandler.class})
class GlobalExceptionHandlerTest {

    @Autowired
    private MockMvc mockMvc;

    @Configuration
    @EnableWebMvc
    static class TestConfig {
        @Bean
        public TestController testController() {
            return new TestController();
        }
    }

    @RestController
    static class TestController {
        @GetMapping("/test/success")
        public ApiResponse<String> success() {
            return ApiResponse.success("ok", "Success message");
        }

        @GetMapping("/test/illegal-argument")
        public ApiResponse<Void> illegalArgument() {
            throw new IllegalArgumentException("Invalid input argument");
        }

        @GetMapping("/test/rejected-execution")
        public ApiResponse<Void> rejectedExecution() {
            throw new RejectedExecutionException("Task rejected from ThreadPoolExecutor@1[Terminated]");
        }

        @GetMapping("/test/job-queue-full")
        public ApiResponse<Void> jobQueueFull() {
            throw new JobQueueFullException("job queue is full");
        }

        @GetMapping("/test/circuit-open")
        public ApiResponse<Void> circuitOpen() {
            throw new CircuitBreakerOpenException(CircuitState.OPEN, Instant.parse("2030-01-01T00:00:00Z"), "probe failed");
        }

        @PostMapping("/test/validation")
        public ApiResponse<String> validation(@Valid @RequestBody DummyPayload payload) {
            return ApiResponse.success(payload.name());
        }
    }

    record DummyPayload(@NotBlank(message = "Name is required") String name) {}

    @Test
    @DisplayName("Should return 200 with standard response structure on success")
    void shouldReturn200OnSuccess() throws Exception {
        mockMvc.perform(get("/test/success"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.message").value("Success message"))
                .andExpect(jsonPath("$.data").value("ok"))
                .andExpect(jsonPath("$.timestamp").exists());
    }

    @Test
    @DisplayName("Should return 400 when IllegalArgumentException is thrown")
    void shouldReturn400OnIllegalArgument() throws Exception {
        mockMvc.perform(get("/test/illegal-argument"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("BAD_REQUEST"))
                .andExpect(jsonPath("$.message").value("Invalid input argument"));
    }

    @Test
    @DisplayName("Should return 400 when validation fails on request body")
    void shouldReturn400OnValidationError() throws Exception {
        mockMvc.perform(post("/test/validation")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\": \"\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details").isArray());
    }

    @Test
    @DisplayName("Should return 503 when the circuit breaker is open")
    void shouldReturn503WhenCircuitBreakerIsOpen() throws Exception {
        mockMvc.perform(get("/test/circuit-open"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("CIRCUIT_OPEN"))
                .andExpect(jsonPath("$.message").value("Service unavailable: circuit breaker is open"))
                .andExpect(jsonPath("$.details.state").value("OPEN"))
                .andExpect(jsonPath("$.details.resetAt").exists())
                .andExpect(jsonPath("$.details.reason").value("probe failed"));
    }

    @Test
    @DisplayName("UTILTOOLS-198 DOD-04: RejectedExecutionException maps to 429 RESOURCE_EXHAUSTED")
    void rejectedExecutionMapsTo429ResourceExhausted() throws Exception {
        mockMvc.perform(get("/test/rejected-execution").header("X-Request-Id", "reject-429-01"))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("RESOURCE_EXHAUSTED"))
                .andExpect(jsonPath("$.message").value("Maintenance scheduler rejected the submission"));
        // requestId is attached by the correlation filter, which this @WebMvcTest slice does not load;
        // the end-to-end requestId/entry correlation is asserted in MaintenanceSchedulerRejectionAuditTest.
    }

    @Test
    @DisplayName("UTILTOOLS-198 DOD-04: JobQueueFullException keeps its more specific QUEUE_FULL code")
    void jobQueueFullKeepsItsOwnCode() throws Exception {
        mockMvc.perform(get("/test/job-queue-full"))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("QUEUE_FULL"));
    }
}
