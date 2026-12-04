package com.speedbet.api.common;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * Public build version — lets anyone prove which backend release is
 * actually deployed, with a single curl:
 *   curl https://sevenupbackend-kwnv.onrender.com/api/public/version
 *
 * v238: added because the admin referral code kept "changing daily" after
 * v234, and there was no way to tell from outside whether the v234
 * backend had actually deployed or the old build was still running.
 * Bump VERSION on every release. Render auto-deploys from GitHub main;
 * if this endpoint does not return the newest version after a push,
 * the deploy did not happen — check Render, not the code.
 */
@RestController
@RequestMapping("/api/public/version")
public class VersionController {

    /** Current backend release. Bump on every release. */
    public static final String VERSION = "v244";

    @GetMapping
    public ResponseEntity<Map<String, Object>> version() {
        return ResponseEntity.ok(Map.of(
                "version", VERSION,
                "backend", "7upBackend"));
    }
}
