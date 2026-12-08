package com.example.busbooking.exception;

import com.example.busbooking.api.controller.AuthController;
import com.example.busbooking.api.mapper.AuthDtoMapper;
import com.example.busbooking.business.service.AuthService;
import com.example.busbooking.business.service.EmailVerificationService;
import com.example.busbooking.domain.exception.ServiceBusyException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ExtendWith(OutputCaptureExtension.class)
class ServiceBusyExceptionHandlerTest {

    @Test
    void serviceBusyMapsTo503WithRetryAfterAndNoSecretLeak(CapturedOutput output) throws Exception {
        AuthService auth = mock(AuthService.class);
        when(auth.login(any())).thenThrow(new ServiceBusyException("bcrypt"));
        AuthController controller = new AuthController(auth, mock(EmailVerificationService.class), new AuthDtoMapper());
        MockMvc mvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler(new ApiErrorWriter(new ObjectMapper(), Clock.systemUTC())))
                .build();

        mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"user@example.com\",\"password\":\"SecretPass123!\"}"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().string("Retry-After", "1"))
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.status").value(503))
                .andExpect(jsonPath("$.error").value("SERVICE_BUSY"))
                .andExpect(jsonPath("$.message").value("Service is busy; retry shortly"))
                .andExpect(jsonPath("$.path").value("/api/auth/login"));

        assertThat(output.getAll())
                .contains("WARN", "SERVICE_BUSY: POST /api/auth/login rejected by bcrypt bulkhead")
                .doesNotContain("user@example.com", "SecretPass123!");
    }
}
