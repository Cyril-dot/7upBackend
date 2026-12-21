package com.speedbet.api.config;

import com.speedbet.api.security.JwtAuthFilter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;
import org.springframework.http.HttpMethod;
import org.springframework.security.access.hierarchicalroles.RoleHierarchy;
import org.springframework.security.access.hierarchicalroles.RoleHierarchyImpl;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.AuthenticationProvider;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.config.annotation.authentication.configuration.AuthenticationConfiguration;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import java.util.List;

@Configuration
@EnableWebSecurity
@EnableMethodSecurity
public class SecurityConfig {

    private final JwtAuthFilter jwtAuthFilter;
    private final UserDetailsService userDetailsService;
    private final PasswordEncoder passwordEncoder;

    @Value("${app.platform.frontend-url:http://localhost:5173}")
    private String frontendUrl;

    @Value("${app.super-admin.path:/x-control-9f3a2b}")
    private String superAdminPath;

    public SecurityConfig(@Lazy JwtAuthFilter jwtAuthFilter,
                          UserDetailsService userDetailsService,
                          PasswordEncoder passwordEncoder) {
        this.jwtAuthFilter = jwtAuthFilter;
        this.userDetailsService = userDetailsService;
        this.passwordEncoder = passwordEncoder;
    }

    @Bean
    public SecurityFilterChain filterChain(HttpSecurity http) throws Exception {
        http
                .csrf(AbstractHttpConfigurer::disable)
                .cors(cors -> cors.configurationSource(corsConfigurationSource()))
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth

                        // ── Swagger / OpenAPI ──────────────────────────────────────────────
                        .requestMatchers(
                                "/swagger-ui/**",
                                "/swagger-ui.html",
                                "/v3/api-docs/**",
                                "/v3/api-docs.yaml",
                                "/api/geo/**"
                        ).permitAll()

                        // ── Auth ───────────────────────────────────────────────────────────
                        .requestMatchers(HttpMethod.POST, "/api/auth/**").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/auth/demo-login").permitAll()

                        // ── Fully public: all /api/public/** ──────────────────────────────
                        // Covers every sport controller's public routes in one rule:
                        //   MatchController       → /api/public/matches/**
                        //                           /api/public/football/**
                        //                           /api/public/leagues/**
                        //                           /api/public/cups/**
                        //                           /api/public/teams/**
                        //                           /api/public/standings/**
                        //                           /api/public/scorers/**
                        //                           /api/public/config
                        //   NbaMatchController    → /api/public/nba/**
                        //                           /api/public/basketball/**
                        //   NflMatchController    → /api/public/nfl/**
                        //   TennisMatchController → /api/public/tennis/**
                        //   MmaMatchController    → /api/public/mma/**
                        //   BaseballMatchController→/api/public/baseball/**
                        .requestMatchers(HttpMethod.GET, "/api/public/**").permitAll()

                        // ── Public unauthenticated match endpoints ────────────────────────
                        // Generic football / cross-sport
                        .requestMatchers(HttpMethod.GET, "/api/matches/live").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/matches/today").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/matches/upcoming").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/matches/future").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/matches/featured").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/matches/search").permitAll()
                        .requestMatchers(HttpMethod.POST,
                                "/api/wallet/deposit/flutterwave/gh/init",
                                "/api/wallet/deposit/flutterwave/ng/init"
                        ).authenticated()
                        // ── NBA / Basketball public unauthenticated ────────────────────────
                        .requestMatchers(HttpMethod.GET, "/api/nba/matches/live").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/nba/matches/today").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/nba/matches/upcoming").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/nba/matches/future").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/nba/matches/results").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/nba/standings").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/basketball/matches/live").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/basketball/matches/today").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/basketball/matches/upcoming").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/basketball/matches/future").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/basketball/matches/results").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/basketball/standings").permitAll()

                        .requestMatchers(HttpMethod.POST,
                                "/api/wallet/deposit/expresspay/verify"
                        ).authenticated()

                        // ── NFL public unauthenticated ────────────────────────────────────
                        .requestMatchers(HttpMethod.GET, "/api/nfl/matches/live").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/nfl/matches/today").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/nfl/matches/upcoming").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/nfl/matches/results").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/nfl/standings").permitAll()

                        // ── Tennis public unauthenticated ─────────────────────────────────
                        .requestMatchers(HttpMethod.GET, "/api/tennis/matches/live").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/tennis/matches/upcoming").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/tennis/matches/results").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/tennis/matches/featured").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/tennis/atp/rankings").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/tennis/wta/rankings").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/tennis/atp/tournaments").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/tennis/wta/tournaments").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/tennis/atp/live").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/tennis/wta/live").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/tennis/atp/upcoming").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/tennis/wta/upcoming").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/tennis/atp/matches").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/tennis/wta/matches").permitAll()

                        // ── MMA public unauthenticated ────────────────────────────────────
                        .requestMatchers(HttpMethod.GET, "/api/mma/matches/live").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/mma/matches/upcoming").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/mma/matches/results").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/mma/matches/featured").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/mma/espn/events").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/mma/espn/events/live").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/mma/espn/events/upcoming").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/mma/espn/events/finished").permitAll()

                        // ── Baseball public unauthenticated ───────────────────────────────
                        .requestMatchers(HttpMethod.GET, "/api/baseball/matches/live").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/baseball/matches/today").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/baseball/matches/upcoming").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/baseball/matches/results").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/baseball/standings").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/baseball/espn/live").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/baseball/espn/today").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/baseball/espn/upcoming").permitAll()

                        // ── Tips & webhooks ───────────────────────────────────────────────
                        // NOTE: /api/webhooks/** covers /api/webhooks/moolre automatically.
                        //       Moolre webhook identity is verified internally via the secret
                        //       field in the payload (see MoolreController.verifyWebhookSecret).
                        //       It ALSO covers /api/webhooks/telegram/{superAdminId} — the
                        //       per-SA support-bot webhook (v251); its identity is proven
                        //       internally via the X-Telegram-Bot-Api-Secret-Token header
                        //       (see SupportTelegramService.handleUpdate).
                        .requestMatchers(HttpMethod.GET,  "/api/tip/**").permitAll()
                        // Velora browser return (v264): Velora checkout redirects the
                        // customer's browser to our callback_url after payment; the
                        // non-POST handler 302s to the wallet page. The signed POST
                        // stays HMAC-validated inside VeloraController either way.
                        .requestMatchers("/api/webhooks/velora").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/webhooks/**").permitAll()
                        // ── Booking ───────────────────────────────────────────────────────
                        .requestMatchers(HttpMethod.POST, "/api/booking/redeem").permitAll()

                        // ── WebSocket & health ────────────────────────────────────────────
                        .requestMatchers("/ws/**").permitAll()
                        .requestMatchers("/actuator/health").permitAll()

                        // ── Moolre — deposit flow (authenticated) ─────────────────────────
                        // POST /api/wallet/deposit/moolre/init   — initiates USSD direct charge
                        // POST /api/wallet/deposit/moolre/verify — polls / verifies payment
                        .requestMatchers(HttpMethod.POST,
                                "/api/wallet/deposit/moolre/init",
                                "/api/wallet/deposit/moolre/verify"
                        ).authenticated()

                        // ── Moolre — admin upgrade flow (authenticated) ───────────────────
                        // POST /api/user/upgrade-to-admin/moolre/init — pays GHS 200 upgrade fee
                        .requestMatchers(HttpMethod.POST,
                                "/api/user/upgrade-to-admin/moolre/init"
                        ).authenticated()
                        // ── Moolre — USSD deposit flow (authenticated) ────────────────────
                        // POST /api/wallet/deposit/moolre/ussd/init   — initiates USSD direct charge
                        // POST /api/wallet/deposit/moolre/ussd/otp    — submits SMS/OTP code
                        // POST /api/wallet/deposit/moolre/ussd/verify — polls / verifies payment
                        .requestMatchers(HttpMethod.POST,
                                "/api/wallet/deposit/moolre/ussd/init",
                                "/api/wallet/deposit/moolre/ussd/otp",
                                "/api/wallet/deposit/moolre/ussd/verify"
                        ).authenticated()

                        // ── Moolre — Payment Link deposit flow (authenticated) ────────────
                        // POST /api/wallet/deposit/moolre/init   — generates hosted checkout link
                        // POST /api/wallet/deposit/moolre/verify — polls / verifies payment
                        .requestMatchers(HttpMethod.POST,
                                "/api/wallet/deposit/moolre/init",
                                "/api/wallet/deposit/moolre/verify"
                        ).authenticated()

                        // ── Moolre — admin upgrade flows (authenticated) ──────────────────
                        .requestMatchers(HttpMethod.POST,
                                "/api/user/upgrade-to-admin/moolre/init",
                                "/api/user/upgrade-to-admin/moolre/ussd/init"
                        ).authenticated()

                        // ── Web Rabbit — Ghana Mobile Money deposit (authenticated) ─────
                        // The webhook is covered by /api/webhooks/** above and uses HMAC.
                        .requestMatchers(HttpMethod.POST,
                                "/api/wallet/deposit/webrabbit-momo/init"
                        ).authenticated()
                        .requestMatchers(HttpMethod.GET,
                                "/api/wallet/deposit/webrabbit-momo/verify/**"
                        ).authenticated()

                        // ── Admin & super-admin ───────────────────────────────────────────
                        .requestMatchers("/api/site-owner/**").hasRole("SITE_OWNER")
                        .requestMatchers((superAdminPath + "/**")).hasRole("SUPER_ADMIN")
                        .requestMatchers("/api/super-admin/**").hasRole("SUPER_ADMIN")
                        .requestMatchers("/api/admin/kyc/**").hasRole("SUPER_ADMIN")
                        .requestMatchers("/api/admin/matches/auto", "/api/admin/matches/auto/**").hasAnyRole("ADMIN", "SUPER_ADMIN")
                        .requestMatchers("/api/admin/matches", "/api/admin/matches/**").hasAnyRole("ADMIN", "SUPER_ADMIN")
                        .requestMatchers("/api/admin/**").hasRole("ADMIN")

                                // ── NALOPAY — deposit + admin upgrade init (authenticated) ────────
// MoMo hits NALOPAY /clientapi/collection/ (approval prompt on handset);
// card/bank mint a hosted checkout session and return checkout_url.
// The callback (POST /api/webhooks/nalopay/{token}) is covered by the
// /api/webhooks/** permitAll rule above. NALOPAY does NOT sign callbacks —
// unlike the HMAC gateways — so identity is proven by a shared secret in the
// URL path, compared in constant time (NaloPayController.callback).
                                .requestMatchers(HttpMethod.POST,
                                        "/api/wallet/deposit/nalopay-momo/init",
                                        "/api/wallet/deposit/nalopay-card/init",
                                        "/api/wallet/deposit/nalopay-bank/init",
                                        "/api/user/upgrade-to-admin/nalopay-momo/init",
                                        "/api/user/upgrade-to-admin/nalopay-card/init"
                                ).authenticated()

                                .requestMatchers(HttpMethod.GET,
                                        "/api/wallet/deposit/nalopay/verify/**"
                                ).authenticated()
                        // ── Everything else requires auth ─────────────────────────────────
                        .anyRequest().authenticated()
                )
                // v275: never a bare 401/403. The default entry point
                // answered unauthenticated protected calls with an empty
                // 403 body, which the frontend could only render as
                // "Request failed (401)." while the session looked alive.
                // Unauthenticated -> 401 JSON; authenticated but wrong
                // role -> 403 JSON. Both carry a message field.
                .exceptionHandling(eh -> eh
                        .authenticationEntryPoint(unauthorizedEntryPoint())
                        .accessDeniedHandler(forbiddenDeniedHandler()))
                .authenticationProvider(authenticationProvider())
                .addFilterBefore(jwtAuthFilter, UsernamePasswordAuthenticationFilter.class);
        return http.build();
    }

    static AuthenticationEntryPoint unauthorizedEntryPoint() {
        return (req, res, ex) -> writeAuthError(res, 401,
                "Authentication required. Please log in again.");
    }

    static AccessDeniedHandler forbiddenDeniedHandler() {
        return (req, res, ex) -> writeAuthError(res, 403,
                "You do not have access to this.");
    }

    private static void writeAuthError(
            jakarta.servlet.http.HttpServletResponse res, int status, String message)
            throws java.io.IOException {
        res.setStatus(status);
        res.setContentType("application/json");
        res.getWriter().write("{\"success\":false,\"message\":\"" + message
                + "\",\"error\":\"" + message + "\"}");
    }

    @Bean
    public RoleHierarchy roleHierarchy() {
        RoleHierarchyImpl hierarchy = new RoleHierarchyImpl();
        hierarchy.setHierarchy("ROLE_SITE_OWNER > ROLE_SUPER_ADMIN\nROLE_SUPER_ADMIN > ROLE_ADMIN\nROLE_ADMIN > ROLE_USER");
        return hierarchy;
    }


    @Bean
    public org.springframework.security.access.expression.method.MethodSecurityExpressionHandler methodSecurityExpressionHandler(
            RoleHierarchy roleHierarchy) {
        var handler = new org.springframework.security.access.expression.method.DefaultMethodSecurityExpressionHandler();
        handler.setRoleHierarchy(roleHierarchy);
        return handler;
    }

    @Bean
    public CorsConfigurationSource corsConfigurationSource() {
        var config = new CorsConfiguration();

        var origins = new java.util.ArrayList<>(List.of(
                "http://localhost:5173",
                "http://localhost:5500",
                "http://localhost:4173",
                "http://localhost:3000",
                "http://localhost:8081",

                "https://speedbet.site",
                "https://www.speedbet.site",

                "https://futball-gamma.vercel.app",
                "https://futballadmin.vercel.app",

                "https://poikiloblastic-leeanne-gazeless.ngrok-free.dev",

                "https://www.futball.site",

                "https://superbet.vercel.app",

                // ── nxtbet ────────────────────────────────────────────
                "https://nxtbet.site",
                "https://www.nxtbet.site",
                "https://nxtbetadmin.vercel.app",

                // ── bett75 ────────────────────────────────────────────
                "https://bett75.com",
                "https://www.bett75.com",
                "https://bet75.vercel.app",
                "https://bet75-ui-1.vercel.app",
                "https://bet75admin.vercel.app",

                // ── zynobet ───────────────────────────────────────────
                "https://zynobet.site",
                "https://www.zynobet.site",
                "https://oddsking-ui.vercel.app",
                "https://zynobetadmin.vercel.app",

                // ── bet (new) ─────────────────────────────────────────
                "https://bet-sooty-omega.vercel.app",
                "https://bet-ej8t5pu7e-cyril-dots-projects.vercel.app",

                // ── bbet360 ───────────────────────────────────────────
                "https://bbet360.site",
                "https://www.bbet360.site",
                "https://winningbet-chi.vercel.app",

                // ── bet360admin ───────────────────────────────────────
                "https://bet360admin.vercel.app",
                "https://www.winningbbet.site",
                "https://winningbetadmin.vercel.app",
                "https://championbet-jade.vercel.app",

                // ── zynobet ───────────────────────────────────────────
                "https://zynobet.site",
                "https://www.zynobet.site",
                "https://oddsking-ui.vercel.app",
                "https://zynobetadmin.vercel.app",

                // ── zynobett (new) ────────────────────────────────────
                "https://zynobett.site",
                "https://www.zynobett.site",
                "https://championbett.site",
                "https://www.championbett.site",
                "https://championbet-jade.vercel.app",
                "https://championbetadmin.vercel.app",
                "https://pulsebetui.vercel.app",
                "https://winningbetadmin.vercel.app",
                "https://nexbetadmin.vercel.app",

                // ── pulsebett ─────────────────────────────────────────
                "https://pulsebett.site",
                "https://www.pulsebett.site",
                "https://pulsebetui.vercel.app",
                "https://pulsebetadmin.vercel.app",

                // ── omegabett ─────────────────────────────────────────
                "https://omega-bet-gh.vercel.app",
                "https://omegabett.site",
                "https://www.omegabett.site",
                "https://omega-bet-admin.vercel.app",

                // ── africabett (NEW) ──────────────────────────────────
                "https://africabett.site",
                "https://www.africabett.site",
                "https://africa-bet-ten.vercel.app",
                "https://africabett-admin.vercel.app",

                "https://crownbet-superadmin.vercel.app",

                // ── betchamp ──────────────────────────────────────────
                "https://bet-champ.vercel.app",
                "https://betchamp.site",
                "https://www.betchamp.site",

                // ── nexbett ───────────────────────────────────────────
                "https://nexbett.xyz",
                "https://www.nexbett.xyz",
                "https://nex-bet-pink.vercel.app",
                "https://nex-bet-admin.vercel.app",

                // ── crownbett ─────────────────────────────────────────
                "https://crown-bet-xi.vercel.app",
                "https://crownbett.xyz",
                "https://www.crownbett.xyz",
                "https://betnova-seven.vercel.app",
                // ── africabet / africabett ──────────────────────────────────
                "https://africabet.site",
                "https://www.africabet.site",
                "https://africabett.site",
                "https://www.africabett.site",
                "https://africa-bet-ten.vercel.app",
                "https://africabet-admin.vercel.app",
                "https://africabett-admin.vercel.app",
                "https://nex-bet-pink.vercel.app",
                "https://www.bettnova.xyz",
                "https://betnovasuper-admin.vercel.app",
                "https://bet-nova-admin.vercel.app",
                "https://omega-subadmin.vercel.app",
                "https://www.bbetnova.xyz",
                "https://nxt-bet-admin-ui.vercel.app",
                "https://eaglebet-ui.vercel.app",
                "https://africabett.xyz",
                "https://www.africabett.xyz",
                "https://www.eaglebett.xyz",
                "https://eaglebet-subadmin.vercel.app",
                "https://eaglebet-superadmin.vercel.app",
                "https://nexbetbg-qua5xs9p.manus.space",
                "https://royalbet-nine.vercel.app",
                "https://www.royallbett.com",
                // Apex origins are DIFFERENT origins to CORS — a browser on the
                // bare domain gets 403 "Invalid CORS request" on every API call
                // if only the www host is listed (RoyalBet deposit bug,
                // diagnosed live 2026-10-15: init returned 403 from the apex
                // while the same request from www reached the gateway fine).
                "https://royallbett.com",
                "https://www.bet360africa.xyz",
                "https://bet360africa-admin.vercel.app",
                "https://bet360africa-superadmin.vercel.app",
                "https://titanbet-opal.vercel.app",
                "https://royalbet-admin.vercel.app",
                "https://royalbet-superadmin.vercel.app",
                "https://eliteprime-ui.vercel.app",
                "https://mighty-stake-ui.vercel.app",
                "https://titan-bet-tau.vercel.app",
                "https://powerbet-phi.vercel.app",
                "https://www.powerbett.xyz",
                "https://powerbet-admin.vercel.app",
                "https://powerbetsuperadmin.vercel.app",
                "http://skybet.space",
                "https://www.skybet.space",
                "https://www.skybet.space",
                "https://eliteprime-ui-phi.vercel.app",
                "https://www.elitteprime.xyz",
                "https://skybetsuper-admin.vercel.app",
                "https://eliteprime-superadmin.vercel.app",
                "https://www.omegahbet.com",
                "https://omegabet-sub-admin.vercel.app",
                "https://hotbet-teal.vercel.app",
                "https://www.superrbett.com",
                "https://lucky-stake-orcin.vercel.app",
                "https://lucky-stake-orcin.vercel.app",
                "https://megasport-bay.vercel.app",
                "https://plus-bet.vercel.app",
                "https://megasport-jet.vercel.app",
                "https://megasport-jet.vercel.app/",
                "https://plusbet.vercel.app",
                "https://msport-clone.vercel.app",
                "https://www.superrbett.xyz",
                "https://superrbett.xyz",
                "https://luckysttake.site",
                "https://lucky-stake-mu.vercel.app",
                "https://megasport-puce.vercel.app",
                "https://www.luckysttake.site",
                "https://plusbet-delta.vercel.app",
                "https://www.plusbett.site",
                "https://plusbett.site",
                "https://www.megasportt.com",
                "https://www.eliteprime.site",
                "https://www.eliteprime.site/",

                // ── blazebet / bet360-africa ──────────────────────────
                "https://blaze-bet.vercel.app",
                "https://bet360-africa.vercel.app",

                // ── hotbet ────────────────────────────────────────────
                "https://hotbet-tau.vercel.app",

                // ── 7up ───────────────────────────────────────────────
                "https://7up-six.vercel.app",

                // ── playbett ──────────────────────────────────────────
                "https://playbett.xyz",
                "https://www.playbett.xyz",

                // ── 7upsport ──────────────────────────────────────────
                "https://7upsport.com",
                "https://www.7upsport.com"
        ));

        if (frontendUrl != null && !frontendUrl.isBlank() && !origins.contains(frontendUrl)) {
            origins.add(frontendUrl);
        }

        config.setAllowedOrigins(origins);
        config.setAllowedMethods(List.of(
                "GET",
                "POST",
                "PUT",
                "PATCH",
                "DELETE",
                "OPTIONS"
        ));
        config.setAllowedHeaders(List.of("*"));
        config.setExposedHeaders(List.of("Authorization"));
        config.setAllowCredentials(true);
        config.setMaxAge(3600L);

        var source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", config);

        return source;
    }

    @Bean
    public AuthenticationProvider authenticationProvider() {
        var provider = new DaoAuthenticationProvider();
        provider.setUserDetailsService(userDetailsService);
        provider.setPasswordEncoder(passwordEncoder);
        return provider;
    }

    @Bean
    public AuthenticationManager authenticationManager(AuthenticationConfiguration config) throws Exception {
        return config.getAuthenticationManager();
    }
}
