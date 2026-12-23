import { buildDailyPnlFromCalendarTrades, buildDailyPnlFromDbTrades, formatCompactCurrency } from "../utils/dashboardUtils";
import { financialTone, riskMultiple, sumMeasurements } from "../utils/financial";
import { act, renderHook, waitFor } from "@testing-library/react";
import { expect, it, vi } from "vitest";
import { api } from "../api/api";
import { getDailyCoach } from "../api/coachApi";
import type { CoachSnapshot } from "../types/coachTypes";
import { formatSessionLabel, normalizeSessionBucket } from "../utils/analyticsUtils";
import { financial, latestDay, marketDate, monday, periodDays, summarizeDays } from "../utils/performance";
import { useTradeAnalytics } from "./useTradeAnalytics";
import { useDailyCoach } from "./useDailyCoach";

vi.mock("../api/api", () => ({ api: { get: vi.fn() } }));
vi.mock("../api/coachApi", () => ({ getDailyCoach: vi.fn() }));

function day(date: string, amount: number) {
  return { date, totalPnl: amount, cumulativePnl: amount, tradeCount: 1,
    winningTrades: Number(amount > 0), losingTrades: Number(amount < 0),
    breakevenTrades: Number(amount === 0), winRate: amount > 0 ? 100 : 0 };
}
const a = [day("2026-12-05", -100), day("2026-11-30", 500), day("2027-01-02", -400),
  day("2026-12-01", 200), day("2026-12-15", 0), day("2026-12-10", 300)];
const b = [day("2026-12-08", -250), day("2026-12-02", 150)];

it("recomputes December from counts and signed amounts without adjacent months", () => {
  const december = (source: typeof a) => summarizeDays(periodDays(source, "month", "2026-12-31"));
  expect(december(a)).toMatchObject({ total: 400, wins: 2, losses: 1, flat: 1, trades: 4, rate: 50,
    factor: 5, averageWinner: 250, averageLoser: -100, expectancy: 100 });
  expect(december(b)).toMatchObject({ total: -100, wins: 1, losses: 1, trades: 2, factor: 0.6 });
  expect(december([...a, ...b])).toMatchObject({ total: 300, wins: 3, losses: 2, trades: 6,
    factor: 1.86, rate: 50, expectancy: 50, averageWinner: 216.67, averageLoser: -175 });
  expect(summarizeDays(a).total).toBe(500);
});

it("selects dated periods independently of order, future trades and stale history", () => {
  const today = "2026-12-15";
  expect(latestDay(a, today)?.date).toBe(today);
  expect(periodDays(a, "today", today)).toEqual([day(today, 0)]);
  expect(periodDays(a, "previous", today)).toEqual([day("2026-12-10", 300)]);
  expect(periodDays(a, "week", "2026-12-06")).toHaveLength(3);
  expect(periodDays(a, "priorMonth", "2027-01-02")).toHaveLength(4);
  expect(periodDays(a, "month", "2026-12-03")).toEqual([day("2026-12-01", 200)]);
  expect(periodDays(a, "month", "2027-02-01")).toEqual([]);
  expect(periodDays(a, "latest", "2027-02-01")).toEqual([day("2027-01-02", -400)]);
  expect(monday("2027-01-03")).toBe("2026-12-28");
  expect(marketDate(new Date("2024-03-01T04:59Z"))).toBe("2024-02-29");
  expect(marketDate(new Date("2026-03-09T04:00Z"))).toBe("2026-03-09");
  expect(marketDate(new Date("2026-11-02T04:59Z"))).toBe("2026-11-01");
});

it("never seeds extrema with zero and treats flats as streak breakers", () => {
  const wins = [day("2026-11-30", 2000), day("2026-12-02", 200)];
  expect(summarizeDays(wins)).toMatchObject({ worst: wins[1], best: wins[0], winStreak: 2, factor: null });
  expect(summarizeDays(periodDays(wins, "month", "2026-12-30")).total).toBe(200);
  expect(summarizeDays([day("2026-12-01", 0), ...wins]).winStreak).toBe(1);
  expect(summarizeDays([a[0], a[2]])).toMatchObject({ best: a[0], worst: a[2], lossStreak: 2, factor: 0 });
  expect(summarizeDays([])).toMatchObject({ total: null, rate: null, factor: null, expectancy: null });
  expect(summarizeDays([day("2026-12-01", -0)])).toMatchObject({ rate: 0, factor: null, flat: 1 });
  expect(financial(-0)).toBe("$0.00");
  expect(financial(null)).toBe("N/A");
  expect(financial(Infinity)).toBe("N/A");
});

it("uses intraday components rather than daily signs or a mean of rates", () => {
  const mixed = { ...day("2026-04-02", -2), tradeCount: 2, winningTrades: 1, gains: 4, negatives: -6 };
  expect(summarizeDays([mixed, day("2026-04-03", 1)])).toMatchObject({ wins: 2, rate: 66.67,
    factor: 0.83, total: -1, expectancy: -0.33, averageWinner: 2.5, averageLoser: -6 });
  expect(summarizeDays([{ ...mixed, gains: null }]).factor).toBeNull();
  expect(summarizeDays([day("2026-04-03", -0.01), day("2026-04-02", -0.02)]).averageLoser).toBe(-0.02);
  expect(summarizeDays([{ ...day("2026-04-02", 0), breakevenTrades: 0, unpriced: 1 }]))
    .toMatchObject({ rate: null, total: null, unpriced: 1, best: undefined });
});

it("distinguishes whole sessions from the legacy NY_AM heatmap key", () => {
  expect(formatSessionLabel("NY_AM")).toContain("09:30–12:30");
  expect(formatSessionLabel("NY_PM")).toContain("12:30–16:00");
  expect(formatSessionLabel("ASIA")).toContain("18:00–03:00");
  expect(formatSessionLabel("LONDON")).toContain("03:00–09:30");
  expect(formatSessionLabel(normalizeSessionBucket("NY_AM"))).toContain("09:45–11:00");
  expect(normalizeSessionBucket(null)).toBe("UNKNOWN");
});

it("scopes all four calls and ignores stale successes, failures and empty selection", async () => {
  const get = vi.mocked(api.get);
  let release!: () => void;
  const slow = new Promise<void>(resolve => { release = resolve; });
  get.mockImplementation(async (url, options) => {
    const id = (options?.params as { accountId?: number }).accountId;
    if (id === 1) await slow;
    if (id === 3 && url.endsWith("heatmap")) throw new Error("delayed service");
    return { data: [{ session: String(id ?? "all") }] };
  });
  const { result, rerender } = renderHook((id: number | "" | "ALL") => useTradeAnalytics(id), { initialProps: 1 as number | "" | "ALL" });
  rerender(2);
  await waitFor(() => expect(result.current.sessions[0]?.session).toBe("2"));
  await act(async () => { release(); await slow; });
  expect(result.current.sessions[0]?.session).toBe("2");
  rerender(3);
  await waitFor(() => expect(result.current.error).toContain("Failed"));
  expect(result.current.sessions).toEqual([]);
  rerender("ALL");
  await waitFor(() => expect(result.current.sessions[0]?.session).toBe("all"));
  rerender("");
  expect(get.mock.calls.map(call => (call[1]?.params as { accountId?: number }).accountId)).toEqual(
    [1, 2, 3, undefined].flatMap(id => Array(4).fill(id)));
  expect(result.current.sessions).toEqual([]);
});

it("rejects late daily coach results across account and date changes", async () => {
  let release!: () => void;
  const slow = new Promise<void>(resolve => { release = resolve; });
  vi.mocked(getDailyCoach).mockImplementation(async (accountId, periodStart) => {
    if (accountId === 1) await slow;
    return { accountId, periodStart, status: "COMPLETED" } as CoachSnapshot;
  });
  const { result, rerender } = renderHook(([id, date]: [number, string]) => useDailyCoach(id, date),
    { initialProps: [1, "2026-12-01"] as [number, string] });
  rerender([2, "2026-12-02"]);
  await waitFor(() => expect(result.current.data?.accountId).toBe(2));
  await act(async () => { release(); await slow; });
  expect(result.current.data?.periodStart).toBe("2026-12-02");
  rerender([0, ""]);
  expect(result.current.data).toBeNull();
});

it("preserves monetary signs, unavailable measurements and independent R", () => {
  for (const cents of [1, 10, 49, 50, 125]) {
    for (const sign of [1, -1]) {
      const n = sign * cents / 100;
      expect(formatCompactCurrency(n)).toEqual((n < 0 ? "-$" : "$") + Math.abs(n).toFixed(2));
      expect(financialTone(n)).toBe(n > 0 ? "positive" : "negative");
    }
  }
  for (const invalid of [null, undefined, " ", "bad", false, Infinity, NaN]) {
    expect(financial(invalid)).toBe("N/A");
    expect(financialTone(invalid)).toBeUndefined();
    expect(riskMultiple(invalid)).toBe("N/A");
  }
  expect(riskMultiple(0)).toBe("0.00R");
  expect(financial(-0)).toBe("$0.00");
  expect(financial(-0.001)).toBe("−<$0.01");
  const days = buildDailyPnlFromDbTrades([
    {tradeDate: "2026-12-01", pnlAmount: null, pnlR: 0},
    {tradeDate: "2026-12-02", pnlAmount: "invalid"},
    {tradeDate: "2026-12-02", pnlAmount: 0},
    {tradeDate: "2026-12-02", pnlAmount: 0.01},
  ]);
  expect(buildDailyPnlFromCalendarTrades([{ tradeDate: "2026-12-01", pnlAmount: null, pnl: 0 }])[0])
    .toMatchObject({unpriced: 1, breakevenTrades: 0, winRate: null});
  expect(days[0]).toMatchObject({winRate: null, breakevenTrades: 0, totalR: 0});
  expect(days[1]).toMatchObject({winRate: 50, breakevenTrades: 1, totalR: null});
  expect(summarizeDays(days)).toMatchObject({trades: 4, unpriced: 2, rate: 50, total: 0.01});
});

it("keeps exact profit factors without overflowing intermediate cents", () => {
  const ratio = (...pnl: number[]) => summarizeDays(buildDailyPnlFromDbTrades(
    pnl.map(pnlAmount => ({tradeDate: "2026-12-07", pnlAmount}))
  )).factor;
  expect(ratio(1e12, -1e12)).toBe(1);
  expect(ratio(1e12, -0.01)).toBe(1e14);
  expect(financial(ratio(1e12, -0.03), "ratio")).toBe("33333333333333.33");
  expect(ratio(-0.01)).toBe(0);
  expect(ratio(0, 1e12)).toBeNull();
});

it("keeps Calendar R flat across every ordering and both daily and monthly aggregation", () => {
  function check(prefix: number[], remaining: number[]) {
    if (remaining.length) {
      remaining.forEach((n, i) => check([...prefix, n], remaining.filter((_, j) => i !== j)));
      return;
    }
    const result = sumMeasurements(prefix);
    expect(result).toBe(0);
    expect(financialTone(result)).toBeUndefined();
    expect(riskMultiple(result, true)).toBe("0.00R");
    const trades = prefix.map(pnlR => ({ tradeDate: "2026-12-01", pnlR }));
    expect(buildDailyPnlFromDbTrades(trades)[0]).toMatchObject({ totalR: 0, measuredRiskTrades: 4 });
  }
  check([], [0.1, 0.2, -0.1, -0.2]);
});

it("rounds decimal R only at presentation and keeps signed small results distinct from zero", () => {
  for (const [value, label] of [["1.005", "1.01"], ["1.015", "1.02"], ["2.675", "2.68"],
    ["0.005", "0.01"], ["0.009", "0.01"]]) {
    expect(riskMultiple(value, true)).toBe("+" + label + "R");
    expect(riskMultiple(-Number(value), true)).toBe("-" + label + "R");
  }
  expect(riskMultiple(-0, true)).toBe("0.00R");
  expect(sumMeasurements([null, undefined, " ", "invalid", NaN, Infinity])).toBeNull();
  expect(riskMultiple(sumMeasurements([0.004, null, 0.004]), true)).toBe("+0.01R");
  expect(riskMultiple(sumMeasurements(["100000000000000.001", "-100000000000000"]), true)).toBe("+<0.01R");
  expect(riskMultiple(sumMeasurements([-0.004, null]), true)).toBe("−<0.01R");
  expect(riskMultiple("1.00499999999999999999")).toBe("1.00R");
  expect(financial("333333333333333.67", "ratio")).toBe("333333333333333.67");
});

it("preserves adjacent safe gross cent inputs even when JSON numbers would coincide", () => {
  for (const [gain, expected] of [["90071992547409.90", "9007199254740990.00"],
    ["90071992547409.91", "9007199254740991.00"], ["90071992547409.92", "N/A"]]) {
    const daily = buildDailyPnlFromDbTrades([gain, "-0.01"].map(pnlAmount => ({ tradeDate: "2026-12-07", pnlAmount })));
    expect(financial(summarizeDays(daily).factor, "ratio")).toBe(expected);
  }
});
