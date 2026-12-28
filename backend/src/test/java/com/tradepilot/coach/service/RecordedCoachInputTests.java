package com.tradepilot.coach.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tradepilot.coach.entity.CoachSnapshotType;
import com.tradepilot.config.OpenAiProperties;
import com.tradepilot.entity.Trade;
import com.tradepilot.observability.ObservabilityService;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class RecordedCoachInputTests {
    private final LocalDate date = LocalDate.of(2026, 12, 7);
    private final CoachAnalyticsAggregator analytics = new CoachAnalyticsAggregator(null);

    private Trade trade(String side, Integer dollars) {
        return Trade.builder().side(side).tradeDate(date).symbol("NQ").quantity(1)
                .pnlAmount(dollars == null ? null : BigDecimal.valueOf(dollars)).build();
    }

    @Test
    void requestIncludesOnlyMeasuredResultsForEachDirection() throws Exception {
        var mapper = new ObjectMapper().findAndRegisterModules();
        var props = mock(OpenAiProperties.class);
        when(props.getApiKey()).thenReturn("synthetic");
        when(props.getModel()).thenReturn("synthetic");
        record Case(List<Trade> trades, Integer longs, Integer shorts, int missing) {}
        for (var type : CoachSnapshotType.values()) {
            for (var sample : List.of(
                    new Case(List.of(trade("LONG", null)), null, null, 1),
                    new Case(List.of(trade("SHORT", null)), null, null, 1),
                    new Case(List.of(trade("LONG", 0)), 0, null, 0),
                    new Case(List.of(trade("SHORT", 0)), null, 0, 0),
                    new Case(List.of(trade("SHORT", -1), trade("LONG", 3)), 3, -1, 0),
                    new Case(List.of(trade("LONG", null), trade("SHORT", -5)), null, -5, 1),
                    new Case(List.of(trade("LONG", 7), trade("LONG", null), trade("SHORT", null)), 7, null, 2))) {
                var summary = analytics.summarize(sample.trades(), type, date, false);
                var client = new RestTemplate();
                var server = MockRestServiceServer.bindTo(client).build();
                server.expect(request -> {
                    var body = mapper.readTree(((MockClientHttpRequest) request).getBodyAsBytes());
                    String prompt = body.at("/messages/1/content").asText();
                    var facts = mapper.readTree(prompt.substring(prompt.indexOf("Analytics JSON:") + 15,
                            prompt.indexOf("Deterministic behavioral evidence")));
                    assertThat(facts.get("longPnl")).isEqualTo(mapper.valueToTree(sample.longs()));
                    assertThat(facts.get("shortPnl")).isEqualTo(mapper.valueToTree(sample.shorts()));
                    assertThat(facts.get("unpricedTrades").asInt()).isEqualTo(sample.missing());
                    for (String side : List.of("long", "short")) {
                        var rows = sample.trades().stream().filter(t -> side.equalsIgnoreCase(t.getSide())).toList();
                        assertThat(facts.get(side + "TradeCount").asInt()).isEqualTo(rows.size());
                        assertThat(facts.get(side + "PricedTrades").asLong())
                                .isEqualTo(rows.stream().filter(t -> t.getPnlAmount() != null).count());
                    }
                    assertThat(facts.get("executionScoreAverage").isNull()).isTrue();
                    assertThat(facts.get("warnings").toString()).doesNotContain("score was weak");
                    if (sample.missing() == sample.trades().size()) {
                        assertThat(facts.get("netPnl").isNull()).isTrue();
                        assertThat(facts.get("setupDirectionReview").asText()).doesNotContain("breakeven");
                    }
                }).andRespond(withSuccess("""
                        {"choices":[{"finish_reason":"stop","message":{"content":%s}}]}
                        """.formatted(mapper.writeValueAsString(mapper.writeValueAsString(java.util.Map.of(
                                "headline", "Risk", "emotionalPattern", "Steady", "bestBehavior", "Order size",
                                "biggestMistake", "Late exit", "bestSetup", "ORB", "avoidNextSession", "Chasing",
                                "nextSessionFocus", "Plan", "riskNote", "Set a stop", "disciplineNote", "Review",
                                "oneRuleForNextSession", "Set a loss limit")))), MediaType.APPLICATION_JSON));
                new CoachAiGeneratorService(client, mapper, props, new CoachAiPromptBuilder(mapper),
                        mock(ObservabilityService.class)).generate(type, summary, 1L);
                server.verify();
            }
            var empty = analytics.summarize(List.of(), type, date, false);
            assertThat(empty.getTotalTrades()).isZero();
            assertThat(empty.getNetPnl()).isNull();
            assertThat(empty.getLongPnl()).isNull();
            assertThat(empty.getShortPnl()).isNull();
        }
    }
}
