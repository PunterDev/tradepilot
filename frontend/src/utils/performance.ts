import { amountCents } from "./financial";
export { financial } from "./financial";
import { calculateBestStreak, type DailyPnl } from "./dashboardUtils";

export const periods = {
  history: "All time", today: "Today", previous: "Previous trading day",
  week: "Week to date", month: "Month to date", priorMonth: "Previous month",
  latest: "Latest trading day",
};
export type Period = keyof typeof periods;

const market = new Intl.DateTimeFormat("sv-SE", { timeZone: "America/New_York" });
export function marketDate(at = new Date()) {
  return market.format(at);
}

// Saved dates are calendar keys, not browser-local instants.
function shift(date: string, days: number) {
  const d = new Date(date + "T00:00:00Z");
  d.setUTCDate(d.getUTCDate() + days);
  return d.toISOString().slice(0, 10);
}

export function monday(date: string) {
  return shift(date, -((new Date(date + "T00:00:00Z").getUTCDay() + 6) % 7));
}

export function latestDay(days: DailyPnl[], through: string) {
  return days.reduce<DailyPnl | undefined>((last, day) =>
    day.tradeCount > 0 && day.date <= through && (!last || day.date > last.date) ? day : last, undefined);
}

export function periodDays(days: DailyPnl[], period: Period, today: string) {
  if (period === "history") return days;
  if (period === "latest" || period === "previous") {
    const last = latestDay(days, period === "previous" ? shift(today, -1) : today);
    return last ? [last] : [];
  }
  const first = today.slice(0, 7) + "-01";
  if (period === "priorMonth") {
    const month = shift(first, -1).slice(0, 7);
    return days.filter(day => day.date.startsWith(month));
  }
  const start = period === "week" ? monday(today) : period === "month" ? first : today;
  return days.filter(day => day.date >= start && day.date <= today);
}

// Final division only. Round half cents away from zero.
function rounded(n: number, d: number) {
  if (!d || !Number.isSafeInteger(n) || !Number.isSafeInteger(d)) return null;
  const cents = Number((BigInt(Math.abs(n)) + BigInt(d) / 2n) / BigInt(d));
  return cents === 0 ? 0 : Math.sign(n) * cents / 100;
}

// Inputs are accumulated cents. Scaling a safe integer by 100 in Number
// arithmetic can destroy precision even for a ratio of exactly one.
function profitFactor(gains: number, losses: number) {
  if (losses <= 0 || !Number.isSafeInteger(gains) || !Number.isSafeInteger(losses)) return null;
  const divisor = BigInt(losses);
  const hundredths = (BigInt(gains) * 100n + divisor / 2n) / divisor;
  const decimal = `${hundredths / 100n}.${String(hundredths % 100n).padStart(2, "0")}`;
  const n = Number(decimal);
  return n.toFixed(2) === decimal ? n : decimal;
}

export function winPercent(wins: number, priced: number) {
  return rounded(wins * 10000, priced);
}

export function summarizeDays(source: DailyPnl[]) {
  const days = source.filter(d => d.tradeCount > 0).sort((a, b) => a.date.localeCompare(b.date));
  let wins = 0, losses = 0, flat = 0, trades = 0, cents = 0, gains = 0, negatives = 0;
  let best: DailyPnl | undefined, worst: DailyPnl | undefined;
  let known = true;
  for (const day of days) {
    trades += day.tradeCount;
    if (!Number.isFinite(day.totalPnl) || day.unpriced === day.tradeCount) continue;
    wins += day.winningTrades;
    losses += day.losingTrades;
    flat += day.breakevenTrades;
    const amount = amountCents(day.totalPnl);
    cents += amount;
    if (day.gains != null && day.negatives != null) {
      gains += amountCents(day.gains);
      negatives += amountCents(day.negatives);
    } else if (!day.losingTrades) gains += amount;
    else if (!day.winningTrades) negatives += amount;
    else known = false; // Older APIs cannot split a mixed day's total.
    if (day.unpriced) continue;
    if (!best || day.totalPnl > best.totalPnl) best = day;
    if (!worst || day.totalPnl < worst.totalPnl) worst = day;
  }
  const priced = wins + losses + flat;
  return {
    trades, wins, losses, flat, unpriced: trades - priced, best, worst,
    total: priced && Number.isSafeInteger(cents) ? cents / 100 : null,
    rate: winPercent(wins, priced),
    factor: known ? profitFactor(gains, -negatives) : null,
    averageWinner: known ? rounded(gains, wins) : null,
    averageLoser: known ? rounded(negatives, losses) : null,
    expectancy: rounded(cents, priced),
    winStreak: trades === priced ? calculateBestStreak(days, "WIN") : null,
    lossStreak: trades === priced ? calculateBestStreak(days, "LOSS") : null,
  };
}
