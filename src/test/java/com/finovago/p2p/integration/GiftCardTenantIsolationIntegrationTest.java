package com.finovago.p2p.integration;

import static org.springframework.http.HttpHeaders.AUTHORIZATION;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import com.finovago.p2p.AbstractIntegrationTest;
import com.finovago.p2p.config.PostgresTestcontainerInitializer;
import com.finovago.p2p.dto.AuthResponse;
import com.finovago.p2p.dto.GiftCardResponse;
import com.finovago.p2p.model.Merchant;
import com.finovago.p2p.model.Role;
import com.finovago.p2p.model.User;
import com.finovago.p2p.repository.GiftCardRepository;
import com.finovago.p2p.repository.IdempotencyKeyRepository;
import com.finovago.p2p.repository.MerchantRepository;
import com.finovago.p2p.repository.RefreshTokenRepository;
import com.finovago.p2p.repository.UserRepository;

import tools.jackson.databind.json.JsonMapper;

/**
 * Proves that gift cards are isolated per merchant: neither merchant can see or redeem the
 * other's cards through the public API, even though the card code is now system-generated rather
 * than caller-supplied.
 *
 * Not @Transactional: redemption runs on a separate thread pool (see
 * GiftCardService#redeemGiftCardAsync), so a test-managed transaction bound to the main thread
 * would be invisible to it. Rows are cleaned up manually in setUp() instead.
 */
class GiftCardTenantIsolationIntegrationTest extends AbstractIntegrationTest {

    private static final String PASSWORD = "securePassword123";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private MerchantRepository merchantRepository;

    @Autowired
    private GiftCardRepository giftCardRepository;

    @Autowired
    private IdempotencyKeyRepository idempotencyKeyRepository;

    @Autowired
    private RefreshTokenRepository refreshTokenRepository;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Autowired
    private JsonMapper objectMapper;

    private String merchantAToken;
    private String merchantBToken;

    @BeforeEach
    void setUp() throws Exception {
        idempotencyKeyRepository.deleteAll();
        PostgresTestcontainerInitializer.executeAsMigrator("TRUNCATE TABLE gift_card_ledger RESTART IDENTITY");
        giftCardRepository.deleteAll();
        refreshTokenRepository.deleteAll();
        userRepository.deleteAll();
        merchantRepository.deleteAll();

        Merchant merchantA = merchantRepository.save(new Merchant("Merchant A", "a@example.com"));
        Merchant merchantB = merchantRepository.save(new Merchant("Merchant B", "b@example.com"));

        userRepository.save(TestUsers.verified("usera@example.com", passwordEncoder.encode(PASSWORD), Role.MERCHANT, merchantA));
        userRepository.save(TestUsers.verified("userb@example.com", passwordEncoder.encode(PASSWORD), Role.MERCHANT, merchantB));

        merchantAToken = loginAndGetAccessToken("usera@example.com");
        merchantBToken = loginAndGetAccessToken("userb@example.com");
    }

    private String loginAndGetAccessToken(String email) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + email + "\",\"password\":\"" + PASSWORD + "\"}"))
                .andExpect(status().isOk())
                .andReturn();

        String body = result.getResponse().getContentAsString();
        return objectMapper.readValue(body, AuthResponse.class).accessToken();
    }

    /** Creates a card via the public API and returns its system-generated code. */
    private String createCard(String token, double balance) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/giftcards/create")
                        .header(AUTHORIZATION, "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"balance\":" + balance + ",\"active\":true}"))
                .andExpect(status().isCreated())
                .andReturn();

        return objectMapper.readValue(result.getResponse().getContentAsString(), GiftCardResponse.class).giftCardCode();
    }

    @Test
    void should_allowBothMerchants_toCreateGiftCards_independently() throws Exception {
        String codeA = createCard(merchantAToken, 100.0);
        String codeB = createCard(merchantBToken, 200.0);

        mockMvc.perform(get("/api/v1/giftcards/lookup/" + codeA).header(AUTHORIZATION, "Bearer " + merchantAToken))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/giftcards/lookup/" + codeB).header(AUTHORIZATION, "Bearer " + merchantBToken))
                .andExpect(status().isOk());
    }

    @Test
    void should_returnNotFound_when_merchantLooksUp_anotherMerchantsCard() throws Exception {
        String code = createCard(merchantAToken, 100.0);

        mockMvc.perform(get("/api/v1/giftcards/lookup/" + code)
                        .header(AUTHORIZATION, "Bearer " + merchantBToken))
                .andExpect(status().isNotFound());
    }

    @Test
    void should_returnNotFound_when_merchantRedeems_anotherMerchantsCard() throws Exception {
        String code = createCard(merchantAToken, 100.0);

        MvcResult result = mockMvc.perform(post("/api/v1/giftcards/redeem")
                        .header(AUTHORIZATION, "Bearer " + merchantBToken)
                        .header("Idempotency-Key", java.util.UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"giftCardCode\":\"" + code + "\",\"amount\":10.0}"))
                .andExpect(request().asyncStarted())
                .andReturn();

        mockMvc.perform(asyncDispatch(result))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.message").value("Gift card not found"));
    }

    @Test
    void should_returnSuccessBody_when_merchantRedeemsOwnCard() throws Exception {
        String code = createCard(merchantAToken, 100.0);

        MvcResult result = mockMvc.perform(post("/api/v1/giftcards/redeem")
                        .header(AUTHORIZATION, "Bearer " + merchantAToken)
                        .header("Idempotency-Key", java.util.UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"giftCardCode\":\"" + code + "\",\"amount\":10.0}"))
                .andExpect(request().asyncStarted())
                .andReturn();

        mockMvc.perform(asyncDispatch(result))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.deductedAmount").value(10.0))
                .andExpect(jsonPath("$.remainingBalance").value(90.0));
    }

    @Test
    void should_returnLedgerHistory_when_merchantFetchesOwnCard() throws Exception {
        String code = createCard(merchantAToken, 100.0);

        MvcResult redeemResult = mockMvc.perform(post("/api/v1/giftcards/redeem")
                        .header(AUTHORIZATION, "Bearer " + merchantAToken)
                        .header("Idempotency-Key", java.util.UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"giftCardCode\":\"" + code + "\",\"amount\":10.0}"))
                .andExpect(request().asyncStarted())
                .andReturn();
        mockMvc.perform(asyncDispatch(redeemResult)).andExpect(status().isAccepted());

        mockMvc.perform(get("/api/v1/giftcards/" + code + "/ledger")
                        .header(AUTHORIZATION, "Bearer " + merchantAToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content.length()").value(2))
                .andExpect(jsonPath("$.content[0].entryType").value("CREATION"))
                .andExpect(jsonPath("$.content[0].balanceAfter").value(100.0))
                .andExpect(jsonPath("$.content[1].entryType").value("REDEMPTION"))
                .andExpect(jsonPath("$.content[1].balanceAfter").value(90.0))
                .andExpect(jsonPath("$.page").value(0))
                .andExpect(jsonPath("$.size").value(20))
                .andExpect(jsonPath("$.totalElements").value(2))
                .andExpect(jsonPath("$.totalPages").value(1));
    }

    @Test
    void should_paginateLedgerHistory_whenSizeSmallerThanEntryCount() throws Exception {
        String code = createCard(merchantAToken, 100.0);

        MvcResult redeemResult = mockMvc.perform(post("/api/v1/giftcards/redeem")
                        .header(AUTHORIZATION, "Bearer " + merchantAToken)
                        .header("Idempotency-Key", java.util.UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"giftCardCode\":\"" + code + "\",\"amount\":10.0}"))
                .andExpect(request().asyncStarted())
                .andReturn();
        mockMvc.perform(asyncDispatch(redeemResult)).andExpect(status().isAccepted());

        // Two entries exist (CREATION, REDEMPTION); size=1 forces two pages - proves page boundaries
        // are respected, not just that pagination metadata is echoed back unused.
        mockMvc.perform(get("/api/v1/giftcards/" + code + "/ledger")
                        .header(AUTHORIZATION, "Bearer " + merchantAToken)
                        .param("page", "0")
                        .param("size", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content.length()").value(1))
                .andExpect(jsonPath("$.content[0].entryType").value("CREATION"))
                .andExpect(jsonPath("$.page").value(0))
                .andExpect(jsonPath("$.size").value(1))
                .andExpect(jsonPath("$.totalElements").value(2))
                .andExpect(jsonPath("$.totalPages").value(2));

        mockMvc.perform(get("/api/v1/giftcards/" + code + "/ledger")
                        .header(AUTHORIZATION, "Bearer " + merchantAToken)
                        .param("page", "1")
                        .param("size", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content.length()").value(1))
                .andExpect(jsonPath("$.content[0].entryType").value("REDEMPTION"))
                .andExpect(jsonPath("$.page").value(1))
                .andExpect(jsonPath("$.totalPages").value(2));
    }

    @Test
    void should_rejectLedgerRequest_whenSizeExceedsMax() throws Exception {
        String code = createCard(merchantAToken, 100.0);

        mockMvc.perform(get("/api/v1/giftcards/" + code + "/ledger")
                        .header(AUTHORIZATION, "Bearer " + merchantAToken)
                        .param("size", "101"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void should_returnNotFound_when_merchantFetchesLedger_forAnotherMerchantsCard() throws Exception {
        String code = createCard(merchantAToken, 100.0);

        mockMvc.perform(get("/api/v1/giftcards/" + code + "/ledger")
                        .header(AUTHORIZATION, "Bearer " + merchantBToken))
                .andExpect(status().isNotFound());
    }
}
