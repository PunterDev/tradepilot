import { amountCents, decimalValue, financial, measurement, sumMeasurements } from "./financial";

export type DailyPnl = {
  date: string;
  totalPnl: number;
  totalR?: number | string | null;
  assessedTrades?: number;
  planFollowed?: number;
  measuredRiskTrades?: number;
  cumulativePnl: number;
  tradeCount: number;
  winningTrades: number;
  losingTrades: number;
  breakevenTrades: number;
  winRate: number | null;
  unpriced?: number;
  gains?: number | string | null;
  negatives?: number | string | null;
};

type DbTrade = {
  tradeDate?: string;
  exitTime?: string;
  entryTime?: string;
  pnlAmount?: number | string | null;
  pnlR?: number | string | null;
};

export function formatCurrency(value: unknown) {
  return financial(value);
}

export function formatCompactCurrency(value: unknown) {
  const n = measurement(value);
  if (n == null || Math.abs(n) < 0.01) return financial(n);
  const sign = n < 0 ? "-" : "";
  const abs = Math.abs(n);
  for (const [scale, suffix] of [[1e12, "T"], [1e9, "B"], [1e6, "M"], [1e3, "K"]] as const) {
    if (abs >= scale) return `${sign}$${(abs / scale).toFixed(2)}${suffix}`;
  }
  return `${sign}$${abs.toFixed(2)}`;
}

export function getMonthCalendarDays(year: number, month: number) {
  const firstDay = new Date(year, month, 1);
  const startDay = firstDay.getDay();
  const daysInMonth = new Date(year, month + 1, 0).getDate();

  const days: Array<{ date: string; dayNumber: number | null }> = [];

  for (let i = 0; i < startDay; i++) {
    days.push({ date: "", dayNumber: null });
  }

  for (let day = 1; day <= daysInMonth; day++) {
    const date = `${year}-${String(month + 1).padStart(2, "0")}-${String(day).padStart(2, "0")}`;
    days.push({ date, dayNumber: day });
  }

  return days;
}

export function getDefaultCalendarMonth(dailyPnl: DailyPnl[]) {
  if (dailyPnl.length > 0) {
    const [year, month] = dailyPnl[dailyPnl.length - 1].date
      .split("-")
      .map(Number);
    return { year, month: month - 1 };
  }

  const now = new Date();
  return { year: now.getFullYear(), month: now.getMonth() };
}

export function getTradeDate(timestamp: unknown): string {
  if (!timestamp) return "Unknown";

  const value =
    timestamp instanceof Date ? timestamp.toISOString() : String(timestamp);

  if (/^\d{4}-\d{2}-\d{2}/.test(value)) {
    return value.slice(0, 10);
  }

  const [datePart] = value.split(" ");
  const parts = datePart.split("/");

  if (parts.length !== 3) return "Unknown";

  const [month, day, year] = parts;

  if (!month || !day || !year) return "Unknown";

  return `${year}-${month.padStart(2, "0")}-${day.padStart(2, "0")}`;
}

export function normalizeCalendarDate(value: unknown): string | null {
  if (!value) return null;

  if (value instanceof Date) {
    const year = value.getFullYear();
    const month = String(value.getMonth() + 1).padStart(2, "0");
    const day = String(value.getDate()).padStart(2, "0");
    return `${year}-${month}-${day}`;
  }

  const raw = String(value).trim();
  if (!raw) return null;

  const isoMatch = raw.match(/^(\d{4})-(\d{2})-(\d{2})/);
  if (isoMatch) {
    return `${isoMatch[1]}-${isoMatch[2]}-${isoMatch[3]}`;
  }

  const slashMatch = raw.match(/^(\d{1,2})\/(\d{1,2})\/(\d{4})/);
  if (slashMatch) {
    const [, month, day, year] = slashMatch;
    return `${year}-${month.padStart(2, "0")}-${day.padStart(2, "0")}`;
  }

  return null;
}

export function getTradeCalendarDate(trade: {
  tradeDate?: unknown;
  date?: unknown;
  soldTimestamp?: unknown;
  exitTime?: unknown;
  boughtTimestamp?: unknown;
  entryTime?: unknown;
}): string | null {
  return (
    normalizeCalendarDate(trade.tradeDate) ||
    normalizeCalendarDate(trade.date) ||
    normalizeCalendarDate(trade.soldTimestamp) ||
    normalizeCalendarDate(trade.exitTime) ||
    normalizeCalendarDate(trade.boughtTimestamp) ||
    normalizeCalendarDate(trade.entryTime)
  );
}

export function calculateCurrentStreak(
  dailyPnl: DailyPnl[],
  type: "WIN" | "LOSS"
): number {
  let streak = 0;

  for (let i = dailyPnl.length - 1; i >= 0; i--) {
    const day = dailyPnl[i];

    if (type === "WIN" && day.totalPnl > 0) {
      streak++;
    } else if (type === "LOSS" && day.totalPnl < 0) {
      streak++;
    } else {
      break;
    }
  }

  return streak;
}

export function calculateBestStreak(
  dailyPnl: DailyPnl[],
  type: "WIN" | "LOSS"
): number {
  let best = 0;
  let current = 0;

  dailyPnl.forEach((day) => {
    const matches = type === "WIN" ? day.totalPnl > 0 : day.totalPnl < 0;

    if (matches) {
      current++;
      best = Math.max(best, current);
    } else {
      current = 0;
    }
  });

  return best;
}

export function buildDailyPnlFromDbTrades(dbTrades: DbTrade[]): DailyPnl[] {
  const dailyMap = new Map<string, DailyPnl>();

  dbTrades.forEach((trade) => {
    const date = getTradeCalendarDate(trade);
    const amount = decimalValue(trade.pnlAmount);

    if (!date) return;

    if (!dailyMap.has(date)) {
      dailyMap.set(date, {
        date,
        totalPnl: 0,
        totalR: null,
        measuredRiskTrades: 0,
        cumulativePnl: 0,
        tradeCount: 0,
        winningTrades: 0,
        losingTrades: 0,
        breakevenTrades: 0,
        winRate: 0,
      });
    }

    const day = dailyMap.get(date)!;
    const pnlR = decimalValue(trade.pnlR);
    if (pnlR !== null) {
      day.measuredRiskTrades = (day.measuredRiskTrades ?? 0) + 1;
      day.totalR = sumMeasurements([day.totalR, pnlR]);
    }
    day.tradeCount += 1;

    if (amount === null) {
      day.unpriced = (day.unpriced ?? 0) + 1;
      return;
    }
    const pnl = Number(amount);
    day.totalPnl = (amountCents(day.totalPnl) + amountCents(amount)) / 100;
    day.gains = sumMeasurements([day.gains, pnl > 0 ? amount : 0]);
    day.negatives = sumMeasurements([day.negatives, pnl < 0 ? amount : 0]);
    if (pnl > 0) day.winningTrades += 1;
    else if (pnl < 0) day.losingTrades += 1;
    else day.breakevenTrades += 1;
  });

  let cumulativePnl = 0;

  return Array.from(dailyMap.values())
    .sort((a, b) => a.date.localeCompare(b.date))
    .map((day) => {
      const priced = day.tradeCount - (day.unpriced ?? 0);
      cumulativePnl = (Math.round(cumulativePnl * 100) + Math.round(day.totalPnl * 100)) / 100;

      return {
        ...day,
        cumulativePnl,
        winRate:
          priced > 0 ? Number(((day.winningTrades / priced) * 100).toFixed(2)) : null,
      };
    });
}

export function buildDailyPnlFromCalendarTrades(
  trades: Array<{
    tradeDate?: unknown;
    date?: unknown;
    soldTimestamp?: unknown;
    exitTime?: unknown;
    boughtTimestamp?: unknown;
    entryTime?: unknown;
    pnl?: number | string;
    pnlAmount?: number | string | null;
    pnlR?: number | string | null;
  }>
): DailyPnl[] {
  return buildDailyPnlFromDbTrades(
    trades.map((trade) => ({
      tradeDate: getTradeCalendarDate(trade) ?? undefined,
      pnlAmount: trade.pnlAmount === undefined ? trade.pnl : trade.pnlAmount,
      pnlR: trade.pnlR,
    }))
  );
}
