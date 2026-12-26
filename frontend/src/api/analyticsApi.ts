import { api } from "./api";
import type {
  BehavioralInsightDto,
  FridayOpexAnalyticsResponse,
  HeatmapCellDto,
  SessionPerformanceDto,
} from "../types/analytics";

export async function getFridayOpexAnalytics(accountId?: number, signal?: AbortSignal) {
  const res = await api.get<FridayOpexAnalyticsResponse>(
    "/analytics/friday-opex", { params: accountId == null ? {} : { accountId }, signal }
  );
  return res.data;
}

export async function getSessionAnalytics(accountId?: number, signal?: AbortSignal) {
  const res = await api.get<SessionPerformanceDto[]>(
    "/analytics/sessions", { params: accountId == null ? {} : { accountId }, signal }
  );
  return res.data;
}

export async function getHeatmapAnalytics(accountId?: number, signal?: AbortSignal) {
  const res = await api.get<HeatmapCellDto[]>(
    "/analytics/heatmap", { params: accountId == null ? {} : { accountId }, signal }
  );
  return res.data;
}

export async function getBehavioralInsights(accountId?: number, signal?: AbortSignal) {
  const res = await api.get<BehavioralInsightDto[]>(
    "/analytics/behavioral-insights", { params: accountId == null ? {} : { accountId }, signal }
  );
  return res.data;
}

export type CalendarSummaryItem = {
  date: string;
  tradeCount: number;
  netPnl: number | string | null;
  unpricedTrades?: number;
  assessedTrades?: number;
  planFollowed?: number;
  measuredRiskTrades?: number;
  grossProfit?: number | string | null;
  grossProfitExact?: string | null;
  grossLoss?: number | string | null;
  grossLossExact?: string | null;
  totalR?: number | string | null;
  totalRExact?: string | null;
  winningTrades: number;
  losingTrades: number;
  breakevenTrades: number;
};

export async function getCalendarSummary(accountId?: number) {
  const res = await api.get<CalendarSummaryItem[]>("/analytics/calendar-summary", {
    params: accountId ? { accountId } : {},
  });
  return res.data;
}
