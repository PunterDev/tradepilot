import { describe, expect, it } from "vitest";
import { drawdown, expectancy, InputError, positionSize, profitLoss, riskReward } from "./calculations";
import { instruments, type SymbolCode } from "./instruments";

const size = { symbol: "NQ", method: "fixed", risk: 200, distance: 5, unit: "points" } as const;
const trade = { symbol: "NQ", direction: "long", entry: 20000, exit: 20010, contracts: 2 } as const;
const setup = { ...trade, entry: 100, stop: 95, target: 115, contracts: 1 };
const rules = { model: "static", start: 50000, current: 51200, maximum: 2000, proposed: 300 } as const;

describe("outright contracts", () => {
  it.each([
    ["ES", 50, .25, 12.5], ["MES", 5, .25, 1.25], ["NQ", 20, .25, 5], ["MNQ", 2, .25, .5],
    ["YM", 5, 1, 5], ["MYM", .5, 1, .5], ["RTY", 50, .1, 5], ["M2K", 5, .1, .5],
    ["CL", 1000, .01, 10], ["MCL", 100, .01, 1], ["GC", 100, .1, 10], ["MGC", 10, .1, 1],
  ] as const)("%s pays one tick on a one-tick move", (symbol, pointValue, tickSize, tickValue) => {
    expect(instruments[symbol]).toMatchObject({ pointValue, tickSize, tickValue });
    expect(pointValue * tickSize).toBe(tickValue);
    expect(profitLoss({ ...trade, symbol: symbol as SymbolCode, contracts: 1, entry: 100, exit: 100 + tickSize }).gross).toBe(tickValue);
  });
});

describe("position sizing", () => {
  it("uses whole contracts, points and ticks", () => {
    expect(positionSize(size)).toMatchObject({ contracts: 2, perContract: 100, total: 200, remaining: 0, stopTicks: 20 });
    expect(positionSize({ ...size, unit: "ticks", distance: 20 })).toEqual(positionSize(size));
    expect(positionSize({ ...size, risk: 199.99 })).toMatchObject({ contracts: 1, remaining: 99.99 });
    expect(positionSize({ ...size, risk: 0 }).contracts).toBe(0);
    expect(positionSize({ ...size, commission: 101 }).contracts).toBe(0);
  });
  it("does not lose an exact multiple to floating point division", () => {
    expect(positionSize({ ...size, symbol: "MNQ", risk: 3.3, distance: .5, commission: .1 }))
      .toMatchObject({ contracts: 3, total: 3.3, remaining: 0 });
  });
  it("floors fractional cents and reports actual account risk", () => {
    expect(positionSize({ ...size, method: "percent", balance: 20000.99, risk: 1, commission: 1 }))
      .toMatchObject({ budget: 200, contracts: 1, total: 101, remaining: 99 });
    expect(positionSize({ ...size, balance: 10000 }).accountRisk).toBe(2);
  });
  it.each([{ distance: 0 }, { distance: .2 }, { risk: NaN }, { commission: -.01 }, { commission: .001 },
    { method: "percent" }, { balance: 0 }, { unit: "ticks", distance: 1.1 }, { method: "percent", balance: 10, risk: 101 }] as const)
    ("rejects invalid values %o", change => expect(() => positionSize({ ...size, ...change })).toThrow(InputError));
});

describe("direction and costs", () => {
  it("handles long, short, flat and negative results", () => {
    expect(profitLoss(trade)).toEqual({ gross: 400, net: 400, ticks: 40, points: 10, commissions: 0 });
    expect(profitLoss({ ...trade, direction: "short", commission: 2.25 }))
      .toEqual({ gross: -400, net: -404.5, ticks: -40, points: -10, commissions: 4.5 });
    expect(profitLoss({ ...trade, direction: "short", exit: 20000, commission: 1 }).net).toBe(-2);
    expect(profitLoss({ ...trade, direction: "short", symbol: "MCL", entry: 70.11, exit: 70.08 }))
      .toMatchObject({ points: .03, ticks: 3, net: 6 });
  });
  it("separates gross and net risk and reward", () => {
    expect(riskReward(setup)).toMatchObject({ risk: 100, reward: 300, ratio: 3, breakEven: 25, netRatio: 3 });
    const short = riskReward({ ...setup, direction: "short", stop: 105, target: 85, commission: 4 });
    expect(short).toMatchObject({ netRisk: 104, netReward: 296, netRatio: 296 / 104, netBreakEven: 26 });
    expect(riskReward({ ...setup, commission: 301 }).netBreakEven).toBeGreaterThan(100);
  });
  it.each([{ stop: 100 }, { target: 90 }, { direction: "short" }, { contracts: 1.5 }, { contracts: 0 },
    { entry: Infinity }, { target: NaN }, { stop: 90.03 }, { contracts: 1e9, target: 1e9 }] as const)
    ("rejects bad trades %o", change => expect(() => riskReward({ ...setup, ...change })).toThrow(InputError));
});

describe("drawdown", () => {
  it("distinguishes static, closing and intraday high-water marks", () => {
    expect(drawdown({ ...rules, high: 52000 })).toMatchObject({ threshold: 48000, buffer: 3200 });
    expect(drawdown({ ...rules, model: "eod", high: 52000 }))
      .toEqual({ threshold: 50000, buffer: 1200, after: 900, consumed: 25, atLimit: false });
    expect(drawdown({ ...rules, model: "intraday", high: 53500, cap: 50500, equity: 50700 }))
      .toMatchObject({ threshold: 50500, buffer: 200, after: -100, consumed: 150, atLimit: true });
  });
  it("handles zero buffer, equality, existing breaches and zero risk", () => {
    expect(drawdown({ ...rules, current: 48000 })).toMatchObject({ consumed: null, atLimit: true, after: -300 });
    expect(drawdown({ ...rules, current: 48300 }).atLimit).toBe(true);
    expect(drawdown({ ...rules, current: 47900 }).buffer).toBe(-100);
    expect(drawdown({ ...rules, proposed: 0 }).consumed).toBe(0);
  });
  it("rejects missing or impossible marks and nonfinite inputs", () => {
    expect(() => drawdown({ ...rules, model: "eod" })).toThrow(InputError);
    expect(() => drawdown({ ...rules, model: "intraday", high: 50500 })).toThrow(InputError);
    expect(() => drawdown({ ...rules, current: NaN })).toThrow(InputError);
  });
});

describe("expectancy", () => {
  it("projects net and reports gross profit factor", () => {
    expect(expectancy(50, 300, 150, 2.5, 40)).toMatchObject({ grossExpectancy: 75, netExpectancy: 72.5, monthlyExpectancy: 2900, profitFactor: 2 });
    expect(expectancy(50, 300, 150).netExpectancy).toBe(75);
    expect(expectancy(25, 300, 100).netExpectancy).toBe(0);
  });
  it("handles both endpoints without division by zero", () => {
    expect(expectancy(0, 300, 150)).toMatchObject({ netExpectancy: -150, profitFactor: 0 });
    expect(expectancy(100, 300, 150)).toMatchObject({ netExpectancy: 300, profitFactor: null });
  });
  it("rejects bad probabilities, zero loss and fractional trade counts", () => {
    for (const rate of [-1, 101, Infinity, NaN]) expect(() => expectancy(rate, 300, 150)).toThrow(InputError);
    expect(() => expectancy(50, 300, 0)).toThrow(InputError);
    expect(() => expectancy(50, 300, 150, 0, 1.5)).toThrow(InputError);
  });
});

describe("reference trade plans", () => {
  it.each([["MNQ", 10, 10], ["ES", 2, 2], ["MES", 4, 10]] as const)(
    "sizes %s with a 200 USD budget", (symbol, distance, contracts) => {
      expect(positionSize({ ...size, symbol, distance })).toMatchObject({ contracts, total: 200 });
    });
  it.each(["long", "short"] as const)("computes NQ risk and reward going %s", direction => {
    const sign = direction === "long" ? 1 : -1;
    expect(riskReward({ ...trade, contracts: 1, direction, stop: 20000 - sign * 10, target: 20000 + sign * 20 }))
      .toMatchObject({ risk: 200, reward: 400, ratio: 2 });
  });
});
