package com.speedbet.api.match;

import com.speedbet.api.common.ApiException;
import com.speedbet.api.common.ApiResponse;
import com.speedbet.api.odds.Odds;
import com.speedbet.api.odds.OddsRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.web.bind.annotation.*;

import java.util.*;

@Slf4j
@RestController
@RequestMapping("/api/public/admin-matches")
@RequiredArgsConstructor
public class AdminMatchPublicController {

    private final MatchRepository matchRepo;
    private final OddsRepository  oddsRepo;
    private final AdminMatchOddsService oddsService;

    /* v243: cached 15s (see CacheConfig adminMatches) — this list is fetched
       on every home-page load and every 5s live tick. */
    @Cacheable(value = "adminMatches", key = "'all'")
    @GetMapping
    public ResponseEntity<ApiResponse<List<Match>>> allAdminMatches() {
        List<Match> matches = matchRepo.findBySourceOrderByKickoffAtDesc(MatchSource.ADMIN_CREATED);
        log.info("GET /api/public/admin-matches — {} match(es)", matches.size());
        return ResponseEntity.ok(ApiResponse.ok(matches));
    }

    /* v243: cached 15s — live games are re-checked by the 5s worker, so a 15s
       staleness window is acceptable and matches the liveScores 10s precedent. */
    @Cacheable(value = "adminMatches", key = "'live'")
    @GetMapping("/live")
    public ResponseEntity<ApiResponse<List<Match>>> liveAdminMatches() {
        // Live phases: LIVE + HALF_TIME + SECOND_HALF (the feed live endpoint
        // already includes all three — HALF_TIME used to vanish from it too).
        // Returning only "LIVE" hid auto matches for 60 of their 105 minutes.
        List<Match> matches = matchRepo.findBySourceAndStatusIn(
                MatchSource.ADMIN_CREATED, List.of("LIVE", "HALF_TIME", "SECOND_HALF"));
        log.info("GET /api/public/admin-matches/live — {} match(es)", matches.size());
        return ResponseEntity.ok(ApiResponse.ok(matches));
    }

    /* v243: cached 15s — a newly created game appears within 15s. */
    @Cacheable(value = "adminMatches", key = "'upcoming'")
    @GetMapping("/upcoming")
    public ResponseEntity<ApiResponse<List<Match>>> upcomingAdminMatches() {
        List<Match> matches = matchRepo.findBySourceAndStatus(MatchSource.ADMIN_CREATED, "SCHEDULED");
        log.info("GET /api/public/admin-matches/upcoming — {} match(es)", matches.size());
        return ResponseEntity.ok(ApiResponse.ok(matches));
    }

    /* v250: batch odds for the 5s live tick — ONE call per refresh instead
       of one /odds/all per live match (~26 calls per tick at peak, each
       two DB queries, uncached). Each ID goes through the per-match
       "odds" cache (15s TTL) in AdminMatchOddsService. Unknown / bad /
       non-admin IDs are skipped silently — same as the old per-match
       behaviour, where a failed fetch drops that match. Cap 100; the
       tick never sends more than ~30. Placed before the /{id} mappings:
       /odds/batch is a distinct 2-segment path (/{id} is 1 segment),
       so there is no route conflict — Spring prefers the literal. */
    @GetMapping("/odds/batch")
    public ResponseEntity<ApiResponse<Map<String, Object>>> adminMatchOddsBatch(
            @RequestParam(required = false) String ids) {
        Map<String, Object> out = new LinkedHashMap<>();
        int asked = 0;
        if (ids != null && !ids.isBlank()) {
            for (String raw : ids.split(",")) {
                if (asked >= 100) break;
                String s = raw == null ? "" : raw.trim();
                if (s.isEmpty()) continue;
                UUID id;
                try {
                    id = UUID.fromString(s);
                } catch (IllegalArgumentException e) {
                    continue;
                }
                asked++;
                try {
                    out.put(s, oddsService.groupedOdds(id));
                } catch (RuntimeException e) {
                    // skip unknown / non-admin IDs silently (no log per skip:
                    // this endpoint is hit every 5s)
                }
            }
        }
        log.info("GET /api/public/admin-matches/odds/batch — {} asked, {} returned", asked, out.size());
        return ResponseEntity.ok(ApiResponse.ok(out));
    }

    @GetMapping("/{id}")
    public ResponseEntity<ApiResponse<Match>> adminMatchById(@PathVariable UUID id) {
        Match match = matchRepo.findById(id)
                .filter(m -> m.getSource() == MatchSource.ADMIN_CREATED)
                .orElseThrow(() -> new ApiException("Match not found: " + id, HttpStatus.NOT_FOUND));
        log.info("GET /api/public/admin-matches/{} — home='{}' away='{}' status={}",
                id, match.getHomeTeam(), match.getAwayTeam(), match.getStatus());
        return ResponseEntity.ok(ApiResponse.ok(match));
    }

    @GetMapping("/{id}/odds")
    public ResponseEntity<ApiResponse<List<Odds>>> adminMatchOdds(@PathVariable UUID id) {
        ensureAdminMatch(id);
        List<Odds> odds = oddsRepo.findByMatchId(id);
        log.info("GET /api/public/admin-matches/{}/odds — {} row(s)", id, odds.size());
        return ResponseEntity.ok(ApiResponse.ok(odds));
    }

    @GetMapping("/{id}/odds/all")
    public ResponseEntity<ApiResponse<Map<String, Object>>> adminMatchOddsAll(@PathVariable UUID id) {
        // v250: same response shape, now served through the cached service
        // ("odds" cache, 15s TTL) instead of two raw DB queries per call.
        return ResponseEntity.ok(ApiResponse.ok(oddsService.groupedOdds(id)));
    }

    // ── Helpers ───────────────────────────────────────────────────────────

    private void ensureAdminMatch(UUID id) {
        matchRepo.findById(id)
                .filter(m -> m.getSource() == MatchSource.ADMIN_CREATED)
                .orElseThrow(() -> new ApiException("Match not found: " + id, HttpStatus.NOT_FOUND));
    }
}
