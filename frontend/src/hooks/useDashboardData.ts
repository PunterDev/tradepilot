import { measurement as toNullableNumber, decimalValue } from "../utils/financial";
import { winPercent } from "../utils/performance";
import { useLayoutEffect, useRef, useMemo, useState } from "react";
import {
  getAllTrades,
  getTradesByAccount,
  previewCsvImport,
  saveCsvImport,
  type TradeImportPreviewResponse,
} from "../api/tradeApi";
import { getDashboardStats, type DashboardStats } from "../api/statsApi";
import { getCalendarSummary, type CalendarSummaryItem } from "../api/analyticsApi";
import type { TradovateTrade } from "../utils/tradovateCsv";
import {
  buildDailyPnlFromDbTrades,
  calculateBestStreak,
  calculateCurrentStreak,
  getDefaultCalendarMonth,
  type DailyPnl,
} from "../utils/dashboardUtils";
import type { SelectedAccountId } from "../types/dashboard";

type CalendarMonth = {
  year: number;
  month: number;
};

type UseDashboardDataParams = {
  authReady: boolean;
  selectedAccountId: SelectedAccountId;
  onDefaultCalendarMonthChange: (month: CalendarMonth) => void;
  onTradesSaved?: () => void;
};

export type ImportFeedback = {
  type: "success" | "error" | "warning";
  message: string;
  details?: string[];
};

export function useDashboardData({
  authReady,
  selectedAccountId,
  onDefaultCalendarMonthChange,
  onTradesSaved,
}: UseDashboardDataParams) {
  const [fileName, setFileName] = useState("");
  type Preview = { accountId: number; file: File; data: TradeImportPreviewResponse };
  const [preview, setPreview] = useState<Preview | null>(null);
  const activeFile = useRef<File | null>(null);
  const savingTo = useRef<number | null>(null);
  const scope = useRef<SelectedAccountId>("");
  const request = useRef(0);
  const history = useRef(0);
  const importPreview = preview?.accountId === selectedAccountId ? preview.data : null;
  const parsedImportCount = importPreview?.completedTrades ?? 0;
  const [trades, setTrades] = useState<TradovateTrade[]>([]);
  const [dailyPnl, setDailyPnl] = useState<DailyPnl[]>([]);
  const [parsing, setParsing] = useState(false);
  const [saving, setSaving] = useState(false);
  const [importFeedback, setImportFeedback] = useState<ImportFeedback | null>(null);
  const [dashboardStats, setDashboardStats] = useState<DashboardStats | null>(null);
  const [historyFailed, setHistoryFailed] = useState(false);
  const [loadingStats, setLoadingStats] = useState(false);
  const [reconciliationImportId, setReconciliationImportId] = useState<number | null>(null);

  function applyDbTrades(dbTrades: any[], calendarSummary?: CalendarSummaryItem[]) {
    const mappedTrades: TradovateTrade[] = dbTrades.map((trade: any) => ({
      id: trade.id,
      accountId: trade.accountId,
      accountName: trade.accountName,
      symbol: trade.symbol,
      qty: trade.quantity,
      buyPrice: Number((trade.side === "SHORT" ? trade.exitPrice : trade.entryPrice) ?? 0),
      sellPrice: Number((trade.side === "SHORT" ? trade.entryPrice : trade.exitPrice) ?? 0),
      pnl: toNullableNumber(trade.pnlAmount),
      boughtTimestamp: (trade.side === "SHORT" ? trade.exitTime : trade.entryTime) ?? "",
      soldTimestamp: (trade.side === "SHORT" ? trade.entryTime : trade.exitTime) ?? "",
      duration: "",
      side: trade.side,
      setup: trade.setup,
      session: trade.session,
      mistakeTag: trade.mistakeTag,
      notes: trade.notes,
      psychologyNotes: trade.psychologyNotes,
      lessonLearned: trade.lessonLearned,
      pnlR: toNullableNumber(trade.pnlR),
      tradeDate: trade.tradeDate,
    }));

    const rebuiltDailyPnl = calendarSummary
      ? buildDailyPnlFromCalendarSummary(calendarSummary)
      : buildDailyPnlFromDbTrades(dbTrades);

    setTrades(mappedTrades);
    setDailyPnl(rebuiltDailyPnl);
    onDefaultCalendarMonthChange(getDefaultCalendarMonth(rebuiltDailyPnl));
  }

  async function refresh(account: SelectedAccountId) {
    if (!account) return false;
    const current = ++history.current;
    const accountId = account === "ALL" ? undefined : account;
    setLoadingStats(true);
    try {
      const [rows, calendar, stats] = await Promise.all([
        accountId ? getTradesByAccount(accountId, { sortDir: "desc" }) : getAllTrades({ sortDir: "desc" }),
        getCalendarSummary(accountId),
        getDashboardStats(accountId ? { accountId } : {}),
      ]);
      if (current !== history.current) return false;
      applyDbTrades(rows, calendar);
      setDashboardStats(stats);
      setHistoryFailed(false);
      return true;
    } catch {
      if (current === history.current) setHistoryFailed(true);
      return false;
    } finally {
      if (current === history.current) setLoadingStats(false);
    }
  }

  useLayoutEffect(() => {
    scope.current = authReady ? selectedAccountId : "";
    const previous = activeFile.current;
    activeFile.current = null;
    setPreview(null);
    setFileName("");
    setParsing(false);
    setReconciliationImportId(null);
    setTrades([]);
    setDailyPnl([]);
    setDashboardStats(null);
    setHistoryFailed(false);
    setLoadingStats(false);
    setSaving(savingTo.current !== null);
    setImportFeedback(savingTo.current ? {
      type: "warning", message: `Import in progress for account #${savingTo.current}. Check that account before importing again.`,
    } : previous ? {
      type: "warning", message: "Account changed. Preview cleared. Select the CSV again for this account.",
    } : null);
    if (scope.current) void refresh(scope.current);
    return () => {
      scope.current = "";
      ++request.current;
      ++history.current;
    };
  }, [authReady, selectedAccountId]);

  function cancelPreview() {
    if (savingTo.current || !preview || preview.file !== activeFile.current) return;
    activeFile.current = null;
    setPreview(null);
    setFileName("");
    setImportFeedback({ type: "warning", message: "Preview cancelled. No trades saved." });
  }

  async function handleCsvUpload(event: React.ChangeEvent<HTMLInputElement>) {
    const file = event.target.files?.[0];
    event.target.value = "";
    if (!file || savingTo.current || selectedAccountId !== scope.current) return;
    const id = ++request.current;
    setPreview(null);
    activeFile.current = null;
    setParsing(false);
    setFileName("");
    setReconciliationImportId(null);
    if (typeof selectedAccountId !== "number") {
      setImportFeedback({ type: "warning", message: "Select one trading account before importing CSV trades." });
      return;
    }
    if (!file.name.toLowerCase().endsWith(".csv")) {
      setImportFeedback({ type: "error", message: "Upload a CSV file exported from Tradovate or Topstep." });
      return;
    }

    const accountId = selectedAccountId;
    activeFile.current = file;
    setFileName(file.name);
    setImportFeedback(null);
    setParsing(true);
    try {
      const data = await previewCsvImport(accountId, file);
      if (request.current !== id) return;
      setPreview({ accountId, file, data });
      setImportFeedback({
        type: data.completedTrades === data.duplicateTrades ? "warning" : "success",
        message: importPreviewMessage(data),
        details: data.warnings,
      });
    } catch (error) {
      if (request.current !== id) return;
      activeFile.current = null;
      setImportFeedback({ type: "error", message: importErrorMessage(error), details: importErrorDetails(error) });
    } finally {
      if (request.current === id) setParsing(false);
    }
  }

  async function handleSaveToDatabase() {
    if (savingTo.current || !preview || !parsedImportCount || preview.file !== activeFile.current ||
        preview.accountId !== scope.current || preview.accountId !== selectedAccountId) return;
    const { accountId, file } = preview;
    const id = request.current;
    savingTo.current = accountId;
    setSaving(true);
    setImportFeedback(null);
    try {
      const saved = await saveCsvImport(accountId, file);
      if (!scope.current) return;
      activeFile.current = null;
      setFileName("");
      setPreview(null);
      const savedCount = Array.isArray(saved) ? saved.length : saved.savedCount;
      const sameView = id === request.current;
      if (sameView) setReconciliationImportId(Array.isArray(saved) ? null : saved.importId);
      const view = scope.current as SelectedAccountId;
      const current = request.current;
      const refreshed = (view !== accountId && view !== "ALL") || await refresh(view);
      if (current !== request.current) {
        if (scope.current) setImportFeedback({
          type: "warning", message: `Import completed for account #${accountId}. Check that account for saved trades.`,
        });
        return;
      }
      if (sameView) onTradesSaved?.();
      setImportFeedback({
        type: refreshed && savedCount > 0 ? "success" : "warning",
        message: !refreshed
          ? `Import completed for account #${accountId}. Refresh failed. Reload the dashboard, do not import again.`
          : savedCount === 0
            ? saved.preview?.completedTrades && !saved.preview.invalidRows && !saved.preview.incompletePositions
              ? `You're already up to date. All completed trades are already in account #${accountId}. No new trades were added.`
              : `No new trades were added to account #${accountId}. Check the export and any warnings.`
            : `Saved ${savedCount} new trade${savedCount === 1 ? "" : "s"} to account #${accountId}.`,
        details: saved.preview?.warnings,
      });
    } catch (error) {
      if (scope.current) setImportFeedback({
        type: "error",
        message: importErrorMessage(error).startsWith("Free storage limit")
          ? `Account #${accountId}. ${importErrorMessage(error)}`
          : `Could not confirm import for account #${accountId}. Check saved trades before retrying.`,
        details: importErrorDetails(error),
      });
    } finally {
      savingTo.current = null;
      if (scope.current) setSaving(false);
    }
  }

  const metrics = useMemo(() => {
    const summary = dashboardStats?.summary;
    const winningDays = dailyPnl.filter((day) => day.totalPnl > 0).length;
    const losingDays = dailyPnl.filter((day) => day.totalPnl < 0).length;
    const completeDays = dailyPnl.filter(day => !day.unpriced);
    const worstDay = completeDays.reduce(
      (worst, day) => (day.totalPnl < worst ? day.totalPnl : worst),
      completeDays[0]?.totalPnl ?? 0
    );

    return {
      totalPnl: toNullableNumber(summary?.totalPnl),
      totalTrades: summary?.totalTrades ?? 0,
      winningTrades: summary?.wins ?? 0,
      losingTrades: summary?.losses ?? 0,
      breakevenTrades: summary?.breakevens ?? 0,
      averageR: toNullableNumber(summary?.averageR),
      overallWinRate: toNullableNumber(summary?.winRate),
      winningDays,
      losingDays,
      worstDay,
      currentWinStreak: calculateCurrentStreak(dailyPnl, "WIN"),
      currentLossStreak: calculateCurrentStreak(dailyPnl, "LOSS"),
      bestWinStreak: calculateBestStreak(dailyPnl, "WIN"),
      worstLossStreak: calculateBestStreak(dailyPnl, "LOSS"),
    };
  }, [dailyPnl, dashboardStats]);

  return {
    retryHistory: () => { if (scope.current) void refresh(scope.current); },
    fileName,
    parsedImportCount,
    trades,
    dailyPnl,
    parsing,
    saving,
    dashboardStats,
    historyFailed,
    loadingStats,
    reconciliationImportId,
    importPreview,
    importFeedback,
    cancelPreview,
    handleCsvUpload,
    handleSaveToDatabase,
    metrics,
  };
}

export function buildDailyPnlFromCalendarSummary(summary: CalendarSummaryItem[]): DailyPnl[] {
  let cumulativePnl = 0;
  return summary
    .slice()
    .sort((a, b) => a.date.localeCompare(b.date))
    .map((day) => {
      const amount = toNullableNumber(day.netPnl);
      const tradeCount = Number(day.tradeCount ?? 0);
      const unpriced = amount == null ? tradeCount : day.unpricedTrades ?? 0;
      const priced = tradeCount - unpriced;
      const totalPnl = priced ? amount ?? 0 : 0; // accumulator only, winRate=null marks an unavailable day
      const winningTrades = priced ? Number(day.winningTrades ?? 0) : 0;
      cumulativePnl = (Math.round(cumulativePnl * 100) + Math.round(totalPnl * 100)) / 100;
      return {
        date: day.date,
        totalPnl,
        cumulativePnl,
        tradeCount,
        winningTrades,
        losingTrades: priced ? Number(day.losingTrades ?? 0) : 0,
        breakevenTrades: priced ? Number(day.breakevenTrades ?? 0) : 0,
        totalR: decimalValue(day.totalRExact ?? day.totalR),
        assessedTrades: day.assessedTrades,
        planFollowed: day.planFollowed,
        measuredRiskTrades: day.measuredRiskTrades,
        unpriced,
        gains: decimalValue(day.grossProfitExact ?? day.grossProfit),
        negatives: decimalValue(day.grossLossExact ?? day.grossLoss),
        winRate: winPercent(winningTrades, priced),
      };
    });
}

function importPreviewMessage(preview: TradeImportPreviewResponse): string {
  const format = preview.detectedFormat === "TOPSTEP" ? "Topstep order history" : "Tradovate trade export";
  if (preview.completedTrades > 0 && preview.completedTrades === preview.duplicateTrades) {
    return `${format} detected. All ${preview.completedTrades} completed trades already exist.`;
  }
  return `${format} detected. ${preview.completedTrades} completed trades reconstructed.`;
}

function importErrorMessage(error: any): string {
  return error?.response?.data?.message
    || error?.response?.data?.error
    || "Failed to parse CSV. Upload a supported Tradovate or Topstep export.";
}

function importErrorDetails(error: any): string[] | undefined {
  const requestId = error?.response?.data?.requestId;
  return requestId ? [`Request ID: ${requestId}`] : undefined;
}
