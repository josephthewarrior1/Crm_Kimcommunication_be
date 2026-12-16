package com.crm.tagtog;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import java.io.IOException;
import java.util.Map;

@Component @Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class TagtogAccessFilter extends OncePerRequestFilter {
    private final TagtogProperties config;
    private final TagtogService service;
    private final ObjectMapper json;
    public TagtogAccessFilter(TagtogProperties config, TagtogService service, ObjectMapper json) {
        this.config = config; this.service = service; this.json = json;
    }
    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        String normalized = path.replace('\\', '/').replaceAll("/+", "/");
        String servletPath = request.getServletPath();
        if (!config.enabled || !(normalized.startsWith("/api") || servletPath != null && servletPath.startsWith("/api"))) {
            chain.doFilter(request, response); return;
        }
        try {
            if (path.contains("%") || path.contains(";") || path.contains("\\") || path.contains("//")
                    || path.indexOf(0) >= 0 || path.matches(".*/\\.\\.?(/.*)?"))
                throw new TagtogException(400, "INVALID_PATH", "Invalid API path");
            if ("OPTIONS".equals(request.getMethod())) { chain.doFilter(request, response); return; }
            if (path.equals("/api/auth/login") || path.equals("/api/auth/register")
                    || path.matches("/api/users/[^/]+/password(/.*)?") || path.startsWith("/api/dev"))
                throw new TagtogException(403, "CENTRAL_LOGIN_REQUIRED", "Use TAGTOG to manage your login");
            if (config.roleManagementEnabled && isNativePermissionWrite(request.getMethod(), path))
                throw new TagtogException(403, "CRM_MANAGEMENT_CENTRALIZED", "Manage CRM permissions in TAGTOG");
            if (!exempt(request.getMethod(), path))
                service.authorize(TagtogService.bearer(request.getHeader("Authorization")), request.getMethod(), path);
            response.setHeader("Cache-Control", "no-store");
        } catch (TagtogException ex) {
            response.setStatus(ex.status); response.setContentType("application/json"); response.setHeader("Cache-Control", "no-store");
            json.writeValue(response.getOutputStream(), Map.of("error", ex.code, "message", ex.getMessage())); return;
        }
        chain.doFilter(request, response);
    }
    private boolean isNativePermissionWrite(String method, String path) {
        return ("PUT".equals(method) && path.matches("/api/users/[^/]+/(profile|role|allowed-events)/?"))
                || (("PUT".equals(method) || "DELETE".equals(method)) && path.matches("/api/tagtog/admin/links/[^/]+/?"))
                || ("DELETE".equals(method) && path.matches("/api/users/[^/]+/?"));
    }

    private boolean exempt(String method, String path) {
        // This self-only read validates a Portal IAM bearer before any native profile exists.
        if ("GET".equals(method) && path.equals("/api/tagtog/profile-readiness")) return true;
        if (("GET".equals(method) || "PUT".equals(method))
                && path.matches("/api/tagtog/management/users/[^/]+/(account|permissions)")) return true;
        if ("POST".equals(method) && (path.equals("/api/tagtog/exchange") || path.equals("/api/auth/logout"))) return true;
        // Only these office operations authenticate a current IAM office administrator themselves.
        if ("POST".equals(method) && path.matches("/api/tagtog/office/staff/[1-9][0-9]{0,18}/provision")) return true;
        if (("GET".equals(method) || "PUT".equals(method))
                && path.matches("/api/tagtog/office/staff/[1-9][0-9]{0,18}/role")) return true;
        // Mapping endpoints have their own live IAM SUPER_ADMIN checks.
        if (path.startsWith("/api/tagtog/admin/")) return true;
        // Numeric tracking IDs are not a tenant-safe public capability. In SSO mode
        // they use the same authenticated company check as every other API read.
        return false;
    }
}
