import type { CalendarSummaryItem } from "./analyticsApi";
import type { TradeDetailTrade } from "./tradeDetailApi";
import { api } from "./axios";
import type { PageParams, PagedResponse } from "./pagination";

export type TradeImportFormat = "TRADOVATE" | "TOPSTEP";

export type TradeImportPreviewTrade = {
  symbol: string;
  side: string;
  tradeDate: string;
  entryTime: string;
  exitTime: string;
  quantity: number;
  entryPrice: number | string;
  exitPrice: number | string;
  pnlAmount: number | string;
  originalBrokerSymbol: string | null;
  contractSymbol: string | null;
  externalTradeKey: string;
  sourceExecutionIds: string[];
  duplicate: boolean;
};

export type TradeImportPreviewResponse = {
  detectedFormat: TradeImportFormat;
  sourceAccountNames: string[];
  totalRows: number;
  filledRows: number;
  cancelledRowsIgnored: number;
  invalidRows: number;
  completedTrades: number;
  duplicateTrades: number;
  repeatedTrades?: number;
  incompletePositions: number;
  warnings: string[];
  trades: TradeImportPreviewTrade[];
};

export type TradeImportSaveResponse = {
  preview: TradeImportPreviewResponse;
  savedTrades: any[];
  savedCount: number;
  importId: number | null;
};

export async function getTrades(params: PageParams = {}) {
  const res = await api.get("/trades", { params: { size: 25, ...params } });
  return res.data;
}

export async function getDayTrades(accountId: number | undefined, date: string, page: number, revision?: string) {
  const size = 100;
  const { data: snapshot } = await api.get<{
    accountId: number | null; date: string; revision: string; quantity: number;
    trades: PagedResponse<TradeDetailTrade>; month: CalendarSummaryItem[];
  }>("/trades/calendar-day", { params: { accountId, date, page, revision } });
  const { trades: data, month, quantity } = snapshot;
  const day = month.find(item => item.date === date);
  if (snapshot.accountId !== (accountId ?? null) || snapshot.date !== date ||
      !/^[0-9a-f]{64}$/.test(snapshot.revision) || (revision && revision !== snapshot.revision) ||
      (page > 0 && !revision) || !Number.isSafeInteger(quantity) ||
      new Set(month.map(item => item.date)).size !== month.length ||
      month.some(item => !item.date.startsWith(date.slice(0, 8)) || !Number.isFinite(Number(item.netPnl)) ||
        (item.totalR != null && !Number.isFinite(Number(item.totalR))) ||
        (item.netPnl == null && !(item.netPnl === null && item.tradeCount > 0 && item.unpricedTrades === item.tradeCount)) ||
        ![item.winningTrades, item.losingTrades, item.breakevenTrades, item.tradeCount]
          .every(n => Number.isSafeInteger(n) && n >= 0) ||
        !Number.isSafeInteger(item.unpricedTrades ?? 0) || (item.unpricedTrades ?? 0) < 0 ||
        item.winningTrades + item.losingTrades + item.breakevenTrades + (item.unpricedTrades ?? 0) !== item.tradeCount) ||
      (day?.tradeCount ?? 0) !== data.totalElements || data.page !== page || data.size !== size || !Number.isSafeInteger(data.totalElements) ||
      data.totalElements < 0 || data.totalPages !== Math.ceil(data.totalElements / size) ||
      data.content.length !== Math.min(size, data.totalElements - page * size) ||
      new Set(data.content.map(row => row.id)).size !== data.content.length ||
      data.content.some(row => !Number.isSafeInteger(row.id) || row.tradeDate !== date ||
        (accountId !== undefined && row.accountId !== accountId))) {
    throw new Error("Incomplete or mismatched calendar data");
  }
  return { ...data, month, quantity, revision: snapshot.revision };
}

export async function getTradesByAccount(accountId: number, params: PageParams = {}) {
  const res = await api.get<PagedResponse<any>>("/trades", {
    params: {
      accountId,
      page: 0,
      size: 100,
      sortBy: "tradeDate",
      sortDir: "asc",
      ...params,
    },
  });

  return res.data.content;
}

export async function getAllTrades(params: PageParams = {}) {
  const res = await api.get<PagedResponse<any>>("/trades", {
    params: {
      page: 0,
      size: 100,
      sortBy: "tradeDate",
      sortDir: "asc",
      ...params,
    },
  });

  return res.data.content;
}

export async function previewCsvImport(accountId: number, file: File) {
  const formData = new FormData();
  formData.append("file", file);
  const res = await api.post<TradeImportPreviewResponse>("/trades/import/preview", formData, {
    params: { accountId },
    headers: { "Content-Type": "multipart/form-data" },
  });
  return res.data;
}

export async function saveCsvImport(accountId: number, file: File) {
  const formData = new FormData();
  formData.append("file", file);
  const res = await api.post<TradeImportSaveResponse>("/trades/import/csv", formData, {
    params: { accountId },
    headers: { "Content-Type": "multipart/form-data" },
  });
  return res.data;
}
