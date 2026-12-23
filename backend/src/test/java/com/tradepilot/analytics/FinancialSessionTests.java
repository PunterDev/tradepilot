package com.tradepilot.analytics;

import java.time.LocalDateTime;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class FinancialSessionTests {
    @Test
    void offsetAndChicagoRowsUseNewYorkWindows() {
        for (String symbol : new String[]{"NQ", "MNQ", "ES", "MES"}) {
            var entry = LocalDateTime.parse("2026-07-15T08:35");
            String key = "TOPSTEP|1|A|" + symbol + "|SHORT|2026-07-15T08:35-05:00|exit|1|ids";
            assertThat(TradeAnalyticsService.marketEntry(entry, key)).hasToString("09:35");
            assertThat(TradeAnalyticsService.marketEntry(entry, "TRADOVATE_PERFORMANCE|1")).hasToString("09:35");
            assertThat(TradeAnalyticsService.marketEntry(entry, null)).hasToString("08:35");
            assertThat(TradeAnalyticsService.marketEntry(entry, "OTHER|venue")).isNull();
            assertThat(TradeAnalyticsService.marketEntry(entry, "2|NQ|b|s|1|2|3|4")).hasToString("08:35");
            assertThat(TradeAnalyticsService.marketEntry(entry.plusHours(1), key)).isNull();
        }
    }

    @Test
    void missingAndAmbiguousTimestampsDoNotProduceInferredWindows() {
        assertThat(TradeAnalyticsService.marketEntry(null, null)).isNull();
        assertThat(TradeAnalyticsService.marketEntry(LocalDateTime.parse("2026-11-01T01:30"), null)).isNull();
        assertThat(TradeAnalyticsService.marketEntry(LocalDateTime.parse("2026-03-08T02:30"), null)).isNull();
        assertThat(TradeAnalyticsService.marketEntry(LocalDateTime.parse("2026-03-08T03:15"), "TOPSTEP|x")).isNull();
    }
}
