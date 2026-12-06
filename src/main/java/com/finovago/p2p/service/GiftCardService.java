package com.finovago.p2p.service;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;

import org.springframework.transaction.annotation.Transactional;

import com.finovago.p2p.dto.GiftCardCreateRequest;
import com.finovago.p2p.dto.GiftCardResponse;
import com.finovago.p2p.dto.GiftCardSortField;
import com.finovago.p2p.dto.GiftCardStatusResponse;
import com.finovago.p2p.dto.LedgerEntryResponse;
import com.finovago.p2p.dto.PagedResponse;
import com.finovago.p2p.dto.RedemptionResponse;
import com.finovago.p2p.dto.RedemptionRequest;
import com.finovago.p2p.exception.MerchantNotFoundException;
import com.finovago.p2p.exception.UnknownGiftCardException;
import com.finovago.p2p.model.GiftCard;
import com.finovago.p2p.model.LedgerEntry;
import com.finovago.p2p.model.LedgerEntryType;
import com.finovago.p2p.model.Merchant;
import com.finovago.p2p.repository.GiftCardRepository;
import com.finovago.p2p.repository.MerchantRepository;
import com.finovago.p2p.repository.specification.GiftCardSpecifications;
import com.finovago.p2p.security.CurrentUserContext;

@Service
public class GiftCardService {
    private final GiftCardRepository giftCardRepository;
    private final MerchantRepository merchantRepository;
    private final CurrentUserContext currentUserContext;
    private final IdempotencyKeyService idempotencyKeyService;
    private final LedgerService ledgerService;
    private final GiftCardCodeGenerator giftCardCodeGenerator;
    private final Executor taskExecutor;
    private static final Logger log = LoggerFactory.getLogger(GiftCardService.class);

    public GiftCardService(
            GiftCardRepository giftCardRepository,
            MerchantRepository merchantRepository,
            CurrentUserContext currentUserContext,
            IdempotencyKeyService idempotencyKeyService,
            LedgerService ledgerService,
            GiftCardCodeGenerator giftCardCodeGenerator,
            @Qualifier("taskExecutor") Executor taskExecutor) {
        this.giftCardRepository = giftCardRepository;
        this.merchantRepository = merchantRepository;
        this.currentUserContext = currentUserContext;
        this.idempotencyKeyService = idempotencyKeyService;
        this.ledgerService = ledgerService;
        this.giftCardCodeGenerator = giftCardCodeGenerator;
        this.taskExecutor = taskExecutor;
    }

    public CompletableFuture<RedemptionResponse> redeemGiftCardAsync(RedemptionRequest request, String idempotencyKey) {
        Long merchantId = currentUserContext.currentMerchantId();
        // Captured on the calling thread, same as merchantId above: supplyAsync runs on taskExecutor,
        // where SecurityContextHolder (and therefore CurrentUserContext) is not populated.
        Long actorUserId = currentUserContext.currentUserIdOrNull();
        boolean actorViaApiKey = currentUserContext.isApiKeyAuthenticated();
        return CompletableFuture.supplyAsync(() -> {
            String requestHash = idempotencyKeyService.hashRequest(request.giftCardCode(), request.amount().setScale(2, RoundingMode.HALF_UP).toPlainString());

            Optional<RedemptionResponse> cached = idempotencyKeyService.claim(merchantId, "redeem", idempotencyKey, requestHash, RedemptionResponse.class);
            if (cached.isPresent()) {
                log.info("Idempotency-Key {} already completed, returning cached result", idempotencyKey);
                return cached.get();
            }

            try {
                RedemptionResponse response = executeRedemptionSync(merchantId, request.giftCardCode(), request.amount(), actorUserId, actorViaApiKey);
                idempotencyKeyService.complete(merchantId, "redeem", idempotencyKey, response);
                return response;
            } catch (RuntimeException e) {
                idempotencyKeyService.discard(merchantId, "redeem", idempotencyKey);
                throw e;
            }
        }, taskExecutor);
    }

    @Transactional
    public RedemptionResponse executeRedemptionSync(Long merchantId, String code, BigDecimal amount) {
        return executeRedemptionSync(merchantId, code, amount, null, false);
    }

    @Transactional
    public RedemptionResponse executeRedemptionSync(Long merchantId, String code, BigDecimal amount, Long actorUserId, boolean actorViaApiKey) {

        log.info("Processing database validation for card code: {}", code);

        long startTime = System.currentTimeMillis();

        if (code == null || code.isEmpty()) {
            throw new IllegalArgumentException("Card code invalid");
        }

        if (amount == null || amount.signum() <= 0) {
            throw new IllegalArgumentException("Amount must be greater than zero");
        }

        // @Digits on RedemptionRequest already rejects more than 2 decimal places, so this only
        // pads the scale (e.g. "1" -> "1.00") - it never rounds away precision. Doing it here,
        // before the amount touches the balance/ledger/response, keeps every downstream value at
        // a consistent scale instead of echoing back whatever scale the client happened to send.
        amount = amount.setScale(2, RoundingMode.HALF_UP);

        GiftCard giftCard = giftCardRepository.findByMerchantIdAndCardCode(merchantId, code)
                .orElseThrow(() -> new UnknownGiftCardException("Gift card not found"));

        giftCard.ensureUsable();

        BigDecimal deducted;
        BigDecimal remainingToPay = BigDecimal.ZERO.setScale(2);

        if (giftCard.getBalance().compareTo(amount) > 0) {
            giftCard.deductBalance(amount);
            deducted = amount;
        } else {
            deducted = giftCard.getBalance();
            remainingToPay = amount.subtract(giftCard.getBalance());
            giftCard.drainCard();
        }

        giftCardRepository.save(giftCard);

        ledgerService.record(giftCard, merchantId, LedgerEntryType.REDEMPTION, deducted, giftCard.getBalance(), null, actorUserId, actorViaApiKey);

        long duration = System.currentTimeMillis() - startTime;

        log.info("Redemption done in {}ms. Remaining balance: {}", duration, giftCard.getBalance());

        return new RedemptionResponse(
                "SUCCESS",
                deducted,
                giftCard.getBalance(),
                remainingToPay
        );
    }


    @Transactional
    public GiftCardResponse createGiftCard(GiftCardCreateRequest request) {
        Long merchantId = currentUserContext.currentMerchantId();

        // merchantId is trusted (derived from the authenticated principal, never from the request body).
        // getReferenceById avoids an extra round-trip to load the full Merchant just to set the FK.
        Merchant merchant = merchantRepository.getReferenceById(merchantId);

        String cardCode = giftCardCodeGenerator.generateUniqueCode(merchant);

        return persistNewGiftCard(merchantId, merchant, cardCode, request);
    }

    /**
     * Seed-only variant for deterministic demo/test codes (DevDataSeeder): skips the generator so
     * repeated seed runs produce the same codes. Never reachable from the controller - the public
     * API always goes through createGiftCard above.
     */
    @Transactional
    public GiftCardResponse createSeededGiftCard(String cardCode, GiftCardCreateRequest request) {
        Long merchantId = currentUserContext.currentMerchantId();
        Merchant merchant = merchantRepository.getReferenceById(merchantId);

        return persistNewGiftCard(merchantId, merchant, cardCode, request);
    }

    private GiftCardResponse persistNewGiftCard(Long merchantId, Merchant merchant, String cardCode, GiftCardCreateRequest request) {
        log.debug("Database command issued: Instantiating new entity record for code: {}", cardCode);

        // See executeRedemptionSync for why this is a plain setScale, not a rounding decision.
        BigDecimal balance = request.balance().setScale(2, RoundingMode.HALF_UP);
        GiftCard giftCard = new GiftCard(merchant, cardCode, balance, request.active(), request.expirationDate());
        GiftCard savedCard = giftCardRepository.save(giftCard);

        ledgerService.record(savedCard, merchantId, LedgerEntryType.CREATION, savedCard.getBalance(), savedCard.getBalance(), null, currentUserContext.currentUserIdOrNull(), currentUserContext.isApiKeyAuthenticated());

        log.info("Administrative Event: Gift card [{}] successfully registered into database vault.", cardCode);

        return new GiftCardResponse(savedCard.getCardCode(), savedCard.getBalance(), savedCard.isActive(), savedCard.getCreatedAt(), savedCard.getExpirationDate(), merchantId);
    }

    @Transactional(readOnly = true)
    public PagedResponse<GiftCardResponse> getMyGiftCards(Boolean active, String code, LocalDate createdAfter, LocalDate createdBefore, int page, int size, GiftCardSortField sortBy, Sort.Direction sortDirection) {
        Long merchantId = currentUserContext.currentMerchantId();

        log.info("Listing gift cards for merchant {}. page={}, size={}, active={}, code={}, createdAfter={}, createdBefore={}", merchantId, page, size, active, code, createdAfter, createdBefore);

        return listGiftCardsForMerchant(merchantId, active, code, createdAfter, createdBefore, page, size, sortBy, sortDirection);
    }

    /**
     * ADMIN-side equivalent of getMyGiftCards: same pagination/filtering/sorting, but for an arbitrary
     * merchant given by id rather than the caller's own - an ADMIN has no merchantId of its own to derive
     * it from a JWT.
     */
    @Transactional(readOnly = true)
    public PagedResponse<GiftCardResponse> getGiftCardsForMerchant(Long merchantId, Boolean active, String code, LocalDate createdAfter, LocalDate createdBefore, int page, int size, GiftCardSortField sortBy, Sort.Direction sortDirection) {
        if (!merchantRepository.existsById(merchantId)) {
            throw new MerchantNotFoundException("Merchant not found: " + merchantId);
        }

        log.info("Listing gift cards for merchant {} via admin. page={}, size={}, active={}, code={}, createdAfter={}, createdBefore={}", merchantId, page, size, active, code, createdAfter, createdBefore);

        return listGiftCardsForMerchant(merchantId, active, code, createdAfter, createdBefore, page, size, sortBy, sortDirection);
    }

    private PagedResponse<GiftCardResponse> listGiftCardsForMerchant(Long merchantId, Boolean active, String code, LocalDate createdAfter, LocalDate createdBefore, int page, int size, GiftCardSortField sortBy, Sort.Direction sortDirection) {
        Specification<GiftCard> spec = Specification
                .where(GiftCardSpecifications.belongsToMerchant(merchantId))
                .and(GiftCardSpecifications.hasActive(active))
                .and(GiftCardSpecifications.codeContains(code)) // Object that builds the WHERE (standart for ORM filtering)
                .and(GiftCardSpecifications.createdAfter(createdAfter))
                .and(GiftCardSpecifications.createdBefore(createdBefore));

        // Tie-breaker on id keeps ordering deterministic across pages when the primary sort field
        // has duplicate values (e.g. several cards with the same balance) - without it, a row could
        // be skipped or repeated between two page requests depending on how Postgres happens to
        // order ties internally.
        Sort sort = Sort.by(sortDirection, sortBy.getPropertyName()).and(Sort.by("id")); // Object that builds the ORDER BY, (here sort by the param and his direction, AND always id (tie-breaker) to avoid to see one line twice or maybe never)
        Pageable pageable = PageRequest.of(page, size, sort); // object that groups the controller's page, size, and the sort object we built) (interface)

        Page<GiftCard> result = giftCardRepository.findAll(spec, pageable); // now get the result with our spec object and our pageable object

        Page<GiftCardResponse> mapped = result.map(card -> new GiftCardResponse(
                card.getCardCode(), card.getBalance(), card.isActive(), card.getCreatedAt(), card.getExpirationDate(), merchantId));

        return PagedResponse.from(mapped);
    }

    @Transactional(readOnly = true)
    public GiftCardResponse lookupGiftCard(String code) {
        log.info("Looking up gift card with code: {}", code);

        Long merchantId = currentUserContext.currentMerchantId();
        GiftCard giftCard = giftCardRepository.findByMerchantIdAndCardCode(merchantId, code)
                .orElseThrow(() -> new UnknownGiftCardException("Gift card not found"));

        return new GiftCardResponse(
                giftCard.getCardCode(),
                giftCard.getBalance(),
                giftCard.isActive(),
                giftCard.getCreatedAt(),
                giftCard.getExpirationDate(),
                merchantId
        );
    }

    /**
     * Idempotent by target state: deactivating an already-inactive card (or activating an already-active
     * one) simply replays the same status, no error - unlike hold capture/release, active/inactive isn't
     * a terminal state machine, just a flag. Not ledgered: the ledger is scoped to balance-affecting
     * operations (see getLedger), and this doesn't touch balance - same reasoning as merchant/user
     * activate/deactivate, which only log.
     */
    @Transactional
    public GiftCardStatusResponse setActive(String code, boolean active) {
        Long merchantId = currentUserContext.currentMerchantId();

        GiftCard giftCard = giftCardRepository.findByMerchantIdAndCardCode(merchantId, code)
                .orElseThrow(() -> new UnknownGiftCardException("Gift card not found"));

        if (active) {
            giftCard.activate();
        } else {
            giftCard.deactivate();
        }
        giftCardRepository.save(giftCard);

        log.info("Gift card {} (merchant {}) {}", code, merchantId, active ? "reactivated" : "deactivated");

        return new GiftCardStatusResponse(giftCard.getCardCode(), giftCard.isActive());
    }

    @Transactional(readOnly = true)
    public PagedResponse<LedgerEntryResponse> getLedger(String code, int page, int size) {
        log.info("Fetching ledger for gift card with code: {}. page={}, size={}", code, page, size);

        Long merchantId = currentUserContext.currentMerchantId();
        GiftCard giftCard = giftCardRepository.findByMerchantIdAndCardCode(merchantId, code)
                .orElseThrow(() -> new UnknownGiftCardException("Gift card not found"));

        // Chronological order is the point of an audit trail, not a caller-chosen preference (unlike
        // getMyGiftCards' sortBy) - id is a tie-breaker for entries sharing the same createdAt, same
        // reasoning as getMyGiftCards above.
        Sort sort = Sort.by(Sort.Direction.ASC, "createdAt").and(Sort.by("id"));
        Pageable pageable = PageRequest.of(page, size, sort);

        Page<LedgerEntry> entries = ledgerService.getEntriesForCard(giftCard.getId(), pageable);
        Map<Long, String> actorsByUserId = ledgerService.resolveActors(entries.getContent());

        Page<LedgerEntryResponse> mapped = entries.map(entry -> new LedgerEntryResponse(
                entry.getEntryType().name(),
                entry.getAmount(),
                entry.getBalanceAfter(),
                entry.getHoldId(),
                entry.getCreatedAt(),
                resolveActorDisplay(entry.getActorUserId(), entry.isActorViaApiKey(), actorsByUserId),
                entry.getReason()
        ));

        return PagedResponse.from(mapped);
    }

    private static String resolveActorDisplay(Long actorUserId, boolean actorViaApiKey, Map<Long, String> actorsByUserId) {
        if (actorUserId == null) {
            return actorViaApiKey ? "SYSTEM" : "Unknown";
        }
        return actorsByUserId.getOrDefault(actorUserId, "Deleted user");
    }
}
