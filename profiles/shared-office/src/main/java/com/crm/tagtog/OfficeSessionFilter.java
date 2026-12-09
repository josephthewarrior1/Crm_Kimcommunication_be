package com.crm.tagtog;

import java.io.IOException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/** The bearer is only a lookup key. The database authenticates it before assigning an office. */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 9)
public final class OfficeSessionFilter extends OncePerRequestFilter {
    private static final ThreadLocal<String> SESSION_HASH = new ThreadLocal<>();

    static String currentHash() { return SESSION_HASH.get(); }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String token = TagtogService.bearer(request.getHeader("Authorization"));
        // A callback or management bearer must never influence the scope chosen by IAM.
        String path = request.getRequestURI().substring(request.getContextPath().length());
        if (token != null && token.matches("[A-Za-z0-9_-]{43}") && !path.startsWith("/api/tagtog/")) {
            SESSION_HASH.set(TagtogService.digest(token));
        }
        try {
            chain.doFilter(request, response);
        } finally {
            SESSION_HASH.remove();
        }
    }
}
