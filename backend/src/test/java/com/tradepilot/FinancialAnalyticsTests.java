package com.tradepilot;

import com.tradepilot.analytics.RealizedMetrics;
import com.tradepilot.coach.entity.CoachSnapshotType;
import com.tradepilot.coach.entity.AiCoachSnapshot;
import com.tradepilot.coach.entity.CoachSnapshotStatus;
import com.tradepilot.coach.dto.CoachSnapshotDto;
import com.tradepilot.coach.service.AiCoachService;
import com.tradepilot.coach.repository.AiCoachSnapshotRepository;
import com.tradepilot.coach.service.CoachAnalyticsAggregator;
import com.tradepilot.coach.service.CoachAiPromptBuilder;
import com.tradepilot.service.SessionReviewService;
import com.tradepilot.service.AiSessionReviewGeneratorService;
import com.tradepilot.exception.ResourceNotFoundException;
import java.util.List;
import java.util.Map;
import com.tradepilot.dto.stats.DashboardSummaryResponse;
import com.tradepilot.analytics.TradeAnalyticsService;
import com.tradepilot.entity.Trade;
import com.tradepilot.entity.TradingAccount;
import com.tradepilot.entity.User;
import com.tradepilot.enums.*;
import com.tradepilot.repository.TradeRepository;
import com.tradepilot.repository.TradingAccountRepository;
import com.tradepilot.repository.UserRepository;
import com.tradepilot.service.StatsService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;
import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
@ActiveProfiles("test")
class FinancialAnalyticsTests {

    @Autowired UserRepository userRepository;
    @Autowired TradingAccountRepository tradingAccountRepository;
    @Autowired TradeRepository tradeRepository;
    @Autowired StatsService statsService;
    @Autowired TradeAnalyticsService tradeAnalyticsService;

    @Autowired SessionReviewService reviews;
    @Autowired CoachAnalyticsAggregator coach;
    @Autowired CoachAiPromptBuilder prompts;
    @Autowired AiCoachService coachService;
    @Autowired AiCoachSnapshotRepository snapshots;
    @Autowired AiSessionReviewGeneratorService sessionPrompt;
    private static final LocalDate FIRST = LocalDate.parse("2026-12-01");

    @Test
    void decemberUsesSavedDatesAndCombinedSumsAndDeniesOtherOwners() {
        User owner = user("december@example.invalid"), other = user("other-december@example.invalid");
        var a = account(owner, "A", null);
        var b = account(owner, "B", null);
        var foreign = account(other, "A", null);
        var second = account(other, "B", null);
        row(owner, a, 0, "500");
        row(owner, a, 1, "200");
        row(owner, a, 5, "-100");
        row(owner, a, 10, "300");
        row(owner, a, 15, "-0.00");
        row(owner, a, 33, "-400");
        row(owner, b, 2, "150");
        row(owner, b, 8, "-250");
        row(other, foreign, 1, "987");
        row(other, second, 1, "-555");
        b.setStatus(TradingAccountStatus.ARCHIVED);
        tradingAccountRepository.save(b);

        december(owner, a.getId(), 4, 2, 1, 1, "400", "5", "250", "-100", "100");
        december(owner, b.getId(), 2, 1, 1, 0, "-100", "0.60", "150", "-250", "-50");
        december(owner, null, 6, 3, 2, 1, "300", "1.86", "216.67", "-175", "50");
        assertThat(statsService.getDashboardSummary(other, null, null, null).getTotalPnl()).isEqualByComparingTo("432");
        assertThat(statsService.getDashboardSummary(owner, null, null, null).getTotalPnl()).isEqualByComparingTo("400");
        assertThat(tradeAnalyticsService.getSessionPerformance(owner, a.getId()).get(0).getTradeCount()).isEqualTo(6);
        assertThat(tradeAnalyticsService.getSessionPerformance(owner, b.getId()).get(0).getTotalPnl()).isEqualByComparingTo("-100");
        assertThatThrownBy(() -> tradeAnalyticsService.getHeatmap(other, a.getId())).isInstanceOf(ResourceNotFoundException.class);
        assertThatThrownBy(() -> statsService.getDashboardSummary(owner, foreign.getId(), null, null))
                .isInstanceOf(ResourceNotFoundException.class);
    }

    private void december(User u, Long id, long count, long w, long l, long flat, String total,
                          String pf, String avgWin, String avgLoss, String mean) {
        var last = FIRST.plusDays(30);
        DashboardSummaryResponse d = statsService.getDashboardSummary(u, id, FIRST, last);
        assertThat(d.getTotalTrades()).isEqualTo(count);
        assertThat(d.getWins()).isEqualTo(w);
        assertThat(d.getLosses()).isEqualTo(l);
        assertThat(d.getBreakevens()).isEqualTo(flat);
        assertThat(d.getTotalPnl()).isEqualByComparingTo(total);
        assertThat(d.getProfitFactor()).isEqualByComparingTo(pf);
        assertThat(d.getWinRate()).isEqualByComparingTo("50");
        assertThat(d.getAverageWinner()).isEqualByComparingTo(avgWin);
        assertThat(d.getAverageLoser()).isEqualByComparingTo(avgLoss);
        assertThat(d.getExpectancy()).isEqualByComparingTo(mean);
        assertThat(d.getAverageR()).isNull();
        assertThat(tradeAnalyticsService.calendarRange(u, id, FIRST, last)).hasSize((int) count);
        assertThat(statsService.getStatsBySession(u, id, FIRST, last).get(0).getWinRate()).isEqualByComparingTo("50");
    }

    @Test
    void financialMetricsAndActualPromptsAgreeEvenWithinScratchBand() throws Exception {
        User u = user("small@example.invalid");
        var a = account(u, "Small", null);
        row(u, a, 1, "4");
        row(u, a, 1, "-6");
        var session = reviews.getSessionReview(u, a.getId(), FIRST);
        assertThat(session.getNetPnl()).isEqualByComparingTo("-2");
        assertThat(session.getProfitFactor()).isEqualByComparingTo("0.67");
        assertThat(session.getWinRate()).isEqualByComparingTo("50");
        assertThat(session.getAverageWinner()).isEqualByComparingTo("4");
        assertThat(session.getAverageLoser()).isEqualByComparingTo("-6");
        assertThat(session.getExpectancy()).isEqualByComparingTo("-1");
        assertThat(session.getBestTrade()).isNull();
        assertThat(session.getWinners()).isOne();
        assertThat(session.getBreakevenTrades()).isZero();
        var text = (String) org.springframework.test.util.ReflectionTestUtils.invokeMethod(sessionPrompt, "prompt",
                FIRST, session.getTrades(), session.getTotalPnl(), session.getWinRate(), Map.of(), 95);
        assertThat(text).contains("[0.67, -1.00, 4.00, -6.00]", "50.00", "-2.00", "fees");
        for (var type : List.of(CoachSnapshotType.DAILY, CoachSnapshotType.WEEKLY)) {
            var summary = coach.aggregate(u.getId(), a.getId(), type, FIRST,
                    type == CoachSnapshotType.DAILY ? FIRST : FIRST.plusDays(6));
            assertThat(summary.getProfitFactor()).isEqualByComparingTo("0.67");
            assertThat(summary.getWinRate()).isEqualByComparingTo("50");
            assertThat(summary.getNetPnl()).isEqualByComparingTo("-2");
            assertThat(prompts.buildPrompt(type, summary)).contains("0.67", "50.00", "-2.00", "expectancy", "averageWinner")
                    .doesNotContain("Infinity", "NaN");
        }
        var day = tradeAnalyticsService.getCalendarSummary(u, a.getId()).get(0);
        assertThat(day.getGrossProfit()).isEqualByComparingTo("4");
        assertThat(day.getGrossLoss()).isEqualByComparingTo("-6");
        assertThat(tradeAnalyticsService.getHeatmap(u, a.getId()).get(0).getWinRate()).isEqualByComparingTo("50");
    }

    @Test
    void noLossIsNotAProfitFactorAndMissingValuesAreNotFlats() {
        User u = user("one@example.invalid");
        var a = account(u, "One", null);
        assertThat(statsService.getDashboardSummary(u, a.getId(), null, null).getWinRate()).isNull();
        assertThat(coach.aggregate(u.getId(), a.getId(), CoachSnapshotType.DAILY, FIRST, FIRST).getWinRate()).isNull();
        row(u, a, 1, "200");
        assertThat(reviews.getSessionReview(u, a.getId(), FIRST).getProfitFactor()).isNull();
        assertThat(coach.aggregate(u.getId(), a.getId(), CoachSnapshotType.DAILY, FIRST, FIRST).getProfitFactor()).isNull();
        row(u, a, 1, null);
        row(u, a, 1, "0");
        var stats = statsService.getDashboardSummary(u, a.getId(), null, null);
        assertThat(stats.getWinRate()).isEqualByComparingTo("50");
        assertThat(stats.getBreakevens()).isOne();
        assertThat(stats.getProfitFactor()).isNull();
        assertThat(tradeAnalyticsService.getCalendarSummary(u, a.getId()).get(0).getUnpricedTrades()).isOne();
        assertThat(reviews.getSessionReview(u, a.getId(), FIRST).getWinRate()).isEqualByComparingTo("50");
        assertThat(coach.aggregate(u.getId(), a.getId(), CoachSnapshotType.DAILY, FIRST, FIRST).getWinRate())
                .isEqualByComparingTo("50");
    }

    @Test
    void originalPaidSnapshotUsesCurrentNumbersWithoutWritingOrRequestingGeneration() throws Exception {
        User u = user("existing-coach@example.invalid");
        var a = account(u, "Existing", null);
        row(u, a, 1, "200.00");
        // Serialized by PRODUCT-06 for the same NQ short. Never derive the old key from new calculations.
        String json = """
                {"selectedDate":"2026-12-01","totalTrades":1,"netPnl":200.00,"winRate":100.00,"profitFactor":200.00,"longTradeCount":0,"shortTradeCount":1,"unknownTradeCount":0,"winningTradeCount":1,"losingTradeCount":0,"dominantDirection":"SHORT","instruments":["NQ"],"longPnl":0,"shortPnl":200.00,"worstTradeSide":"SHORT","selectedDaySummary":"One trade, $200.00 net. The session result came from a single NQ SHORT trade.","primaryIssueToday":"This was not an overtrading day. The key review is whether the entry had enough confirmation, a predefined stop, and a realistic target before execution.","setupDirectionReview":"The SHORT trade was profitable. Review whether the entry had a clear thesis, invalidation point, predefined stop, and realistic target before taking a similar setup.","dataQuality":"Limited Data","dataQualityReason":"Limited confidence: only one trade was taken.","nextSessionRule":"Before entering, define direction thesis, invalidation, and target. Skip the trade if any are unclear.","bestSetup":"ORB","worstSetup":"ORB","bestSession":"NY AM","worstSession":"NY AM","biggestMistake":"No repeated mistake detected","setupAnalysis":"Setup Analysis: best ORB generated 200.00; weakest ORB generated 200.00.","emotionAnalysis":"Emotion Analysis: no metadata available.","confidenceAnalysis":"Confidence Analysis: no metadata available.","journalMetadataExamples":["NQ 200.00 (setup=ORB)"],"executionScoreAverage":0,"riskScoreAverage":0,"disciplineScoreAverage":70.00,"repeatedMistakes":[],"strengths":["Win rate was above 50%.","Profit factor was positive.","Best setup: ORB","Best session: NY AM","Discipline score was strong."],"warnings":["Weakest setup: ORB","Weakest session: NY AM","Execution score was weak.","Risk score was weak."]}
                """.strip();
        var saved = snapshots.save(AiCoachSnapshot.builder().userId(u.getId()).accountId(a.getId())
                .snapshotType(CoachSnapshotType.DAILY).periodStart(FIRST).periodEnd(FIRST)
                .status(CoachSnapshotStatus.COMPLETED).totalTrades(1).profitFactor(new BigDecimal("200.00"))
                .deterministicSummaryJson(json).reviewHash("9751ecff875916b4fe78a52b8028ad83383256f82757c50c11430d75777fdf53")
                .aiResponseJson("{\"headline\":\"Prior report\"}").build());
        // No creation object. Any attempt to reserve credits or enqueue a worker fails the test.
        CoachSnapshotDto dto = org.springframework.test.util.ReflectionTestUtils.invokeMethod(coachService,
                "findOrCreateCachedSnapshot", u, u.getId(), a.getId(), CoachSnapshotType.DAILY, FIRST, FIRST, false, null);
        assertThat(dto.getStatus()).isEqualTo(CoachSnapshotStatus.COMPLETED);
        assertThat(dto.getId()).isEqualTo(saved.getId());
        assertThat(dto.getAiResponseJson()).contains("Prior report");
        assertThat(dto.getProfitFactor()).isNull();
        assertThat(dto.getWinRate()).isEqualByComparingTo("100");
        assertThat(dto.getDeterministicSummaryJson()).contains("expectancy").doesNotContain("\"profitFactor\":200");
        assertThat(snapshots.findById(saved.getId()).orElseThrow().getDeterministicSummaryJson()).isEqualTo(json);
        var hashes = new com.tradepilot.coach.service.CoachHashService(new com.fasterxml.jackson.databind.ObjectMapper()
                .findAndRegisterModules().disable(com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS));
        row(u, a, 1, "-25.00");
        Boolean hit = org.springframework.test.util.ReflectionTestUtils.invokeMethod(hashes, "matchesPrior",
                coach.aggregate(u.getId(), a.getId(), CoachSnapshotType.DAILY, FIRST, FIRST), json, saved.getReviewHash());
        assertThat(hit).isFalse();
        var read = coachService.getDailyCoach(u, a.getId(), FIRST);
        assertThat(read.getId()).isEqualTo(saved.getId());
        assertThat(read.getAiResponseJson()).isEqualTo(saved.getAiResponseJson());
        assertThat(read.getTotalTrades()).isEqualTo(2);
        assertThat(read.getNetPnl()).isEqualByComparingTo("175");
        assertThat(read.getProfitFactor()).isEqualByComparingTo("8");
        assertThat(read.getShortPnl()).isEqualByComparingTo("175");
        assertThat(read.getLongPnl()).isNull();
        var original = snapshots.findById(saved.getId()).orElseThrow();
        assertThat(original.getDeterministicSummaryJson()).isEqualTo(json);
        assertThat(original.getUpdatedAt()).isEqualToIgnoringNanos(saved.getUpdatedAt());
    }

    @Test
    void unpricedDayDoesNotInventPerformanceAndDayRiskIsNotRoundedBeforeAggregation() {
        var u = user("missing-pnl@example.invalid");
        var a = account(u, "Unpriced", BigDecimal.valueOf(3));
        row(u, a, 1, null);
        var summary = coach.aggregate(u.getId(), a.getId(), CoachSnapshotType.DAILY, FIRST, FIRST);
        assertThat(summary.getNetPnl()).isNull();
        assertThat(summary.getWinRate()).isNull();
        assertThat(summary.getSetupDirectionReview()).doesNotContain("breakeven");
        assertThat(summary.getSelectedDaySummary()).contains("unavailable");
        var session = reviews.getSessionReview(u, a.getId(), FIRST);
        assertThat(session.getNetPnl()).isNull();
        assertThat(session.getGrossLoss()).isNull();
        assertThat(session.getGrossProfit()).isNull();
        assertThat(session.getLargestWinner()).isNull();
        assertThat(session.getLargestLoser()).isNull();
        assertThat(session.getSessionGrade()).isNull();
        assertThat(session.getWorstTradeWhy()).contains("incomplete");
        assertThat(summary.getShortPnl()).isNull();
        assertThat(summary.getLongPnl()).isNull();
        assertThat(statsService.getDashboardSummary(u, a.getId(), FIRST, FIRST).getTotalPnl()).isNull();
        assertThat(tradeAnalyticsService.getCalendarSummary(u, a.getId()).get(0).getNetPnl()).isNull();
        assertThat(tradeAnalyticsService.getSessionPerformance(u, a.getId()).get(0).getTotalPnl()).isNull();
        assertThat(tradeAnalyticsService.getHeatmap(u, a.getId()).get(0).getTotalPnl()).isNull();
        assertThat(tradeAnalyticsService.getBehavioralInsights(u, a.getId())).isEmpty();
        String text = org.springframework.test.util.ReflectionTestUtils.invokeMethod(sessionPrompt, "prompt",
                FIRST, session.getTrades(), BigDecimal.ZERO, session.getWinRate(), Map.of(), 95);
        assertThat(text).contains("Total P&L: unavailable");
        com.tradepilot.dto.session.AiSessionReviewResponse fallback =
                org.springframework.test.util.ReflectionTestUtils.invokeMethod(sessionPrompt, "fallback",
                        FIRST, session.getTrades(), BigDecimal.ZERO, session.getWinRate(), Map.of(), 95);
        assertThat(fallback.getSummary()).contains("P&L and win rate unavailable");
        for (int i = 2; i <= 4; i++) row(u, a, i, "1.00");
        assertThat(tradeAnalyticsService.calendarRange(u, a.getId(), FIRST.plusDays(1), FIRST.plusDays(3))
                .stream().map(day -> day.getTotalR()).reduce(BigDecimal.ZERO, BigDecimal::add)
                .setScale(2, java.math.RoundingMode.HALF_UP)).isEqualByComparingTo("1.00");
    }

    @Test
    void preservesUnroundedCalendarRiskAndExactSessionFactorAlongsideNumericFields() {
        var owner = user("decimal-display@example.invalid");
        var withRisk = account(owner, "R", new BigDecimal("100.00"));
        row(owner, withRisk, 1, "100.50");
        var day = tradeAnalyticsService.getCalendarSummary(owner, withRisk.getId()).get(0);
        assertThat(day.getTotalR()).isEqualByComparingTo("1.005");
        assertThat(day.getTotalRExact()).isEqualTo(day.getTotalR().toPlainString());
        assertThat(statsService.getDashboardSummary(owner, withRisk.getId(), FIRST, FIRST).getAverageR())
                .isEqualByComparingTo("1.01");
        assertThat(reviews.getSessionReview(owner, withRisk.getId(), FIRST).getProfitFactorExact()).isNull();

        var noRisk = account(owner, "Ratio", null);
        row(owner, noRisk, 1, "10000000000000.01");
        row(owner, noRisk, 1, "-0.03");
        var session = reviews.getSessionReview(owner, noRisk.getId(), FIRST);
        assertThat(session.getProfitFactor()).isEqualByComparingTo("333333333333333.67");
        assertThat(session.getProfitFactorExact()).isEqualTo("333333333333333.67");
        var ratioDay = tradeAnalyticsService.getCalendarSummary(owner, noRisk.getId()).get(0);
        assertThat(ratioDay.getTotalRExact()).isNull();
        assertThat(ratioDay.getGrossProfitExact()).isEqualTo("10000000000000.01");
        assertThat(ratioDay.getGrossLossExact()).isEqualTo("-0.03");
    }

    @Test
    void missingAndMeasuredRiskRemainDistinctOnOneTradingDay() {
        var user = user("risk-coverage@example.invalid");
        var a = account(user, "With risk", BigDecimal.TEN);
        var b = account(user, "Without risk", null);
        row(user, a, 1, "0");
        row(user, a, 1, null);
        row(user, b, 1, "10");
        var day = tradeAnalyticsService.getCalendarSummary(user, null).get(0);
        assertThat(day.getTradeCount()).isEqualTo(3);
        assertThat(day.getMeasuredRiskTrades()).isOne();
        assertThat(day.getUnpricedTrades()).isOne();
        assertThat(day.getNetPnl()).isEqualByComparingTo("10");
        assertThat(day.getTotalR()).isZero();
        assertThat(tradeAnalyticsService.getCalendarSummary(user, b.getId()).get(0).getTotalR()).isNull();
    }

    @Test
    void opexCombinesRawCountsAndSignedSums() {
        User u = user("friday@example.invalid");
        var a = account(u, "Friday", null);
        row(u, a, 4, "20.01");
        row(u, a, 18, "3");
        row(u, a, 18, "-5");
        row(u, a, 18, "0");
        var fridays = tradeAnalyticsService.getFridayOpexAnalytics(u, a.getId());
        assertThat(fridays.getAllFridays().getWinRate()).isEqualByComparingTo("50");
        assertThat(fridays.getAllFridays().getAvgWin()).isEqualByComparingTo("11.51");
        assertThat(fridays.getAllFridays().getAvgLoss()).isEqualByComparingTo("-5");
        assertThat(fridays.getOpexFridays().getWinRate()).isEqualByComparingTo("33.33");
    }

    @Test
    void exactZerosScratchThresholdsSmallLossesAndFractionalCents() {
        var flat = amounts("-0.00", "0");
        assertThat(flat.flat()).isEqualTo(2);
        assertThat(flat.factor()).isNull();
        assertThat(flat.averageWinner()).isNull();
        assertThat(flat.averageLoser()).isNull();
        assertThat(flat.rate()).isEqualByComparingTo("0");
        assertThat(amounts().expectancy()).isNull();
        assertThat(amounts("-2.09").factor()).isEqualByComparingTo("0");
        assertThat(amounts("5", "-5").rate()).isEqualByComparingTo("50");
        assertThat(amounts("0.01", "0.02", "-0.01").factor()).isEqualByComparingTo("3");
        assertThat(amounts("-0.01", "-0.02").averageLoser()).isEqualByComparingTo("-0.02");
        assertThat(amounts("100000.99", "-0.01").factor()).isEqualByComparingTo("10000099");
    }

    private RealizedMetrics amounts(String... amounts) {
        return RealizedMetrics.from(java.util.Arrays.stream(amounts).map(BigDecimal::new).toList());
    }

    private void row(User user, TradingAccount a, int day, String amount) {
        var date = FIRST.plusDays(day - 1);
        tradeRepository.save(Trade.builder().user(user).account(a).symbol("NQ").market("FUTURES")
                .tradeDate(date).entryTime(date.atTime(9, 35)).exitTime(date.atTime(9, 40))
                .side("SHORT").setup(SetupType.ORB).session(SessionType.NY_AM)
                .entryPrice(BigDecimal.valueOf(20000)).exitPrice(BigDecimal.valueOf(19990))
                .quantity(1).pnlAmount(amount == null ? null : new BigDecimal(amount))
                .outcome(OutcomeType.BE).build()); // Deliberately conflicting stored label.
    }

    private User user(String email) {
        return userRepository.save(User.builder()
                .name("R Multiple")
                .email(email)
                .passwordHash("test-password-hash")
                .emailVerified(true)
                .role(UserRole.USER)
                .plan(com.tradepilot.billing.PlanType.PRO)
                .subscriptionStatus(com.tradepilot.billing.SubscriptionStatus.ACTIVE)
                .build());
    }

    private TradingAccount account(User user, String name, BigDecimal defaultRiskAmount) {
        return tradingAccountRepository.save(TradingAccount.builder()
                .user(user)
                .name(name)
                .propFirm(PropFirmType.TOPSTEP)
                .accountType(TradingAccountType.PERSONAL)
                .startingBalance(BigDecimal.valueOf(50_000))
                .defaultRiskAmount(defaultRiskAmount)
                .status(TradingAccountStatus.ACTIVE)
                .build());
    }


    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource(delimiter = '|', textBlock = """
            original|40 -200 -480 -80 ?|5|4|-720.00|25.00|0.05
            wins|1 2|2|2|3.00|100.00|NA
            losses|-1 -2|2|2|-3.00|0.00|0.00
            flat|0 0|2|2|0.00|0.00|NA
            missing|? ?|2|0|NA|NA|NA
            mixed|0 1 ? -1 0.01|5|4|0.01|50.00|1.01
            empty|empty|0|0|NA|NA|NA
            fractional|2.01 -3.02 0 ?|4|3|-1.01|33.33|0.67
            asymmetric|1 -1 -1 -1 ? -1|6|5|-3.00|20.00|0.25
            filtered|1 -1 -1 -1 ?|5|4|-2.00|25.00|0.33
            """)
    void journeyUsesPricedTrades(String scenario, String input, int rows, int priced, String total, String rate, String factor) {
        var trades = new java.util.ArrayList<Trade>();
        if (rows > 0) for (String amount : input.split(" ")) {
            trades.add(Trade.builder().tradeDate(FIRST).riskAmount(new BigDecimal("3"))
                    .pnlAmount(amount.equals("?") ? null : new BigDecimal(amount)).build());
        }
        var metrics = new com.tradepilot.performancetimeline.service.PerformanceTimelineMetricsService().calculate(trades, null);
        assertThat(metrics.getTotalTrades()).isEqualTo(rows);
        decimalResult(metrics.getWinRate(), rate);
        decimalResult(metrics.getNetPnl(), total);
        decimalResult(metrics.getProfitFactor(), factor);
        assertThat(metrics.getScratchTradeCount()).isLessThanOrEqualTo(priced);
        if (priced == 0) assertThat(metrics.getTotalR()).isNull();
    }

    private void decimalResult(BigDecimal value, String expected) {
        if ("NA".equals(expected)) assertThat(value).isNull();
        else assertThat(value).isEqualByComparingTo(expected);
    }

    @Test
    void trustAccountAndPeriodUseUnderlyingCounts() {
        var owner = user("trust-period@example.invalid");
        var first = account(owner, "A", null);
        var second = account(owner, "B", null);
        row(owner, first, 1, "1");
        for (int day = 1; day <= 4; day++) row(owner, second, day, "-1");
        row(owner, second, 2, null);
        assertThat(statsService.getDashboardSummary(owner, first.getId(), FIRST, FIRST).getWinRate()).isEqualByComparingTo("100");
        assertThat(statsService.getDashboardSummary(owner, null, FIRST, FIRST.plusDays(3)).getWinRate()).isEqualByComparingTo("20");
        assertThat(statsService.getDashboardSummary(owner, null, FIRST, FIRST.plusDays(2)).getWinRate()).isEqualByComparingTo("25");
    }

    @Test
    void trustUnknownAdherenceCannotEarnPerfectDiscipline() {
        var owner = user("trust-plan@example.invalid");
        var account = account(owner, "Review", null);
        row(owner, account, 1, "100");
        assertThat(reviews.getSessionReview(owner, account.getId(), FIRST).getSessionDisciplineScore()).isNull();
    }
}
