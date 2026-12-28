import { createElement } from "react";
import TradeDetailModal from "../components/TradeDetailModal";
import { getTradeDetail, updateTradeJournal } from "../api/tradeDetailApi";
import { act, renderHook, waitFor, render, fireEvent } from "@testing-library/react";
import { beforeEach, expect, it, vi } from "vitest";
import { getAllTrades, getTradesByAccount, previewCsvImport, saveCsvImport, type TradeImportPreviewResponse } from "../api/tradeApi";
import { getCalendarSummary } from "../api/analyticsApi";
import { getDashboardStats } from "../api/statsApi";
import { getJournalByDate, saveJournal } from "../api/journalApi";
import { useDashboardData } from "./useDashboardData";
import { useDayJournal } from "./useDayJournal";
import { analysisTrade, tradeDuration } from "../utils/analysisTrade";
import type { SelectedAccountId } from "../types/dashboard";

// This standalone modal has no authenticated workspace. Journal edits remain available without a credit quote.
vi.mock("./useBillingUsage", () => ({ useBillingUsage: () => ({ usage: null }) }));
vi.mock("../api/tradeApi", () => ({
  getAllTrades: vi.fn(), getTradesByAccount: vi.fn(), previewCsvImport: vi.fn(), saveCsvImport: vi.fn(),
}));
vi.mock("../api/analyticsApi", () => ({ getCalendarSummary: vi.fn() }));
vi.mock("../api/statsApi", () => ({ getDashboardStats: vi.fn() }));
vi.mock("../api/tradeDetailApi", () => ({ getTradeDetail: vi.fn(), updateTradeJournal: vi.fn() }));
vi.mock("../api/journalApi", () => ({ getJournalByDate: vi.fn(), saveJournal: vi.fn() }));

function deferred<T>() {
  let resolve!: (result: T) => void;
  let reject!: (reason: Error) => void;
  const promise = new Promise<T>((yes, no) => { resolve = yes; reject = no; });
  return { resolve, reject, promise };
}

const date = "2026-12-02";
const row = {
  id: 101, accountId: 7, symbol: "NQ", tradeDate: date, side: "SHORT" as const, quantity: 1,
  entryTime: date + "T09:35:00", exitTime: date + "T09:40:00",
  entryPrice: 20000, exitPrice: 19990, pnlAmount: 200,
};
const preview: TradeImportPreviewResponse = {
  detectedFormat: "TRADOVATE", sourceAccountNames: [], totalRows: 1, filledRows: 1,
  cancelledRowsIgnored: 0, invalidRows: 0, completedTrades: 1, duplicateTrades: 0,
  incompletePositions: 0, warnings: [], trades: [{ ...row, contractSymbol: "NQ", externalTradeKey: "fixture",
    sourceExecutionIds: [], originalBrokerSymbol: "NQ", duplicate: false }],
};
const saved = { savedCount: 1, importId: 39, preview, savedTrades: [row] };
const file = new File(["synthetic"], "trades.csv");
const event = (csv = file) => ({ target: { files: [csv], value: "" } } as unknown as React.ChangeEvent<HTMLInputElement>);

beforeEach(() => {
  vi.resetAllMocks();
  vi.mocked(getTradesByAccount).mockImplementation(async accountId => accountId === 7 ? [row] : []);
  vi.mocked(getAllTrades).mockResolvedValue([row]);
  vi.mocked(getCalendarSummary).mockImplementation(async id => id === 7 ? [{
    date, tradeCount: 1, netPnl: 200, winningTrades: 1, losingTrades: 0, breakevenTrades: 0,
  }] : []);
  vi.mocked(getDashboardStats).mockResolvedValue({
    summary: { totalTrades: 1, totalPnl: 200, wins: 1, losses: 0, breakevens: 0, averageR: null, winRate: 100 },
    bySetup: [], bySession: [], bySymbol: [], byWeekday: [],
  });
  vi.mocked(previewCsvImport).mockResolvedValue(preview);
  vi.mocked(saveCsvImport).mockResolvedValue(saved);
});

async function dashboard() {
  const changeMonth = vi.fn();
  const hook = renderHook((id: SelectedAccountId) => useDashboardData({
    authReady: true, selectedAccountId: id, onDefaultCalendarMonthChange: changeMonth,
  }), { initialProps: 7 as SelectedAccountId });
  await waitFor(() => expect(hook.result.current.loadingStats).toBe(false));
  return { ...hook, changeMonth };
}

it("does not replace committed rows, calendar, month or metrics with preview data", async () => {
  const { result, changeMonth } = await dashboard();
  const prior = result.current;
  expect(prior.trades[0]).toMatchObject({ sellPrice: 20000, buyPrice: 19990,
    soldTimestamp: row.entryTime, boughtTimestamp: row.exitTime });
  await act(() => prior.handleCsvUpload(event()));
  expect(result.current.importPreview).toBe(preview);
  for (const key of ["trades", "dailyPnl", "metrics", "dashboardStats"] as const) expect(result.current[key]).toBe(prior[key]);
  expect(changeMonth).toHaveBeenCalledTimes(1);
  await act(() => result.current.handleCsvUpload(event(new File([], "bad.txt"))));
  expect(result.current.trades).toBe(prior.trades);
  expect(result.current.importPreview).toBeNull();
});

it("rejects a stale save handler even on A → B → A, failed reads and All Accounts", async () => {
  const { result, rerender } = await dashboard();
  await act(() => result.current.handleCsvUpload(event()));
  const staleSave = result.current.handleSaveToDatabase;
  vi.mocked(getTradesByAccount).mockRejectedValueOnce(new Error("503"));
  for (const id of [8, "ALL", 7] as const) {
    await act(async () => rerender(id));
    expect(result.current.importPreview).toBeNull();
    expect(result.current.historyFailed).toBe(id === 8);
    await act(staleSave);
    await act(result.current.handleSaveToDatabase);
  }
  expect(saveCsvImport).not.toHaveBeenCalled();
});

it("drops late previews across accounts and a replacement file with the same name", async () => {
  const { result, rerender } = await dashboard();
  const pending = deferred<TradeImportPreviewResponse>();
  vi.mocked(previewCsvImport).mockReturnValueOnce(pending.promise);
  act(() => { void result.current.handleCsvUpload(event()); });
  await act(async () => rerender(8));
  const replacement = new File(["replacement"], file.name);
  await act(() => result.current.handleCsvUpload(event(replacement)));
  await act(async () => pending.resolve({ ...preview, completedTrades: 10 }));
  expect(result.current.parsedImportCount).toBe(1);
  await act(() => result.current.handleSaveToDatabase());
  expect(saveCsvImport).toHaveBeenCalledExactlyOnceWith(8, replacement);
});

it("ignores a delayed dashboard refresh after switching away", async () => {
  const { result, rerender } = await dashboard();
  const slow = deferred<typeof row[]>();
  vi.mocked(getTradesByAccount).mockReturnValueOnce(slow.promise);
  rerender(8);
  await act(async () => rerender(7));
  await act(async () => slow.resolve([]));
  expect(result.current.trades[0].id).toBe(101);
  expect(result.current.loadingStats).toBe(false);
});

it("allows one save of the captured file and never applies its history to another account", async () => {
  const { result, rerender } = await dashboard();
  const pending = deferred<typeof saved>();
  vi.mocked(saveCsvImport).mockReturnValueOnce(pending.promise);
  await act(() => result.current.handleCsvUpload(event()));
  act(() => { void result.current.handleSaveToDatabase(); void result.current.handleSaveToDatabase(); });
  await act(async () => rerender(8));
  await act(async () => pending.resolve(saved));
  expect(saveCsvImport).toHaveBeenCalledExactlyOnceWith(7, file);
  expect(result.current.reconciliationImportId).toBeNull();
  expect(result.current.trades).toEqual([]);
  expect(result.current.dailyPnl).toEqual([]);
  expect(result.current.saving).toBe(false);
  expect(result.current.importFeedback?.message).toContain("#7");
});

it("does not invite resubmission when persistence succeeds but refresh fails", async () => {
  const { result } = await dashboard();
  vi.mocked(getCalendarSummary).mockRejectedValueOnce(new Error("503"));
  await act(() => result.current.handleCsvUpload(event()));
  await act(() => result.current.handleSaveToDatabase());
  expect(result.current.importFeedback?.message).toContain("do not import again");
  expect(result.current.historyFailed).toBe(true);
  expect(result.current.importPreview).toBeNull();
  await act(() => result.current.handleSaveToDatabase());
  expect(saveCsvImport).toHaveBeenCalledTimes(1);
});

const stored = { id: 15, accountId: 7, journalDate: date, updatedAt: date+"T14:00:00", mood: "Calm",
  setupQuality: "Good", mistakes: "", notes: "Saved", lessonLearned: "" };
const existing = { accountId: 7, date, entry: stored, revision: "a".repeat(64) };
const absence = (accountId: number, date: string) => ({ accountId, date, entry: null, revision: "c".repeat(64) });
it.each(["offline", "503", "401"])("blocks blind saves after %s and restores existing notes on retry", async reason => {
  vi.mocked(getJournalByDate).mockRejectedValueOnce(new Error(reason)).mockResolvedValueOnce(existing);
  const { result } = renderHook(() => useDayJournal(7, date));
  expect(result.current.status).toBe("loading");
  await act(result.current.save);
  await waitFor(() => expect(result.current.status).toBe("failed"));
  await act(result.current.save);
  expect(saveJournal).not.toHaveBeenCalled();
  act(result.current.reload);
  await waitFor(() => expect(result.current.status).toBe("existing"));
  expect(result.current.draft.notes).toBe("Saved");
});

it("retains a draft only for its own account, date and version", async () => {
  vi.mocked(getJournalByDate).mockResolvedValueOnce(existing).mockResolvedValueOnce(absence(8, "2026-12-03"))
    .mockResolvedValueOnce(existing).mockResolvedValueOnce({ ...existing, entry: { ...stored, updatedAt: date+"T15:00:00" }, revision: "b".repeat(64) });
  const { result, rerender } = renderHook(({ account, day }) => useDayJournal(account, day),
    { initialProps: { account: 7, day: date } });
  await waitFor(() => expect(result.current.editable).toBe(true));
  act(() => result.current.edit("notes", "my draft"));
  const stale = result.current.save;
  await act(async () => rerender({ account: 8, day: "2026-12-03" }));
  expect(result.current.draft.notes).toBe("");
  await act(async () => rerender({ account: 7, day: date }));
  expect(result.current.draft.notes).toBe("my draft");
  await act(stale);
  expect(saveJournal).not.toHaveBeenCalled();
  vi.mocked(saveJournal).mockRejectedValueOnce(new Error("409"));
  await act(result.current.save);
  expect(result.current.status).toBe("uncertain");
  await act(async () => result.current.reload());
  expect(result.current.status).toBe("conflict");
  expect(result.current.draft.notes).toBe("my draft");
  expect(result.current.editable).toBe(false);
});

it("rejects mismatched and malformed journal responses and ignores a late response", async () => {
  const pending = deferred<typeof existing>();
  vi.mocked(getJournalByDate).mockReturnValueOnce(pending.promise).mockResolvedValueOnce(existing)
    .mockResolvedValueOnce({}).mockResolvedValueOnce(absence(7, "2026-12-04"));
  const { result, rerender } = renderHook(({ id, d }) => useDayJournal(id, d), { initialProps: { id: 7, d: date } });
  await act(async () => rerender({ id: 8, d: date }));
  expect(result.current.status).toBe("failed");
  await act(async () => rerender({ id: 8, d: "2026-12-03" }));
  expect(result.current.status).toBe("failed");
  await act(async () => rerender({ id: 7, d: "2026-12-04" }));
  await act(async () => pending.resolve(existing));
  expect(result.current.status).toBe("new");
  expect(result.current.draft.notes).toBe("");
});

it.each([
  ["NQ", "SHORT", 1, 20000, 19990, 200],
  ["MNQ", "SHORT", 2, 20000, 20005, -20],
  ["ES", "LONG", 2, 5000, 5001, 100],
  ["MES", "LONG", 3, 5000, 4999, -15],
  ["ES", "SHORT", 1, 5000, 5000, 0],
  ["NQ", "LONG", 1, 20000, 20000, 0],
] as const)("preserves %s %s qty %i entry %i exit %i P&L %i", (symbol, side, quantity, entryPrice, exitPrice, pnl) => {
  expect(analysisTrade({ ...row, symbol, side, quantity, entryPrice, exitPrice, pnlAmount: pnl })).toMatchObject({
    id: 101, symbol, side, quantity, entryPrice, exitPrice, pnl, entryTime: date+"T09:35:00", exitTime: date+"T09:40:00",
  });
});
it("preserves overnight times and refuses an unknown side, reversed times or missing economics", () => {
  expect(tradeDuration({ ...row, entryTime: "2026-12-01T23:40:00", exitTime: date+"T00:10:00" })).toBe("30m 0s");
  expect(analysisTrade({ ...row, side: "UNKNOWN" })).toBeNull();
  expect(analysisTrade({ ...row, entryTime: row.exitTime, exitTime: row.entryTime })).toBeNull();
  expect(analysisTrade({ ...row, entryPrice: null })).toBeNull();
  expect(analysisTrade({ ...row, id: 0 })).toBeNull();
});

it("never accepts an absent journal without a scoped read or an unrelated acknowledgement", async () => {
  vi.mocked(getJournalByDate).mockResolvedValueOnce(null).mockResolvedValueOnce(absence(7, date));
  const { result } = renderHook(() => useDayJournal(7, date));
  await waitFor(() => expect(result.current.status).toBe("failed"));
  await act(result.current.save);
  expect(saveJournal).not.toHaveBeenCalled();
  act(result.current.reload);
  await waitFor(() => expect(result.current.status).toBe("new"));
  act(() => result.current.edit("notes", "unconfirmed"));
  vi.mocked(saveJournal).mockResolvedValueOnce(existing);
  await act(result.current.save);
  expect(result.current.status).toBe("uncertain");
  expect(result.current.draft.notes).toBe("unconfirmed");
  expect(result.current.editable).toBe(false);
});

it("keeps newer trade text unsaved when an earlier save completes", async () => {
  const trade = { ...row, setup: "OTHER", notes: "original", confidence: null, emotion: null };
  vi.mocked(getTradeDetail).mockResolvedValueOnce({
    trade, journalRevision: "b".repeat(64), relatedBehavioralInsights: [], disciplineViolations: [],
  });
  const response = deferred<Awaited<ReturnType<typeof updateTradeJournal>>>();
  vi.mocked(updateTradeJournal).mockReturnValueOnce(response.promise);
  const view = render(createElement(TradeDetailModal, {
    tradeId: trade.id, onSelectTrade: vi.fn(), onClose: vi.fn(), tradingMemoryEnabled: false, tradeReplayEnabled: false,
  }));
  const field = await view.findByDisplayValue("original");
  fireEvent.change(field, { target: { value: "submitted" } });
  const button = view.getByRole("button", { name: "Save Journal" });
  fireEvent.click(button);
  fireEvent.click(button);
  expect(updateTradeJournal).toHaveBeenCalledTimes(1);
  fireEvent.change(field, { target: { value: "newer" } });
  await act(async () => response.resolve({ trade: { ...trade, notes: "submitted" }, journalRevision: "c".repeat(64) }));
  expect(view.getByDisplayValue("newer")).toBe(field);
  expect(view.getByText("Unsaved changes")).toBeTruthy();
  expect(view.queryByText("Journal saved.")).toBeNull();
  view.unmount();
});
