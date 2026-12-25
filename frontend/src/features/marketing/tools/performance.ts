import Decimal from "decimal.js-light";

const Amount = Decimal.clone({ precision: 80 });
const whole = new Intl.NumberFormat("en-US", { style: "currency", currency: "USD", maximumFractionDigits: 0 });
const cents = new Intl.NumberFormat("en-US", { style: "currency", currency: "USD" });

export function formatMoney(value: number, showCents = false, signed = true) {
  if (!Number.isFinite(value)) return "N/A";
  const sign = value < 0 ? "-" : signed && value > 0 ? "+" : "";
  const magnitude = Math.abs(value);
  if (magnitude > 0 && magnitude < 0.005) return sign + "<$0.01";
  const formatter = showCents || !Number.isInteger(magnitude) ? cents : whole;
  return sign + formatter.format(magnitude);
}

export function formatMoneyWithCents(value: number) {
  return formatMoney(value, true);
}

export function formatGap(value: number) {
  return formatMoney(value, false, false);
}

export function recordedTotal(wins: number, losses: number) {
  return new Amount(wins).minus(losses).toNumber();
}

type Group = { netPnl: number; trades: number };

// Equivalent to sum((reference expectancy - group expectancy) * group trades).
// Subtract before division to keep equal or offsetting groups exactly neutral.
export function performanceGap(reference: Group, ...groups: Group[]) {
  const numerator = groups.reduce((sum, group) =>
    sum.plus(new Amount(reference.netPnl).times(group.trades))
      .minus(new Amount(group.netPnl).times(reference.trades)), new Amount(0));
  return numerator.div(reference.trades).toNumber();
}

export function factorText(gains: number, losses: number) {
  if (!losses) return "N/A";
  const factor = new Amount(gains).div(losses);
  const rounded = factor.toFixed(2, Decimal.ROUND_HALF_UP);
  return gains && rounded === "0.00" ? "<0.01" : rounded;
}
