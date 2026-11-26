package com.example.busbooking.security;

import com.example.busbooking.exception.ApiErrorWriter;
import com.example.busbooking.exception.DatabaseBusy;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
import org.springframework.http.HttpHeaders;
import org.springframework.web.filter.OncePerRequestFilter;
import java.io.IOException;

public final class ApiExceptionBoundaryFilter extends OncePerRequestFilter {
    private final ApiErrorWriter errors;
    public ApiExceptionBoundaryFilter(ApiErrorWriter errors) { this.errors = errors; }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        try { chain.doFilter(request, response); }
        catch (RuntimeException failure) {
            if (response.isCommitted()) { throw failure; }
            if (DatabaseBusy.matches(failure)) {
                // e.g. the JWT filter's user lookup could not get a pooled connection in time.
                response.setHeader(HttpHeaders.RETRY_AFTER, DatabaseBusy.RETRY_AFTER_SECONDS);
                errors.write(request, response, DatabaseBusy.STATUS, DatabaseBusy.CODE, DatabaseBusy.MESSAGE);
                return;
            }
            errors.write(request, response, 500, "INTERNAL_ERROR", "An internal error occurred");
        }
    }
}
