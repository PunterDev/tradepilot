package com.tradepilot.discipline;

import com.tradepilot.dto.ai.TradeSnapshot;
import com.tradepilot.dto.discipline.RuleViolationDto;
import org.springframework.stereotype.Component;

import java.time.*;
import java.time.format.DateTimeParseException;
import java.util.*;

@Component
public class DeterministicRuleDetector {
    public List<RuleViolationDto> detect(Long tradeId, TradeSnapshot trade, int dailyTradeCount, double dailyPnl) {
        List<RuleViolationDto> violations = new ArrayList<>();
        if (trade == null || tradeId == null) return violations;

        LocalTime entryTime = parseTime(trade.getEntryTime());

        if (entryTime != null && entryTime.isBefore(LocalTime.of(9, 45))) {
            violations.add(build(tradeId, "NO_TRADE_BEFORE_945", "System benchmark · entry before 09:45",
                    "SESSION", "MAJOR", "Recorded entry time was before the system benchmark of 09:45.", "SYSTEM"));
        }

        if (dailyTradeCount > 5) {
            violations.add(build(tradeId, "MAX_TRADES_PER_DAY", "System benchmark · trade count",
                    "DISCIPLINE", "MODERATE", "Daily trade count exceeded the system benchmark of 5 trades.", "SYSTEM"));
        }

        if (dailyPnl <= -1000) {
            violations.add(build(tradeId, "MAX_DAILY_LOSS_BREACH", "System benchmark · daily loss",
                    "RISK", "CRITICAL", "Daily PnL reached the system loss benchmark of $1,000.", "SYSTEM"));
        }

        return violations;
    }

    private RuleViolationDto build(Long tradeId, String code, String title, String category, String severity, String reason, String source) {
        return RuleViolationDto.builder()
                .tradeId(tradeId)
                .ruleCode(code)
                .ruleTitle(title)
                .category(category)
                .severity(severity)
                .reason(reason)
                .source(source)
                .build();
    }

    private LocalTime parseTime(String value) {
        if (value == null || value.isBlank()) return null;
        try {
            return OffsetDateTime.parse(value).toLocalTime();
        } catch (DateTimeParseException ignored) {
        }
        try {
            return LocalDateTime.parse(value).toLocalTime();
        } catch (DateTimeParseException ignored) {
        }
        try {
            return LocalTime.parse(value);
        } catch (DateTimeParseException ignored) {
        }
        return null;
    }
}
