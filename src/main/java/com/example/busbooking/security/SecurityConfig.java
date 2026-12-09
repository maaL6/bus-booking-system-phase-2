package com.example.busbooking.security;

import com.example.busbooking.cache.AppCacheProperties;
import com.example.busbooking.exception.ApiErrorWriter;
import com.example.busbooking.security.ratelimit.*;
import jakarta.servlet.DispatcherType;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.*;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.context.NullSecurityContextRepository;
import org.springframework.web.cors.*;
import org.springframework.web.filter.CorsFilter;
import java.time.Clock;
import java.util.*;

@Configuration
@EnableConfigurationProperties(AuthRateLimitProperties.class)
public class SecurityConfig {
    /**
     * Shared counters in {@code redis-app} when the application cache is enabled (the same switch,
     * {@code app.cache.enabled}, that picks the no-op cache client); otherwise, as in tests and local
     * runs without Redis, the in-memory limiter of this replica. The in-memory limiter is also the
     * fallback while Redis is unreachable; after a Redis failure it is used for
     * {@code app.cache.circuit-open-duration} before Redis is tried again.
     */
    @Bean
    public AuthRateLimiter authRateLimiter(AuthRateLimitProperties properties, Clock clock,
            AppCacheProperties cache, ObjectProvider<StringRedisTemplate> redis) {
        var inMemory = new AuthRequestRateLimiter(properties, clock);
        if (!cache.isEnabled()) {
            return inMemory;
        }
        return new RedisAuthRateLimiter(redis.getObject(), properties, inMemory,
                cache.getCircuitOpenDuration(), System::nanoTime);
    }

    @Bean
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    public SecurityFilterChain apiSecurity(HttpSecurity http, JwtService jwt, CurrentUserLoader users,
            ApiErrorWriter errors, AuthRateLimiter limiter,
            @Value("${springdoc.api-docs.enabled:false}") boolean docsEnabled,
            @Value("${auth.cors.enabled:true}") boolean corsEnabled,
            @Value("${auth.cors.allowed-origins:}") List<String> allowedOrigins) throws Exception {
        var entryPoint = new JsonAuthenticationEntryPoint(errors);
        var deniedHandler = new JsonAccessDeniedHandler(errors);
        var jwtFilter = new JwtAuthenticationFilter(jwt, users, entryPoint);
        var rateFilter = new AuthRateLimitFilter(limiter, errors);
        var boundary = new ApiExceptionBoundaryFilter(errors);
        var corsSource = new UrlBasedCorsConfigurationSource();
        var cors = new CorsConfiguration();
        var origins = allowedOrigins.stream().map(String::strip).filter(origin -> !origin.isEmpty()).toList();
        if (origins.stream().anyMatch(origin -> origin.contains("*"))) {
            throw new IllegalStateException("CORS origins must use explicit origins without wildcards");
        }
        cors.setAllowedOrigins(origins);
        cors.setAllowedMethods(List.of("GET", "POST", "PUT", "DELETE", "OPTIONS"));
        cors.setAllowedHeaders(List.of("Authorization", "Content-Type", "Idempotency-Key"));
        cors.setExposedHeaders(List.of("Retry-After"));
        cors.setAllowCredentials(false);
        cors.setMaxAge(600L);
        corsSource.registerCorsConfiguration("/api/**", cors);
        var corsFilter = new CorsFilter(corsSource);
        corsFilter.setCorsProcessor(new JsonCorsProcessor(errors));

        http.csrf(csrf -> csrf.disable())
                .cors(corsConfig -> corsConfig.disable())
                .httpBasic(basic -> basic.disable())
                .formLogin(form -> form.disable())
                .logout(logout -> logout.disable())
                .requestCache(cache -> cache.disable())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .securityContext(context -> context.requireExplicitSave(true)
                        .securityContextRepository(new NullSecurityContextRepository()))
                .exceptionHandling(exceptions -> exceptions.authenticationEntryPoint(entryPoint).accessDeniedHandler(deniedHandler))
                .authorizeHttpRequests(access -> {
                    access.dispatcherTypeMatchers(DispatcherType.ERROR).permitAll();
                    access.requestMatchers(HttpMethod.POST, "/api/auth/register", "/api/auth/login",
                            "/api/auth/verify-email", "/api/auth/resend-verification").permitAll();
                    access.requestMatchers(HttpMethod.GET, "/api/auth/me").hasAnyRole("USER", "ADMIN", "SUPER_ADMIN");
                    access.requestMatchers(HttpMethod.GET, "/api/trips", "/api/trips/{id}").permitAll();
                    access.requestMatchers(HttpMethod.GET, "/api/locations").permitAll();
                    access.requestMatchers(HttpMethod.GET, "/api/users/me").hasAnyRole("USER", "ADMIN", "SUPER_ADMIN");
                    access.requestMatchers(HttpMethod.PUT, "/api/users/me").hasAnyRole("USER", "ADMIN", "SUPER_ADMIN");
                    access.requestMatchers(HttpMethod.GET, "/api/users/me/bookings").hasRole("USER");
                    access.requestMatchers(HttpMethod.POST, "/api/bookings").hasRole("USER");
                    access.requestMatchers(HttpMethod.GET, "/api/bookings/{id}").hasAnyRole("USER", "ADMIN", "SUPER_ADMIN");
                    access.requestMatchers(HttpMethod.DELETE, "/api/bookings/{id}").hasAnyRole("USER", "ADMIN", "SUPER_ADMIN");
                    access.requestMatchers("/api/admin/users/{userId}/role").hasRole("SUPER_ADMIN");
                    access.requestMatchers("/api/admin/**").hasAnyRole("ADMIN", "SUPER_ADMIN");
                    // Only health is exposed (management.endpoints.web.exposure.include); the rest stays denied.
                    access.requestMatchers(HttpMethod.GET, "/actuator/health", "/actuator/health/**").permitAll();
                    // Exists only when MANAGEMENT_EXPOSURE includes prometheus (internal networks only:
                    // the gateway's allow-list never routes /actuator/**). Aggregate counters, no PII.
                    access.requestMatchers(HttpMethod.GET, "/actuator/prometheus").permitAll();
                    if (docsEnabled) {
                        access.requestMatchers(HttpMethod.GET, "/swagger-ui/**", "/swagger-ui.html", "/v3/api-docs", "/v3/api-docs/**").permitAll();
                    }
                    access.anyRequest().denyAll();
                })
                .addFilterBefore(jwtFilter, UsernamePasswordAuthenticationFilter.class)
                .addFilterBefore(rateFilter, JwtAuthenticationFilter.class)
                .addFilterBefore(boundary, AuthRateLimitFilter.class);
        // Disabled behind the gateway, which answers CORS at the edge: a request with an Origin
        // header is then handled like any other request and gets no CORS headers from here.
        if (corsEnabled) {
            http.addFilterAt(corsFilter, CorsFilter.class);
        }
        return http.build();
    }
}
