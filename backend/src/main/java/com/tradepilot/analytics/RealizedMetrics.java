package com.tradepilot.analytics;

import com.tradepilot.enums.OutcomeType;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Collection;

/** Saved amounts in USD. Losses are signed. Combine sums and counts before dividing. */
public record RealizedMetrics(long rows, long wins, long losses, long flat,
                              BigDecimal gains, BigDecimal lossesUsd) {
    public static RealizedMetrics from(Collection<BigDecimal> amounts) {
        long wins = 0, losses = 0, flat = 0;
        BigDecimal gains = BigDecimal.ZERO, negatives = BigDecimal.ZERO;
        for (BigDecimal amount : amounts) {
            if (amount == null) continue;
            if (amount.signum() > 0) {
                wins++;
                gains = gains.add(amount);
            } else if (amount.signum() < 0) {
                losses++;
                negatives = negatives.add(amount);
            } else flat++;
        }
        return new RealizedMetrics(amounts.size(), wins, losses, flat, gains, negatives);
    }

    public static OutcomeType outcome(BigDecimal amount) {
        if (amount == null) return null;
        return amount.signum() > 0 ? OutcomeType.WIN : amount.signum() < 0 ? OutcomeType.LOSS : OutcomeType.BE;
    }

    public RealizedMetrics plus(RealizedMetrics other) {
        return new RealizedMetrics(rows + other.rows, wins + other.wins, losses + other.losses,
                flat + other.flat, gains.add(other.gains), lossesUsd.add(other.lossesUsd));
    }

    public long priced() { return wins + losses + flat; }
    public BigDecimal total() { return gains.add(lossesUsd); }
    public BigDecimal rate() { return divide(BigDecimal.valueOf(wins).movePointRight(2), priced()); }
    public BigDecimal averageWinner() { return divide(gains, wins); }
    public BigDecimal averageLoser() { return divide(lossesUsd, losses); }
    public BigDecimal expectancy() { return divide(total(), priced()); }
    public BigDecimal factor() {
        return lossesUsd.signum() == 0 ? null : gains.divide(lossesUsd.abs(), 2, RoundingMode.HALF_UP);
    }

    private static BigDecimal divide(BigDecimal numerator, long count) {
        return count == 0 ? null : numerator.divide(BigDecimal.valueOf(count), 2, RoundingMode.HALF_UP);
    }
}
