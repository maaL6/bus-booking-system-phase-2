package com.example.busbooking.exception;

import jakarta.servlet.http.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.http.*;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerMapping;
import tools.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Map;

@Component
public class ApiErrorWriter {
    private static final Logger log = LoggerFactory.getLogger(ApiErrorWriter.class);
    private final ObjectMapper mapper;
    private final Clock clock;

    public ApiErrorWriter(ObjectMapper mapper, Clock clock) { this.mapper = mapper; this.clock = clock; }

    public ErrorResponse body(String path, int status, String error, String message, Map<String, String> details) {
        return new ErrorResponse(clock.instant(), status, error, message, path, details);
    }

    public void write(HttpServletRequest request, HttpServletResponse response, int status,
                      String error, String message) throws IOException {
        response.setStatus(status);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        response.getOutputStream().write(mapper.writeValueAsBytes(body(request.getRequestURI(), status, error, message, Map.of())));
    }

    public void logUnexpectedFailure(HttpServletRequest request, int status, Exception error) {
        // Log the server-defined route template and exception types without request data or exception messages.
        Object route = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        Throwable cause = NestedExceptionUtils.getMostSpecificCause(error);
        log.error("HANDLED_HTTP_5XX status={} route={} exception={} cause={}", status,
                route == null ? "unmatched" : route, error.getClass().getName(), cause.getClass().getName());
    }
}
