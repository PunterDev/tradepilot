package com.tradepilot.survival;

import com.tradepilot.entity.Trade;
import com.tradepilot.entity.TradingAccount;
import com.tradepilot.entity.User;
import com.tradepilot.repository.TradeRepository;
import com.tradepilot.service.TradingAccountService;
import com.tradepilot.survival.dto.SessionTurningPointResponse;
import com.tradepilot.survival.entity.AccountRiskProfile;
import com.tradepilot.survival.repository.AccountRiskProfileRepository;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class SurvivalChronologyTests {
    private static final LocalDate DAY = LocalDate.of(2026, 10, 8);
    private final TradingAccount account = new TradingAccount();
    private final AccountRiskProfile profile = new AccountRiskProfile();

    private Trade trade(int entry, int exit, int quantity, int pnl) {
        Trade t = new Trade();
        t.setAccount(account);
        t.setTradeDate(DAY);
        t.setSymbol("NQ");
        t.setEntryTime(DAY.atStartOfDay().plusMinutes(entry));
        if (exit >= 0) t.setExitTime(DAY.atStartOfDay().plusMinutes(exit));
        t.setQuantity(quantity);
        t.setPnlAmount(BigDecimal.valueOf(pnl));
        return t;
    }

    private Trade loss() { return trade(600, 605, 1, -100); }
    private Trade larger() { return trade(607, 618, 2, -500); }

    private SessionTurningPointResponse review(List<Trade> inserted) {
        // Model generated IDs and the repository's entry-time / ID ordering.
        for (int i = 0; i < inserted.size(); i++) inserted.get(i).setId(9000L + i);
        var trades = mock(TradeRepository.class);
        var profiles = mock(AccountRiskProfileRepository.class);
        var access = mock(AccountSurvivalAccessService.class);
        var owner = new User();
        account.setId(1L);
        when(access.decision(owner)).thenReturn(new AccountSurvivalAccessService.Decision(
                AccountSurvivalRolloutMode.GENERAL_AVAILABILITY, true, false));
        when(profiles.findByAccount_IdAndUser(1L, owner)).thenReturn(Optional.of(profile));
        when(trades.findByUserAndAccount_IdOrderByTradeDateAscEntryTimeAscIdAsc(owner, 1L))
                .thenReturn(inserted.stream().sorted(java.util.Comparator.comparing(Trade::getEntryTime)).toList());
        var service = new AccountSurvivalService(mock(TradingAccountService.class), null, null,
                trades, profiles, null, null, null, null, new CrossAccountContinuationDetector(), access);
        return service.assessment(owner, 1L, DAY).turningPoint();
    }

    private void supported(List<Trade> rows, Trade trigger, int before, int difference) {
        var result = review(rows);
        assertThat(result.detected()).isTrue();
        assertThat(result.type()).isEqualTo(TurningPointType.POST_LOSS_SIZE_ESCALATION);
        assertThat(result.tradeId()).isEqualTo(trigger.getId());
        assertThat(result.timestamp()).isEqualTo(DAY.atTime(10, 7));
        assertThat(result.minutesSincePriorLoss()).isEqualTo(2L);
        assertThat(result.previousNormalizedExposure()).isEqualByComparingTo("10");
        assertThat(result.newNormalizedExposure()).isEqualByComparingTo("20");
        assertThat(result.pnlBefore()).isEqualByComparingTo(BigDecimal.valueOf(before));
        assertThat(result.stopBeforeActionPnl()).isEqualByComparingTo(result.pnlBefore());
        assertThat(result.finalSessionPnl()).isEqualByComparingTo(BigDecimal.valueOf(before - difference));
        assertThat(result.netImpact()).isEqualByComparingTo(BigDecimal.valueOf(difference));
    }

    private void unavailable(Trade... trades) {
        var result = review(List.of(trades));
        assertThat(result.detected()).isFalse();
        assertThat(result.tradeId()).isNull();
        assertThat(result.minutesSincePriorLoss()).isNull();
        assertThat(result.netImpact()).isNull();
        assertThat(result.limitations().get(0)).contains("Insufficient timing information");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "0123", "0132", "0213", "0231", "0312", "0321",
            "1023", "1032", "1203", "1230", "1302", "1320",
            "2013", "2031", "2103", "2130", "2301", "2310",
            "3012", "3021", "3102", "3120", "3201", "3210"
    })
    void earlierWinnersInEveryInsertionOrder(String order) {
        var rows = List.of(trade(540, 545, 1, 10), trade(540, 545, 1, 20), loss(), larger());
        supported(order.chars().mapToObj(i -> rows.get(i - '0')).toList(), rows.get(3), -70, 500);
    }

    @Test void interveningWinner() {
        var trigger = larger();
        supported(List.of(trade(540, 545, 1, 10), trade(540, 545, 1, 20),
                trade(550, 560, 1, 5), loss(), trigger), trigger, -65, 500);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 10})
    void multipleGroupsWithIdenticalRowsAndDifferentIds(int amount) {
        var trigger = larger();
        supported(List.of(trade(540, 545, 1, amount), trade(540, 545, 1, amount),
                trade(540, 547, 1, amount), trade(550, 560, 1, amount),
                trade(550, 551, 1, amount), loss(), trigger), trigger, 5 * amount - 100, 500);
    }

    @Test void largeSessionOfSettledGroups() {
        var rows = new ArrayList<Trade>();
        for (int i = 0; i < 10000; i++) rows.add(trade(2 * (i / 100), 2 * (i / 100) + 1, 1, 1));
        var trigger = larger();
        rows.add(loss());
        rows.add(trigger);
        supported(rows, trigger, 9900, 500);
    }

    @Test void completedNonLossesMayOverlapEachOther() {
        var trigger = larger();
        supported(List.of(trade(540, 549, 1, 10), trade(544, 546, 1, 0), loss(), trigger),
                trigger, -90, 500);
    }

    @Test void tiedWinnersCanCompeteForAnEarlierTrigger() {
        unavailable(trade(530, 538, 1, -10), trade(540, 545, 1, 10), trade(540, 545, 2, 20),
                loss(), larger());
    }

    @Test void crossedLimitStillAppliesAtTheFirstTiedEntry() {
        profile.setDailyLossLimit(BigDecimal.valueOf(20));
        unavailable(trade(500, 510, 1, -20), trade(540, 545, 1, 10), trade(540, 545, 1, 20),
                loss(), larger());
    }

    @Test void givebackMakesTheFirstTiedEntryMaterial() {
        unavailable(trade(480, 485, 1, 50), trade(500, 510, 1, -20),
                trade(540, 545, 1, 10), trade(540, 545, 1, 20), loss(), larger());
    }

    @Test void competingLossesHaveNoUniquePredecessor() {
        unavailable(loss(), trade(600, 604, 2, -20), larger());
    }

    @Test void unresolvedCloseCannotBeIgnored() {
        unavailable(trade(600, -1, 1, -100), larger());
        unavailable(trade(540, 603, 1, 10), trade(540, 545, 1, 20), loss(), larger());
        unavailable(loss(), larger(), trade(610, 630, 1, 200));
    }

    @Test void laterUnrecordedCloseDoesNotMoveTheTrigger() {
        var trigger = larger();
        supported(List.of(loss(), trigger, trade(625, -1, 1, 200)), trigger, -100, 300);
    }
}
