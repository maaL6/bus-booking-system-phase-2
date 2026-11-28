package com.example.busbooking.integration;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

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
