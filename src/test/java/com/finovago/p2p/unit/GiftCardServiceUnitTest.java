package com.finovago.p2p.unit;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;

import com.finovago.p2p.dto.GiftCardCreateRequest;
import com.finovago.p2p.dto.GiftCardResponse;
import com.finovago.p2p.dto.GiftCardSortField;
import com.finovago.p2p.dto.GiftCardStatusResponse;
import com.finovago.p2p.dto.LedgerEntryResponse;
import com.finovago.p2p.dto.PagedResponse;
import com.finovago.p2p.dto.RedemptionRequest;
import com.finovago.p2p.dto.RedemptionResponse;
import com.finovago.p2p.exception.ExpiredGiftCardException;
import com.finovago.p2p.exception.InactiveGiftCardException;
import com.finovago.p2p.exception.MerchantNotFoundException;
import com.finovago.p2p.exception.UnknownGiftCardException;
import com.finovago.p2p.model.GiftCard;
import com.finovago.p2p.model.LedgerEntry;
import com.finovago.p2p.model.LedgerEntryType;
import com.finovago.p2p.model.Merchant;
import com.finovago.p2p.repository.GiftCardRepository;
import com.finovago.p2p.repository.MerchantRepository;
import com.finovago.p2p.security.CurrentUserContext;
import com.finovago.p2p.service.GiftCardCodeGenerator;
import com.finovago.p2p.service.GiftCardService;
import com.finovago.p2p.service.IdempotencyKeyService;
import com.finovago.p2p.service.LedgerService;

@ExtendWith(MockitoExtension.class)
class GiftCardServiceUnitTest
{
    private static final Long MERCHANT_ID = 1L;
    private static final String IDEMPOTENCY_KEY = "client-key-abc";

    @Mock
    private GiftCardRepository giftCardRepository;

    @Mock
    private MerchantRepository merchantRepository;

    @Mock
    private CurrentUserContext currentUserContext;

    @Mock
    private IdempotencyKeyService idempotencyKeyService;

    @Mock
    private LedgerService ledgerService;

    @Mock
    private GiftCardCodeGenerator giftCardCodeGenerator;

    @Mock
    private Executor taskExecutor;

    @InjectMocks
    private GiftCardService giftCardService;

    private Merchant merchant;

    @BeforeEach
    void setUp() {
        merchant = new Merchant("Test Merchant", "merchant@example.com");
        lenient().when(currentUserContext.currentMerchantId()).thenReturn(MERCHANT_ID);
        lenient().when(currentUserContext.currentUserIdOrNull()).thenReturn(null);
        lenient().when(merchantRepository.getReferenceById(MERCHANT_ID)).thenReturn(merchant);
        // Runs the supplyAsync task synchronously on the calling thread so tests don't need to wait on a real pool.
        lenient().doAnswer(invocation -> {
            invocation.getArgument(0, Runnable.class).run();
            return null;
        }).when(taskExecutor).execute(any());
    }

    private static void assertMoneyEquals(BigDecimal expected, BigDecimal actual) {
        assertEquals(0, expected.compareTo(actual), () -> "expected " + expected + " but was " + actual);
    }

    @Test
    void should_throw_exception_when_card_code_is_invalid()
    {
        assertThrows(IllegalArgumentException.class, () -> giftCardService.executeRedemptionSync(MERCHANT_ID, null, BigDecimal.valueOf(100.0)));
        assertThrows(IllegalArgumentException.class, () -> giftCardService.executeRedemptionSync(MERCHANT_ID, "", BigDecimal.valueOf(100.0)));
    }

    @Test
    void should_throw_exception_when_amount_is_invalid()
    {
        assertThrows(IllegalArgumentException.class, () -> giftCardService.executeRedemptionSync(MERCHANT_ID, "VALID_CODE", BigDecimal.ZERO));
        assertThrows(IllegalArgumentException.class, () -> giftCardService.executeRedemptionSync(MERCHANT_ID, "VALID_CODE", BigDecimal.valueOf(-50.0)));
    }

    @Test
    void should_throw_exception_when_gift_card_not_found()
    {
        when(giftCardRepository.findByMerchantIdAndCardCode(MERCHANT_ID, "INVALID_CODE")).thenReturn(Optional.empty());
        assertThrows(UnknownGiftCardException.class, () -> giftCardService.executeRedemptionSync(MERCHANT_ID, "INVALID_CODE", BigDecimal.valueOf(100.0)));
    }

    @Test
    void should_throw_exception_when_gift_card_is_not_active()
    {
        String fakeGiftCardCode = "ABC123";
        GiftCard inactiveGiftCard = new GiftCard(merchant, fakeGiftCardCode, BigDecimal.valueOf(100.0), false, LocalDate.now().plusDays(30));
        when(giftCardRepository.findByMerchantIdAndCardCode(MERCHANT_ID, fakeGiftCardCode)).thenReturn(Optional.of(inactiveGiftCard));

        assertThrows(InactiveGiftCardException.class, () -> giftCardService.executeRedemptionSync(MERCHANT_ID, fakeGiftCardCode, BigDecimal.valueOf(50.0)));
        verify(ledgerService, never()).record(any(), any(), any(), any(BigDecimal.class), any(BigDecimal.class), any(), any(), org.mockito.ArgumentMatchers.anyBoolean());
    }

    @Test
    void should_throw_exception_when_gift_card_is_expired()
    {
        String expiredCardCode = "EXPIRED123";
        GiftCard expiredCard = new GiftCard(merchant, expiredCardCode, BigDecimal.valueOf(100.0), true, LocalDate.now().minusDays(1));
        when(giftCardRepository.findByMerchantIdAndCardCode(MERCHANT_ID, expiredCardCode)).thenReturn(Optional.of(expiredCard));

        assertThrows(ExpiredGiftCardException.class, () -> giftCardService.executeRedemptionSync(MERCHANT_ID, expiredCardCode, BigDecimal.valueOf(50.0)));
    }

    @Test
    void should_deduct_balance_when_sufficient_funds()
    {
        String cardCode = "VALID123";
        GiftCard activeCard = new GiftCard(merchant, cardCode, BigDecimal.valueOf(100.0), true, LocalDate.now().plusDays(30));

        when(giftCardRepository.findByMerchantIdAndCardCode(MERCHANT_ID, cardCode)).thenReturn(Optional.of(activeCard));

        RedemptionResponse response = giftCardService.executeRedemptionSync(MERCHANT_ID, cardCode, BigDecimal.valueOf(30.0));

        assertEquals("SUCCESS", response.status());
        assertMoneyEquals(BigDecimal.valueOf(30.0), response.deductedAmount());
        assertMoneyEquals(BigDecimal.valueOf(70.0), response.remainingBalance());
        assertMoneyEquals(BigDecimal.ZERO, response.remainingToPay());
        // executeRedemptionSync normalizes the incoming amount to scale 2, so the ledger record
        // reflects "30.00"/"70.00", not the scale-1 literals the request/entity were built with.
        verify(ledgerService).record(eq(activeCard), eq(MERCHANT_ID), eq(LedgerEntryType.REDEMPTION), eq(new BigDecimal("30.00")), eq(new BigDecimal("70.00")), eq(null), eq(null), eq(false));
    }

    @Test
    void redeemGiftCardAsync_returnsCachedResponse_withoutTouchingBusinessLogic_whenIdempotencyKeyAlreadyCompleted() {
        RedemptionResponse cached = new RedemptionResponse("SUCCESS", BigDecimal.valueOf(30.0), BigDecimal.valueOf(70.0), BigDecimal.ZERO);
        when(idempotencyKeyService.hashRequest("VALID123", "30.00")).thenReturn("hash");
        when(idempotencyKeyService.claim(MERCHANT_ID, "redeem", IDEMPOTENCY_KEY, "hash", RedemptionResponse.class)).thenReturn(Optional.of(cached));

        CompletableFuture<RedemptionResponse> future = giftCardService.redeemGiftCardAsync(
                new RedemptionRequest(BigDecimal.valueOf(30.0), "VALID123"), IDEMPOTENCY_KEY);

        assertEquals(cached, future.join());
        verify(giftCardRepository, never()).findByMerchantIdAndCardCode(any(), any());
        verify(idempotencyKeyService, never()).complete(any(), any(), any(), any());
    }

    @Test
    void redeemGiftCardAsync_executesAndRecordsCompletion_whenNoCachedResponse() {
        String cardCode = "VALID123";
        GiftCard activeCard = new GiftCard(merchant, cardCode, BigDecimal.valueOf(100.0), true, LocalDate.now().plusDays(30));
        when(idempotencyKeyService.hashRequest(cardCode, "30.00")).thenReturn("hash");
        when(idempotencyKeyService.claim(MERCHANT_ID, "redeem", IDEMPOTENCY_KEY, "hash", RedemptionResponse.class)).thenReturn(Optional.empty());
        when(giftCardRepository.findByMerchantIdAndCardCode(MERCHANT_ID, cardCode)).thenReturn(Optional.of(activeCard));

        CompletableFuture<RedemptionResponse> future = giftCardService.redeemGiftCardAsync(
                new RedemptionRequest(BigDecimal.valueOf(30.0), cardCode), IDEMPOTENCY_KEY);
        RedemptionResponse response = future.join();

        assertMoneyEquals(BigDecimal.valueOf(30.0), response.deductedAmount());
        verify(idempotencyKeyService).complete(eq(MERCHANT_ID), eq("redeem"), eq(IDEMPOTENCY_KEY), eq(response));
    }

    @Test
    void redeemGiftCardAsync_discardsClaim_whenBusinessLogicFails() {
        String unknownCode = "MISSING";
        when(idempotencyKeyService.hashRequest(unknownCode, "30.00")).thenReturn("hash");
        when(idempotencyKeyService.claim(MERCHANT_ID, "redeem", IDEMPOTENCY_KEY, "hash", RedemptionResponse.class)).thenReturn(Optional.empty());
        when(giftCardRepository.findByMerchantIdAndCardCode(MERCHANT_ID, unknownCode)).thenReturn(Optional.empty());

        CompletableFuture<RedemptionResponse> future = giftCardService.redeemGiftCardAsync(
                new RedemptionRequest(BigDecimal.valueOf(30.0), unknownCode), IDEMPOTENCY_KEY);

        CompletionException thrown = assertThrows(CompletionException.class, future::join);
        assertEquals(UnknownGiftCardException.class, thrown.getCause().getClass());
        verify(idempotencyKeyService).discard(MERCHANT_ID, "redeem", IDEMPOTENCY_KEY);
        verify(idempotencyKeyService, never()).complete(any(), any(), any(), any());
    }

    @Test
    void createGiftCard_usesCodeFromGenerator() {
        String generatedCode = "TESTME-7F3K9QXZ2P";
        GiftCard savedCard = new GiftCard(merchant, generatedCode, BigDecimal.valueOf(100.0), true, LocalDate.now().plusDays(30));

        when(giftCardCodeGenerator.generateUniqueCode(merchant)).thenReturn(generatedCode);
        when(giftCardRepository.save(ArgumentMatchers.any(GiftCard.class))).thenReturn(savedCard);

        var response = giftCardService.createGiftCard(new GiftCardCreateRequest(BigDecimal.valueOf(100.0), true, LocalDate.now().plusDays(30)));

        assertEquals(generatedCode, response.giftCardCode());
        verify(giftCardRepository, never()).findByMerchantIdAndCardCode(any(), any());
    }

    @Test
    void should_use_default_expiration_date_when_not_provided() {
        String cardCode = "DEFAULT_DATE";
        LocalDate expectedDate = LocalDate.now().plusYears(2);
        GiftCard savedCard = new GiftCard(merchant, cardCode, BigDecimal.valueOf(100.0), true, expectedDate);

        when(giftCardCodeGenerator.generateUniqueCode(merchant)).thenReturn(cardCode);
        when(giftCardRepository.save(ArgumentMatchers.any(GiftCard.class))).thenReturn(savedCard);

        var response = giftCardService.createGiftCard(new GiftCardCreateRequest(BigDecimal.valueOf(100.0), true, null));

        assertEquals(expectedDate, response.expirationDate());
        assertEquals(savedCard.getCreatedAt(), response.createdAt());
        verify(ledgerService).record(eq(savedCard), eq(MERCHANT_ID), eq(LedgerEntryType.CREATION), eq(BigDecimal.valueOf(100.0)), eq(BigDecimal.valueOf(100.0)), eq(null), eq(null), eq(false));
    }

    @Test
    void should_drain_card_when_insufficient_funds()
    {
        String cardCode = "VALID456";
        GiftCard activeCard = new GiftCard(merchant, cardCode, BigDecimal.valueOf(20.0), true, LocalDate.now().plusDays(30));

        when(giftCardRepository.findByMerchantIdAndCardCode(MERCHANT_ID, cardCode)).thenReturn(Optional.of(activeCard));

        RedemptionResponse response = giftCardService.executeRedemptionSync(MERCHANT_ID, cardCode, BigDecimal.valueOf(50.0));

        assertEquals("SUCCESS", response.status());
        assertMoneyEquals(BigDecimal.valueOf(20.0), response.deductedAmount());
        assertMoneyEquals(BigDecimal.ZERO, response.remainingBalance());
        assertMoneyEquals(BigDecimal.valueOf(30.0), response.remainingToPay());
        // drainCard() zeroes the balance as "0.00" (scale 2), not the bare BigDecimal.ZERO (scale 0).
        verify(ledgerService).record(eq(activeCard), eq(MERCHANT_ID), eq(LedgerEntryType.REDEMPTION), eq(BigDecimal.valueOf(20.0)), eq(BigDecimal.ZERO.setScale(2)), eq(null), eq(null), eq(false));
    }

    @Test
    void should_return_gift_card_details_on_lookup()
    {
        String cardCode = "LOOKUP123";
        LocalDate expirationDate = LocalDate.now().plusDays(30);
        GiftCard giftCard = new GiftCard(merchant, cardCode, BigDecimal.valueOf(150.0), true, expirationDate);

        when(giftCardRepository.findByMerchantIdAndCardCode(MERCHANT_ID, cardCode)).thenReturn(Optional.of(giftCard));

        GiftCardResponse response = giftCardService.lookupGiftCard(cardCode);

        assertEquals(cardCode, response.giftCardCode());
        assertMoneyEquals(BigDecimal.valueOf(150.0), response.balance());
        assertEquals(true, response.active());
        assertEquals(expirationDate, response.expirationDate());
        assertEquals(giftCard.getCreatedAt(), response.createdAt());
    }

    @Test
    void should_throw_exception_when_looking_up_non_existent_card()
    {
        String nonExistentCode = "NONEXISTENT";
        when(giftCardRepository.findByMerchantIdAndCardCode(MERCHANT_ID, nonExistentCode)).thenReturn(Optional.empty());

        assertThrows(UnknownGiftCardException.class, () -> giftCardService.lookupGiftCard(nonExistentCode));
    }

    @Test
    void should_return_ledger_entries_oldest_first_on_getLedger()
    {
        String cardCode = "LEDGER123";
        GiftCard giftCard = new GiftCard(merchant, cardCode, BigDecimal.valueOf(70.0), true, LocalDate.now().plusDays(30));
        LedgerEntry creation = new LedgerEntry(giftCard, MERCHANT_ID, LedgerEntryType.CREATION, new BigDecimal("100.00"), new BigDecimal("100.00"), null, 7L);
        LedgerEntry redemption = new LedgerEntry(giftCard, MERCHANT_ID, LedgerEntryType.REDEMPTION, new BigDecimal("30.00"), new BigDecimal("70.00"), null, null);

        when(giftCardRepository.findByMerchantIdAndCardCode(MERCHANT_ID, cardCode)).thenReturn(Optional.of(giftCard));
        List<LedgerEntry> entries = List.of(creation, redemption);
        Page<LedgerEntry> repositoryPage = new PageImpl<>(entries, PageRequest.of(0, 20), 2);
        when(ledgerService.getEntriesForCard(eq(giftCard.getId()), any(Pageable.class))).thenReturn(repositoryPage);
        when(ledgerService.resolveActors(entries)).thenReturn(java.util.Map.of(7L, "merchant@example.com"));

        PagedResponse<LedgerEntryResponse> response = giftCardService.getLedger(cardCode, 0, 20);

        assertEquals(2, response.content().size());
        assertEquals("CREATION", response.content().get(0).entryType());
        assertMoneyEquals(new BigDecimal("100.00"), response.content().get(0).amount());
        assertEquals("merchant@example.com", response.content().get(0).actor());
        assertEquals("REDEMPTION", response.content().get(1).entryType());
        assertMoneyEquals(new BigDecimal("30.00"), response.content().get(1).amount());
        assertMoneyEquals(new BigDecimal("70.00"), response.content().get(1).balanceAfter());
        assertEquals("Unknown", response.content().get(1).actor());
        assertEquals(0, response.page());
        assertEquals(20, response.size());
        assertEquals(2, response.totalElements());
        assertEquals(1, response.totalPages());
    }

    @Test
    void should_buildPageableWithChronologicalOrderAndIdTiebreaker_onGetLedger()
    {
        String cardCode = "LEDGER123";
        GiftCard giftCard = new GiftCard(merchant, cardCode, BigDecimal.valueOf(70.0), true, LocalDate.now().plusDays(30));
        when(giftCardRepository.findByMerchantIdAndCardCode(MERCHANT_ID, cardCode)).thenReturn(Optional.of(giftCard));
        when(ledgerService.getEntriesForCard(eq(giftCard.getId()), any(Pageable.class))).thenReturn(new PageImpl<>(List.of()));
        ArgumentCaptor<Pageable> pageableCaptor = ArgumentCaptor.forClass(Pageable.class);

        giftCardService.getLedger(cardCode, 2, 5);

        verify(ledgerService).getEntriesForCard(eq(giftCard.getId()), pageableCaptor.capture());
        Pageable pageable = pageableCaptor.getValue();

        assertEquals(2, pageable.getPageNumber());
        assertEquals(5, pageable.getPageSize());
        List<Sort.Order> orders = pageable.getSort().toList();
        assertEquals(2, orders.size());
        assertEquals("createdAt", orders.get(0).getProperty());
        assertEquals(Sort.Direction.ASC, orders.get(0).getDirection());
        assertEquals("id", orders.get(1).getProperty());
        assertEquals(Sort.Direction.ASC, orders.get(1).getDirection());
    }

    @Test
    void should_throw_exception_when_getting_ledger_for_non_existent_card()
    {
        String nonExistentCode = "NONEXISTENT";
        when(giftCardRepository.findByMerchantIdAndCardCode(MERCHANT_ID, nonExistentCode)).thenReturn(Optional.empty());

        assertThrows(UnknownGiftCardException.class, () -> giftCardService.getLedger(nonExistentCode, 0, 20));
        verify(ledgerService, never()).getEntriesForCard(any(), any());
    }

    @Test
    void getMyGiftCards_mapsRepositoryPageIntoPagedResponse() {
        GiftCard cardA = new GiftCard(merchant, "GC-A", BigDecimal.valueOf(100.0), true, LocalDate.now().plusDays(30));
        GiftCard cardB = new GiftCard(merchant, "GC-B", BigDecimal.valueOf(200.0), false, LocalDate.now().plusDays(60));
        Page<GiftCard> repositoryPage = new PageImpl<>(List.of(cardA, cardB), PageRequest.of(1, 2), 37);

        when(giftCardRepository.findAll(ArgumentMatchers.<Specification<GiftCard>>any(), any(Pageable.class)))
                .thenReturn(repositoryPage);

        PagedResponse<GiftCardResponse> response = giftCardService.getMyGiftCards(
                null, null, null, null, 1, 2, GiftCardSortField.CARD_CODE, Sort.Direction.ASC);

        assertEquals(2, response.content().size());
        assertEquals("GC-A", response.content().get(0).giftCardCode());
        assertEquals(cardA.getCreatedAt(), response.content().get(0).createdAt());
        assertEquals(MERCHANT_ID, response.content().get(0).merchantId());
        assertEquals(1, response.page());
        assertEquals(2, response.size());
        assertEquals(37, response.totalElements());
        assertEquals(19, response.totalPages()); // ceil(37/2)
    }

    @Test
    void getMyGiftCards_buildsPageableWithRequestedSortAndIdTiebreaker() {
        when(giftCardRepository.findAll(ArgumentMatchers.<Specification<GiftCard>>any(), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of()));
        ArgumentCaptor<Pageable> pageableCaptor = ArgumentCaptor.forClass(Pageable.class);

        giftCardService.getMyGiftCards(true, "GC", null, null, 3, 10, GiftCardSortField.BALANCE, Sort.Direction.DESC);

        verify(giftCardRepository).findAll(ArgumentMatchers.<Specification<GiftCard>>any(), pageableCaptor.capture());
        Pageable pageable = pageableCaptor.getValue();

        assertEquals(3, pageable.getPageNumber());
        assertEquals(10, pageable.getPageSize());
        List<Sort.Order> orders = pageable.getSort().toList();
        assertEquals(2, orders.size());
        assertEquals("balance", orders.get(0).getProperty());
        assertEquals(Sort.Direction.DESC, orders.get(0).getDirection());
        assertEquals("id", orders.get(1).getProperty());
        assertEquals(Sort.Direction.ASC, orders.get(1).getDirection());
    }

    @Test
    void getGiftCardsForMerchant_mapsRepositoryPageForTheGivenMerchant_notTheCaller() {
        Long otherMerchantId = 2L;
        when(merchantRepository.existsById(otherMerchantId)).thenReturn(true);
        GiftCard card = new GiftCard(merchant, "GC-OTHER", BigDecimal.valueOf(75.0), true, LocalDate.now().plusDays(30));
        Page<GiftCard> repositoryPage = new PageImpl<>(List.of(card), PageRequest.of(0, 20), 1);
        when(giftCardRepository.findAll(ArgumentMatchers.<Specification<GiftCard>>any(), any(Pageable.class)))
                .thenReturn(repositoryPage);

        PagedResponse<GiftCardResponse> response = giftCardService.getGiftCardsForMerchant(
                otherMerchantId, null, null, null, null, 0, 20, GiftCardSortField.CARD_CODE, Sort.Direction.ASC);

        assertEquals(1, response.content().size());
        assertEquals("GC-OTHER", response.content().get(0).giftCardCode());
        assertEquals(otherMerchantId, response.content().get(0).merchantId());
        verify(currentUserContext, never()).currentMerchantId();
    }

    @Test
    void getGiftCardsForMerchant_throwsMerchantNotFound_when_merchantDoesNotExist() {
        Long unknownMerchantId = 999L;
        when(merchantRepository.existsById(unknownMerchantId)).thenReturn(false);

        assertThrows(MerchantNotFoundException.class, () -> giftCardService.getGiftCardsForMerchant(
                unknownMerchantId, null, null, null, null, 0, 20, GiftCardSortField.CARD_CODE, Sort.Direction.ASC));
        verify(giftCardRepository, never()).findAll(ArgumentMatchers.<Specification<GiftCard>>any(), any(Pageable.class));
    }

    @Test
    void should_deactivateGiftCard_when_currentlyActive() {
        String cardCode = "ACTIVE1";
        GiftCard activeCard = new GiftCard(merchant, cardCode, BigDecimal.valueOf(50.0), true, LocalDate.now().plusDays(30));
        when(giftCardRepository.findByMerchantIdAndCardCode(MERCHANT_ID, cardCode)).thenReturn(Optional.of(activeCard));

        GiftCardStatusResponse response = giftCardService.setActive(cardCode, false);

        assertEquals(cardCode, response.giftCardCode());
        assertFalse(response.active());
        assertFalse(activeCard.isActive());
        verify(giftCardRepository).save(activeCard);
    }

    @Test
    void should_activateGiftCard_when_currentlyInactive() {
        String cardCode = "INACTIVE1";
        GiftCard inactiveCard = new GiftCard(merchant, cardCode, BigDecimal.valueOf(50.0), false, LocalDate.now().plusDays(30));
        when(giftCardRepository.findByMerchantIdAndCardCode(MERCHANT_ID, cardCode)).thenReturn(Optional.of(inactiveCard));

        GiftCardStatusResponse response = giftCardService.setActive(cardCode, true);

        assertEquals(cardCode, response.giftCardCode());
        assertTrue(response.active());
        assertTrue(inactiveCard.isActive());
    }

    @Test
    void should_replaySameStatus_when_deactivatingAlreadyInactiveCard() {
        String cardCode = "ALREADY_INACTIVE";
        GiftCard inactiveCard = new GiftCard(merchant, cardCode, BigDecimal.valueOf(50.0), false, LocalDate.now().plusDays(30));
        when(giftCardRepository.findByMerchantIdAndCardCode(MERCHANT_ID, cardCode)).thenReturn(Optional.of(inactiveCard));

        GiftCardStatusResponse response = giftCardService.setActive(cardCode, false);

        assertFalse(response.active());
    }

    @Test
    void should_replaySameStatus_when_activatingAlreadyActiveCard() {
        String cardCode = "ALREADY_ACTIVE";
        GiftCard activeCard = new GiftCard(merchant, cardCode, BigDecimal.valueOf(50.0), true, LocalDate.now().plusDays(30));
        when(giftCardRepository.findByMerchantIdAndCardCode(MERCHANT_ID, cardCode)).thenReturn(Optional.of(activeCard));

        GiftCardStatusResponse response = giftCardService.setActive(cardCode, true);

        assertTrue(response.active());
    }

    @Test
    void should_throwException_when_deactivatingNonExistentCard() {
        String nonExistentCode = "NONEXISTENT";
        when(giftCardRepository.findByMerchantIdAndCardCode(MERCHANT_ID, nonExistentCode)).thenReturn(Optional.empty());

        assertThrows(UnknownGiftCardException.class, () -> giftCardService.setActive(nonExistentCode, false));
        verify(giftCardRepository, never()).save(any());
    }

    @Test
    void should_scopeLookupToCallingMerchant_onSetActive() {
        String cardCode = "SCOPED1";
        GiftCard card = new GiftCard(merchant, cardCode, BigDecimal.valueOf(50.0), true, LocalDate.now().plusDays(30));
        when(giftCardRepository.findByMerchantIdAndCardCode(MERCHANT_ID, cardCode)).thenReturn(Optional.of(card));

        giftCardService.setActive(cardCode, false);

        verify(giftCardRepository).findByMerchantIdAndCardCode(MERCHANT_ID, cardCode);
    }
}
