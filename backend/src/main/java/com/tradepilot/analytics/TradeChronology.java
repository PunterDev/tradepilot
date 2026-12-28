package com.tradepilot.analytics;

import com.tradepilot.entity.Trade;
import java.util.Comparator;
import java.util.List;

/** Evidence for attributing a decision to a previous outcome. Never fills in a missing clock. */
public final class TradeChronology {
    private TradeChronology() {}

    public static boolean completed(Trade trade) {
        return trade.getEntryTime() != null && trade.getExitTime() != null
                && trade.getExitTime().isAfter(trade.getEntryTime());
    }

    /** An unplaced entry could fall between any two attempts. */
    public static List<Trade> orderedEntries(List<Trade> trades) {
        if (trades.stream().anyMatch(t -> t.getEntryTime() == null)) return List.of();
        return trades.stream().sorted(Comparator.comparing(Trade::getEntryTime)).toList();
    }

    /** Both entries must be unique in this ordered scope. Equality is not proof of precedence. */
    public static boolean confirmedStep(List<Trade> ordered, int i) {
        if (i <= 0 || i >= ordered.size()) return false;
        Trade previous = ordered.get(i - 1);
        Trade current = ordered.get(i);
        return completed(previous) && current.getEntryTime() != null
                && previous.getExitTime().isBefore(current.getEntryTime())
                && (i == 1 || !previous.getEntryTime().equals(ordered.get(i - 2).getEntryTime()))
                && (i + 1 == ordered.size() || !current.getEntryTime().equals(ordered.get(i + 1).getEntryTime()));
    }
}
