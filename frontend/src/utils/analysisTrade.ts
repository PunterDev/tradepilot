import type { TradeDetailTrade } from "../api/tradeDetailApi";
import type { Trade } from "../types/trade";

// LocalDateTime values have no offset. Do not let the browser timezone shift them across DST.
function wallTime(value: string) {
  return Date.parse(/[zZ]|[+-]\d\d:\d\d$/.test(value) ? value : value + "Z");
}

export function tradeDuration(trade: TradeDetailTrade) {
  if (!trade.entryTime || !trade.exitTime) return "—";
  const seconds = (wallTime(trade.exitTime) - wallTime(trade.entryTime)) / 1000;
  if (!Number.isFinite(seconds) || seconds < 0) return "—";
  return `${Math.floor(seconds / 60)}m ${Math.floor(seconds % 60)}s`;
}

// Both API views already express chronological legs, including for shorts.
export function analysisTrade(trade: TradeDetailTrade): Trade | null {
  if (!Number.isSafeInteger(trade.id) || trade.id <= 0 || !trade.symbol ||
      (trade.side !== "LONG" && trade.side !== "SHORT") ||
      !trade.quantity || trade.quantity <= 0 || !trade.entryTime || !trade.exitTime ||
      !Number.isFinite(wallTime(trade.entryTime)) || !Number.isFinite(wallTime(trade.exitTime)) ||
      wallTime(trade.exitTime) < wallTime(trade.entryTime) ||
      [trade.entryPrice, trade.exitPrice, trade.pnlAmount].some(value =>
        value == null || String(value).trim() === "" || !Number.isFinite(Number(value)))) return null;
  return {
    id: trade.id,
    accountId: trade.accountId,
    accountName: trade.accountName,
    symbol: trade.symbol,
    side: trade.side,
    pnl: Number(trade.pnlAmount),
    quantity: trade.quantity,
    entryPrice: Number(trade.entryPrice),
    exitPrice: Number(trade.exitPrice),
    entryTime: trade.entryTime,
    exitTime: trade.exitTime,
    notes: trade.notes ?? undefined,
    setup: trade.setup,
    confidence: trade.confidence ?? trade.confidenceRating ?? null,
    emotion: trade.emotion,
    session: trade.session,
    mistakeTag: trade.mistakeTag,
    pnlR: trade.pnlR == null ? null : Number(trade.pnlR),
    tradeDate: trade.tradeDate,
    psychologyNotes: trade.psychologyNotes,
    lessonLearned: trade.lessonLearned,
  };
}
