package com.tradepilot.importing;

import com.tradepilot.discipline.DeterministicRuleDetector;
import com.tradepilot.dto.ai.TradeSnapshot;
import com.tradepilot.tradereplay.service.FuturesContractSymbolNormalizer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class TradingTransparencyTests {
    @ParameterizedTest
    @CsvSource({"NQ,200", "ES,500", "MNQ,20", "MES,50"})
    void overnightTradovateTradeUsesExitDate(String symbol, String profit) {
        var parser = new TradovateCsvParser(new TradingSessionClassifier(),
                new FuturesContractSymbolNormalizer(), new FuturesPointValueService());
        var trade = parser.parse("""
                Symbol,Qty,Buy Price,Sell Price,PnL,Bought Timestamp,Sold Timestamp,Duration
                %sU6,1,5000.00,5010.00,$%s.00,6/14/2026 11:59:00 PM,6/15/2026 12:01:00 AM,2m
                """.formatted(symbol, profit), 6L, "synthetic.csv").trades().get(0);
        assertThat(trade.entryTime()).hasToString("2026-06-14T23:59");
        assertThat(trade.exitTime()).hasToString("2026-06-15T00:01");
        assertThat(trade.tradeDate()).isEqualTo(trade.exitTime().toLocalDate());
        assertThat(trade.pnlAmount()).isEqualByComparingTo(profit);
    }

    @Test
    void builtInThresholdsAreNotCustomerCommitments() {
        var snapshot = mock(TradeSnapshot.class);
        when(snapshot.getEntryTime()).thenReturn("2026-06-15T09:44:59");
        var detector = new DeterministicRuleDetector();
        assertThat(detector.detect(1L, snapshot, 6, -1000)).hasSize(3).allSatisfy(flag -> {
            assertThat(flag.getSource()).isEqualTo("SYSTEM");
            assertThat(flag.getReason()).contains("system").doesNotContain("your", "configured");
        });
        when(snapshot.getEntryTime()).thenReturn("2026-06-15T09:45:00");
        assertThat(detector.detect(1L, snapshot, 5, -999.99)).isEmpty();
    }
}
