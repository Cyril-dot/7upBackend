package com.speedbet.api.match;

import com.speedbet.api.common.ApiException;
import com.speedbet.api.odds.Odds;
import com.speedbet.api.odds.OddsRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.stream.Collectors;

/**
 * v250: grouped admin-match odds, cached per match.
 *
 * Root cause (measured live 5 Dec 19:30): the home page fired one
 * GET /api/public/admin-matches/{id}/odds/all per live + upcoming admin
 * match on EVERY 5s live tick — ~26 distinct IDs, each running TWO DB
 * queries (matchRepo.findById + oddsRepo.findByMatchId) with no cache.
 * The "odds" cache bean (15s TTL, max 2000) existed in CacheConfig but
 * nothing used it. This service is the single cached entry point: the
 * per-match endpoint and the new /odds/batch endpoint both go through it.
 *
 * @Cacheable does NOT cache exceptions by default, so a 404 for a
 * non-admin match is never cached — same behaviour as before. 15s TTL
 * stays short on purpose: odds change. No eviction needed (TTL only,
 * same as the v243 list caches; OddsPersistenceService evicts nothing).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AdminMatchOddsService {

    private final MatchRepository matchRepo;
    private final OddsRepository  oddsRepo;

    @Cacheable(value = "odds", key = "#id")
    public Map<String, Object> groupedOdds(UUID id) {
        ensureAdminMatch(id);

        List<Odds> all = oddsRepo.findByMatchId(id);
        log.info("GET /api/public/admin-matches/{}/odds/all — {} total rows from DB", id, all.size());

        Map<String, List<Map<String, Object>>> grouped = all.stream()
                .collect(Collectors.groupingBy(
                        Odds::getMarket,
                        Collectors.mapping(AdminMatchOddsService::oddsToMap, Collectors.toList())
                ));

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("match_result",   grouped.getOrDefault("1X2",           List.of()));
        result.put("half_time",      grouped.getOrDefault("half_time",      List.of()));
        result.put("asian_handicap", grouped.getOrDefault("asian_handicap", List.of()));
        result.put("correct_score",  grouped.getOrDefault("correct_score",  List.of()));

        return result;
    }

    // ── Helpers ───────────────────────────────────────────────────────────

    private void ensureAdminMatch(UUID id) {
        matchRepo.findById(id)
                .filter(m -> m.getSource() == MatchSource.ADMIN_CREATED)
                .orElseThrow(() -> new ApiException("Match not found: " + id, HttpStatus.NOT_FOUND));
    }

    private static Map<String, Object> oddsToMap(Odds o) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("bookmaker",  "SpeedBet");
        m.put("market",     o.getMarket());
        m.put("selection",  o.getSelection());
        m.put("odd",        o.getValue() != null ? o.getValue().toPlainString() : null);
        if (o.getHandicap() != null) {
            m.put("handicap", o.getHandicap().toPlainString());
        }
        return m;
    }
}
