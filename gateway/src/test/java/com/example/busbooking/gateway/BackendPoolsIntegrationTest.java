package com.example.busbooking.gateway;

import static com.example.busbooking.gateway.support.GatewayAssertions.assertGatewayError;
import static com.example.busbooking.gateway.support.GatewayHttp.headers;
import static org.assertj.core.api.Assertions.assertThat;

import com.example.busbooking.gateway.support.GatewayHttp;
import com.example.busbooking.gateway.support.StubBackend;
import com.example.busbooking.gateway.support.StubBackend.StubResponse;
import com.example.busbooking.gateway.support.TestJwt;
import com.example.busbooking.gateway.upstream.BackendPools;
import com.example.busbooking.gateway.upstream.BackendRegistry;
import java.net.http.HttpResponse;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.route.RouteLocator;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Two pools: the catalog routes go to the read pool, everything else to the default pool, and neither
 * pool takes over the other's requests when it is down.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "management.server.port=0")
class BackendPoolsIntegrationTest {

    static final StubBackend core = StubBackend.start();
    static final StubBackend read1 = StubBackend.start();
    static final StubBackend read2 = StubBackend.start();

    @DynamicPropertySource
    static void backends(DynamicPropertyRegistry registry) {
        registry.add("gateway.backend-uri", core::uri);
        registry.add("gateway.backend.read-uris", () -> read1.uri() + "," + read2.uri());
        registry.add("gateway.backend.unhealthy-cooldown", () -> "5s");
    }

    @LocalServerPort int port;
    @Autowired BackendRegistry defaultPool;
    @Autowired BackendPools pools;
    @Autowired RouteLocator routes;
    GatewayHttp http;

    @BeforeEach
    void setUp() {
        core.reset();
        read1.reset();
        read2.reset();
        defaultPool.resetStates();
        pools.readPool().resetStates();
        http = new GatewayHttp(port);
    }

    @Test
    void catalogReadsGoToTheReadPoolOnly() {
        for (String path : List.of("/api/trips?page=0", "/api/trips/7", "/api/locations", "/api/trips")) {
            assertThat(http.get(path).statusCode()).as(path).isEqualTo(200);
        }

        assertThat(core.requests()).isEmpty();
        assertThat(read1.requests()).hasSize(2);
        assertThat(read2.requests()).hasSize(2);
    }

    @Test
    void everyOtherRouteGoesToTheDefaultPoolOnly() {
        String bearer = TestJwt.bearer();

        assertThat(http.json("POST", "/api/auth/login", "{}").statusCode()).isEqualTo(200);
        assertThat(http.send(http.request("/api/users/me/bookings").header("Authorization", bearer).GET().build())
                .statusCode()).isEqualTo(200);
        assertThat(http.send(http.request("/api/bookings").header("Authorization", bearer)
                .header("Content-Type", "application/json")
                .POST(java.net.http.HttpRequest.BodyPublishers.ofString("{}")).build()).statusCode()).isEqualTo(200);
        assertThat(http.send(http.request("/api/admin/trips").header("Authorization", bearer).GET().build())
                .statusCode()).isEqualTo(200);

        assertThat(core.requests()).hasSize(4);
        assertThat(read1.requests()).isEmpty();
        assertThat(read2.requests()).isEmpty();
    }

    @Test
    void aReadInstanceThatDropsTheConnectionFailsOverInsideTheReadPool() {
        read1.respond("GET", "/api/trips", StubResponse.dropConnection());

        for (int i = 0; i < 6; i++) {
            assertThat(http.get("/api/trips").statusCode()).isEqualTo(200);
        }

        assertThat(read2.requests()).hasSize(6);
        assertThat(core.requests()).isEmpty();
    }

    @Test
    void readPoolFailingDoesNotSpillOverAndTheDefaultPoolKeepsServing() {
        read1.respond("GET", "/api/trips", StubResponse.dropConnection());
        read2.respond("GET", "/api/trips", StubResponse.dropConnection());

        HttpResponse<String> read = http.get("/api/trips");
        HttpResponse<String> write = http.json("POST", "/api/auth/login", "{}");

        assertGatewayError(read.statusCode(), headers(read), read.body(), 502, "UPSTREAM_ERROR", "Service returned an invalid response", "/api/trips");
        assertThat(write.statusCode()).isEqualTo(200);
        assertThat(core.requests()).hasSize(1);
        assertThat(core.onlyRequest().rawPath()).isEqualTo("/api/auth/login");
    }

    @Test
    void defaultPoolFailingDoesNotSpillOverAndTheReadPoolKeepsServing() {
        core.respond("POST", "/api/auth/login", StubResponse.dropConnection());

        HttpResponse<String> write = http.json("POST", "/api/auth/login", "{}");
        HttpResponse<String> read = http.get("/api/trips");

        assertGatewayError(write.statusCode(), headers(write), write.body(), 502, "UPSTREAM_ERROR", "Service returned an invalid response", "/api/auth/login");
        assertThat(read.statusCode()).isEqualTo(200);
        assertThat(core.requests()).hasSize(1);
    }

    /** A typo in a route's pool name must not reach production as a 500 on that route. */
    @Test
    void everyRouteNamesAKnownPool() {
        List<Route> all = routes.getRoutes().collectList().block();

        assertThat(all).isNotEmpty();
        for (Route route : all) {
            Object pool = route.getMetadata().get(BackendPools.POOL_METADATA_KEY);
            assertThat(pool).as("backend-pool of route %s", route.getId())
                    .isIn(null, BackendPools.DEFAULT_POOL, BackendPools.READ_POOL);
            boolean catalog = route.getId().equals("catalog-read");
            assertThat(pools.forRoute(route)).as("pool of route %s", route.getId())
                    .isSameAs(catalog ? pools.readPool() : defaultPool);
        }
    }
}
