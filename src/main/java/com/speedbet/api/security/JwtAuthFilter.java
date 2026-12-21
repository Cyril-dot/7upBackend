package com.speedbet.api.security;

import io.jsonwebtoken.ExpiredJwtException;
import io.jsonwebtoken.JwtException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.lang.NonNull;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.web.authentication.WebAuthenticationDetailsSource;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

@Component
@RequiredArgsConstructor
public class JwtAuthFilter extends OncePerRequestFilter {

    private final JwtService jwtService;
    private final UserDetailsService userDetailsService;

    /**
     * v272: paths that must work with NO valid session. The frontend
     * attaches any stored token to every request, so a user whose old
     * token expired got 401 "Token expired" on POST /api/auth/register
     * and /login before SecurityConfig's permitAll ever ran — "I can't
     * create an account" (and can't log in to fix it). On these paths a
     * bad/expired token is ignored and the request proceeds
     * unauthenticated; on protected paths it still 401s, now with a
     * "message" field the frontend actually displays.
     */
    private boolean isPublicPath(HttpServletRequest req) {
        String path = req.getRequestURI();
        String method = req.getMethod();
        if ("POST".equals(method) && path.startsWith("/api/auth/")) return true;
        if (path.startsWith("/api/public/") || path.startsWith("/api/geo/")
                || path.startsWith("/swagger-ui") || path.startsWith("/v3/api-docs")) return true;
        if ("GET".equals(method)) {
            String[] publicGets = {"/api/matches/", "/api/nba/", "/api/nfl/",
                    "/api/tennis/", "/api/mma/", "/api/baseball/", "/api/basketball/"};
            for (String prefix : publicGets) if (path.startsWith(prefix)) return true;
        }
        return false;
    }

    private void reject(HttpServletResponse res, String message) throws IOException {
        res.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        res.setContentType("application/json");
        res.getWriter().write("{\"success\":false,\"message\":\"" + message
                + "\",\"error\":\"" + message + "\"}");
    }

    @Override
    protected void doFilterInternal(@NonNull HttpServletRequest req,
                                    @NonNull HttpServletResponse res,
                                    @NonNull FilterChain chain) throws ServletException, IOException {
        var authHeader = req.getHeader("Authorization");
        if (authHeader == null || !authHeader.startsWith("Bearer ")) {
            chain.doFilter(req, res);
            return;
        }

        var token = authHeader.substring(7);
        String username;

        try {
            username = jwtService.extractUsername(token);
        } catch (ExpiredJwtException e) {
            if (isPublicPath(req)) { chain.doFilter(req, res); return; }
            reject(res, "Token expired, please log in again");
            return;
        } catch (JwtException e) {
            if (isPublicPath(req)) { chain.doFilter(req, res); return; }
            reject(res, "Invalid token");
            return;
        }

        if (username == null || username.isBlank()) {
            // v275: a signed token with no subject used to fall through
            // unauthenticated into Spring's bare 403 (no JSON body), which
            // the frontend could only show as "Request failed (401).".
            // Public paths ignore it; protected paths get the same clean
            // 401 + message as every other dead token.
            if (isPublicPath(req)) { chain.doFilter(req, res); return; }
            reject(res, "Invalid token");
            return;
        }

        if (SecurityContextHolder.getContext().getAuthentication() == null) {
            org.springframework.security.core.userdetails.UserDetails userDetails;
            try {
                userDetails = userDetailsService.loadUserByUsername(username);
            } catch (org.springframework.security.core.userdetails.UsernameNotFoundException e) {
                // Token for a deleted/renamed account: public paths proceed,
                // protected paths get a clean 401 instead of a 500.
                if (isPublicPath(req)) { chain.doFilter(req, res); return; }
                reject(res, "Invalid token");
                return;
            }
            if (jwtService.isValid(token, userDetails)) {
                var auth = new UsernamePasswordAuthenticationToken(
                        userDetails, null, userDetails.getAuthorities());
                auth.setDetails(new WebAuthenticationDetailsSource().buildDetails(req));
                SecurityContextHolder.getContext().setAuthentication(auth);
            } else if (!isPublicPath(req)) {
                reject(res, "Token expired, please log in again");
                return;
            }
        }
        chain.doFilter(req, res);
    }
}
