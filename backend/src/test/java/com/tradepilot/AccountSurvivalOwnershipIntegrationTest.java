package com.tradepilot;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tradepilot.billing.PlanType;
import com.tradepilot.billing.SubscriptionStatus;
import com.tradepilot.entity.TradingAccount;
import com.tradepilot.entity.Trade;
import com.tradepilot.entity.User;
import com.tradepilot.enums.OutcomeType;
import com.tradepilot.enums.PropFirmType;
import com.tradepilot.enums.SessionType;
import com.tradepilot.enums.TradingAccountStatus;
import com.tradepilot.enums.TradingAccountType;
import com.tradepilot.enums.UserRole;
import com.tradepilot.repository.TradingAccountRepository;
import com.tradepilot.repository.TradeRepository;
import com.tradepilot.repository.UserRepository;
import com.tradepilot.survival.ProtectionCommitmentStatus;
import com.tradepilot.survival.entity.NextSessionProtectionCommitment;
import com.tradepilot.survival.repository.NextSessionProtectionCommitmentRepository;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AccountSurvivalOwnershipIntegrationTest {
    @Autowired MockMvc mockMvc;
    @Autowired ObjectMapper objectMapper;
    @Autowired UserRepository users;
    @Autowired TradingAccountRepository accounts;
    @Autowired TradeRepository trades;
    @Autowired NextSessionProtectionCommitmentRepository commitments;
    @Autowired PasswordEncoder passwordEncoder;

    @Test
    void ownerCanUseEverySurvivalResourceWhileAnotherUserGetsTheSamePrivacySafeNotFoundResponseAsUnknownAccount() throws Exception {
        User owner = user("survival-owner@example.com");
        User other = user("survival-other@example.com");
        TradingAccount account = account(owner, "Owner survival account");
        LocalDate date = LocalDate.of(2026, 10, 1);
        String ownerToken = login(owner.getEmail());
        String otherToken = login(other.getEmail());

        String profile = """
                {"currentBalance":50000,"failureThreshold":48000,"dailyLossLimit":500,"plannedRiskPerTrade":100,"timezone":"America/New_York","effectiveDate":"2026-10-01"}
                """;
        mockMvc.perform(put(profilePath(account)).header("Authorization", bearer(ownerToken)).contentType(MediaType.APPLICATION_JSON).content(profile))
                .andExpect(status().isOk()).andExpect(jsonPath("$.accountId").value(account.getId()));
        mockMvc.perform(get(profilePath(account)).header("Authorization", bearer(ownerToken)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.currentBalance").value(50000));
        mockMvc.perform(get(base(account)).param("date", date.toString()).header("Authorization", bearer(ownerToken)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.remainingBuffer").value(2000));

        String commitment = """
                {"effectiveSessionDate":"2026-10-01","maxAttempts":2,"maxNormalizedExposure":20,"maxSessionLoss":200,"postLossPauseMinutes":20,"allowedWindowStart":"09:30:00","allowedWindowEnd":"12:00:00","requireFreshSetupConfirmation":true}
                """;
        mockMvc.perform(put(commitmentPath(account)).header("Authorization", bearer(ownerToken)).contentType(MediaType.APPLICATION_JSON).content(commitment))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("DRAFT"));
        String editedCommitment = """
                {"effectiveSessionDate":"2026-10-01","maxAttempts":3,"maxNormalizedExposure":10,"maxSessionLoss":175,"postLossPauseMinutes":30,"allowedWindowStart":"10:00:00","allowedWindowEnd":"13:00:00","requireFreshSetupConfirmation":false}
                """;
        mockMvc.perform(put(commitmentPath(account)).header("Authorization", bearer(ownerToken))
                        .contentType(MediaType.APPLICATION_JSON).content(editedCommitment))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DRAFT"))
                .andExpect(jsonPath("$.maxAttempts").value(3));
        mockMvc.perform(post(commitmentPath(account) + "/" + date + "/evaluate").header("Authorization", bearer(ownerToken)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("COMMITMENT_STATE_CONFLICT"));
        String acceptedBody = mockMvc.perform(post(commitmentPath(account) + "/" + date + "/accept")
                        .header("Authorization", bearer(ownerToken)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("ACCEPTED"))
                .andReturn().getResponse().getContentAsString();
        String acceptedAt = objectMapper.readTree(acceptedBody).get("acceptedAt").asText();
        long acceptedId = objectMapper.readTree(acceptedBody).get("id").asLong();
        mockMvc.perform(put(commitmentPath(account)).header("Authorization", bearer(ownerToken))
                        .contentType(MediaType.APPLICATION_JSON).content(commitment))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("COMMITMENT_STATE_CONFLICT"))
                .andExpect(jsonPath("$.userMessage").value(org.hamcrest.Matchers.containsString("locked")));
        mockMvc.perform(get(commitmentPath(account)).param("date", date.toString()).header("Authorization", bearer(ownerToken)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(acceptedId))
                .andExpect(jsonPath("$.status").value("ACCEPTED"))
                .andExpect(jsonPath("$.acceptedAt").value(acceptedAt))
                .andExpect(jsonPath("$.maxAttempts").value(3))
                .andExpect(jsonPath("$.maxNormalizedExposure").value(10))
                .andExpect(jsonPath("$.maxSessionLoss").value(175))
                .andExpect(jsonPath("$.postLossPauseMinutes").value(30))
                .andExpect(jsonPath("$.allowedWindowStart").value("10:00:00"))
                .andExpect(jsonPath("$.allowedWindowEnd").value("13:00:00"))
                .andExpect(jsonPath("$.requireFreshSetupConfirmation").value(false));
        mockMvc.perform(post(commitmentPath(account) + "/" + date + "/accept").header("Authorization", bearer(ownerToken)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(acceptedId))
                .andExpect(jsonPath("$.status").value("ACCEPTED"))
                .andExpect(jsonPath("$.acceptedAt").value(acceptedAt));
        mockMvc.perform(post(commitmentPath(account) + "/" + date + "/evaluate").header("Authorization", bearer(ownerToken)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.available").value(false));
        mockMvc.perform(get(commitmentPath(account) + "/" + date + "/evaluation").header("Authorization", bearer(ownerToken)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.available").value(false));
        mockMvc.perform(get(commitmentPath(account) + "/" + date + "/evaluations")
                        .header("Authorization", bearer(ownerToken)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accountId").value(account.getId()))
                .andExpect(jsonPath("$.commitmentId").value(acceptedId))
                .andExpect(jsonPath("$.effectiveSessionDate").value(date.toString()))
                .andExpect(jsonPath("$.limit").value(20))
                .andExpect(jsonPath("$.hasMore").value(false))
                .andExpect(jsonPath("$.evaluations").isEmpty());
        mockMvc.perform(get(commitmentPath(account) + "/" + date + "/evaluations").param("limit", "51")
                        .header("Authorization", bearer(ownerToken)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("BAD_REQUEST"));
        for (String invalidLimit : new String[] { "0", "-1" }) {
            mockMvc.perform(get(commitmentPath(account) + "/" + date + "/evaluations").param("limit", invalidLimit)
                            .header("Authorization", bearer(ownerToken)))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.errorCode").value("BAD_REQUEST"));
        }
        mockMvc.perform(get(commitmentPath(account) + "/" + date + "/evaluations").param("limit", "50")
                        .header("Authorization", bearer(ownerToken)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.limit").value(50));
        mockMvc.perform(get(commitmentPath(account) + "/" + date + "/evaluations").param("limit", "not-a-number")
                        .header("Authorization", bearer(ownerToken)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("INVALID_REQUEST"));
        mockMvc.perform(get(commitmentPath(account) + "/not-a-date/evaluations")
                        .header("Authorization", bearer(ownerToken)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("INVALID_REQUEST"));

        for (String path : new String[] { profilePath(account), base(account) + "?date=" + date, commitmentPath(account) + "?date=" + date,
                commitmentPath(account) + "/" + date + "/evaluation", commitmentPath(account) + "/" + date + "/evaluations" }) {
            String body = mockMvc.perform(get(path).header("Authorization", bearer(otherToken))).andExpect(status().isNotFound()).andReturn().getResponse().getContentAsString();
            org.assertj.core.api.Assertions.assertThat(body).doesNotContain("50000", "48000", "Owner survival account", "maxAttempts", "America/New_York");
        }
        mockMvc.perform(put(profilePath(account)).header("Authorization", bearer(otherToken)).contentType(MediaType.APPLICATION_JSON).content(profile)).andExpect(status().isNotFound());
        mockMvc.perform(put(commitmentPath(account)).header("Authorization", bearer(otherToken)).contentType(MediaType.APPLICATION_JSON).content(commitment)).andExpect(status().isNotFound());
        mockMvc.perform(post(commitmentPath(account) + "/" + date + "/accept").header("Authorization", bearer(otherToken))).andExpect(status().isNotFound());
        mockMvc.perform(post(commitmentPath(account) + "/" + date + "/evaluate").header("Authorization", bearer(otherToken))).andExpect(status().isNotFound());
        mockMvc.perform(get(commitmentPath(account) + "/" + date + "/evaluations").header("Authorization", bearer(otherToken))).andExpect(status().isNotFound());
        mockMvc.perform(get(profilePath(account)).header("Authorization", bearer(otherToken))).andExpect(status().isNotFound());
        mockMvc.perform(get(profilePath(999999L)).header("Authorization", bearer(otherToken))).andExpect(status().isNotFound());
        mockMvc.perform(get(profilePath(account))).andExpect(status().isUnauthorized());
        mockMvc.perform(get(commitmentPath(account) + "/" + date + "/evaluations")).andExpect(status().isUnauthorized());
        String unknownBody = mockMvc.perform(get("/api/accounts/999999/survival").param("date", date.toString()).header("Authorization", bearer(ownerToken)))
                .andExpect(status().isNotFound()).andReturn().getResponse().getContentAsString();
        org.assertj.core.api.Assertions.assertThat(unknownBody).doesNotContain("Owner survival account", "50000", "48000", "maxAttempts");

        for (String malformedDate : new String[] { "not-a-date", "2026-13-40", "10-25-2026" }) {
            String errorBody = mockMvc.perform(get(base(account)).param("date", malformedDate).header("Authorization", bearer(ownerToken)))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.errorCode").value("INVALID_REQUEST"))
                    .andExpect(jsonPath("$.userMessage").value("Invalid value for parameter `date`. Expected format: YYYY-MM-DD."))
                    .andExpect(jsonPath("$.requestId").exists())
                    .andReturn().getResponse().getContentAsString();
            org.assertj.core.api.Assertions.assertThat(errorBody).doesNotContain("Owner survival account", "50000", "48000", "maxAttempts", "TradePilotApplication");
        }
        mockMvc.perform(get(commitmentPath(account)).param("date", "not-a-date").header("Authorization", bearer(ownerToken)))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.errorCode").value("INVALID_REQUEST"));
        mockMvc.perform(post(commitmentPath(account) + "/not-a-date/evaluate").header("Authorization", bearer(ownerToken)))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.errorCode").value("INVALID_REQUEST"));
        mockMvc.perform(get(commitmentPath(account) + "/2026-13-40/evaluation").header("Authorization", bearer(ownerToken)))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.errorCode").value("INVALID_REQUEST"));
        mockMvc.perform(get(base(account)).param("date", "not-a-date")).andExpect(status().isUnauthorized());
    }

    @Test
    void savingAnotherAccountOrSessionCannotReplaceAnAcceptedCommitment() throws Exception {
        User owner = user("survival-lifecycle-owner@example.com");
        TradingAccount acceptedAccount = account(owner, "Accepted commitment account");
        TradingAccount otherAccount = account(owner, "Other commitment account");
        LocalDate acceptedDate = LocalDate.of(2026, 11, 3);
        String token = login(owner.getEmail());
        String acceptedRequest = commitmentPayload(acceptedDate, 2);

        mockMvc.perform(put(commitmentPath(acceptedAccount)).header("Authorization", bearer(token))
                        .contentType(MediaType.APPLICATION_JSON).content(acceptedRequest))
                .andExpect(status().isOk());
        mockMvc.perform(post(commitmentPath(acceptedAccount) + "/" + acceptedDate + "/accept")
                        .header("Authorization", bearer(token)))
                .andExpect(status().isOk());

        mockMvc.perform(put(commitmentPath(acceptedAccount)).header("Authorization", bearer(token))
                        .contentType(MediaType.APPLICATION_JSON).content(commitmentPayload(acceptedDate.plusDays(1), 4)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DRAFT"));
        mockMvc.perform(put(commitmentPath(otherAccount)).header("Authorization", bearer(token))
                        .contentType(MediaType.APPLICATION_JSON).content(commitmentPayload(acceptedDate, 5)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DRAFT"));

        mockMvc.perform(get(commitmentPath(acceptedAccount)).param("date", acceptedDate.toString())
                        .header("Authorization", bearer(token)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accountId").value(acceptedAccount.getId()))
                .andExpect(jsonPath("$.effectiveSessionDate").value(acceptedDate.toString()))
                .andExpect(jsonPath("$.maxAttempts").value(2))
                .andExpect(jsonPath("$.status").value("ACCEPTED"))
                .andExpect(jsonPath("$.acceptedAt").exists());
    }

    @Test
    void crossAccountTurningPointIsVisibleOnlyToTheOwnersParticipatingAccounts() throws Exception {
        User owner = user("survival-cross-owner@example.com");
        User other = user("survival-cross-other@example.com");
        TradingAccount source = account(owner, "Owner source account");
        TradingAccount later = account(owner, "Owner later account");
        TradingAccount unrelated = account(owner, "Owner unrelated account");
        LocalDate date = LocalDate.of(2026, 10, 2);
        trades.save(trade(owner, source, date, "NQ", "SHORT", "10:00:05", "10:04:05", "-240", 2));
        trades.save(trade(owner, later, date, "MNQ", "SHORT", "10:12:05", "10:18:05", "-540", 20));
        String ownerToken = login(owner.getEmail());
        String otherToken = login(other.getEmail());

        mockMvc.perform(get(base(source)).param("date", date.toString()).header("Authorization", bearer(ownerToken)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.turningPoint.type").value("CROSS_ACCOUNT_CONTINUATION"))
                .andExpect(jsonPath("$.turningPoint.crossAccountEvidence.sourceAccounts[0]").value("Owner source account"))
                .andExpect(jsonPath("$.turningPoint.crossAccountEvidence.laterAccounts[0]").value("Owner later account"))
                .andExpect(jsonPath("$.turningPoint.stopBeforeActionPnl").value(-240))
                .andExpect(jsonPath("$.turningPoint.lossesAvoided").value(540))
                .andExpect(jsonPath("$.turningPoint.winnersForgone").value(0));
        mockMvc.perform(get(base(later)).param("date", date.toString()).header("Authorization", bearer(ownerToken)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.turningPoint.type").value("CROSS_ACCOUNT_CONTINUATION"));
        mockMvc.perform(get(base(unrelated)).param("date", date.toString()).header("Authorization", bearer(ownerToken)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.turningPoint.detected").value(false));

        String body = mockMvc.perform(get(base(source)).param("date", date.toString()).header("Authorization", bearer(otherToken)))
                .andExpect(status().isNotFound()).andReturn().getResponse().getContentAsString();
        org.assertj.core.api.Assertions.assertThat(body).doesNotContain("Owner source account", "Owner later account", "240", "540", "10:12");
    }

    @Test
    void earlierExistingTurningPointWinsOverLaterCrossAccountCandidate() throws Exception {
        User owner = user("survival-order-owner@example.com");
        TradingAccount source = account(owner, "Ordering source account");
        TradingAccount later = account(owner, "Ordering later account");
        LocalDate date = LocalDate.of(2026, 10, 3);
        trades.save(trade(owner, source, date, "NQ", "LONG", "09:50:05", "09:54:05", "-100", 1));
        trades.save(trade(owner, source, date, "NQ", "LONG", "09:56:05", "09:58:05", "25", 2));
        trades.save(trade(owner, later, date, "MNQ", "LONG", "10:00:05", "10:04:05", "-100", 20));

        mockMvc.perform(get(base(source)).param("date", date.toString()).header("Authorization", bearer(login(owner.getEmail()))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.turningPoint.type").value("POST_LOSS_SIZE_ESCALATION"));
    }

    private String login(String email) throws Exception { String body = mockMvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON).content("{\"email\":\"%s\",\"password\":\"password123\"}".formatted(email))).andExpect(status().isOk()).andReturn().getResponse().getContentAsString(); return objectMapper.readTree(body).get("token").asText(); }
    private User user(String email) { return users.save(User.builder().name("Survival test user").email(email).passwordHash(passwordEncoder.encode("password123")).emailVerified(true).role(UserRole.USER).plan(PlanType.PRO).subscriptionStatus(SubscriptionStatus.ACTIVE).build()); }
    private TradingAccount account(User user, String name) { return accounts.save(TradingAccount.builder().user(user).name(name).propFirm(PropFirmType.TOPSTEP).accountType(TradingAccountType.PERSONAL).startingBalance(new BigDecimal("50000")).status(TradingAccountStatus.ACTIVE).build()); }
    private Trade trade(User user, TradingAccount account, LocalDate date, String symbol, String side, String entry, String exit, String pnl, int quantity) {
        return Trade.builder().user(user).account(account).symbol(symbol).market("FUTURES").tradeDate(date).entryTime(time(date, entry)).exitTime(time(date, exit))
                .side(side).session(SessionType.NY_AM).quantity(quantity).pnlAmount(new BigDecimal(pnl))
                .outcome(new BigDecimal(pnl).signum() < 0 ? OutcomeType.LOSS : OutcomeType.WIN).externalTradeKey(account.getId() + "-" + entry).build();
    }
    private LocalDateTime time(LocalDate date, String value) { return LocalDateTime.parse(date + "T" + value); }
    private String base(TradingAccount account) { return "/api/accounts/" + account.getId() + "/survival"; }
    private String profilePath(TradingAccount account) { return base(account) + "/profile"; }
    private String commitmentPath(TradingAccount account) { return base(account) + "/commitment"; }
    private String commitmentPayload(LocalDate date, int maxAttempts) {
        return """
                {"effectiveSessionDate":"%s","maxAttempts":%d,"maxNormalizedExposure":20,"maxSessionLoss":200,"postLossPauseMinutes":20,"allowedWindowStart":"09:30:00","allowedWindowEnd":"12:00:00","requireFreshSetupConfirmation":true}
                """.formatted(date, maxAttempts);
    }
    private String profilePath(long accountId) { return "/api/accounts/" + accountId + "/survival/profile"; }
    private String bearer(String token) { return "Bearer " + token; }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource(delimiter = '|', textBlock = """
            1|original|-160|-480|-640|-80 80|-80|80|0|-640|-160|560|80|480
            2|none|-160|-480|-640|none|0|0|0|-640|-160|480|0|480
            3|loss|-160|-480|-640|-20|-20|0|-20|-660|-160|500|0|500
            4|winner|-160|-480|-640|50|0|50|50|-590|-160|480|50|430
            5|equal|-160|-480|-640|60 -60|-60|60|0|-640|-160|540|60|480
            6|consecutive|-160|-480|-640|-5 -10|-15|0|-15|-655|-160|495|0|495
            7|flat|-160|-480|-640|0|0|0|0|-640|-160|480|0|480
            8|missing|-160|-480|-640|?|NA|NA|NA|NA|NA|NA|NA|NA
            9|profitable continuation|-160|-480|-640|600|0|600|600|-40|-160|480|600|-120
            """)
    void trustStopBeforeContinuation(int day, String scenario, int before, int trigger, int after, String tail,
            String losses, String wins, String net, String actual, String stop, String gross, String forgone, String difference) throws Exception {
        User owner = user("trust-risk-" + day + "@example.invalid");
        var book = account(owner, "Book");
        var date = LocalDate.of(2026, 12, day);
        trades.save(trade(owner, book, date, "NQ", "SHORT", "09:30:00", "09:32:00", "40", 1));
        trades.save(trade(owner, book, date, "NQ", "LONG", "09:36:00", "10:06:00", "-200", 1));
        trades.save(trade(owner, book, date, "NQ", "LONG", "10:08:00", "10:38:00", "-480", 2));
        trades.save(trade(owner, book, date.plusDays(1), "NQ", "LONG", "14:00:00", "14:01:00", "999", 1));
        int hour = 11;
        if (!tail.equals("none")) for (String value : tail.split(" ")) {
            var later = trade(owner, book, date, "NQ", "LONG", hour + ":00:00", hour + ":05:00", value.equals("?") ? "0" : value, 1);
            if (value.equals("?")) later.setPnlAmount(null);
            trades.save(later);
            hour++;
        }
        var result = mockMvc.perform(get(base(book)).param("date", date.toString())
                .header("Authorization", bearer(login(owner.getEmail())))).andExpect(status().isOk());
        String p = "$.turningPoint.";
        if (tail.equals("?")) {
            result.andExpect(jsonPath(p + "detected").value(false)).andExpect(jsonPath(p + "netImpact").doesNotExist());
            return;
        }
        result.andExpect(jsonPath(p + "pnlBefore").value(before))
                .andExpect(jsonPath(p + "finalSessionPnl").value(Integer.parseInt(actual)))
                .andExpect(jsonPath(p + "lossesAvoided").value(Integer.parseInt(gross)))
                .andExpect(jsonPath(p + "winnersForgone").value(Integer.parseInt(forgone)))
                .andExpect(jsonPath(p + "netImpact").value(Integer.parseInt(difference)))
                .andExpect(jsonPath(p + "stopBeforeActionPnl").value(Integer.parseInt(stop)))
                .andExpect(jsonPath(p + "breakdown.trigger").value(trigger))
                .andExpect(jsonPath(p + "breakdown.afterTrigger").value(after))
                .andExpect(jsonPath(p + "breakdown.laterLosses").value(Integer.parseInt(losses)))
                .andExpect(jsonPath(p + "breakdown.laterWins").value(Integer.parseInt(wins)))
                .andExpect(jsonPath(p + "breakdown.laterNet").value(Integer.parseInt(net)));
    }

    @Test
    void planCountsUseRecordedAnswersAcrossAccounts() throws Exception {
        var owner = user("plan-counts@example.invalid");
        var a = account(owner, "A");
        var b = account(owner, "B");
        var date = LocalDate.of(2026, 12, 14);
        Boolean[] assessments = {true, true, false, null, null};
        for (int i = 0; i < assessments.length; i++) {
            var row = trade(owner, i == 0 ? a : b, date, "NQ", "LONG", "10:0" + i + ":00", "10:0" + i + ":30", "0", 1);
            row.setFollowedPlan(assessments[i]);
            row.setExecutionRating(i == 0 ? 1 : 5);
            if (i == 1) row.setPnlAmount(null);
            trades.save(row);
        }
        String token = bearer(login(owner.getEmail()));
        String path = "/api/analytics/calendar-summary";
        mockMvc.perform(get(path).header("Authorization", token)).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].tradeCount").value(5))
                .andExpect(jsonPath("$[0].assessedTrades").value(3))
                .andExpect(jsonPath("$[0].planFollowed").value(2));
        mockMvc.perform(get(path).param("accountId", b.getId().toString()).header("Authorization", token))
                .andExpect(jsonPath("$[0].tradeCount").value(4))
                .andExpect(jsonPath("$[0].assessedTrades").value(2))
                .andExpect(jsonPath("$[0].planFollowed").value(1));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
            "missing-exit", "missing-entry", "equal-boundary", "overlap", "same-exit", "reversed",
            "012", "021", "102", "120", "201", "210"
    })
    void chronologyRequiresEvidence(String scenario) throws Exception {
        var owner = user("clock-" + scenario + "@example.invalid");
        var book = account(owner, "Timing");
        var date = LocalDate.of(2026, 12, 14);
        var prior = trade(owner, book, date, "NQ", "LONG", "10:00:00", "10:10:00", "-100", 1);
        var larger = trade(owner, book, date, "NQ", "LONG", "10:13:00", "10:30:00", "-500", 2);
        if (scenario.length() == 3) {
            var winner = trade(owner, book, date, "NQ", "LONG", "10:13:00", "10:17:00", "900", 1);
            winner.setExternalTradeKey("simultaneous-winner");
            var attempts = java.util.List.of(prior, larger, winner);
            for (char index : scenario.toCharArray()) trades.save(attempts.get(index - '0'));
        } else {
            switch (scenario) {
                case "missing-exit" -> prior.setExitTime(null);
                case "missing-entry" -> larger.setEntryTime(null);
                case "equal-boundary" -> larger.setEntryTime(prior.getExitTime());
                case "overlap" -> larger.setEntryTime(prior.getExitTime().minusSeconds(1));
                case "same-exit" -> prior.setExitTime(larger.getExitTime());
                case "reversed" -> prior.setExitTime(prior.getEntryTime().minusMinutes(1));
                default -> throw new AssertionError(scenario);
            }
            trades.save(prior);
            trades.save(larger);
        }
        mockMvc.perform(get(base(book)).param("date", date.toString())
                        .header("Authorization", bearer(login(owner.getEmail()))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.turningPoint.detected").value(false))
                .andExpect(jsonPath("$.turningPoint.minutesSincePriorLoss").doesNotExist())
                .andExpect(jsonPath("$.turningPoint.netImpact").doesNotExist())
                .andExpect(jsonPath("$.turningPoint.limitations[0]").value(
                        org.hamcrest.Matchers.containsString("Insufficient timing information")));
    }

    @Test
    void confirmedOvernightLossAndImmaterialLaterTies() throws Exception {
        var owner = user("overnight-boundary@example.invalid");
        var book = account(owner, "Overnight");
        var date = LocalDate.of(2026, 12, 14);
        var loss = trade(owner, book, date, "NQ", "LONG", "23:50:00", "00:02:00", "-100", 1);
        loss.setEntryTime(loss.getEntryTime().minusDays(1));
        trades.save(loss);
        trades.save(trade(owner, book, date, "NQ", "LONG", "00:04:00", "00:08:00", "-500", 2));
        var winner = trade(owner, book, date, "NQ", "LONG", "00:10:00", "00:18:00", "900", 1);
        winner.setExternalTradeKey("late-winner");
        trades.save(winner);
        trades.save(trade(owner, book, date, "NQ", "LONG", "00:10:00", "00:18:00", "-50", 1));
        mockMvc.perform(get(base(book)).param("date", date.toString())
                        .header("Authorization", bearer(login(owner.getEmail()))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.turningPoint.minutesSincePriorLoss").value(2))
                .andExpect(jsonPath("$.turningPoint.breakdown.laterNet").value(850))
                .andExpect(jsonPath("$.turningPoint.netImpact").value(-350));
    }
}
