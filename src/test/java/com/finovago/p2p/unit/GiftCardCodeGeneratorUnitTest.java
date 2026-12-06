package com.finovago.p2p.unit;

import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.finovago.p2p.model.GiftCard;
import com.finovago.p2p.model.Merchant;
import com.finovago.p2p.repository.GiftCardRepository;
import com.finovago.p2p.service.GiftCardCodeGenerator;

@ExtendWith(MockitoExtension.class)
class GiftCardCodeGeneratorUnitTest {

    private static final Long MERCHANT_ID = 1L;

    @Mock
    private GiftCardRepository giftCardRepository;

    private GiftCardCodeGenerator generator;
    private Merchant merchant;

    @BeforeEach
    void setUp() {
        generator = new GiftCardCodeGenerator(giftCardRepository);
        merchant = merchantWithIdAndName(MERCHANT_ID, "Acme Corp");
    }

    private static Merchant merchantWithIdAndName(Long id, String name) {
        Merchant merchant = new Merchant(name, "merchant@example.com");
        // Merchant's id is DB-generated (GenerationType.IDENTITY) - reflection gives the test a
        // concrete id without a real persistence round-trip.
        try {
            var idField = Merchant.class.getDeclaredField("id");
            idField.setAccessible(true);
            idField.set(merchant, id);
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
        return merchant;
    }

    @Test
    void generateUniqueCode_usesFirstSixLettersOfMerchantName_asPrefix() {
        when(giftCardRepository.findByMerchantIdAndCardCode(eq(MERCHANT_ID), any())).thenReturn(Optional.empty());

        String code = generator.generateUniqueCode(merchant);

        assertTrue(code.startsWith("ACMECO-"), () -> "expected prefix ACMECO- but got " + code);
    }

    @Test
    void generateUniqueCode_padsPrefixWithX_whenMerchantNameHasFewerThanSixLetters() {
        merchant = merchantWithIdAndName(MERCHANT_ID, "Go");
        when(giftCardRepository.findByMerchantIdAndCardCode(eq(MERCHANT_ID), any())).thenReturn(Optional.empty());

        String code = generator.generateUniqueCode(merchant);

        assertTrue(code.startsWith("GOXXXX-"), () -> "expected prefix GOXXXX- but got " + code);
    }

    @Test
    void generateUniqueCode_stripsNonLetters_includingAccents() {
        merchant = merchantWithIdAndName(MERCHANT_ID, "Café 24/7");
        when(giftCardRepository.findByMerchantIdAndCardCode(eq(MERCHANT_ID), any())).thenReturn(Optional.empty());

        String code = generator.generateUniqueCode(merchant);

        assertTrue(code.startsWith("CAFEXX-"), () -> "expected prefix CAFEXX- but got " + code);
    }

    @Test
    void generateUniqueCode_hasTenCharacterRandomSuffix_fromTheSafeAlphabet() {
        when(giftCardRepository.findByMerchantIdAndCardCode(eq(MERCHANT_ID), any())).thenReturn(Optional.empty());

        String code = generator.generateUniqueCode(merchant);

        String suffix = code.substring(code.indexOf('-') + 1);
        assertEquals(10, suffix.length());
        assertTrue(suffix.matches("[23456789ABCDEFGHJKMNPQRSTUVWXYZ]{10}"), () -> "unexpected suffix alphabet: " + suffix);
    }

    @Test
    void generateUniqueCode_retries_whenFirstCandidateCollides() {
        GiftCard existing = mock(GiftCard.class);
        when(giftCardRepository.findByMerchantIdAndCardCode(eq(MERCHANT_ID), any()))
                .thenReturn(Optional.of(existing))
                .thenReturn(Optional.empty());

        String code = generator.generateUniqueCode(merchant);

        assertTrue(code.startsWith("ACMECO-"));
    }

    @Test
    void generateUniqueCode_throwsIllegalState_whenEveryAttemptCollides() {
        GiftCard existing = mock(GiftCard.class);
        when(giftCardRepository.findByMerchantIdAndCardCode(eq(MERCHANT_ID), any())).thenReturn(Optional.of(existing));

        assertThrows(IllegalStateException.class, () -> generator.generateUniqueCode(merchant));
    }
}
