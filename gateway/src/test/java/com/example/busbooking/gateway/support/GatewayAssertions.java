package com.example.busbooking.gateway.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import org.springframework.http.MediaType;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Checks shared by the gateway tests: the standard error body and the edge response headers. */
public final class GatewayAssertions {

    public static final JsonMapper JSON = JsonMapper.builder().build();

    private GatewayAssertions() { }

    /**
     * Asserts a gateway-generated error: status, JSON body {@code timestamp,status,error,message,path}
     * and the headers every error carries.
     *
     * @param header returns all values of a response header (empty list when absent)
     */
    public static JsonNode assertGatewayError(int actualStatus, Function<String, List<String>> header, String body,
                                              int status, String error, String message, String path) {
        assertThat(actualStatus).as("HTTP status").isEqualTo(status);
        assertThat(header.apply("Content-Type")).singleElement()
                .satisfies(value -> assertThat(MediaType.parseMediaType(value).isCompatibleWith(MediaType.APPLICATION_JSON))
                        .as("Content-Type %s is JSON", value).isTrue());
        assertThat(header.apply("Cache-Control")).containsExactly("no-store");
        JsonNode json = JSON.readTree(body);
        assertThat(json.propertyNames()).containsExactlyInAnyOrderElementsOf(
                Set.of("timestamp", "status", "error", "message", "path"));
        assertThat(json.get("status").asInt()).isEqualTo(status);
        assertThat(json.get("error").asString()).isEqualTo(error);
        assertThat(json.get("message").asString()).isEqualTo(message);
        assertThat(json.get("path").asString()).isEqualTo(path);
        assertThatCode(() -> Instant.parse(json.get("timestamp").asString())).doesNotThrowAnyException();
        assertEdgeResponseHeaders(header);
        return json;
    }

    public static JsonNode assertNotFound(int actualStatus, Function<String, List<String>> header, String body, String path) {
        return assertGatewayError(actualStatus, header, body, 404, "NOT_FOUND", "Request cannot be processed", path);
    }

    /** Every response leaving the gateway: one request id (a UUID), one value per security header, no Server. */
    public static String assertEdgeResponseHeaders(Function<String, List<String>> header) {
        assertThat(header.apply("X-Content-Type-Options")).containsExactly("nosniff");
        assertThat(header.apply("X-Frame-Options")).containsExactly("DENY");
        assertThat(header.apply("Referrer-Policy")).containsExactly("no-referrer");
        assertThat(header.apply("Server")).isEmpty();
        List<String> requestIds = header.apply("X-Request-Id");
        assertThat(requestIds).hasSize(1);
        assertThatCode(() -> UUID.fromString(requestIds.getFirst())).doesNotThrowAnyException();
        return requestIds.getFirst();
    }
}
