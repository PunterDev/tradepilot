package com.tradepilot;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tradepilot.billing.AiUsageEventRepository;
import com.tradepilot.billing.PlanType;
import com.tradepilot.billing.SubscriptionStatus;
import com.tradepilot.entity.Trade;
import com.tradepilot.entity.TradingAccount;
import com.tradepilot.entity.User;
import com.tradepilot.config.FeatureProperties;
import com.tradepilot.entitlement.FeatureEntitlementKey;
import com.tradepilot.entitlement.FeatureEntitlementService;
import com.tradepilot.enums.OutcomeType;
import com.tradepilot.enums.PropFirmType;
import com.tradepilot.enums.SessionType;
import com.tradepilot.enums.TradingAccountStatus;
import com.tradepilot.enums.TradingAccountType;
import com.tradepilot.enums.UserRole;
import com.tradepilot.importing.TradingSessionPolicy;
import com.tradepilot.repository.TradeRepository;
import com.tradepilot.repository.TradingAccountRepository;
import com.tradepilot.repository.UserRepository;
import com.tradepilot.survival.AccountSurvivalService;
import com.tradepilot.survival.repository.NextSessionProtectionCommitmentRepository;
import com.tradepilot.survival.repository.NextSessionProtectionEvaluationRepository;
import com.tradepilot.survival.repository.NextSessionProtectionRuleResultRepository;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AccountSurvivalEntitlementIntegrationTest {
    @Autowired MockMvc mockMvc;
    @Autowired ObjectMapper objectMapper;
    @Autowired UserRepository users;
    @Autowired TradingAccountRepository accounts;
    @Autowired TradeRepository trades;
    @Autowired NextSessionProtectionCommitmentRepository commitments;
    @Autowired NextSessionProtectionEvaluationRepository evaluations;
    @Autowired NextSessionProtectionRuleResultRepository ruleResults;
    @Autowired AiUsageEventRepository aiUsageEvents;
    @Autowired PasswordEncoder passwordEncoder;
    @Autowired FeatureProperties featureProperties;
    @Autowired FeatureEntitlementService featureEntitlements;
    @Autowired AccountSurvivalService survival;

    @Test
    void freePreviewIsAvailableButPremiumMutationsRemainServerDeniedAndPrivacySafe() throws Exception {
        User free = user(PlanType.FREE, SubscriptionStatus.NONE, 100_000);
        User pro = user(PlanType.PRO, SubscriptionStatus.ACTIVE, 0);
        TradingAccount account = account(free);
        String freeToken = login(free);
        String proToken = login(pro);
        LocalDate date = LocalDate.of(2026, 12, 1);
        long commitmentCount = commitments.count();
        long aiUsageCount = aiUsageEvents.count();

        mockMvc.perform(get(base(account) + "/access").header("Authorization", bearer(freeToken)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rolloutAvailable").value(true))
                .andExpect(jsonPath("$.premiumAccess").value(false))
                .andExpect(jsonPath("$.upgradeRequired").value(true));
        mockMvc.perform(put(base(account) + "/profile").header("Authorization", bearer(freeToken))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"currentBalance\":50000,\"failureThreshold\":48000,\"plannedRiskPerTrade\":100}"))
                .andExpect(status().isOk());
        mockMvc.perform(get(base(account)).param("date", date.toString()).header("Authorization", bearer(freeToken)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.turningPoint.crossAccountEvidence").doesNotExist());

        String payload = commitment(date, 2);
        mockMvc.perform(put(base(account) + "/commitment")
                        .header("Authorization", bearer(freeToken))
                        .header("X-Plan", "PRO").param("premiumAccess", "true")
                        .contentType(MediaType.APPLICATION_JSON).content(payload))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("SUBSCRIPTION_REQUIRED"))
                .andExpect(jsonPath("$.feature").value("ACCOUNT_SURVIVAL"));
        assertThat(commitments.count()).isEqualTo(commitmentCount);
        assertThat(aiUsageEvents.count()).isEqualTo(aiUsageCount);
        assertThat(users.findById(free.getId()).orElseThrow().getPurchasedAiCreditsBalance()).isEqualTo(100_000);

        mockMvc.perform(put(base(account) + "/commitment").header("Authorization", bearer(proToken))
                        .contentType(MediaType.APPLICATION_JSON).content(payload))
                .andExpect(status().isNotFound());
        mockMvc.perform(get(base(account) + "/access").header("Authorization", bearer(proToken)))
                .andExpect(status().isNotFound());
        mockMvc.perform(get(base(account) + "/access")).andExpect(status().isUnauthorized());
    }

    @Test
    void expiredStripePlanCannotUseDirectPremiumEndpoint() throws Exception {
        User user = user(PlanType.PRO, SubscriptionStatus.PAST_DUE, 17);
        var now = LocalDateTime.now(java.time.ZoneOffset.UTC);
        user.setStripeCustomerId("cus_expired_survival_" + user.getId());
        user.setStripeSubscriptionId("sub_expired_survival_" + user.getId());
        user.setCurrentPeriodStart(now.minusMonths(1));
        user.setCurrentPeriodEnd(now.minusSeconds(1));
        users.saveAndFlush(user);
        TradingAccount account = account(user);
        String token = login(user);
        assertPremiumAccess(account, token, false);
        mockMvc.perform(put(base(account) + "/commitment").header("Authorization", bearer(token))
                        .contentType(MediaType.APPLICATION_JSON).content(commitment(LocalDate.now(), 2)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("SUBSCRIPTION_REQUIRED"));
        assertThat(users.findById(user.getId()).orElseThrow().getPurchasedAiCreditsBalance()).isEqualTo(17);
    }

    @Test
    void downgradePreservesAcceptedConfigurationAndHistoryAndUpgradeResumesWithoutAiCredits() throws Exception {
        User user = user(PlanType.PRO, SubscriptionStatus.ACTIVE, 77);
        TradingAccount account = account(user);
        String token = login(user);
        LocalDate commitmentDate = LocalDate.of(2026, 12, 3);
        LocalDate evaluatedDate = commitmentDate.plusDays(1);

        acceptAt(user, account, token, commitmentDate, commitmentDate.atTime(17, 59, 59));
        trades.save(trade(user, account, evaluatedDate));
        mockMvc.perform(post(base(account) + "/commitment/" + commitmentDate + "/evaluate")
                        .header("Authorization", bearer(token)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.available").value(true))
                .andExpect(jsonPath("$.evaluatedSessionDate").value(evaluatedDate.toString()));
        long evaluationCount = evaluations.count();
        long ruleCount = ruleResults.count();
        long aiCount = aiUsageEvents.count();

        user.setPlan(PlanType.FREE);
        user.setSubscriptionStatus(SubscriptionStatus.CANCELED);
        users.saveAndFlush(user);
        mockMvc.perform(get(base(account) + "/commitment").param("date", commitmentDate.toString())
                        .header("Authorization", bearer(token)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.maxAttempts").value(3));
        mockMvc.perform(get(base(account) + "/commitment/" + commitmentDate + "/evaluation")
                        .header("Authorization", bearer(token)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.available").value(true));
        mockMvc.perform(get(base(account) + "/commitment/" + commitmentDate + "/evaluations")
                        .header("Authorization", bearer(token)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.evaluations.length()").value(1));
        mockMvc.perform(post(base(account) + "/commitment/" + commitmentDate + "/evaluate")
                        .header("Authorization", bearer(token)))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.errorCode").value("SUBSCRIPTION_REQUIRED"));
        assertThat(evaluations.count()).isEqualTo(evaluationCount);
        assertThat(ruleResults.count()).isEqualTo(ruleCount);
        assertThat(commitments.findByAccount_IdAndUserAndEffectiveSessionDate(account.getId(), user, commitmentDate)
                .orElseThrow().getMaxAttempts()).isEqualTo(3);

        user.setPlan(PlanType.PRO);
        user.setSubscriptionStatus(SubscriptionStatus.PAST_DUE);
        users.saveAndFlush(user);
        mockMvc.perform(post(base(account) + "/commitment/" + commitmentDate + "/evaluate")
                        .header("Authorization", bearer(token)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.available").value(true));
        assertThat(evaluations.count()).isEqualTo(evaluationCount);
        assertThat(ruleResults.count()).isEqualTo(ruleCount);
        assertThat(aiUsageEvents.count()).isEqualTo(aiCount);
        assertThat(users.findById(user.getId()).orElseThrow().getPurchasedAiCreditsBalance()).isEqualTo(77);
    }

    @Test
    void acceptanceAfterEveningOpenExcludesHistoricalImportsOnBothEvaluationPaths() throws Exception {
        User user = user(PlanType.PRO, SubscriptionStatus.ACTIVE, 0);
        TradingAccount account = account(user);
        String token = login(user);
        LocalDate acceptanceDay = LocalDate.of(2026, 7, 8);
        LocalDate effectiveDate = acceptanceDay.minusDays(2);
        LocalDate firstEligibleDate = acceptanceDay.plusDays(2);
        trades.save(trade(user, account, acceptanceDay.minusDays(1)));
        acceptAt(user, account, token, effectiveDate, acceptanceDay.atTime(21, 30));
        String evaluationPath = base(account) + "/commitment/" + effectiveDate;

        mockMvc.perform(post(evaluationPath + "/evaluate").header("Authorization", bearer(token)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.available").value(false))
                .andExpect(jsonPath("$.overallStatus").value("ACCEPTED"));

        // Broker metadata can label an evening fill with tomorrow's trading date.
        Trade importedHistory = trade(user, account, acceptanceDay.plusDays(1));
        importedHistory.setEntryTime(acceptanceDay.atTime(18, 30));
        importedHistory.setExitTime(acceptanceDay.atTime(19, 0));
        importedHistory.setSession(SessionType.ASIA);
        trades.save(importedHistory);
        survival.evaluateEligibleAfterImport(user.getId(), account.getId());
        mockMvc.perform(get(evaluationPath + "/evaluations").header("Authorization", bearer(token)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.evaluations").isEmpty());

        Trade eligibleTrade = trades.save(trade(user, account, firstEligibleDate));
        survival.evaluateEligibleAfterImport(user.getId(), account.getId());
        String importedEvaluationId = mockMvc.perform(get(evaluationPath + "/evaluations")
                        .header("Authorization", bearer(token)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.evaluations.length()").value(1))
                .andExpect(jsonPath("$.evaluations[0].evaluatedSessionDate").value(firstEligibleDate.toString()))
                .andExpect(jsonPath("$.evaluations[0].overallStatus").value("PARTIALLY_OBSERVED"))
                .andReturn().getResponse().getContentAsString();
        long originalId = objectMapper.readTree(importedEvaluationId).at("/evaluations/0/evaluationId").asLong();
        assertThat(originalId).isPositive();
        mockMvc.perform(post(evaluationPath + "/evaluate").header("Authorization", bearer(token)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.available").value(true))
                .andExpect(jsonPath("$.evaluatedSessionDate").value(firstEligibleDate.toString()));
        mockMvc.perform(get(evaluationPath + "/evaluations").header("Authorization", bearer(token)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.evaluations.length()").value(1))
                .andExpect(jsonPath("$.evaluations[0].evaluationId").value(originalId));

        eligibleTrade.setPnlAmount(new BigDecimal("-250"));
        trades.saveAndFlush(eligibleTrade);
        survival.evaluateEligibleAfterImport(user.getId(), account.getId());
        mockMvc.perform(get(evaluationPath + "/evaluations").header("Authorization", bearer(token)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.evaluations.length()").value(2))
                .andExpect(jsonPath("$.evaluations[0].evaluatedSessionDate").value(firstEligibleDate.toString()))
                .andExpect(jsonPath("$.evaluations[0].overallStatus").value("BROKEN"))
                .andExpect(jsonPath("$.evaluations[0].current").value(true))
                .andExpect(jsonPath("$.evaluations[1].evaluationId").value(originalId))
                .andExpect(jsonPath("$.evaluations[1].overallStatus").value("PARTIALLY_OBSERVED"))
                .andExpect(jsonPath("$.evaluations[1].current").value(false));
    }

    @Test
    void evaluationExcludesTheEffectiveDateAndSessionsThatHaveNotStarted() throws Exception {
        User user = user(PlanType.PRO, SubscriptionStatus.ACTIVE, 0);
        TradingAccount account = account(user);
        String token = login(user);
        LocalDate effectiveDate = LocalDate.of(2026, 7, 9);
        acceptAt(user, account, token, effectiveDate, effectiveDate.minusDays(2).atTime(17, 0));
        trades.save(trade(user, account, effectiveDate));
        trades.save(trade(user, account, LocalDate.now(TradingSessionPolicy.MARKET_ZONE).plusDays(2)));

        String path = base(account) + "/commitment/" + effectiveDate;
        mockMvc.perform(post(path + "/evaluate").header("Authorization", bearer(token)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.available").value(false))
                .andExpect(jsonPath("$.overallStatus").value("ACCEPTED"));
        trades.save(trade(user, account, effectiveDate.plusDays(1)));
        mockMvc.perform(post(path + "/evaluate").header("Authorization", bearer(token)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.evaluatedSessionDate").value(effectiveDate.plusDays(1).toString()));
        mockMvc.perform(get(path + "/evaluations").header("Authorization", bearer(token)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.evaluations.length()").value(1));
    }

    @Test
    void topstepConflictingTradeDayCannotGradePreAcceptanceFills() throws Exception {
        User user = user(PlanType.PRO, SubscriptionStatus.ACTIVE, 0);
        TradingAccount account = account(user);
        String token = login(user);
        LocalDate effectiveDate = LocalDate.of(2026, 7, 7);
        acceptAt(user, account, token, effectiveDate, LocalDateTime.of(2026, 7, 8, 17, 0));
        String path = base(account) + "/commitment/" + effectiveDate;
        var imported = importTopstep(account, token, topstepRoundTrip(101, "07/10/2026",
                "07/08/2026 10:05:00 -04:00", "07/08/2026 10:05:10 -04:00"), 1);
        assertThat(imported.path("savedTrades").get(0).path("tradeDate").asText()).isEqualTo("2026-07-10");
        assertNoGradedSession(path, token);

        importTopstep(account, token, topstepRoundTrip(201, "07/09/2026",
                "07/08/2026 16:10:00 -06:00", "07/08/2026 16:15:00 -06:00"), 1);
        mockMvc.perform(get(path + "/evaluation").header("Authorization", bearer(token)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.available").value(true))
                .andExpect(jsonPath("$.evaluatedSessionDate").value("2026-07-09"));
        mockMvc.perform(post(path + "/evaluate").header("Authorization", bearer(token)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.evaluatedSessionDate").value("2026-07-09"));
        mockMvc.perform(get(path + "/evaluations").header("Authorization", bearer(token)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.evaluations.length()").value(1))
                .andExpect(jsonPath("$.evaluations[0].evaluatedSessionDate").value("2026-07-09"))
                .andExpect(jsonPath("$.evaluations[0].current").value(true));
    }

    @Test
    void topstepMixedBucketWithTradeOpenedBeforeAcceptanceCannotBeGraded() throws Exception {
        User user = user(PlanType.PRO, SubscriptionStatus.ACTIVE, 0);
        TradingAccount account = account(user);
        String token = login(user);
        LocalDate effectiveDate = LocalDate.of(2026, 7, 7);
        acceptAt(user, account, token, effectiveDate, LocalDateTime.of(2026, 7, 8, 17, 30));
        importTopstep(account, token, topstepRoundTrip(101, "07/09/2026",
                "07/08/2026 17:29:59 -04:00", "07/08/2026 17:30:01 -04:00")
                + topstepRoundTrip(201, "07/09/2026",
                "07/08/2026 17:10:00 -05:00", "07/08/2026 17:15:00 -05:00"), 2);
        assertNoGradedSession(base(account) + "/commitment/" + effectiveDate, token);
    }

    @ParameterizedTest
    @ValueSource(strings = {"CLOSURE|CONTROL", "CLOSURE||DESK|CONTROL"})
    void topstepOvernightImportWithPipeInAccountNameRemainsEvaluable(String sourceAccount) throws Exception {
        User user = user(PlanType.PRO, SubscriptionStatus.ACTIVE, 0);
        TradingAccount account = account(user);
        String token = login(user);
        LocalDate effectiveDate = LocalDate.of(2026, 7, 7);
        acceptAt(user, account, token, effectiveDate, LocalDateTime.of(2026, 7, 8, 17, 0));
        String path = base(account) + "/commitment/" + effectiveDate;

        JsonNode imported = importTopstep(account, token, topstepRoundTrip(401, sourceAccount, "07/14/2026",
                "07/13/2026 19:10:00 -04:00", "07/13/2026 19:15:00 -04:00"), 1);
        assertThat(imported.at("/preview/sourceAccountNames/0").asText()).isEqualTo(sourceAccount);
        assertThat(imported.at("/savedTrades/0/tradeDate").asText()).isEqualTo("2026-07-14");
        Trade stored = trades.findById(imported.at("/savedTrades/0/id").asLong()).orElseThrow();
        assertThat(stored.getExternalTradeKey()).startsWith("TOPSTEP|" + account.getId() + "|" + sourceAccount + "|");
        assertThat(stored.getEntryTime()).isEqualTo(LocalDateTime.of(2026, 7, 13, 19, 10));
        assertThat(stored.getExitTime()).isEqualTo(LocalDateTime.of(2026, 7, 13, 19, 15));

        mockMvc.perform(get(path + "/evaluation").header("Authorization", bearer(token)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.available").value(true))
                .andExpect(jsonPath("$.evaluatedSessionDate").value("2026-07-14"));
        mockMvc.perform(post(path + "/evaluate").header("Authorization", bearer(token)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.evaluatedSessionDate").value("2026-07-14"));
        mockMvc.perform(get(path + "/evaluations").header("Authorization", bearer(token)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.evaluations.length()").value(1))
                .andExpect(jsonPath("$.evaluations[0].evaluatedSessionDate").value("2026-07-14"))
                .andExpect(jsonPath("$.evaluations[0].current").value(true));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void topstepKeyWithTwoOffsetPairsRemainsIneligible(boolean differentWallTimes) throws Exception {
        User user = user(PlanType.PRO, SubscriptionStatus.ACTIVE, 0);
        TradingAccount account = account(user);
        String token = login(user);
        LocalDate effectiveDate = LocalDate.of(2026, 7, 7);
        acceptAt(user, account, token, effectiveDate, LocalDateTime.of(2026, 7, 13, 17, 0));
        String alternateEntry = differentWallTimes ? "2026-07-13T19:20" : "2026-07-13T19:10";
        String alternateExit = differentWallTimes ? "2026-07-13T19:25" : "2026-07-13T19:15";
        String sourceAccount = "DESK|MESU6|LONG|" + alternateEntry + "-05:00|" + alternateExit + "-05:00|1|LABEL";
        JsonNode imported = importTopstep(account, token, topstepRoundTrip(501, sourceAccount, "07/14/2026",
                "07/13/2026 19:10:00 -04:00", "07/13/2026 19:15:00 -04:00"), 1);
        assertThat(imported.at("/preview/sourceAccountNames/0").asText()).isEqualTo(sourceAccount);
        String path = base(account) + "/commitment/" + effectiveDate;
        assertNoGradedSession(path, token);
        if (differentWallTimes) {
            long tradeId = imported.at("/savedTrades/0/id").asLong();
            String originalKey = trades.findById(tradeId).orElseThrow().getExternalTradeKey();
            updateTopstepWallTimes(token, tradeId, alternateEntry + ":00", alternateExit + ":00");
            assertThat(trades.findById(tradeId).orElseThrow().getExternalTradeKey()).isEqualTo(originalKey);
            assertNoGradedSession(path, token);
        }
    }

    @Test
    void topstepTradeEditsCannotSelectAccountNameTimestampsAsBrokerFills() throws Exception {
        User user = user(PlanType.PRO, SubscriptionStatus.ACTIVE, 0);
        TradingAccount account = account(user);
        String token = login(user);
        LocalDate effectiveDate = LocalDate.of(2026, 7, 7);
        acceptAt(user, account, token, effectiveDate, LocalDateTime.of(2026, 7, 8, 17, 0));
        String path = base(account) + "/commitment/" + effectiveDate;
        String sourceAccount = "DESK|MESU6|LONG|2026-07-13T19:10-04:00|2026-07-13T19:15-04:00|1|LABEL";
        JsonNode saved = importTopstep(account, token, topstepRoundTrip(401, sourceAccount, "07/14/2026",
                "07/08/2026 10:05:00 -04:00", "07/08/2026 10:05:10 -04:00"), 1).at("/savedTrades/0");
        assertThat(saved.path("tradeDate").asText()).isEqualTo("2026-07-14");
        assertThat(saved.path("entryTime").asText()).isEqualTo("2026-07-08T10:05:00");
        long tradeId = saved.path("id").asLong();
        String originalKey = trades.findById(tradeId).orElseThrow().getExternalTradeKey();
        assertNoGradedSession(path, token);

        updateTopstepWallTimes(token, tradeId, "2026-07-13T19:10:00", "2026-07-13T19:15:00");
        assertThat(trades.findById(tradeId).orElseThrow().getExternalTradeKey()).isEqualTo(originalKey);
        assertNoGradedSession(path, token);

        updateTopstepWallTimes(token, tradeId, "2026-07-08T10:05:00", "2026-07-08T10:05:10");
        assertThat(trades.findById(tradeId).orElseThrow().getExternalTradeKey()).isEqualTo(originalKey);
        assertNoGradedSession(path, token);
        assertThat(commitments.findByAccount_IdAndUserAndEffectiveSessionDate(account.getId(), user, effectiveDate)
                .orElseThrow().getStatus().name()).isEqualTo("ACCEPTED");
    }

    @Test
    void editingUnambiguousTopstepTimesCannotExtendHistoryAndRestoringTimesReusesEvaluation() throws Exception {
        User user = user(PlanType.PRO, SubscriptionStatus.ACTIVE, 0);
        TradingAccount account = account(user);
        String token = login(user);
        LocalDate effectiveDate = LocalDate.of(2026, 7, 7);
        acceptAt(user, account, token, effectiveDate, LocalDateTime.of(2026, 7, 8, 17, 0));
        String path = base(account) + "/commitment/" + effectiveDate;
        String brokerEntry = "2026-07-13T19:10:00";
        String brokerExit = "2026-07-13T19:15:00";
        JsonNode saved = importTopstep(account, token, topstepRoundTrip(501, "CLOSURE|CONTROL", "07/14/2026",
                "07/13/2026 19:10:00 -04:00", "07/13/2026 19:15:00 -04:00"), 1).at("/savedTrades/0");
        long tradeId = saved.path("id").asLong();
        String originalKey = trades.findById(tradeId).orElseThrow().getExternalTradeKey();
        JsonNode history = evaluationHistory(path, token);
        assertThat(history.size()).isEqualTo(1);
        assertThat(history.get(0).path("evaluatedSessionDate").asText()).isEqualTo("2026-07-14");
        assertThat(history.get(0).path("current").asBoolean()).isTrue();

        updateTopstepWallTimes(token, tradeId, "2026-07-13T19:11:00", brokerExit);
        mockMvc.perform(post(path + "/evaluate").header("Authorization", bearer(token)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.available").value(false));
        assertThat(evaluationHistory(path, token)).isEqualTo(history);

        updateTopstepWallTimes(token, tradeId, brokerEntry, brokerExit);
        assertThat(trades.findById(tradeId).orElseThrow().getExternalTradeKey()).isEqualTo(originalKey);
        mockMvc.perform(post(path + "/evaluate").header("Authorization", bearer(token)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.available").value(true))
                .andExpect(jsonPath("$.evaluatedSessionDate").value("2026-07-14"));
        assertThat(evaluationHistory(path, token)).isEqualTo(history);
    }

    private void updateTopstepWallTimes(String token, long tradeId, String entryTime, String exitTime)
            throws Exception {
        String body = """
                {"symbol":"MES","market":"FUTURES","tradeDate":"2026-07-14","entryTime":"%s","exitTime":"%s",
                 "side":"LONG","setup":"OTHER","session":"ASIA","quantity":1,"pnlAmount":-250,"outcome":"LOSS"}
                """.formatted(entryTime, exitTime);
        mockMvc.perform(put("/api/trades/" + tradeId).header("Authorization", bearer(token))
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.entryTime").value(entryTime))
                .andExpect(jsonPath("$.exitTime").value(exitTime));
    }

    private JsonNode evaluationHistory(String path, String token) throws Exception {
        String response = mockMvc.perform(get(path + "/evaluations").header("Authorization", bearer(token)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return objectMapper.readTree(response).path("evaluations");
    }

    @ParameterizedTest
    @CsvSource({
            "2026-07-08T17:00:00,2026-07-08T17:05:00,",
            "2026-07-08T16:55:00,2026-07-08T17:00:00,",
            ",2026-07-09T10:00:00,",
            "2026-07-09T10:00:00,,",
            "2026-07-09T10:10:00,2026-07-09T10:00:00,",
            "2026-11-01T01:15:00,2026-11-01T01:30:00,",
            "2026-07-09T10:00:00,2026-07-09T10:05:00,TOPSTEP|missing-offsets",
            "2026-07-09T10:00:00,2026-07-09T10:05:00,TOPSTEP|1|SMOKE|MESU6|LONG|2026-07-08T10:00-04:00|2026-07-08T10:05-04:00|1|a"
    })
    void boundaryOrUnreliableWallTimesCannotAuthorizeEvaluation(String entry, String exit, String key) throws Exception {
        User user = user(PlanType.PRO, SubscriptionStatus.ACTIVE, 0);
        TradingAccount account = account(user);
        String token = login(user);
        LocalDate effectiveDate = LocalDate.of(2026, 7, 7);
        acceptAt(user, account, token, effectiveDate, LocalDateTime.of(2026, 7, 8, 17, 0));
        Trade evidence = trade(user, account, LocalDate.of(2026, 7, 9));
        evidence.setEntryTime(entry == null ? null : LocalDateTime.parse(entry));
        evidence.setExitTime(exit == null ? null : LocalDateTime.parse(exit));
        evidence.setExternalTradeKey(key == null ? evidence.getExternalTradeKey() : key);
        trades.saveAndFlush(evidence);
        survival.evaluateEligibleAfterImport(user.getId(), account.getId());
        assertNoGradedSession(base(account) + "/commitment/" + effectiveDate, token);
    }

    private void assertNoGradedSession(String path, String token) throws Exception {
        mockMvc.perform(get(path + "/evaluation").header("Authorization", bearer(token)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.available").value(false))
                .andExpect(jsonPath("$.overallStatus").value("ACCEPTED"));
        mockMvc.perform(post(path + "/evaluate").header("Authorization", bearer(token)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.available").value(false))
                .andExpect(jsonPath("$.overallStatus").value("ACCEPTED"));
        mockMvc.perform(get(path + "/evaluations").header("Authorization", bearer(token)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.evaluations").isEmpty());
    }

    private JsonNode importTopstep(TradingAccount account, String token,
            String rows, int expectedCount) throws Exception {
        String header = "Id,AccountName,ContractName,Status,Type,Size,Side,FilledAt,TradeDay,ExecutePrice,"
                + "PositionDisposition,CreationDisposition\n";
        MockMultipartFile file = new MockMultipartFile("file", "orders.csv", "text/csv",
                (header + rows).getBytes(StandardCharsets.UTF_8));
        String body = mockMvc.perform(multipart("/api/trades/import/csv").file(file)
                        .param("accountId", account.getId().toString()).header("Authorization", bearer(token)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.savedCount").value(expectedCount))
                .andReturn().getResponse().getContentAsString();
        return objectMapper.readTree(body);
    }

    private String topstepRoundTrip(int id, String tradeDay, String openedAt, String closedAt) {
        return topstepRoundTrip(id, "SMOKE", tradeDay, openedAt, closedAt);
    }

    private String topstepRoundTrip(int id, String sourceAccount, String tradeDay, String openedAt, String closedAt) {
        return ("%d,%s,MESU6,Filled,Market,1,Bid,%s,%s 00:00:00 -04:00,5000.00,Opening,Trader%n"
                + "%d,%s,MESU6,Filled,Market,1,Ask,%s,%s 00:00:00 -04:00,4950.00,Closing,Trader%n")
                .formatted(id, sourceAccount, openedAt, tradeDay, id + 1, sourceAccount, closedAt, tradeDay);
    }

    private void acceptAt(User user, TradingAccount account, String token, LocalDate effectiveDate,
            LocalDateTime marketAcceptance) throws Exception {
        String path = base(account) + "/commitment";
        mockMvc.perform(put(path).header("Authorization", bearer(token))
                        .contentType(MediaType.APPLICATION_JSON).content(commitment(effectiveDate, 3)))
                .andExpect(status().isOk());
        mockMvc.perform(post(path + "/" + effectiveDate + "/accept").header("Authorization", bearer(token)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("ACCEPTED"));
        var stored = commitments.findByAccount_IdAndUserAndEffectiveSessionDate(account.getId(), user, effectiveDate)
                .orElseThrow();
        // Production accepted_at stores a timezone-less server-local timestamp.
        stored.setAcceptedAt(marketAcceptance.atZone(TradingSessionPolicy.MARKET_ZONE)
                .withZoneSameInstant(ZoneId.systemDefault()).toLocalDateTime());
        commitments.saveAndFlush(stored);
    }

    @Test
    void rolloutModesAreAuthoritativeFailClosedAndNeverBypassOwnership() throws Exception {
        User pro = user(PlanType.PRO, SubscriptionStatus.ACTIVE, 0);
        User otherPro = user(PlanType.PRO, SubscriptionStatus.ACTIVE, 0);
        TradingAccount account = account(pro);
        String token = login(pro);
        String otherToken = login(otherPro);
        LocalDate date = LocalDate.of(2026, 12, 8);
        String originalMode = featureProperties.getAccountSurvivalRolloutMode();
        try {
            featureProperties.setAccountSurvivalRolloutMode("disabled");
            mockMvc.perform(get(base(account) + "/access").header("Authorization", bearer(token)))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.rolloutAvailable").value(false));
            mockMvc.perform(put(base(account) + "/commitment").header("Authorization", bearer(token))
                            .contentType(MediaType.APPLICATION_JSON).content(commitment(date, 2)))
                    .andExpect(status().isNotFound()).andExpect(jsonPath("$.errorCode").value("FEATURE_DISABLED"));

            featureProperties.setAccountSurvivalRolloutMode("invalid-enable-value");
            mockMvc.perform(put(base(account) + "/commitment").header("Authorization", bearer(token))
                            .contentType(MediaType.APPLICATION_JSON).content(commitment(date, 2)))
                    .andExpect(status().isNotFound()).andExpect(jsonPath("$.errorCode").value("FEATURE_DISABLED"));

            featureProperties.setAccountSurvivalRolloutMode("beta");
            mockMvc.perform(get(base(account) + "/access").header("Authorization", bearer(token)))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.rolloutAvailable").value(false));
            featureEntitlements.setEntitlement(pro.getId(), FeatureEntitlementKey.ACCOUNT_SURVIVAL_BETA, true, "A5 integration test");
            mockMvc.perform(get(base(account) + "/access").header("Authorization", bearer(token)))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.premiumAccess").value(true));
            mockMvc.perform(put(base(account) + "/commitment").header("Authorization", bearer(token))
                            .contentType(MediaType.APPLICATION_JSON).content(commitment(date, 2)))
                    .andExpect(status().isOk());
            mockMvc.perform(get(base(account) + "/access").header("Authorization", bearer(otherToken)))
                    .andExpect(status().isNotFound());

            featureProperties.setAccountSurvivalRolloutMode("general-availability");
            mockMvc.perform(get(base(account) + "/access").header("Authorization", bearer(token)))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.premiumAccess").value(true));
        } finally {
            featureProperties.setAccountSurvivalRolloutMode(originalMode);
        }
    }

    @Test
    void normalizedSubscriptionPlansKeepTrialAndGraceAccessButDenyCancelledAndExpiredUsers() throws Exception {
        User user = user(PlanType.PRO, SubscriptionStatus.TRIALING, 0);
        TradingAccount account = account(user);
        String token = login(user);

        assertPremiumAccess(account, token, true);
        user.setSubscriptionStatus(SubscriptionStatus.PAST_DUE);
        users.saveAndFlush(user);
        assertPremiumAccess(account, token, true);
        user.setPlan(PlanType.FREE);
        user.setSubscriptionStatus(SubscriptionStatus.CANCELED);
        users.saveAndFlush(user);
        assertPremiumAccess(account, token, false);
        user.setSubscriptionStatus(SubscriptionStatus.NONE);
        users.saveAndFlush(user);
        assertPremiumAccess(account, token, false);
    }

    private void assertPremiumAccess(TradingAccount account, String token, boolean expected) throws Exception {
        mockMvc.perform(get(base(account) + "/access").header("Authorization", bearer(token)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.premiumAccess").value(expected));
    }

    private User user(PlanType plan, SubscriptionStatus status, int credits) {
        String id = UUID.randomUUID().toString();
        return users.save(User.builder().name("Survival entitlement user").email(id + "@example.com")
                .passwordHash(passwordEncoder.encode("password123")).emailVerified(true).role(UserRole.USER)
                .plan(plan).subscriptionStatus(status).purchasedAiCreditsBalance(credits).build());
    }

    private TradingAccount account(User user) {
        return accounts.save(TradingAccount.builder().user(user).name("Entitlement account " + user.getId())
                .propFirm(PropFirmType.TOPSTEP).accountType(TradingAccountType.PERSONAL)
                .startingBalance(new BigDecimal("50000")).status(TradingAccountStatus.ACTIVE).build());
    }

    private Trade trade(User user, TradingAccount account, LocalDate date) {
        return Trade.builder().user(user).account(account).symbol("MNQ").market("FUTURES").tradeDate(date)
                .entryTime(LocalDateTime.of(date, java.time.LocalTime.of(10, 0)))
                .exitTime(LocalDateTime.of(date, java.time.LocalTime.of(10, 10)))
                .side("LONG").session(SessionType.NY_AM).quantity(1).pnlAmount(new BigDecimal("-50"))
                .outcome(OutcomeType.LOSS).externalTradeKey(UUID.randomUUID().toString()).build();
    }

    private String login(User user) throws Exception {
        String response = mockMvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"%s\",\"password\":\"password123\"}".formatted(user.getEmail())))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return objectMapper.readTree(response).get("token").asText();
    }

    private String commitment(LocalDate date, int attempts) {
        return "{\"effectiveSessionDate\":\"%s\",\"maxAttempts\":%d,\"maxNormalizedExposure\":20,\"maxSessionLoss\":200,\"postLossPauseMinutes\":20}".formatted(date, attempts);
    }

    private String base(TradingAccount account) { return "/api/accounts/" + account.getId() + "/survival"; }
    private String bearer(String token) { return "Bearer " + token; }
}
