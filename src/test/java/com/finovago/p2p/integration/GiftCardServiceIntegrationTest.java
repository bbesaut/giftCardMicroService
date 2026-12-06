package com.finovago.p2p.integration;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import com.finovago.p2p.AbstractIntegrationTest;
import com.finovago.p2p.config.PostgresTestcontainerInitializer;
import com.finovago.p2p.dto.GiftCardCreateRequest;
import com.finovago.p2p.dto.GiftCardResponse;
import com.finovago.p2p.dto.RedemptionRequest;
import com.finovago.p2p.dto.RedemptionResponse;
import com.finovago.p2p.exception.ExpiredGiftCardException;
import com.finovago.p2p.model.GiftCard;
import com.finovago.p2p.model.LedgerEntry;
import com.finovago.p2p.model.Merchant;
import com.finovago.p2p.model.Role;
import com.finovago.p2p.model.User;
import com.finovago.p2p.repository.GiftCardRepository;
import com.finovago.p2p.repository.IdempotencyKeyRepository;
import com.finovago.p2p.repository.LedgerEntryRepository;
import com.finovago.p2p.repository.MerchantRepository;
import com.finovago.p2p.repository.RefreshTokenRepository;
import com.finovago.p2p.repository.UserRepository;
import com.finovago.p2p.security.AuthenticatedUser;
import com.finovago.p2p.service.GiftCardService;

class GiftCardServiceIntegrationTest extends AbstractIntegrationTest
{
    @Autowired
    private GiftCardRepository giftCardRepository;

    @Autowired
    private MerchantRepository merchantRepository;

    @Autowired
    private IdempotencyKeyRepository idempotencyKeyRepository;


    @Autowired
    private RefreshTokenRepository refreshTokenRepository;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private LedgerEntryRepository ledgerEntryRepository;

    @Autowired
    private GiftCardService giftCardService;

    private Long merchantId;
    private Long userId;

    @BeforeEach
    void setUp() {
        // Redemption runs on a separate thread pool (see GiftCardService#redeemGiftCardAsync), so this
        // class deliberately does NOT use @Transactional — a test-managed transaction is bound to the
        // main thread only, and the async thread wouldn't see uncommitted data. Rows are cleaned up
        // manually instead, children before merchants (gift_card, idempotency_key and users all have
        // a FK to merchants).
        idempotencyKeyRepository.deleteAll();
        PostgresTestcontainerInitializer.executeAsMigrator("TRUNCATE TABLE gift_card_ledger RESTART IDENTITY");
        giftCardRepository.deleteAll();
        refreshTokenRepository.deleteAll();
        userRepository.deleteAll();
        merchantRepository.deleteAll();

        Merchant merchant = merchantRepository.save(new Merchant("Test Merchant", "giftcard-service-test@example.com"));
        merchantId = merchant.getId();
        userId = userRepository.save(TestUsers.verified("giftcard-service-test@example.com", "hashed", Role.MERCHANT, merchant)).getId();

        AuthenticatedUser authenticatedUser = new AuthenticatedUser("giftcard-service-test@example.com", "MERCHANT", merchantId, userId);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(authenticatedUser, null, List.of()));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    private static void assertMoneyEquals(BigDecimal expected, BigDecimal actual) {
        assertEquals(0, expected.compareTo(actual), () -> "expected " + expected + " but was " + actual);
    }

    @Test
    void should_create_gift_card_successfully()
    {
        BigDecimal balance = BigDecimal.valueOf(100.0);
        boolean active = true;
        LocalDate expirationDate = LocalDate.now().plusYears(1);

        GiftCardCreateRequest request = new GiftCardCreateRequest(balance, active, expirationDate);

        GiftCardResponse created = giftCardService.createGiftCard(request);

        // "Test Merchant" -> letters only "TestMerchant" -> first 6 uppercased.
        assertTrue(created.giftCardCode().startsWith("TESTME-"), () -> "unexpected code: " + created.giftCardCode());

        GiftCard giftCard = giftCardRepository.findByMerchantIdAndCardCode(merchantId, created.giftCardCode()).orElseThrow();
        List<LedgerEntry> entries = ledgerEntryRepository.findByGiftCardIdOrderByCreatedAtAsc(giftCard.getId());
        assertEquals(1, entries.size());
        assertEquals(userId, entries.get(0).getActorUserId());
    }

    @Test
    void should_disable_gift_card_after_full_redeem()
    {
        BigDecimal balance = BigDecimal.valueOf(30.0);
        boolean active = true;
        LocalDate expirationDate = LocalDate.now().plusYears(1);

        GiftCardCreateRequest createRequest = new GiftCardCreateRequest(balance, active, expirationDate);
        String giftCardCode = giftCardService.createGiftCard(createRequest).giftCardCode();

        BigDecimal amountToRedeem = BigDecimal.valueOf(30.0);
        RedemptionRequest redemptionRequest = new RedemptionRequest(amountToRedeem, giftCardCode);
        CompletableFuture<RedemptionResponse> future = giftCardService.redeemGiftCardAsync(redemptionRequest, UUID.randomUUID().toString());
        RedemptionResponse response = future.join();

        assertMoneyEquals(BigDecimal.ZERO, response.remainingToPay());
        GiftCard giftCard = giftCardRepository.findByMerchantIdAndCardCode(merchantId, giftCardCode).orElseThrow(() -> new RuntimeException("Gift card not found"));
        assertMoneyEquals(BigDecimal.ZERO, giftCard.getBalance());
        assertFalse(giftCard.isActive());
    }

    @Test
    void should_allow_same_merchant_name_prefix_for_different_merchants() {
        LocalDate expirationDate = LocalDate.now().plusYears(1);

        // Same name as the default "Test Merchant" set up in setUp(), so both merchants share the
        // same generated 6-letter prefix - proves per-merchant uniqueness isn't broken by that.
        Merchant otherMerchant = merchantRepository.save(new Merchant("Test Merchant", "other@example.com"));
        Long otherUserId = userRepository.save(TestUsers.verified("other@example.com", "hashed", Role.MERCHANT, otherMerchant)).getId();

        String codeA = giftCardService.createGiftCard(new GiftCardCreateRequest(BigDecimal.valueOf(100.0), true, expirationDate)).giftCardCode();

        AuthenticatedUser otherUser = new AuthenticatedUser("other@example.com", "MERCHANT", otherMerchant.getId(), otherUserId);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(otherUser, null, List.of()));

        String codeB = giftCardService.createGiftCard(new GiftCardCreateRequest(BigDecimal.valueOf(200.0), true, expirationDate)).giftCardCode();

        assertTrue(giftCardRepository.findByMerchantIdAndCardCode(merchantId, codeA).isPresent());
        assertTrue(giftCardRepository.findByMerchantIdAndCardCode(otherMerchant.getId(), codeB).isPresent());
    }

    @Test
    void should_reduce_the_original_balance_when_redeeming()
    {
        BigDecimal balance = BigDecimal.valueOf(50.0);
        boolean active = true;
        LocalDate expirationDate = LocalDate.now().plusYears(1);

        GiftCardCreateRequest createRequest = new GiftCardCreateRequest(balance, active, expirationDate);
        String giftCardCode = giftCardService.createGiftCard(createRequest).giftCardCode();

        BigDecimal amountToRedeem = BigDecimal.valueOf(100.0);
        RedemptionRequest request = new RedemptionRequest(amountToRedeem, giftCardCode);
        CompletableFuture<RedemptionResponse> future = giftCardService.redeemGiftCardAsync(request, UUID.randomUUID().toString());
        RedemptionResponse response = future.join();

        assertMoneyEquals(BigDecimal.valueOf(50.0), response.remainingToPay());
        GiftCard giftCard = giftCardRepository.findByMerchantIdAndCardCode(merchantId, giftCardCode).orElseThrow(() -> new RuntimeException("Gift card not found"));
        assertMoneyEquals(BigDecimal.ZERO, giftCard.getBalance());
    }

    @Test
    void should_throw_exception_when_redeeming_expired_gift_card() {
        BigDecimal balance = BigDecimal.valueOf(100.0);
        boolean active = true;
        LocalDate expirationDate = LocalDate.now().minusDays(1);

        GiftCardCreateRequest createRequest = new GiftCardCreateRequest(balance, active, expirationDate);
        String expiredCardCode = giftCardService.createGiftCard(createRequest).giftCardCode();

        BigDecimal amountToRedeem = BigDecimal.valueOf(50.0);
        RedemptionRequest request = new RedemptionRequest(amountToRedeem, expiredCardCode);
        CompletableFuture<RedemptionResponse> future = giftCardService.redeemGiftCardAsync(request, UUID.randomUUID().toString());

        try {
            future.join();
            throw new AssertionError("Expected ExpiredGiftCardException to be thrown");
        } catch (Exception e) {
            if (e.getCause() instanceof ExpiredGiftCardException) {
                return;
            }
            throw e;
        }
    }

    @Test
    void should_set_default_expiration_date_when_not_provided() {
        BigDecimal balance = BigDecimal.valueOf(100.0);
        boolean active = true;

        GiftCardCreateRequest createRequest = new GiftCardCreateRequest(balance, active, null);
        String cardCode = giftCardService.createGiftCard(createRequest).giftCardCode();

        var savedCard = giftCardRepository.findByMerchantIdAndCardCode(merchantId, cardCode).orElseThrow();
        LocalDate expectedExpiration = LocalDate.now().plusYears(2);

        assertEquals(expectedExpiration, savedCard.getExpirationDate());
    }
}
