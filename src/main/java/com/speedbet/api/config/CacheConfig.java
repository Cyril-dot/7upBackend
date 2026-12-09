package com.speedbet.api.config;

import com.github.benmanes.caffeine.cache.Caffeine;
import org.springframework.cache.CacheManager;
import org.springframework.cache.caffeine.CaffeineCache;
import org.springframework.cache.support.SimpleCacheManager;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;
import java.util.concurrent.TimeUnit;

@Configuration
public class CacheConfig {

    @Bean
    public CacheManager cacheManager() {
        var manager = new SimpleCacheManager();
        manager.setCaches(List.of(
                build("matches",            30,    1000),
                /* v243: admin-created matches (live/upcoming/all) are fetched on
                   every home-page load and every 5s live tick. A 15s cache cuts
                   the DB hit per request; a newly created game appears within 15s. */
                build("adminMatches",       15,    500),
                /* v244: owner dashboards (site-owner dashboard + stats overview /
                   super-admins / admins) are batched now, but repeat loads are
                   still one round of aggregate queries — a 30s cache makes them
                   instant. A newly created SA/admin appears within 30s. */
                build("ownerStats",         30,    100),
                build("odds",               15,    2000),
                build("liveScores",         10,    500),
                build("featuredMatches",    30,    100),
                build("todayMatches",       60,    500),
                build("futureMatches",      300,   500),
                build("predictions",        3600,  500),
                build("adminKpis",          60,    200),
                /* v254: decrypted gateway keys (branch + platform, CediLink /
                   DuoSend / PayMulti / AkwaPay). The deposit status polls
                   resolve keys every 250ms, so a 60s cache cuts the settings-
                   row read + AES decrypt per poll to one per minute. Evicted
                   on every key save (see GatewayService), so a save is live
                   immediately — never stale past the save itself. */
                build("gatewayKeys",        60,    500),
                build("config",             300,   50),
                build("vipStatus",          60,    1000),
                build("userProfiles",       120,   1000),
                build("lineups",            86400, 500),
                build("h2h",               86400, 500),
                build("crashInsights",      3600,  100),
                build("mlbTodayMatches",    60,    200),
                build("mlbUpcomingMatches", 300,   200),
                build("nflTodayMatches",    60,    200),
                build("nflUpcomingMatches", 300,   200)
        ));
        return manager;
    }

    private CaffeineCache build(String name, long ttlSeconds, int maxSize) {
        return new CaffeineCache(name,
                Caffeine.newBuilder()
                        .expireAfterWrite(ttlSeconds, TimeUnit.SECONDS)
                        .maximumSize(maxSize)
                        .recordStats()
                        .build());
    }
}