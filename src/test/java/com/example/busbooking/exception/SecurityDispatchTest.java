package com.example.busbooking.exception;

import com.example.busbooking.security.ratelimit.AuthRateLimitProperties;
import jakarta.servlet.RequestDispatcher;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class SecurityDispatchTest {
    private final ApiErrorController errors = new ApiErrorController(
            new ApiErrorWriter(JsonMapper.builder().build(), Clock.systemUTC()));

    @Test
    void errorDispatchPreservesEachStatusAndDropsSensitiveRequestAttributes() {
        var cases = Map.of(400, "INVALID_REQUEST", 401, "UNAUTHORIZED", 403, "FORBIDDEN",
                404, "NOT_FOUND", 405, "METHOD_NOT_ALLOWED", 415, "UNSUPPORTED_MEDIA_TYPE",
                429, "RATE_LIMITED", 418, "INVALID_REQUEST", 500, "INTERNAL_ERROR");
        cases.forEach((status, code) -> {
            var request = errorRequest();
            request.setAttribute(RequestDispatcher.ERROR_STATUS_CODE, status);
            var response = errors.error(request);
            assertThat(response.getStatusCode().value()).isEqualTo(status);
            assertThat(response.getHeaders().getCacheControl()).isEqualTo("no-store");
            assertThat(response.getHeaders().getFirst("WWW-Authenticate"))
                    .isEqualTo(status == 401 ? "Bearer" : null);
            assertThat(response.getBody().error()).isEqualTo(code);
            assertThat(response.getBody().path()).isEqualTo("/api/auth/me");
            assertThat(response.getBody().toString()).doesNotContain("fixture-private-marker");
        });
    }

    @Test
    void absentOrInvalidOriginalStatusUsesGenericInternalError() {
        var request = errorRequest();
        assertThat(errors.error(request).getStatusCode().value()).isEqualTo(500);
        request.setAttribute(RequestDispatcher.ERROR_STATUS_CODE, 200);
        var response = errors.error(request);
        assertThat(response.getStatusCode().value()).isEqualTo(500);
        assertThat(response.getBody().error()).isEqualTo("INTERNAL_ERROR");
        assertThat(response.getBody().message()).isEqualTo("An internal error occurred");
    }

    @Test
    void eachAuthPathHasItsConfiguredQuotaAndTheDefaultIsZero() {
        var properties = new AuthRateLimitProperties();
        properties.setRegisterLimit(2);
        properties.setLoginLimit(3);
        properties.setVerifyLimit(5);
        properties.setResendLimit(7);
        assertThat(properties.quota("/api/auth/register")).isEqualTo(2);
        assertThat(properties.quota("/api/auth/login")).isEqualTo(3);
        assertThat(properties.quota("/api/auth/verify-email")).isEqualTo(5);
        assertThat(properties.quota("/api/auth/resend-verification")).isEqualTo(7);
        assertThat(properties.quota("/api/auth/me")).isZero();
    }

    private MockHttpServletRequest errorRequest() {
        var request = new MockHttpServletRequest("GET", "/error");
        request.setAttribute(RequestDispatcher.ERROR_REQUEST_URI, "/api/auth/me?q=fixture-private-marker");
        request.setAttribute(RequestDispatcher.ERROR_MESSAGE, "fixture-private-marker");
        return request;
    }
}
