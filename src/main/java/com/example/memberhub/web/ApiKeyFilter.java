package com.example.memberhub.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Tenant-scoped API keys with two roles. A key only works for its own tenant.
 *  - agent: member lookup/search, call list, outcomes
 *  - admin: everything, including ingest and the admin view
 *  - export: only the bulk exports under /exports (Orchard's daily SMS pull), nothing else
 * Keys arrive as "Authorization: Bearer KEY", "X-API-Key: KEY", or HTTP Basic (any user, key as
 * password) so the admin page can be opened in a browser. Keys never go in URLs.
 */
@Component
@Order(2)
public class ApiKeyFilter extends OncePerRequestFilter {
    private static final Pattern API = Pattern.compile("^/api/v1/tenants/([^/]+)(/.*)?$");
    private static final Pattern ADMIN_PAGE = Pattern.compile("^/admin/([^/]+)/?$");

    record Key(String tenant, String role, byte[] secret) {}

    private final List<Key> keys = new ArrayList<>();

    public ApiKeyFilter(@Value("${app.api-keys}") String config, @Value("${DATABASE_URL:}") String databaseUrl) {
        if (!databaseUrl.isBlank() && config.contains("dev-admin-key")) {
            // Deployed against a real database: refuse to start with the published local keys.
            throw new IllegalStateException("API_KEYS must be set when DATABASE_URL is set");
        }
        for (String entry : config.split(",")) {
            String[] p = entry.trim().split(":", 3);
            if (p.length == 3 && !p[2].isBlank()) {
                keys.add(new Key(p[0], p[1], p[2].getBytes(StandardCharsets.UTF_8)));
            }
        }
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws ServletException, IOException {
        String path = req.getRequestURI();
        String tenant;
        boolean adminOnly;
        boolean exportPath = false;
        Matcher api = API.matcher(path);
        Matcher page = ADMIN_PAGE.matcher(path);
        if (api.matches()) {
            tenant = api.group(1);
            String rest = api.group(2) == null ? "" : api.group(2);
            adminOnly = rest.startsWith("/admin");
            exportPath = rest.startsWith("/exports");
        } else if (page.matches()) {
            tenant = page.group(1);
            adminOnly = true;
        } else {
            chain.doFilter(req, res);   // health probes and unknown paths (404)
            return;
        }

        Key key = authenticate(req);
        if (key == null) {
            if (page.matches()) res.setHeader("WWW-Authenticate", "Basic realm=\"member-hub admin\"");
            deny(res, 401, "unauthenticated");
            return;
        }
        if (!key.tenant().equals(tenant)) {
            deny(res, 403, "forbidden");
            return;
        }
        boolean allowed = switch (key.role()) {
            case "admin" -> true;
            case "agent" -> !adminOnly && !exportPath;
            case "export" -> exportPath;
            default -> false;
        };
        if (!allowed) {
            deny(res, 403, "forbidden");
            return;
        }
        req.setAttribute("auth.role", key.role());
        chain.doFilter(req, res);
    }

    private Key authenticate(HttpServletRequest req) {
        String presented = req.getHeader("X-API-Key");
        String auth = req.getHeader("Authorization");
        if (presented == null && auth != null) {
            if (auth.regionMatches(true, 0, "Bearer ", 0, 7)) {
                presented = auth.substring(7).trim();
            } else if (auth.regionMatches(true, 0, "Basic ", 0, 6)) {
                try {
                    String decoded = new String(Base64.getDecoder().decode(auth.substring(6).trim()), StandardCharsets.UTF_8);
                    int colon = decoded.indexOf(':');
                    presented = colon >= 0 ? decoded.substring(colon + 1) : null;
                } catch (IllegalArgumentException e) {
                    presented = null;
                }
            }
        }
        if (presented == null || presented.isEmpty()) return null;
        byte[] p = presented.getBytes(StandardCharsets.UTF_8);
        Key match = null;
        for (Key k : keys) {
            if (MessageDigest.isEqual(k.secret(), p)) match = k;   // constant-time compare, no early exit
        }
        return match;
    }

    private static void deny(HttpServletResponse res, int status, String error) throws IOException {
        res.setStatus(status);
        res.setContentType("application/json");
        res.getWriter().write("{\"error\":\"" + error + "\"}");
    }
}
