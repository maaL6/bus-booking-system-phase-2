package com.example.busbooking.integration;

import java.nio.file.Path;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Pins what the generated OpenAPI document says about the booking creation endpoint, so the documented
 * response codes cannot drift from what the controller returns at runtime. Uses the default test context.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class OpenApiContractIntegrationTest {

    private static final String BOOKING_RESPONSES = "$.paths['/api/bookings'].post.responses";

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired @Qualifier("requestMappingHandlerMapping") RequestMappingHandlerMapping controllers;

    @Test
    void committedApiOperationsMatchRegisteredControllers() {
        var registered = new HashSet<String>();
        controllers.getHandlerMethods().keySet().forEach(mapping -> {
            for (String path : mapping.getPatternValues()) {
                if (path.startsWith("/api/")) {
                    assertThat(mapping.getMethodsCondition().getMethods())
                            .as("methods explicitly registered for %s", path).isNotEmpty();
                    mapping.getMethodsCondition().getMethods()
                            .forEach(method -> registered.add(method.name() + " " + path));
                }
            }
        });

        var paths = json.readTree(Path.of("docs/openapi.json").toFile()).get("paths");
        var documented = new HashSet<String>();
        var nonApi = new HashSet<String>();
        var httpMethods = Set.of("get", "post", "put", "delete", "patch", "head", "options", "trace");
        paths.properties().forEach(path -> {
            if (path.getKey().startsWith("/api/")) {
                path.getValue().properties().stream().map(Map.Entry::getKey)
                        .filter(httpMethods::contains)
                        .forEach(method -> documented.add(method.toUpperCase(Locale.ROOT) + " " + path.getKey()));
            } else {
                nonApi.add(path.getKey());
            }
        });
        assertThat(registered).isNotEmpty().containsExactlyInAnyOrderElementsOf(documented);
        // The locked export contains the framework error mapping. It is tracked drift.
        assertThat(nonApi).containsExactly("/error");
    }

    @Test
    void bookingCreationDocuments201NotGeneric200() throws Exception {
        mvc.perform(get("/v3/api-docs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath(BOOKING_RESPONSES + "['201']").exists())
                .andExpect(jsonPath(BOOKING_RESPONSES + "['200']").doesNotExist());
    }

    @Test
    void bookingCreationStillDocuments422And503() throws Exception {
        mvc.perform(get("/v3/api-docs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath(BOOKING_RESPONSES + "['422']").exists())
                .andExpect(jsonPath(BOOKING_RESPONSES + "['503']").exists());
    }
}
