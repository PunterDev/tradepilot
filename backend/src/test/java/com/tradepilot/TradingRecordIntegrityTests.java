package com.tradepilot;

import com.tradepilot.analytics.TradeAnalyticsService;
import com.tradepilot.billing.PlanType;
import com.tradepilot.billing.SubscriptionStatus;
import com.tradepilot.dto.account.TradingAccountRequest;
import com.tradepilot.dto.ai.AiTradeAnalysisRequest;
import com.tradepilot.dto.ai.TradeSnapshot;
import com.tradepilot.ai.strategy.StrategyContextService;
import com.tradepilot.billing.AsyncAiCreditService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tradepilot.dto.journal.JournalRequest;
import com.tradepilot.dto.trade.*;
import com.tradepilot.entity.Trade;
import com.tradepilot.entity.User;
import com.tradepilot.enums.*;
import com.tradepilot.exception.ResourceNotFoundException;
import com.tradepilot.importing.TradeCsvImportService;
import com.tradepilot.repository.TradeRepository;
import com.tradepilot.repository.UserRepository;
import com.tradepilot.service.*;
import com.tradepilot.survival.*;
import com.tradepilot.survival.entity.*;
import com.tradepilot.survival.repository.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.*;

@SpringBootTest(properties = "tradepilot.features.account-survival-rollout-mode=disabled")
@ActiveProfiles("test")
class TradingRecordIntegrityTests {
    @Autowired ObjectMapper mapper;
    @Autowired AsyncAiCreditService credits;
    @Autowired StrategyContextService strategy;
    @Autowired UserRepository users;
    @Autowired TradingAccountService accounts;
    @Autowired TradeCsvImportService imports;
    @Autowired TradeService trades;
    @Autowired TradeRepository records;
    @Autowired org.springframework.transaction.PlatformTransactionManager transactionManager;
    @Autowired TradeDetailService details;
    @Autowired CalendarDayService calendar;
    @org.springframework.test.context.bean.override.mockito.MockitoSpyBean TradeAnalyticsService totals;
    @Autowired JournalService journal;
    @Autowired NextSessionProtectionCommitmentRepository commitments;
    @Autowired NextSessionProtectionEvaluationRepository evaluations;

    private final LocalDate day = LocalDate.of(2026, 6, 16);
    private User owner;
    private Long a, b;

    @BeforeEach void prepare() {
        owner = trader();
        a = account(owner, "One");
        b = account(owner, "Two");
    }

    private User trader() {
        return users.save(User.builder().name("Synthetic").email(UUID.randomUUID() + "@example.invalid")
                .emailVerified(true).passwordHash("unused").plan(PlanType.PRO)
                .subscriptionStatus(SubscriptionStatus.ACTIVE).purchasedAiCreditsBalance(17).build());
    }

    private Long account(User user, String name) {
        return accounts.create(user, new TradingAccountRequest(name, PropFirmType.TOPSTEP, name, null,
                BigDecimal.valueOf(50000), null, TradingAccountStatus.ACTIVE)).getId();
    }

    private MockMultipartFile csv(String text) {
        return new MockMultipartFile("file", "orders.csv", "text/csv", text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private final String shortCsv = """
            Symbol,Qty,Buy Price,Sell Price,PnL,Bought Timestamp,Sold Timestamp,Duration
            NQU6,1,19990,20000,$200,6/16/2026 9:40:00 AM,6/16/2026 9:35:00 AM,5m
            """;

    @Test void previewsAndSavesAreOwnerBoundAndDuplicatesDoNotChangeBalances() {
        var other = trader();
        var foreign = account(other, "Other");
        assertThatThrownBy(() -> imports.preview(owner, foreign, csv(shortCsv))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> imports.save(owner, foreign, csv(shortCsv))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> imports.save(owner, null, csv(shortCsv))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> page(foreign, 0)).isInstanceOf(ResourceNotFoundException.class);
        var commitment = new NextSessionProtectionCommitment();
        commitment.setUser(owner);
        commitment.setAccount(accounts.getAccountForImport(owner, a));
        commitment.setEffectiveSessionDate(day);
        commitment.setSource(ProtectionCommitmentSource.USER_CREATED);
        commitment.setStatus(ProtectionCommitmentStatus.COMPLETED);
        commitments.save(commitment);
        var past = new NextSessionProtectionEvaluation();
        past.setUser(owner);
        past.setAccount(commitment.getAccount());
        past.setCommitment(commitment);
        past.setEvaluatedSessionDate(day);
        past.setSourceFingerprint("existing");
        past.setEvaluationVersion("v1");
        past.setOverallStatus(ProtectionCommitmentStatus.COMPLETED);
        past.setEvidenceCoverage(100);
        past.setIsCurrent(false);
        evaluations.save(past);
        var entry = journal.save(owner, new JournalRequest(a, day, "Calm", "Good", "", "", "original", null, null), journal.read(owner, a, day).revision()).entry();
        assertThat(imports.preview(owner, a, csv(shortCsv)).completedTrades()).isOne();
        assertThat(totals.getCalendarSummary(owner, a)).isEmpty();
        assertThat(imports.save(owner, a, csv(shortCsv)).savedCount()).isOne();
        var shortTrade = page(a, 0).getContent().get(0);
        assertShort(shortTrade);
        assertShort(details.getTradeDetail(owner, shortTrade.getId()).getTrade());
        assertThatThrownBy(() -> details.getTradeDetail(other, shortTrade.getId())).isInstanceOf(ResourceNotFoundException.class);
        assertThat(imports.preview(owner, a, csv(shortCsv)).duplicateTrades()).isOne();
        assertThat(imports.save(owner, a, csv(shortCsv)).savedCount()).isZero();
        assertThat(page(a, 0).getContent()).containsExactly(shortTrade);
        assertThat(page(b, 0).getContent()).isEmpty();
        assertThat(totals.getCalendarSummary(other, foreign)).isEmpty();
        assertThat(journal.getByDate(owner, a, day)).isEqualTo(entry);
        assertThat(evaluations.findById(past.getId()).orElseThrow().getSourceFingerprint()).isEqualTo("existing");
        assertThat(evaluations.findById(past.getId()).orElseThrow().getIsCurrent()).isFalse();
        var unchanged = users.findById(owner.getId()).orElseThrow();
        assertThat(unchanged.getPlan()).isEqualTo(PlanType.PRO);
        assertThat(unchanged.getSubscriptionStatus()).isEqualTo(SubscriptionStatus.ACTIVE);
        assertThat(unchanged.getPurchasedAiCreditsBalance()).isEqualTo(17);
    }

    private void assertShort(TradeResponse row) {
        assertThat(row.getSide().name()).isEqualTo("SHORT");
        assertThat(row.getQuantity()).isOne();
        assertThat(row.getEntryTime()).isEqualTo(day.atTime(9, 35));
        assertThat(row.getExitTime()).isEqualTo(day.atTime(9, 40));
        assertThat(row.getEntryPrice()).isEqualByComparingTo("20000");
        assertThat(row.getExitPrice()).isEqualByComparingTo("19990");
        assertThat(row.getPnlAmount()).isEqualByComparingTo("200");
    }

    @Test void manualShortAndPromptPreserveEntryAndExit() {
        var request = new TradeRequest();
        request.setSymbol("NQ");
        request.setMarket("FUTURES");
        request.setTradeDate(day);
        request.setSide("SHORT");
        request.setOutcome(OutcomeType.WIN);
        request.setSetup(SetupType.OTHER);
        request.setSession(SessionType.NY_AM);
        request.setEntryTime(day.atTime(9, 35));
        request.setExitTime(day.atTime(9, 40));
        request.setEntryPrice(BigDecimal.valueOf(20000));
        request.setExitPrice(BigDecimal.valueOf(19990));
        request.setQuantity(1);
        request.setPnlAmount(BigDecimal.valueOf(200));
        var saved = trades.createTrade(owner, request);
        assertShort(saved);
        var row = page(null, 0).getContent().get(0);
        assertShort(row);
        var snapshot = TradeSnapshot.fromSaved(trades.getOwnedTrade(owner, row.getId()));
        var analysis = new AiTradeAnalysisRequest();
        analysis.setTrade(snapshot);
        analysis.setTradeId(saved.getId());
        assertThat(new AiTradeAnalysisPromptBuilder().build(analysis, false)).contains("Side: SHORT",
                "Entry price: 20000.0", "Exit price: 19990.0", "PnL: 200.0",
                "Entry time: 2026-06-16T09:35", "Exit time: 2026-06-16T09:40");
    }

    @Test void staleShortInputIsReplacedBeforeHashingOrReservingCredits() {
        var row = imports.save(owner, a, csv(shortCsv)).savedTrades().get(0);
        var observed = new ArrayList<AiTradeAnalysisRequest>();
        var stop = new IllegalStateException("Stop before cache lookup and credit reservation");
        var hash = new AiTradeAnalysisHashService(mapper) {
            @Override public String hash(AiTradeAnalysisRequest request, byte[] image) {
                observed.add(request);
                throw stop;
            }
        };
        var analysis = new AiTradeAnalysisService(mapper, null, null, hash, null, trades, null, credits, strategy);
        String payload = """
                {"tradeId":%d,"trade":{"id":999,"accountId":7,"symbol":"NQ","side":"SHORT","pnl":-200,
                "quantity":3,"entryPrice":19990,"exitPrice":20000,"entryTime":"2026-06-16T09:40:00",
                "exitTime":"2026-06-16T09:35:00"},"journalText":"Session note"}
                """.formatted(row.getId());
        var other = trader();
        assertThatThrownBy(() -> analysis.startAsync(other, payload, null)).isInstanceOf(ResourceNotFoundException.class);
        assertThatThrownBy(() -> analysis.startAsync(owner, payload, null)).isSameAs(stop);
        assertThat(observed).hasSize(1);
        assertThat(observed.get(0).getTrade().getId()).isEqualTo(row.getId());
        assertThat(new AiTradeAnalysisPromptBuilder().build(observed.get(0), false))
                .contains("Entry price: 20000.0", "Exit price: 19990.0", "PnL: 200.0", "Quantity: 1",
                        "Entry time: 2026-06-16T09:35", "Exit time: 2026-06-16T09:40", "Session note");
    }

    @Test void topstepPartialExitsUseTradeDayAndWeightedExit() {
        var file = csv("""
                Id,AccountName,ContractName,Status,Type,Size,Side,FilledAt,TradeDay,ExecutePrice,PositionDisposition,CreationDisposition
                1,Sim,MESU6,Filled,Market,2,Bid,06/15/2026 18:56:13 -05:00,06/16/2026 00:00:00 -05:00,5000,Opening,Trader
                2,Sim,MESU6,Filled,Market,1,Ask,06/15/2026 19:01:13 -05:00,06/16/2026 00:00:00 -05:00,5002,Closing,Trader
                3,Sim,MESU6,Filled,Market,1,Ask,06/16/2026 08:02:13 -05:00,06/16/2026 00:00:00 -05:00,5004,Closing,Trader
                """);
        assertThat(imports.preview(owner, b, file).completedTrades()).isOne();
        assertThat(page(b, 0).getContent()).isEmpty();
        assertThat(imports.save(owner, b, file).savedCount()).isOne();
        var row = page(b, 0).getContent().get(0);
        assertThat(row.getEntryTime()).isEqualTo(day.minusDays(1).atTime(18, 56, 13));
        assertThat(row.getExitTime()).isEqualTo(day.atTime(8, 2, 13));
        assertThat(row.getExitPrice()).isEqualByComparingTo("5003");
        assertThat(row.getQuantity()).isEqualTo(2);
        assertThat(row.getPnlAmount()).isEqualByComparingTo("30");
    }

    private com.tradepilot.dto.common.PagedResponse<TradeResponse> page(Long accountId, int index) {
        var filter = new TradeFilterRequest();
        filter.setAccountId(accountId);
        filter.setStartDate(day);
        filter.setEndDate(day);
        return trades.getTrades(owner, filter, index, 100, "tradeDate", "asc");
    }

    @ParameterizedTest @ValueSource(ints = {0, 1, 99, 100, 101, 250, 501})
    void calendarPagesAreCompleteForTiedTrades(int count) {
        var account = accounts.getAccountForImport(owner, a);
        var rows = new ArrayList<Trade>();
        for (int i = 0; i < count; i++) {
            rows.add(Trade.builder().account(account).user(owner).tradeDate(day).symbol("MNQ").market("FUTURES")
                    .entryTime(day.atTime(9, 30)).exitTime(day.atTime(9, 32)).entryPrice(BigDecimal.valueOf(20000))
                    .exitPrice(BigDecimal.valueOf(20001)).side("LONG").quantity(1).pnlAmount(BigDecimal.valueOf(2))
                    .outcome(OutcomeType.WIN).setup(SetupType.OTHER).session(SessionType.NY_AM).build());
        }
        var expected = records.saveAll(rows).stream().map(Trade::getId).toList();
        imports.save(owner, b, csv(shortCsv));
        var ids = new ArrayList<Long>();
        String revision = null;
        for (int i = 0; i == 0 || i * 100 < count; i++) {
            var result = page(a, i);
            var view = calendar.load(owner, a, day, i, revision);
            assertThat(view.trades().getContent()).isEqualTo(result.getContent());
            assertThat(view.quantity()).isEqualTo(count);
            assertThat(view.month().stream().mapToLong(d -> d.getWinningTrades()).sum()).isEqualTo(count);
            assertThat(view.month().stream().map(d -> d.getNetPnl()).reduce(BigDecimal.ZERO, BigDecimal::add))
                    .isEqualByComparingTo(BigDecimal.valueOf(2L * count));
            revision = view.revision();
            assertThat(result.getTotalElements()).isEqualTo(count);
            result.getContent().forEach(row -> ids.add(row.getId()));
        }
        assertThat(ids).containsExactlyElementsOf(expected);
        assertThat(page(null, 0).getTotalElements()).isEqualTo(count + 1);
        var summary = totals.getCalendarSummary(owner, a);
        if (count == 0) assertThat(summary).isEmpty();
        else {
            assertThat(summary).hasSize(1);
            assertThat(summary.get(0).getTradeCount()).isEqualTo(count);
            assertThat(summary.get(0).getNetPnl()).isEqualByComparingTo(BigDecimal.valueOf(2L * count));
        }
    }

    private Trade row(int minute) {
        return Trade.builder().account(accounts.getAccountForImport(owner, a)).user(owner)
                .tradeDate(day).symbol("NQ").market("FUTURES").side("SHORT").quantity(1)
                .entryTime(day.atTime(9, minute)).exitTime(day.atTime(9, minute + 5))
                .entryPrice(BigDecimal.valueOf(20000)).exitPrice(BigDecimal.valueOf(19990))
                .pnlAmount(BigDecimal.valueOf(200)).outcome(OutcomeType.WIN)
                .setup(SetupType.OTHER).session(SessionType.NY_AM).build();
    }

    private void changed(Runnable mutation) {
        var individual = calendar.load(owner, a, day, 0, null);
        var all = calendar.load(owner, null, day, 0, null);
        mutation.run();
        for (var view : java.util.List.of(individual, all)) {
            assertThatThrownBy(() -> calendar.load(owner, view.accountId(), day, 1, view.revision()))
                    .isInstanceOfSatisfying(ResponseStatusException.class, ex -> assertThat(ex.getStatusCode().value()).isEqualTo(409));
        }
    }

    @Test void rejectsChangedEconomicsOrderMembershipAndIdenticalReplacements() {
        var t = records.save(row(35));
        changed(() -> records.save(row(10)));
        changed(() -> records.save(row(50)));
        changed(() -> { t.setEntryTime(day.atTime(9, 5)); records.save(t); });
        changed(() -> { t.setQuantity(3); records.save(t); });
        changed(() -> { t.setPnlAmount(BigDecimal.valueOf(-900)); t.setOutcome(OutcomeType.LOSS); records.save(t); });
        changed(() -> { t.setTradeDate(day.plusDays(1)); records.save(t); });
        changed(() -> { t.setTradeDate(day); records.save(t); });
        changed(() -> { t.setAccount(accounts.getAccountForImport(owner, b)); records.save(t); });
        var same = records.save(row(30));
        changed(() -> { records.deleteById(same.getId()); records.save(row(30)); });
        changed(() -> records.save(row(40)));
        var extra = records.save(row(42));
        changed(() -> records.deleteById(extra.getId()));
        var other = trader();
        assertThat(calendar.load(other, null, day, 0, null).trades().getContent()).isEmpty();
        assertThatThrownBy(() -> calendar.load(other, a, day, 0, null)).isInstanceOf(ResourceNotFoundException.class);
        assertThatThrownBy(() -> calendar.load(owner, a, day, 1, null)).isInstanceOf(ResponseStatusException.class);
    }

    @Test void importCommitsBetweenAggregateAndPageWithoutSplittingSnapshot() throws Exception {
        records.save(row(30));
        var worker = Executors.newSingleThreadExecutor();
        try {
            var first = day.withDayOfMonth(1);
            org.mockito.Mockito.doAnswer(call -> {
                var result = call.callRealMethod();
                worker.submit(() -> imports.save(owner, a, csv(shortCsv))).get(10, TimeUnit.SECONDS);
                return result;
            }).doCallRealMethod().when(totals).calendarRange(owner, a, first, first.plusMonths(1).minusDays(1));
            var seen = calendar.load(owner, a, day, 0, null);
            assertThat(seen.trades().getContent()).hasSize(1);
            assertThat(seen.month().get(0).getTradeCount()).isOne();
            assertThat(seen.quantity()).isOne();
            assertThatThrownBy(() -> calendar.load(owner, a, day, 1, seen.revision())).isInstanceOf(ResponseStatusException.class);
            assertThat(calendar.load(owner, a, day, 0, null).trades().getContent()).hasSize(2);
        } finally {
            worker.shutdownNow();
        }
    }

    @Test void aConcurrentContractChangeCannotRestoreStaleJournalColumns() {
        var id = records.save(row(35)).getId();
        var version = details.getTradeDetail(owner, id).getJournalRevision();
        var outer = new org.springframework.transaction.support.TransactionTemplate(transactionManager);
        var concurrent = new org.springframework.transaction.support.TransactionTemplate(transactionManager);
        concurrent.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        outer.executeWithoutResult(status -> {
            var loadedBeforeEdit = records.findById(id).orElseThrow();
            concurrent.executeWithoutResult(other -> trades.updateTradeJournal(owner, id,
                    new TradeJournalRequest("IFVG", 4, "CALM", "preserve"), version));
            loadedBeforeEdit.setContractSymbol("NQU6");
        });
        var result = records.findById(id).orElseThrow();
        assertThat(result.getContractSymbol()).isEqualTo("NQU6");
        assertThat(result.getNotes()).isEqualTo("preserve");
        assertThat(result.getConfidence()).isEqualTo(4);
        assertThat(result.getSetup()).isEqualTo(SetupType.IFVG);
        assertThat(result.getEmotion()).isEqualTo("CALM");
    }

    @Test void onlyOneTradeJournalUpdateCanUseTheSameRead() throws Exception {
        var id = records.save(row(35)).getId();
        String revision = details.getTradeDetail(owner, id).getJournalRevision();
        var pool = Executors.newFixedThreadPool(2);
        var barrier = new CyclicBarrier(2);
        try {
            var results = new ArrayList<java.util.concurrent.Future<String>>();
            for (String note : java.util.List.of("one", "two")) {
                results.add(pool.submit(() -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    try {
                        return trades.updateTradeJournal(owner, id,
                                new TradeJournalRequest("OTHER", 3, null, note), revision).trade().getNotes();
                    } catch (ResponseStatusException e) {
                        assertThat(e.getStatusCode().value()).isEqualTo(409);
                        return "conflict";
                    }
                }));
            }
            assertThat(java.util.List.of(results.get(0).get(), results.get(1).get()))
                    .containsExactlyInAnyOrder("conflict", details.getTradeDetail(owner, id).getTrade().getNotes());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test void onlyOneJournalWriterCanUseTheSameBase() throws Exception {
        var pool = Executors.newFixedThreadPool(2);
        try {
            for (int iteration = 0; iteration < 2; iteration++) {
                var read = journal.read(owner, a, day);
                var base = read.entry();
                var barrier = new CyclicBarrier(2);
                var writes = new ArrayList<java.util.concurrent.Future<String>>();
                for (String note : java.util.List.of("left-" + iteration, "right-" + iteration)) {
                    writes.add(pool.submit(() -> {
                        var edit = new JournalRequest(a, day, "Calm", "Good", "", "", note,
                                base == null ? null : base.id(), base == null ? null : base.updatedAt());
                        barrier.await(5, TimeUnit.SECONDS);
                        try {
                            return journal.save(owner, edit, read.revision()).entry().notes();
                        } catch (ResponseStatusException e) {
                            assertThat(e.getStatusCode().value()).isEqualTo(409);
                            return "conflict";
                        }
                    }));
                }
                var left = writes.get(0).get(10, TimeUnit.SECONDS);
                var right = writes.get(1).get(10, TimeUnit.SECONDS);
                assertThat(java.util.List.of(left, right)).containsExactlyInAnyOrder(
                        "conflict", journal.getByDate(owner, a, day).notes());
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test void journalRejectsForeignBlindAndStaleEdits() {
        var other = trader();
        var initial = new JournalRequest(a, day, "Calm", "Good", "", "", "original", null, null);
        assertThat(journal.getByDate(owner, a, day)).isNull();
        var absent = journal.read(owner, a, day).revision();
        assertThatThrownBy(() -> journal.save(owner, initial, null)).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> journal.save(owner, initial, journal.read(owner, b, day).revision())).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> journal.save(owner, initial, journal.read(owner, a, day.plusDays(1)).revision())).isInstanceOf(ResponseStatusException.class);
        var created = journal.save(owner, initial, absent);
        var saved = created.entry();
        assertThatThrownBy(() -> journal.save(other, initial, absent)).isInstanceOf(ResourceNotFoundException.class);
        assertThatThrownBy(() -> journal.getByDate(other, a, day)).isInstanceOf(ResourceNotFoundException.class);
        assertThatThrownBy(() -> journal.save(owner, initial, absent)).isInstanceOf(ResponseStatusException.class);
        var edit = new JournalRequest(a, day, "Calm", "Good", "", "", "new", saved.id(), saved.updatedAt());
        journal.save(owner, edit, created.revision());
        assertThatThrownBy(() -> journal.save(owner, edit, created.revision())).isInstanceOf(ResponseStatusException.class);
        assertThat(journal.getByDate(owner, a, day).notes()).isEqualTo("new");
        assertThat(journal.getByDate(owner, b, day)).isNull();
        assertThat(journal.getByDate(owner, a, day.plusDays(1))).isNull();
    }

    @Test void trustNullablePlanSurvivesNoteEditsAndAssessmentChanges() {
        var id = records.save(row(35)).getId();
        assertThat(records.findById(id).orElseThrow().getFollowedPlan()).isNull();
        for (Boolean state : new Boolean[]{true, false, null, false, true, null}) {
            var request = new com.tradepilot.dto.trade.TradeRequest();
            org.springframework.beans.BeanUtils.copyProperties(records.findById(id).orElseThrow(), request);
            request.setFollowedPlan(state);
            trades.updateTrade(owner, id, request);
            var version = details.getTradeDetail(owner, id).getJournalRevision();
            var saved = trades.updateTradeJournal(owner, id, new TradeJournalRequest("OTHER", 3, null, "note " + state), version);
            assertThat(saved.trade().getFollowedPlan()).isEqualTo(state);
            assertThat(records.findById(id).orElseThrow().getFollowedPlan()).isEqualTo(state);
        }
    }
}
