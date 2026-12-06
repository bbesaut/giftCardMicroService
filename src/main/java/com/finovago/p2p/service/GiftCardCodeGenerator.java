package com.finovago.p2p.service;

import java.security.SecureRandom;
import java.text.Normalizer;

import org.springframework.stereotype.Component;

import com.finovago.p2p.model.Merchant;
import com.finovago.p2p.repository.GiftCardRepository;

/**
 * Generates gift card codes server-side (format "PREFIX-SUFFIX", e.g. "ACMECO-7F3K9QXZ2P") so a
 * merchant never has to invent or type one in: the prefix identifies the issuing merchant at a
 * glance, the suffix carries the entropy.
 */
@Component
public class GiftCardCodeGenerator {

    private static final int PREFIX_LENGTH = 6;
    private static final int SUFFIX_LENGTH = 10;

    // Excludes 0/O, 1/I/L: these codes get read aloud and typed in by support staff and customers,
    // so visually ambiguous characters would cause avoidable mistakes.
    private static final String SUFFIX_ALPHABET = "23456789ABCDEFGHJKMNPQRSTUVWXYZ";

    // 32^10 possible suffixes per prefix - a collision is practically impossible. This bound only
    // guards against an infinite loop if the database check kept failing for some other reason.
    private static final int MAX_ATTEMPTS = 5;

    private final GiftCardRepository giftCardRepository;
    private final SecureRandom random = new SecureRandom();

    public GiftCardCodeGenerator(GiftCardRepository giftCardRepository) {
        this.giftCardRepository = giftCardRepository;
    }

    /**
     * Builds a code unique for this merchant (uniqueness is scoped by merchant, matching the
     * gift_card table's unique constraint), retrying on the practically-impossible chance of a
     * random collision.
     */
    public String generateUniqueCode(Merchant merchant) {
        String prefix = merchantPrefix(merchant.getName());
        for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
            String candidate = prefix + "-" + randomSuffix();
            if (giftCardRepository.findByMerchantIdAndCardCode(merchant.getId(), candidate).isEmpty()) {
                return candidate;
            }
        }
        throw new IllegalStateException("Failed to generate a unique gift card code after " + MAX_ATTEMPTS + " attempts");
    }

    private static String merchantPrefix(String merchantName) {
        // NFD splits accented letters into a base letter plus a combining mark; stripping
        // everything outside A-Za-z then drops the mark and keeps the plain ASCII base letter.
        String lettersOnly = Normalizer.normalize(merchantName, Normalizer.Form.NFD)
                .replaceAll("[^A-Za-z]", "")
                .toUpperCase();

        StringBuilder prefix = new StringBuilder(PREFIX_LENGTH);
        for (int i = 0; i < PREFIX_LENGTH; i++) {
            prefix.append(i < lettersOnly.length() ? lettersOnly.charAt(i) : 'X');
        }
        return prefix.toString();
    }

    private String randomSuffix() {
        StringBuilder suffix = new StringBuilder(SUFFIX_LENGTH);
        for (int i = 0; i < SUFFIX_LENGTH; i++) {
            suffix.append(SUFFIX_ALPHABET.charAt(random.nextInt(SUFFIX_ALPHABET.length())));
        }
        return suffix.toString();
    }
}
