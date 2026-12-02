package com.example.busbooking.integration;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.health.actuate.endpoint.HealthEndpointGroups;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.core.env.Environment;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.io.IOException;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.anyOf;
import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Every test here runs against one context whose SMTP port is closed, so the same context also proves
 * that an unreachable mail server never turns the public health endpoints DOWN. Requests carry no token.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class HealthEndpointIntegrationTest {

    @DynamicPropertySource
    static void closedSmtpPort(DynamicPropertyRegistry registry) throws IOException {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        registry.add("spring.mail.host", () -> "localhost");
        registry.add("spring.mail.port", () -> closedPort);
    }

    @Autowired MockMvc mvc;
    @Autowired HealthEndpointGroups groups;
    @Autowired Environment environment;

    @Test
    void healthIsPublicAndUp() throws Exception {
        mvc.perform(get("/actuator/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"));
    }

    @Test
    void readinessIncludesDatabase() throws Exception {
        // The status alone would stay UP if "db" were dropped from the group, so check the membership.
        assertThat(groups.get("readiness").isMember("db")).isTrue();
        assertThat(groups.get("readiness").isMember("readinessState")).isTrue();
        // Redis & RabbitMQ outages fail open / buffer in DB outbox and never take readiness DOWN.
        assertThat(groups.get("readiness").isMember("redis")).isFalse();
        assertThat(groups.get("readiness").isMember("rabbit")).isFalse();
        // Liveness must not depend on the database: a DB outage must not get the process restarted.
        assertThat(groups.get("liveness").isMember("db")).isFalse();

        mvc.perform(get("/actuator/health/readiness"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"));
    }

    @Test
    void livenessIsPublic() throws Exception {
        mvc.perform(get("/actuator/health/liveness"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"));
    }

    @Test
    void healthHidesComponentDetails() throws Exception {
        mvc.perform(get("/actuator/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.components").doesNotExist())
                .andExpect(jsonPath("$.details").doesNotExist());
        mvc.perform(get("/actuator/health/readiness"))
                .andExpect(jsonPath("$.components").doesNotExist());
    }

    @Test
    void otherActuatorEndpointsAreDenied() throws Exception {
        for (String path : new String[] {"/actuator", "/actuator/env", "/actuator/metrics", "/actuator/beans"}) {
            mvc.perform(get(path))
                    .andExpect(status().is(anyOf(is(401), is(403))));
        }
        // Only GET is permitted on the health paths; other methods fall through to denyAll.
        mvc.perform(post("/actuator/health"))
                .andExpect(status().is(anyOf(is(401), is(403))));
    }

    @Test
    void smtpDownDoesNotFailHealth() throws Exception {
        // Premise: the configured SMTP endpoint is really unreachable, so UP below can only come from
        // management.health.mail.enabled=false and not from a mail server that happens to answer.
        String host = environment.getProperty("spring.mail.host");
        int port = environment.getRequiredProperty("spring.mail.port", Integer.class);
        assertThatThrownBy(() -> {
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress(host, port), 1_000);
            }
        }).isInstanceOf(ConnectException.class);

        mvc.perform(get("/actuator/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"));
    }
}
