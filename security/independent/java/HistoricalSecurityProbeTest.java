package com.example.busbooking;

import com.example.busbooking.business.port.repository.EmailVerificationRepository;
import com.example.busbooking.business.port.repository.BookingRepository;
import com.example.busbooking.business.port.repository.TripRepository;
import com.example.busbooking.business.port.security.VerificationCodeProvider;
import com.example.busbooking.business.service.BookingService;
import com.example.busbooking.domain.model.Trip;
import com.example.busbooking.domain.enums.TripStatus;
import com.example.busbooking.security.JwtService;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.http.MediaType;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.Instant;
import java.util.Base64;
import java.util.Optional;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class HistoricalSecurityProbeTest {
    @Autowired JdbcTemplate jdbc;
    @Autowired EmailVerificationRepository verifications;
    @Autowired VerificationCodeProvider codes;
    @Autowired JavaMailSenderImpl mail;
    @Autowired JwtService jwt;
    @Autowired MockMvc mvc;

    @AfterEach void cleanup() {
        jdbc.update("DELETE FROM bookings WHERE user_id IN (SELECT id FROM users WHERE email LIKE 'independent.probe.%@example.com')");
        jdbc.update("DELETE FROM trips WHERE route_id IN (SELECT id FROM routes WHERE origin_id IN (SELECT id FROM locations WHERE name LIKE 'Independent Probe %'))");
        jdbc.update("DELETE FROM routes WHERE origin_id IN (SELECT id FROM locations WHERE name LIKE 'Independent Probe %')");
        jdbc.update("DELETE FROM vehicles WHERE operator_id IN (SELECT id FROM bus_operators WHERE email='independent.probe.operator@example.com')");
        jdbc.update("DELETE FROM bus_operators WHERE email='independent.probe.operator@example.com'");
        jdbc.update("DELETE FROM users WHERE email LIKE 'independent.probe.%@example.com'");
        jdbc.update("DELETE FROM locations WHERE name LIKE 'Independent Probe %'");
    }
    long user(String suffix, boolean verified) {
        return jdbc.queryForObject("INSERT INTO users(full_name,email,password,phone,role_id,status,email_verified) VALUES ('Probe',?, 'synthetic-hash', '0901234567',(SELECT id FROM roles WHERE name='USER'),'ACTIVE',?) RETURNING id", Long.class, "independent.probe." + suffix + "@example.com", verified);
    }
    @Test void persistedChallengesAreBoundToTheAccount() {
        long a=user("a",false), b=user("b",false);
        Instant now=Instant.parse("2026-01-01T00:00:00Z");
        for (var entry : new Object[][]{{a,"independent.probe.a@example.com","111111"},{b,"independent.probe.b@example.com","222222"}}) {
            jdbc.update("INSERT INTO email_verifications(user_id,code_hash,sent_at,expires_at) VALUES (?,?,?,?)",entry[0], codes.digest((String)entry[1],(String)entry[2]),java.sql.Timestamp.from(now),java.sql.Timestamp.from(now.plusSeconds(600)));
        }
        assertFalse(verifications.verify("independent.probe.b@example.com",codes.digest("independent.probe.b@example.com","111111"),Clock.fixed(now,java.time.ZoneOffset.UTC),5));
        assertEquals(1,jdbc.queryForObject("SELECT failed_attempts FROM email_verifications WHERE user_id=?",Integer.class,b));
        assertTrue(verifications.verify("independent.probe.a@example.com",codes.digest("independent.probe.a@example.com","111111"),Clock.fixed(now,java.time.ZoneOffset.UTC),5));
        assertFalse(jdbc.queryForObject("SELECT email_verified FROM users WHERE id=?",Boolean.class,b));
    }
    @Test void smtpConnectionReadWriteTimeoutsAreFinite() {
        var p=mail.getJavaMailProperties();
        for (String key : new String[]{"mail.smtp.connectiontimeout","mail.smtp.timeout","mail.smtp.writetimeout"}) {
            assertTrue(Long.parseLong(p.getProperty(key,"0"))>0,key+" must have a positive timeout");
        }
    }
    @Test void jwtAlgorithmIsRs256ForLaterSecurityPolicy() {
        String header = new String(Base64.getUrlDecoder().decode(jwt.issue(42L).value().split("\\.")[0]));
        assertTrue(header.contains("\"RS256\""),"Later security policy expects RS256; historical HS256 is a compatibility difference, not proof of exploitation");
    }
    @Test void departedTripMustNotBeBookable() {
        TripRepository trips=mock(TripRepository.class); BookingRepository bookings=mock(BookingRepository.class);
        var departure=LocalDateTime.now().minusDays(1);
        var trip=new Trip(11L,12L,13L,departure,departure.plusHours(1),BigDecimal.TEN,5,TripStatus.SCHEDULED);
        when(trips.findByIdForUpdate(11L)).thenReturn(Optional.of(trip));
        when(trips.updateAvailableSeats(11L,-1)).thenReturn(true);
        var service=new BookingService(bookings,trips);
        assertThrows(RuntimeException.class,()->service.create(22L,11L,"Passenger","0901234567",1),"Past departures should be rejected before seat changes");
        verify(trips,never()).updateAvailableSeats(anyLong(),anyInt());
    }
    @Test void databaseLockAndStatementTimeoutsAreBounded() {
        String lock=jdbc.queryForObject("SHOW lock_timeout",String.class);
        String statement=jdbc.queryForObject("SHOW statement_timeout",String.class);
        assertNotEquals("0",lock,"No PostgreSQL lock timeout on test datasource");
        assertNotEquals("0",statement,"No PostgreSQL statement timeout on test datasource");
    }
    @Test void locationResultsAreBoundedAt100() throws Exception {
        for (int i=0;i<101;i++) jdbc.update("INSERT INTO locations(name,province,address) VALUES (?, 'Probe province', ?)","Independent Probe "+i,"Probe address "+i);
        String body=mvc.perform(get("/api/locations").param("q","Independent Probe")).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        var json=new tools.jackson.databind.ObjectMapper().readTree(body);
        assertTrue(json.isArray() && json.size()<=100,"Location search must return at most 100 rows; got "+json.size());
    }
    @Test void profileRejectsPrivilegeFieldsAndPreservesRole() throws Exception {
        long id=user("profile",true); String token=jwt.issue(id).value();
        mvc.perform(put("/api/users/me").header("Authorization","Bearer "+token).contentType(MediaType.APPLICATION_JSON).content("{\"fullName\":\"Probe\",\"phone\":\"0901234567\",\"role\":\"ADMIN\"}")).andExpect(status().isBadRequest());
        assertEquals("USER",jdbc.queryForObject("SELECT r.name FROM users u JOIN roles r ON r.id=u.role_id WHERE u.id=?",String.class,id));
    }
    @Test void forwardedHeaderCannotBypassPeerQuota() throws Exception {
        for (int i=0;i<11;i++) {
            final int n=i;
            int status=mvc.perform(post("/api/auth/login").with(req->{req.setRemoteAddr("192.0.2.111");return req;}).header("X-Forwarded-For","198.51.100."+(n+1)).contentType(MediaType.APPLICATION_JSON).content("{\"email\":\"unknown@example.com\",\"password\":\"BadPassword123\"}")).andReturn().getResponse().getStatus();
            if(i<10) assertNotEquals(429,status); else assertEquals(429,status);
        }
    }
    @Test void distinctPeerHasSeparateQuotaDespiteSameForwardedHeader() throws Exception {
        int status=mvc.perform(post("/api/auth/login").with(req->{req.setRemoteAddr("192.0.2.112");return req;}).header("X-Forwarded-For","198.51.100.1").contentType(MediaType.APPLICATION_JSON).content("{\"email\":\"unknown@example.com\",\"password\":\"BadPassword123\"}")).andReturn().getResponse().getStatus();
        assertNotEquals(429,status);
    }
    long futureTrip() {
        long a=jdbc.queryForObject("INSERT INTO locations(name,province,address) VALUES ('Independent Probe Origin','Probe','Origin') RETURNING id",Long.class);
        long b=jdbc.queryForObject("INSERT INTO locations(name,province,address) VALUES ('Independent Probe Destination','Probe','Destination') RETURNING id",Long.class);
        long route=jdbc.queryForObject("INSERT INTO routes(origin_id,destination_id,estimated_duration_minutes,status) VALUES (?,?,120,'ACTIVE') RETURNING id",Long.class,a,b);
        long operator=jdbc.queryForObject("INSERT INTO bus_operators(name,address,phone,email,status) VALUES ('Probe Operator','Probe','0901234567','independent.probe.operator@example.com','ACTIVE') RETURNING id",Long.class);
        long vehicle=jdbc.queryForObject("INSERT INTO vehicles(operator_id,license_plate,vehicle_type,seat_capacity,status) VALUES (?,'PROBE-100','SLEEPER',10,'ACTIVE') RETURNING id",Long.class,operator);
        return jdbc.queryForObject("INSERT INTO trips(route_id,vehicle_id,departure_time,arrival_time,price,available_seats,status) VALUES (?,?,localtimestamp+interval '1 day',localtimestamp+interval '1 day 2 hours',100,10,'SCHEDULED') RETURNING id",Long.class,route,vehicle);
    }
    org.springframework.test.web.servlet.ResultActions createBooking(long uid,long trip,String key,int quantity) throws Exception {
        String body="{\"tripId\":"+trip+",\"passengerName\":\"Probe\",\"passengerPhone\":\"0901234567\",\"quantity\":"+quantity+"}";
        return mvc.perform(post("/api/bookings").header("Authorization","Bearer "+jwt.issue(uid).value()).header("Idempotency-Key",key).contentType(MediaType.APPLICATION_JSON).content(body));
    }
    long responseId(org.springframework.test.web.servlet.ResultActions result) throws Exception {
        return new tools.jackson.databind.ObjectMapper().readTree(result.andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).path("id").asLong();
    }
    @Test void sameIdempotencyKeyForDifferentUsersHasSeparateStableBookings() throws Exception {
        long one=user("one",true), two=user("two",true), trip=futureTrip();
        long first=responseId(createBooking(one,trip,"independent-key-1",1));
        long second=responseId(createBooking(two,trip,"independent-key-1",1));
        assertNotEquals(first,second);
        assertEquals(first,responseId(createBooking(one,trip,"independent-key-1",1)),"Replay must reuse first user's booking");
        assertEquals(second,responseId(createBooking(two,trip,"independent-key-1",1)),"Replay must reuse second user's booking");
    }
    @Test void failedRequestDoesNotConsumeIdempotencyKey() throws Exception {
        long uid=user("idem",true), trip=futureTrip();
        int error=createBooking(uid,trip,"independent-key-2",999).andReturn().getResponse().getStatus();
        assertTrue(error>=400 && error<500,"Oversized booking should fail");
        long created=responseId(createBooking(uid,trip,"independent-key-2",1));
        assertEquals(created,responseId(createBooking(uid,trip,"independent-key-2",1)),"Successful retry must be idempotent after prior failure");
    }
    @Test void openApiDocumentsSecurityAndBookingOperations() throws Exception {
        String body=mvc.perform(get("/v3/api-docs")).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        var root=new tools.jackson.databind.ObjectMapper().readTree(body);
        assertTrue(root.path("paths").has("/api/bookings"));
        assertTrue(root.path("components").path("securitySchemes").has("bearerAuth"));
    }
}
