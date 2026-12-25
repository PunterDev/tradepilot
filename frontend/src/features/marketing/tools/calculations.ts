import { factorText } from "./performance";
import { instruments, type SymbolCode } from "./instruments";

export class InputError extends Error {
  constructor(public field: string, message: string) { super(message); }
}

// Work in hundredths of a point and integer cents, including when dividing a budget.
function hundredths(value: number, field: string, min = 0) {
  if (!Number.isFinite(value) || value < min || value > 1e9 || Number(value.toFixed(2)) !== value)
    throw new InputError(field, `Use a number from ${min} to 1 billion with up to two decimal places.`);
  return Math.round(value * 100);
}

function whole(value: number, field: string) {
  if (!Number.isInteger(value) || value < 1 || value > 1e9)
    throw new InputError(field, "Enter a positive whole number up to 1 billion.");
  return value;
}

function dollars(cents: number) {
  if (!Number.isSafeInteger(cents)) throw new InputError("contracts", "This position is too large to calculate accurately.");
  return cents / 100;
}

function ticks(symbol: SymbolCode, value: number, field: string) {
  const { tickSize } = instruments[symbol];
  const count = hundredths(value, field, 0.01) / Math.round(tickSize * 100);
  if (!Number.isInteger(count)) throw new InputError(field, `Use increments of ${tickSize} points for ${symbol}.`);
  return count;
}

interface ContractInput { symbol: SymbolCode; commission?: number }

export function positionSize({ symbol, balance, method, risk, distance, unit, commission = 0 }: ContractInput & {
  balance?: number; method: "fixed" | "percent"; risk: number; distance: number; unit: "points" | "ticks";
}) {
  const account = balance === undefined ? undefined : hundredths(balance, "balance", 0.01);
  let budget = hundredths(risk, "risk");
  if (method === "percent") {
    if (!account) throw new InputError("balance", "Enter your balance to use percentage risk.");
    if (risk > 100) throw new InputError("risk", "Risk cannot exceed 100% of the balance.");
    // A fractional cent cannot fund additional risk.
    budget = Math.floor(account * budget / 10000);
  }
  const stopTicks = unit === "ticks" ? whole(distance, "distance") : ticks(symbol, distance, "distance");
  const perContract = stopTicks * (instruments[symbol].tickValue * 100) + hundredths(commission, "commission");
  const contracts = Math.floor(budget / perContract);
  const total = contracts * perContract;
  return { contracts, perContract: dollars(perContract), total: dollars(total), remaining: dollars(budget - total),
    stopTicks, stopPoints: stopTicks * Math.round(instruments[symbol].tickSize * 100) / 100,
    accountRisk: account ? total * 100 / account : null, budget: dollars(budget) };
}

interface Trade extends ContractInput { direction: "long" | "short"; entry: number; contracts: number }

function tradeTerms({ symbol, entry, direction, contracts, commission = 0 }: Trade) {
  const quantity = whole(contracts, "contracts");
  return {
    entryTicks: ticks(symbol, entry, "entry"),
    sign: direction === "long" ? 1 : -1,
    value: instruments[symbol].tickValue * 100 * quantity,
    tickSize: Math.round(instruments[symbol].tickSize * 100),
    fees: hundredths(commission, "commission") * quantity,
  };
}

export function profitLoss(input: Trade & { exit: number }) {
  const { entryTicks, sign, value, tickSize, fees } = tradeTerms(input);
  const move = (ticks(input.symbol, input.exit, "exit") - entryTicks) * sign || 0;
  const gross = move * value;
  return { points: move * tickSize / 100, ticks: move, gross: dollars(gross), commissions: dollars(fees), net: dollars(gross - fees) };
}

export function riskReward(input: Trade & { stop: number; target: number }) {
  const { entryTicks, sign, value, tickSize, fees } = tradeTerms(input);
  const loss = (entryTicks - ticks(input.symbol, input.stop, "stop")) * sign;
  const gain = (ticks(input.symbol, input.target, "target") - entryTicks) * sign;
  if (loss <= 0) throw new InputError("stop", `Stop must be ${sign > 0 ? "below" : "above"} entry for a ${input.direction} trade.`);
  if (gain <= 0) throw new InputError("target", `Target must be ${sign > 0 ? "above" : "below"} entry for a ${input.direction} trade.`);
  const risk = loss * value;
  const reward = gain * value;
  return { riskPoints: loss * tickSize / 100, rewardPoints: gain * tickSize / 100,
    risk: dollars(risk), reward: dollars(reward), netRisk: dollars(risk + fees), netReward: dollars(reward - fees),
    ratio: gain / loss, netRatio: (reward - fees) / (risk + fees),
    breakEven: 100 * loss / (loss + gain), netBreakEven: 100 * (risk + fees) / (risk + reward) };
}

export function drawdown({ start, current, equity, maximum, model, high, cap, proposed }: {
  start: number; current: number; equity?: number; maximum: number; model: "static" | "eod" | "intraday";
  high?: number; cap?: number; proposed: number;
}) {
  const initial = hundredths(start, "start", 0.01);
  const balance = hundredths(current, "current");
  const basis = equity === undefined ? balance : hundredths(equity, "equity");
  const limit = hundredths(maximum, "maximum", 0.01);
  const risk = hundredths(proposed, "proposed");
  let threshold = initial - limit;
  if (model !== "static") {
    if (high === undefined) throw new InputError("high", "Enter the high-water mark.");
    const peak = hundredths(high, "high");
    if (peak < initial || (model === "intraday" && peak < basis))
      throw new InputError("high", "The peak must include the starting balance and any higher live value for intraday trailing.");
    threshold = peak - limit;
    if (cap !== undefined) {
      const ceiling = hundredths(cap, "cap");
      if (ceiling < initial - limit) throw new InputError("cap", "The threshold cap cannot lower the initial threshold.");
      threshold = Math.min(threshold, ceiling);
    }
  }
  const buffer = basis - threshold;
  return { threshold: dollars(threshold), buffer: dollars(buffer), after: dollars(buffer - risk),
    consumed: buffer > 0 ? risk * 100 / buffer : null, atLimit: buffer <= risk };
}

export function expectancy(winRate: number, win: number, loss: number, cost = 0, trades: number | null = null) {
  const rate = hundredths(winRate, "winRate");
  if (rate > 10000) throw new InputError("winRate", "Win rate cannot exceed 100%.");
  const gains = rate * hundredths(win, "avgWin");
  const losses = (10000 - rate) * hundredths(loss, "avgLoss", 0.01);
  const grossExpectancy = (gains - losses) / 1e6;
  const netMillionths = gains - losses - hundredths(cost, "fees") * 10000;
  const netExpectancy = netMillionths / 1e6;
  const monthlyExpectancy = trades === null ? null
    : Number(BigInt(netMillionths) * BigInt(whole(trades, "trades"))) / 1e6;
  if (monthlyExpectancy !== null && Math.abs(monthlyExpectancy) > Number.MAX_SAFE_INTEGER / 100)
    throw new InputError("trades", "Reduce the number of trades for an accurate projection.");
  return { grossExpectancy, netExpectancy, monthlyExpectancy, profitFactor: losses ? gains / losses : null, profitFactorText: factorText(gains, losses),
    rewardToRisk: win / loss, breakevenWinRate: 100 * loss / (win + loss), netBreakeven: 100 * (loss + cost) / (win + loss) };
}
