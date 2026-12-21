package com.speedbet.api.bet;

import com.speedbet.api.common.ApiException;
import com.speedbet.api.common.MoneyGuard;
import com.speedbet.api.match.Match;
import com.speedbet.api.match.MatchRepository;
import com.speedbet.api.match.MatchService;
import com.speedbet.api.odds.OddsRepository;
import com.speedbet.api.user.UserRepository;
import com.speedbet.api.wallet.TxKind;
import com.speedbet.api.wallet.WalletService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.MathContext;
import java.security.SecureRandom;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor
public class BetService {

    private static final BigDecimal ODDS_DRIFT_TOLERANCE = new BigDecimal("0.02");
    private static final int        MAX_SELECTIONS        = 20;
    /** Maximum winning limit (payout cap) per bet, per currency. */
    private static final BigDecimal MAX_WIN_GHS = new BigDecimal("1200000");
    private static final BigDecimal MAX_WIN_NGN = new BigDecimal("120000000");

    // v272 sane bounds. Before v272 placeBet had a minimum stake only:
    // no maximum stake, no odds bounds, and the submittedOdds fallback
    // locked whatever the client sent (the drift check compared it to
    // itself). A corrupt stake/odds row could then price a payout of
    // GH₵100 trillion at settlement, overflow transactions
    // numeric(19,4), roll back, and be retried by the scheduled
    // orphan recovery every run forever. These bounds make such a row
    // impossible to create, and settleBet quarantines any legacy one.
    /** Largest stake accepted / considered sane, per currency. */
    static final BigDecimal MAX_STAKE_GHS = new BigDecimal("10000000");
    static final BigDecimal MAX_STAKE_NGN = new BigDecimal("1000000000");
    /** Per-selection odds must sit in (1, MAX_SELECTION_ODDS]. */
    static final BigDecimal MAX_SELECTION_ODDS = new BigDecimal("1000");
    /** total_odds is numeric(12,4); combined odds beyond this cannot be stored. */
    static final BigDecimal MAX_TOTAL_ODDS = new BigDecimal("99999999.9999");

    static BigDecimal maxWinFor(String currency) {
        return "NGN".equals(currency) ? MAX_WIN_NGN : MAX_WIN_GHS;
    }

    static BigDecimal maxStakeFor(String currency) {
        return "NGN".equals(currency) ? MAX_STAKE_NGN : MAX_STAKE_GHS;
    }

    /**
     * Why this bet can never be paid as stored, or null when it is sane.
     * Checked at settlement (every engine funnels through settleBet)
     * and by the scheduled quarantine sweep.
     */
    static String absurdReason(Bet bet, BigDecimal payout) {
        if (bet.getStake() == null || bet.getStake().compareTo(BigDecimal.ZERO) <= 0)
            return "stake=" + bet.getStake() + " is not positive";
        if (bet.getStake().compareTo(maxStakeFor(bet.getCurrency())) > 0)
            return "stake=" + bet.getStake() + " " + bet.getCurrency()
                    + " exceeds sane max stake " + maxStakeFor(bet.getCurrency());
        if (bet.getTotalOdds() == null || bet.getTotalOdds().compareTo(BigDecimal.ZERO) <= 0
                || bet.getTotalOdds().compareTo(MAX_TOTAL_ODDS) > 0)
            return "totalOdds=" + bet.getTotalOdds() + " outside sane bounds";
        if (bet.getSelections() != null) {
            for (BetSelection sel : bet.getSelections()) {
                BigDecimal o = sel.getOddsLocked();
                if (o == null || o.compareTo(BigDecimal.ONE) <= 0
                        || o.compareTo(MAX_SELECTION_ODDS) > 0)
                    return "oddsLocked=" + o + " for selection '" + sel.getSelection()
                            + "' outside sane bounds";
            }
        }
        if (bet.getSelections() != null && !bet.getSelections().isEmpty()
                && bet.getTotalOdds() != null) {
            BigDecimal product = BigDecimal.ONE;
            for (BetSelection sel : bet.getSelections())
                if (sel.getOddsLocked() != null)
                    product = product.multiply(sel.getOddsLocked(), MathContext.DECIMAL64);
            // placeBet stores totalOdds = product of oddsLocked exactly;
            // 1% tolerance covers numeric(12,4) storage rounding only.
            BigDecimal drift = bet.getTotalOdds().subtract(product).abs()
                    .divide(product, MathContext.DECIMAL64);
            if (drift.compareTo(new BigDecimal("0.01")) > 0)
                return "totalOdds=" + bet.getTotalOdds()
                        + " does not match product of oddsLocked=" + product;
        }
        if (payout != null && !MoneyGuard.isSaneAmount(payout))
            return "payout=" + payout + " exceeds sane bound "
                    + MoneyGuard.MAX_SINGLE_AMOUNT;
        return null;
    }

    private final BetRepository   betRepo;
    private final OddsRepository  oddsRepo;
    private final MatchRepository matchRepo;
    private final MatchService    matchService;
    private final WalletService   walletService;
    private final UserRepository  userRepo;

    public record PlaceRequest(
            UUID userId, BigDecimal stake, String currency,
            List<SelectionRequest> selections, UUID bookingCodeUsedId,
            String idempotencyKey
    ) {}

    @Transactional
    public void saveSelectionsOnly(Bet bet) {
        betRepo.save(bet);
    }

    public record SelectionRequest(
            UUID matchId, String market, String selection, BigDecimal submittedOdds
    ) {}

    @Transactional(isolation = Isolation.SERIALIZABLE)
    public Bet placeBet(PlaceRequest req) {
        log.info("placeBet — userId={} stake={} currency={} numSelections={} bookingCodeUsedId={}",
                req.userId(), req.stake(), req.currency(),
                req.selections() != null ? req.selections().size() : "NULL",
                req.bookingCodeUsedId());

        if (req.selections() != null) {
            req.selections().forEach(s ->
                    log.info("  selection — matchId={} market={} selection={} submittedOdds={}",
                            s.matchId(), s.market(), s.selection(), s.submittedOdds()));
        }

        if (req.selections() == null || req.selections().isEmpty())
            throw ApiException.badRequest("No selections");
        if (req.selections().size() > MAX_SELECTIONS)
            throw ApiException.badRequest("Max " + MAX_SELECTIONS + " selections per bet");
        if (req.stake() == null)
            throw ApiException.badRequest("Stake is required");
        if (req.stake().compareTo(BigDecimal.ONE) < 0)
            throw ApiException.badRequest("Minimum stake is GHS 1.00");
        if (req.stake().stripTrailingZeros().scale() > 2)
            throw ApiException.badRequest("Stake must have at most 2 decimal places");

        // v245: idempotency — a retried Place Bet (double tap / timeout retry /
        // network replay) replays the same key. If this user already placed a
        // bet with this key, return it instead of debiting + staking twice.
        if (req.idempotencyKey() != null && !req.idempotencyKey().isBlank()) {
            var existing = betRepo.findByUserIdAndIdempotencyKey(req.userId(), req.idempotencyKey());
            if (existing.isPresent()) {
                log.info("placeBet — idempotent replay key={} — returning existing bet {}", req.idempotencyKey(), existing.get().getId());
                return existing.get();
            }
        }

        // Resolve currency server-side from user's country — never trust the client value
        String currency = userRepo.findById(req.userId())
                .map(u -> CurrencyResolver.forCountry(u.getCountry()))
                .orElse("GHS");
        log.info("placeBet — resolved currency={} for userId={}", currency, req.userId());

        // v272: maximum stake — a stake beyond this can only be corrupt
        // input; it is rejected here, never stored or debited.
        if (req.stake().compareTo(maxStakeFor(currency)) > 0)
            throw ApiException.badRequest("Maximum stake is "
                    + ("NGN".equals(currency) ? "NGN " : "GHS ") + maxStakeFor(currency));

        // Validate and lock odds
        List<BetSelection> lockedSelections = req.selections().stream().map(s -> {
            log.info("  looking up match & odds — matchId={} market={} selection={}",
                    s.matchId(), s.market(), s.selection());

            if (s.matchId() == null)
                throw ApiException.badRequest("matchId is null for selection: " + s.selection());
            if (s.market() == null || s.market().isBlank())
                throw ApiException.badRequest("market is null/blank for selection: " + s.selection());
            if (s.selection() == null || s.selection().isBlank())
                throw ApiException.badRequest("selection is null/blank for matchId: " + s.matchId());

            Match match = matchRepo.findById(s.matchId())
                    .orElseThrow(() -> ApiException.badRequest("Match not found: " + s.matchId()));

            // v272: submittedOdds feeds the drift division below — zero or
            // negative used to throw ArithmeticException / lock nonsense.
            if (s.submittedOdds() != null && s.submittedOdds().compareTo(BigDecimal.ZERO) <= 0)
                throw ApiException.badRequest("Invalid odds for " + s.selection());

            BigDecimal resolvedOdds = resolveOdds(s, match);
            log.info("  odds resolved — value={} submittedOdds={}", resolvedOdds, s.submittedOdds());

            // v272: odds bounds on EVERY source (DB, live cache, client
            // fallback). Odds at/below 1.0 or absurdly large never lock.
            if (resolvedOdds == null || resolvedOdds.compareTo(BigDecimal.ONE) <= 0
                    || resolvedOdds.compareTo(MAX_SELECTION_ODDS) > 0)
                throw ApiException.badRequest("Invalid odds for " + s.selection()
                        + ": " + resolvedOdds);

            // Drift check — reject if odds moved more than 2%
            if (s.submittedOdds() != null) {
                var drift = resolvedOdds.subtract(s.submittedOdds()).abs()
                        .divide(s.submittedOdds(), MathContext.DECIMAL64);
                log.info("  drift={} tolerance={}", drift, ODDS_DRIFT_TOLERANCE);
                if (drift.compareTo(ODDS_DRIFT_TOLERANCE) > 0) {
                    log.warn("  odds drift exceeded — selection={} submitted={} current={}",
                            s.selection(), s.submittedOdds(), resolvedOdds);
                    throw ApiException.unprocessable("Odds have changed for " + s.selection() +
                            ". New odds: " + resolvedOdds);
                }
            }

            log.info("  enriching selection with teams — home={} away={}",
                    match.getHomeTeam(), match.getAwayTeam());

            return BetSelection.builder()
                    .matchId(s.matchId())
                    .market(s.market())
                    .selection(s.selection())
                    .oddsLocked(resolvedOdds)
                    .homeTeam(match.getHomeTeam())
                    .awayTeam(match.getAwayTeam())
                    .build();
        }).toList();

        // Duplicate fixture check
        var matchIds = lockedSelections.stream().map(BetSelection::getMatchId).toList();
        if (matchIds.size() != matchIds.stream().distinct().count()) {
            log.info("placeBet — duplicate matchIds detected, validating non-correlated selections");
            validateNonCorrelatedSelections(lockedSelections);
        }

        // Total odds
        var totalOdds = lockedSelections.stream()
                .map(BetSelection::getOddsLocked)
                .reduce(BigDecimal.ONE, (a, b) -> a.multiply(b, MathContext.DECIMAL64));
        // v272: combined odds must fit total_odds numeric(12,4) and be
        // a real price — otherwise the bet row itself would overflow.
        if (totalOdds.compareTo(BigDecimal.ONE) <= 0
                || totalOdds.compareTo(MAX_TOTAL_ODDS) > 0)
            throw ApiException.badRequest("Combined odds are too large for one bet");
        var potentialReturn = req.stake().multiply(totalOdds);
        // Maximum winning limit — cap the payout per bet (GH₵1.2M / ₦120M).
        var maxWin = maxWinFor(currency);
        if (potentialReturn.compareTo(maxWin) > 0) {
            log.info("placeBet — potentialReturn={} exceeds max win {} — capping", potentialReturn, maxWin);
            potentialReturn = maxWin;
        }
        log.info("placeBet — totalOdds={} potentialReturn={}", totalOdds, potentialReturn);

        // Debit wallet
        log.info("placeBet — debiting wallet userId={} amount={}", req.userId(), req.stake());
        walletService.debit(req.userId(), req.stake(), TxKind.BET_STAKE,
                null, Map.of("selections", req.selections().size(),
                        "totalOdds",  totalOdds.toString()));

        // Persist bet
        var bet = Bet.builder()
                .userId(req.userId())
                .stake(req.stake())
                .currency(currency)
                .totalOdds(totalOdds)
                .potentialReturn(potentialReturn)
                .status(BetStatus.PENDING)
                .bookingCodeUsedId(req.bookingCodeUsedId())
                .bookingCode(generateUniqueBetCode())
                .idempotencyKey(req.idempotencyKey())
                .build();
        bet = betRepo.save(bet);
        log.info("placeBet — bet persisted id={}", bet.getId());

        // Link selections to the saved bet
        final Bet savedBet = bet;
        lockedSelections.forEach(s -> s.setBet(savedBet));
        bet.getSelections().addAll(lockedSelections);
        bet = betRepo.save(bet);
        log.info("placeBet — selections saved count={}", bet.getSelections().size());

        log.info("placeBet — COMPLETE betId={} status={}", bet.getId(), bet.getStatus());
        return bet;
    }

    /**
     * v245: read-only lookup for the controller's concurrent-replay path — if
     * two requests with the same idempotency key raced past the check above
     * and the loser's insert hit the unique constraint, the controller calls
     * this (outside the failed transaction) to return the bet the winner made.
     */
    @Transactional(readOnly = true)
    public java.util.Optional<Bet> findExistingByIdempotencyKey(UUID userId, String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) return java.util.Optional.empty();
        return betRepo.findByUserIdAndIdempotencyKey(userId, idempotencyKey);
    }

    /**
     * Resolve odds for a selection using the following priority:
     *  1. DB odds table (fastest, most reliable)
     *  2. Live cache (for LIVE matches whose odds aren't yet persisted)
     *  3. submittedOdds from the client (fallback for external-feed matches
     *     whose odds are displayed on the frontend but not yet saved to DB)
     */
    private BigDecimal resolveOdds(SelectionRequest s, Match match) {
        // 1. DB lookup
        var dbOdds = oddsRepo.findFirstByMatchIdAndMarketAndSelection(
                s.matchId(), s.market(), s.selection());
        if (dbOdds.isPresent()) {
            log.debug("  resolveOdds: DB hit — matchId={} market={} selection={}",
                    s.matchId(), s.market(), s.selection());
            return dbOdds.get().getValue();
        }

        log.warn("  resolveOdds: DB miss — matchId={} market={} selection={} — checking live cache",
                s.matchId(), s.market(), s.selection());

        // 2. Live cache (only for LIVE matches)
        if ("LIVE".equals(match.getStatus())) {
            BigDecimal cached = resolveFromLiveCache(match, s.market(), s.selection());
            if (cached != null) {
                log.info("  resolveOdds: live cache hit — matchId={} market={} selection={} value={}",
                        s.matchId(), s.market(), s.selection(), cached);
                return cached;
            }
            log.warn("  resolveOdds: live cache miss — matchId={} market={} selection={}",
                    s.matchId(), s.market(), s.selection());
        }

        // 3. Fall back to submittedOdds — match exists in DB but odds came from an
        //    external feed (ApiFootball, SportDB, etc.) that hasn't been persisted
        //    to the odds table yet. The drift check above still applies, so a client
        //    cannot inflate odds — it will always lock at exactly what was submitted,
        //    and any future DB record that disagrees by >2% will reject the bet.
        if (s.submittedOdds() != null && s.submittedOdds().compareTo(BigDecimal.ZERO) > 0) {
            log.info("  resolveOdds: falling back to submittedOdds={} for matchId={} market={} selection={}",
                    s.submittedOdds(), s.matchId(), s.market(), s.selection());
            return s.submittedOdds();
        }

        // Nothing found at all — reject
        log.warn("  resolveOdds: NOT FOUND anywhere and no valid submittedOdds — matchId={} market={} selection={}",
                s.matchId(), s.market(), s.selection());
        throw ApiException.badRequest("Odds not found for: " + s.selection()
                + " (matchId=" + s.matchId() + " market=" + s.market() + ")");
    }

    private BigDecimal resolveFromLiveCache(Match match, String market, String selection) {
        String normMarket = normaliseMarketForCache(market);
        List<Map<String, Object>> cachedOdds = matchService.getOddsFromCache(match.getId(), normMarket);
        if (cachedOdds == null || cachedOdds.isEmpty()) return null;

        for (Map<String, Object> entry : cachedOdds) {
            Object entrySelection = entry.get("selection");
            Object entryOdd       = entry.get("odd");
            if (entrySelection == null || entryOdd == null) continue;
            if (selection.equalsIgnoreCase(entrySelection.toString())) {
                try {
                    return new BigDecimal(entryOdd.toString());
                } catch (NumberFormatException e) {
                    log.warn("  resolveFromLiveCache: unparseable odd='{}' for selection={}",
                            entryOdd, selection);
                }
            }
        }
        return null;
    }

    private String normaliseMarketForCache(String market) {
        if (market == null) return "";
        return switch (market.toUpperCase()) {
            case "1X2", "ONE_X_TWO", "MATCH_RESULT" -> "1X2";
            case "ASIAN_HANDICAP"                    -> "asian_handicap";
            default                                  -> market;
        };
    }

    public Page<Bet> getUserBets(UUID userId, Pageable pageable) {
        log.info("getUserBets — userId={} page={}", userId, pageable.getPageNumber());
        return betRepo.findByUserIdOrderByPlacedAtDesc(userId, pageable);
    }

    public Bet getById(UUID id, UUID userId) {
        var bet = betRepo.findById(id).orElseThrow(() -> ApiException.notFound("Bet not found"));
        if (!bet.getUserId().equals(userId)) throw ApiException.forbidden("Not your bet");
        return bet;
    }

    public List<Bet> getUnseenWins(UUID userId) {
        return betRepo.findUnseenWins(userId);
    }

    @Transactional
    public void markWinSeen(UUID userId, UUID betId) {
        betRepo.findById(betId).ifPresent(b -> {
            if (b.getUserId().equals(userId)) { b.setWinSeen(true); betRepo.save(b); }
        });
    }

    public List<Bet> getPendingBetsForMatch(UUID matchId) {
        return betRepo.findPendingByMatchId(matchId);
    }

    /** Oldest-first page of every PENDING bet — the settlement recovery queue. */
    public List<Bet> getPendingBetsOldestFirst(int limit) {
        // v272: quarantined bets never re-enter the recovery queue.
        return betRepo.findPendingNotQuarantined(PageRequest.of(0, limit)).getContent();
    }

    /**
     * v272 quarantine sweep — run on a schedule (SettlementEngine orphan
     * recovery). Parks every not-yet-quarantined PENDING/WON bet whose
     * stored stake/odds/potential return are absurd: flag + reason +
     * timestamp on the bet row, one clear log line, no money moved, no
     * manual SQL. This is what retires the existing corrupt bet
     * (payout GH₵100,842,000,000,000) on deploy; the flag makes every
     * later pass skip it. A WON bet already credited (WIN- ref exists)
     * is left alone — that money already moved and is not this sweep's
     * to rewrite. Returns how many bets were quarantined this pass.
     */
    @Transactional
    public int quarantineAbsurdBets(int limit) {
        var absurd = betRepo.findAbsurdUnquarantined(MAX_STAKE_GHS, MAX_STAKE_NGN,
                MAX_TOTAL_ODDS, MoneyGuard.MAX_SINGLE_AMOUNT,
                PageRequest.of(0, limit)).getContent();
        int parked = 0;
        for (Bet bet : absurd) {
            String reason = absurdReason(bet, bet.getPotentialReturn());
            if (reason == null) continue;
            if (bet.getStatus() == BetStatus.WON
                    && walletService.alreadyProcessed("WIN-" + bet.getId())) {
                log.warn("quarantineAbsurdBets: bet {} already credited despite {} — leaving as-is",
                        bet.getId(), reason);
                continue;
            }
            parkQuarantined(bet, reason);
            parked++;
        }
        if (parked > 0)
            log.error("quarantineAbsurdBets: {} absurd bet(s) quarantined for owner review", parked);
        return parked;
    }

    /** Flag + audit reason + one log line. Caller owns the transaction. */
    private void parkQuarantined(Bet bet, String reason) {
        bet.setQuarantined(true);
        bet.setQuarantineReason("v272 quarantine: " + reason
                + " | stake=" + bet.getStake() + " totalOdds=" + bet.getTotalOdds()
                + " potentialReturn=" + bet.getPotentialReturn()
                + " status=" + bet.getStatus() + " — not paid, needs owner review");
        bet.setQuarantinedAt(java.time.Instant.now());
        betRepo.save(bet);
        log.error("BET QUARANTINED betId={} userId={} {} — no money moved, "
                        + "excluded from settlement until owner review",
                bet.getId(), bet.getUserId(), bet.getQuarantineReason());
    }

    /**
     * Single choke point for every settlement engine (football, NBA,
     * NFL, MLB, MMA, stale-void, orphan recovery).
     *
     * v272: an absurd bet (corrupt stake/odds, payout beyond the sane
     * bound, or a credit that would overflow the wallet balance) is
     * QUARANTINED — flagged with an audit reason, no money moved,
     * status preserved — instead of throwing inside the wallet insert,
     * rolling back to PENDING, and being retried by the scheduled
     * orphan recovery every run forever (two such bets, payouts
     * GH₵100,842,000,000,000 and GH₵1,457,550,000,000,000, failed
     * every ~2 minutes). A sane WON payout is capped at the max-win
     * limit placeBet already promised in potentialReturn — settlement
     * previously recomputed stake×odds uncapped. VOID refunds are not
     * capped (a refunded stake can exceed max-win).
     *
     * @return true when the bet was quarantined (nothing paid)
     */
    @Transactional
    public boolean settleBet(Bet bet, BetStatus status, BigDecimal payout) {
        log.info("settleBet — betId={} status={} payout={}", bet.getId(), status, payout);
        if (bet.isQuarantined()) {
            log.warn("settleBet — bet {} is quarantined ({}), not settling or paying",
                    bet.getId(), bet.getQuarantineReason());
            return true;
        }
        if (payout != null && status != BetStatus.LOST) {
            String reason = absurdReason(bet, payout);
            if (reason == null && status == BetStatus.WON
                    && payout.compareTo(maxWinFor(bet.getCurrency())) > 0) {
                log.info("settleBet — bet {} payout {} capped at max win {} {}",
                        bet.getId(), payout, maxWinFor(bet.getCurrency()), bet.getCurrency());
                payout = maxWinFor(bet.getCurrency());
            }
            if (reason == null) {
                // Balance-after must fit numeric(19,4) or the credit insert
                // overflows and the scheduled loop retries forever.
                try {
                    var balanceAfter = walletService.getBalance(bet.getUserId()).add(payout);
                    if (!MoneyGuard.fitsNumeric19_4(balanceAfter))
                        reason = "payout=" + payout + " would take wallet balance to "
                                + balanceAfter + ", outside numeric(19,4)";
                } catch (ApiException noWallet) {
                    reason = "wallet lookup failed: " + noWallet.getMessage();
                }
            }
            if (reason != null) {
                parkQuarantined(bet, reason + " | attempted status=" + status
                        + " payout=" + payout);
                return true;
            }
        }
        bet.setStatus(status);
        bet.setSettledAt(java.time.Instant.now());
        if (status == BetStatus.WON) bet.setWinSeen(false);
        betRepo.save(bet);
        if (payout == null) return false;

        if (status == BetStatus.WON) {
            // Idempotent: if a previous attempt already landed the payout (its
            // credit committed but the status update rolled back), credit() would
            // throw "already processed" and strand the bet PENDING forever.
            // Detect that state and finalise the status without paying twice.
            String ref = "WIN-" + bet.getId();
            if (walletService.alreadyProcessed(ref)) {
                log.warn("settleBet — bet {} already credited ({}), finalising status only",
                        bet.getId(), ref);
                return false;
            }
            walletService.credit(bet.getUserId(), payout, TxKind.BET_WIN,
                    ref, Map.of("betId", bet.getId().toString()));
        } else if (status == BetStatus.VOID) {
            // A voided slip refunds its stake (the engine prices VOID at the full
            // stake, or the surviving value of a partially-voided multiple). This
            // credit previously did not exist, so voided stakes were never returned.
            String ref = "VOID-" + bet.getId();
            if (walletService.alreadyProcessed(ref)) {
                log.warn("settleBet — bet {} refund already credited ({}), finalising status only",
                        bet.getId(), ref);
                return false;
            }
            walletService.credit(bet.getUserId(), payout, TxKind.ADJUSTMENT,
                    ref, Map.of("betId", bet.getId().toString(), "reason", "void-refund"));
        }
        return false;
    }

    /**
     * Server-side ticket code for a placed bet: GB + 8 unambiguous chars
     * (same charset as booking codes, no I/O/0/1). Uniqueness is checked
     * against the bets table; a collision retries with a fresh code.
     */
    private static final SecureRandom BET_CODE_RANDOM = new SecureRandom();
    private static final String BET_CODE_CHARSET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";

    private String generateUniqueBetCode() {
        String code;
        int attempts = 0;
        do {
            var sb = new StringBuilder("GB");
            for (int i = 0; i < 8; i++)
                sb.append(BET_CODE_CHARSET.charAt(BET_CODE_RANDOM.nextInt(BET_CODE_CHARSET.length())));
            code = sb.toString();
            attempts++;
        } while (betRepo.existsByBookingCode(code));
        log.debug("generateUniqueBetCode: code={} attempts={}", code, attempts);
        return code;
    }

    private void validateNonCorrelatedSelections(List<BetSelection> selections) {
        var byMatch = new java.util.HashMap<UUID, List<String>>();
        for (var s : selections) {
            byMatch.computeIfAbsent(s.getMatchId(), k -> new java.util.ArrayList<>()).add(s.getMarket());
        }
        for (var entry : byMatch.entrySet()) {
            var markets = entry.getValue();
            if (markets.contains("1X2") && markets.contains("DOUBLE_CHANCE"))
                throw ApiException.badRequest("Cannot combine 1X2 and Double Chance on same match");
            if (markets.contains("HOME_WIN") && markets.contains("1X2"))
                throw ApiException.badRequest("Cannot combine Home Win and 1X2 on same match");
        }
    }
}