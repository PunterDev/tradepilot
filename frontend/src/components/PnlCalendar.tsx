import { financialColor, financialTone, riskMultiple, sumMeasurements } from "../utils/financial";
import { financial, summarizeDays } from "../utils/performance";
import { buildDailyPnlFromCalendarSummary } from "../hooks/useDashboardData";
import { useRef, useLayoutEffect, useMemo, useState } from "react";
import type { CSSProperties } from "react";
import type { DailyPnl } from "../utils/dashboardUtils";
import { getDayTrades } from "../api/tradeApi";
import WorkspaceDialog from "./WorkspaceDialog";
import { useDayJournal } from "../hooks/useDayJournal";
import { analysisTrade, tradeDuration } from "../utils/analysisTrade";
import AiTradeAnalysisPanel from "./AiTradeAnalysisPanel";
import {
  formatCurrency,
  formatCompactCurrency,
  getMonthCalendarDays,
} from "../utils/dashboardUtils";
import {
  button,
  calendarBadge,
  calendarCellBase,
  calendarDayNumber,
  calendarGrid,
  calendarHeaderCell,
  calendarMonthlyFooter,
  calendarPnlAmount,
  calendarPnlWrap,
  calendarTradeCount,
  card,
  hoverPopup,
  input,
  journalGrid,
  label,
  modalCard,
  monthLabel,
  mutedText,
  sectionHeader,
  sectionTitle,
  table,
  tableCard,
  td,
  textarea,
  th,
} from "../styles/dashboardStyles";

type CalendarDisplayMode = "DOLLARS" | "R" | "BOTH";
type SelectedAccountId = number | "ALL" | "";

const CALENDAR_DISPLAY_MODE_KEY = "tradepilot.pnlCalendar.displayMode";

const displayModeOptions: Array<{ value: CalendarDisplayMode; label: string }> = [
  { value: "DOLLARS", label: "$" },
  { value: "R", label: "R" },
  { value: "BOTH", label: "Both" },
];

function getStoredDisplayMode(): CalendarDisplayMode {
  if (typeof window === "undefined") return "DOLLARS";
  const stored = window.localStorage.getItem(CALENDAR_DISPLAY_MODE_KEY);
  return stored === "R" || stored === "BOTH" || stored === "DOLLARS" ? stored : "DOLLARS";
}

function formatR(value: number | string) {
  return riskMultiple(value, true);
}

type PnlCalendarProps = {
  historyMessage: string | null;
  dailyPnl: DailyPnl[];
  selectedAccountId: SelectedAccountId;
  calendarYear: number;
  calendarMonth: number;
  setCalendarYear: React.Dispatch<React.SetStateAction<number>>;
  setCalendarMonth: React.Dispatch<React.SetStateAction<number>>;
  onTradeSelect?: (tradeId: number) => void;
};

export default function PnlCalendar({
  historyMessage,
  dailyPnl,
  selectedAccountId,
  calendarYear,
  calendarMonth,
  setCalendarYear,
  setCalendarMonth,
  onTradeSelect,
}: PnlCalendarProps) {
  const [hoveredDate, setHoveredDate] = useState<string | null>(null);
  const [selectedDate, setSelectedDate] = useState<string | null>(null);
  const [displayMode, setDisplayMode] = useState<CalendarDisplayMode>(getStoredDisplayMode);

  function updateDisplayMode(nextMode: CalendarDisplayMode) {
    setDisplayMode(nextMode);
    if (typeof window !== "undefined") {
      window.localStorage.setItem(CALENDAR_DISPLAY_MODE_KEY, nextMode);
    }
  }

  // Replace the whole visible month. A date change can affect two grid cells.
  const [snapshot, setSnapshot] = useState<{ source: DailyPnl[]; month: string; days: DailyPnl[] }>();
  const calendarDailyPnl = useMemo(() => snapshot?.source === dailyPnl
    ? [...dailyPnl.filter(day => !day.date.startsWith(snapshot.month)), ...snapshot.days]
    : dailyPnl, [dailyPnl, snapshot]);
  const dailyPnlByDate = useMemo(() => new Map(calendarDailyPnl.map(day => [day.date, day])), [calendarDailyPnl]);

  const calendarDays = useMemo(
    () => getMonthCalendarDays(calendarYear, calendarMonth),
    [calendarYear, calendarMonth]
  );

  const monthName = new Date(calendarYear, calendarMonth).toLocaleString("default", {
    month: "long",
    year: "numeric",
  });

  const monthDays = useMemo(() => calendarDailyPnl.filter(day =>
    day.date.startsWith(`${calendarYear}-${String(calendarMonth + 1).padStart(2, "0")}-`)),
    [calendarDailyPnl, calendarMonth, calendarYear]);
  const month = useMemo(() => summarizeDays(monthDays), [monthDays]);
  const monthlyPnl = month.total;

  const [monthlyR, riskCoverage] = useMemo(() => {
    const measured = monthDays.filter(day => day.totalR != null);
    const coverage = measured.reduce<number | undefined>((count, day) =>
      count == null || day.measuredRiskTrades == null ? undefined : count + day.measuredRiskTrades, 0);
    return [sumMeasurements(measured.map(day => day.totalR)), coverage] as const;
  }, [monthDays]);

  const revision = useRef<string | undefined>(undefined);
  const [changed, setChanged] = useState(false);
  const [page, setPage] = useState(0);
  const [attempt, retry] = useState(0);
  const [result, setResult] = useState<Awaited<ReturnType<typeof getDayTrades>> | null>(null);
  const selectedDayStats = selectedDate && result ? dailyPnlByDate.get(selectedDate) : undefined;
  const [failed, setFailed] = useState(false);
  const [selectedId, select] = useState<number | null>(null);
  const journal = useDayJournal(selectedAccountId, selectedDate);
  const selected = result?.content.find(row => row.id === selectedId);
  const aiTrade = selected && analysisTrade(selected);

  useLayoutEffect(() => {
    setSnapshot(undefined);
    setSelectedDate(null);
    setPage(0);
  }, [selectedAccountId]);

  useLayoutEffect(() => {
    let active = true;
    setFailed(false);
    setResult(null);
    select(null);
    if (!selectedDate || !selectedAccountId) {
      revision.current = undefined;
      setChanged(false);
      return;
    }
    const account = selectedAccountId === "ALL" ? undefined : selectedAccountId;
    getDayTrades(account, selectedDate, page, revision.current).then(data => {
      if (!active) return;
      const days = buildDailyPnlFromCalendarSummary(data.month);
      revision.current = data.revision;
      setSnapshot({ source: dailyPnl, month: selectedDate.slice(0, 8), days });
      setResult(data);
      if (data.totalElements === 1) select(data.content[0].id);
    }).catch(error => {
      if (!active) return;
      if (error?.response?.status === 409 && revision.current && !changed) {
        revision.current = undefined;
        setChanged(true);
        setPage(0);
        retry(n => n + 1);
      } else {
        setFailed(true);
      }
    });
    return () => { active = false; };
  }, [page, selectedDate, selectedAccountId, dailyPnl, attempt, changed]);

  if (historyMessage) return <p role="status" style={mutedText}>{historyMessage}</p>;

  return (
    <>
      <style>
        {`
          .pnl-days {
            overflow-x: auto;
          }
          .pnl-days > div {
            min-width: 840px;
          }
          .pnl-days > div > div {
            overflow-wrap: anywhere;
          }
          @media (max-width: 1100px) {
            .pnl-days > div { min-width: 742px; gap: 6px !important; }
            .pnl-days > div > div { padding: 8px !important; }
            .pnl-days [role=button] > div:nth-child(3) { height: auto !important; padding-top: 28px !important; }
            .pnl-days [role=button] > div:nth-child(3) > div:first-child { font-size: 14px !important; }
          }
          .journal-trades-table {
            min-width: 880px;
          }

          .journal-direction-cell {
            min-width: 118px;
          }

          @media (max-width: 700px) {
            .pnl-detail {
              min-width: 0;
              padding: 14px !important;
            }
            .pnl-detail fieldset > div:first-child {
              grid-template-columns: minmax(0, 1fr) !important;
            }
            .pnl-detail input, .pnl-detail select, .pnl-detail textarea {
              box-sizing: border-box;
              max-width: 100%;
            }
            .journal-trades-table {
              min-width: 0;
            }

            .journal-trades-table thead {
              display: none;
            }

            .journal-trades-table,
            .journal-trades-table tbody,
            .journal-trades-table tr,
            .journal-trades-table td {
              display: block;
              width: 100%;
            }

            .journal-trades-table tr {
              margin: 12px 0;
              box-sizing: border-box;
              padding: 12px;
              border: 1px solid rgba(148, 163, 184, 0.14);
              border-radius: 18px;
              background: rgba(15, 23, 42, 0.68);
            }

            .journal-trades-table td {
              display: flex;
              flex-wrap: wrap;
              white-space: normal !important;
              align-items: center;
              justify-content: space-between;
              gap: 8px;
              padding: 9px 0 !important;
              border-bottom: 1px solid rgba(148, 163, 184, 0.09) !important;
            }

            .journal-trades-table td:last-child {
              border-bottom: 0 !important;
            }

            .journal-trades-table td::before {
              content: attr(data-label);
              color: #94a3b8;
              font-size: 11px;
              font-weight: 900;
              text-transform: uppercase;
              letter-spacing: 0.06em;
            }
          }
        `}
      </style>
      <div className="calendar-card" style={{ ...card, marginTop: 32 }}>
        <div style={{ ...sectionHeader, flexWrap: "wrap" }}>
          <div>
            <h2 style={sectionTitle}>PnL Calendar</h2>
            <p style={mutedText}>Select a trading day for details and journal. Scroll sideways within the calendar for more days.</p>
          </div>

          <div className="calendar-controls" style={{ display: "flex", gap: 12, alignItems: "center", flexWrap: "wrap", justifyContent: "flex-end" }}>
            <div
              aria-label="Calendar display mode"
              style={{
                display: "inline-flex",
                alignItems: "center",
                gap: 4,
                padding: 4,
                borderRadius: 999,
                border: "1px solid rgba(148,163,184,0.18)",
                background: "rgba(15,23,42,0.66)",
              }}
            >
              {displayModeOptions.map((option) => {
                const active = displayMode === option.value;
                return (
                  <button
                    key={option.value}
                    type="button"
                    onClick={() => updateDisplayMode(option.value)}
                    aria-pressed={active}
                    style={{
                      border: 0,
                      borderRadius: 999,
                      padding: "7px 12px",
                      minWidth: option.value === "BOTH" ? 58 : 38,
                      fontWeight: 900,
                      fontSize: 12,
                      cursor: "pointer",
                      color: active ? "#02131f" : "#cbd5e1",
                      background: active
                        ? "linear-gradient(135deg, #34d399, #22d3ee)"
                        : "transparent",
                    }}
                  >
                    {option.label}
                  </button>
                );
              })}
            </div>

            <button
              style={{ ...button, width: 105 }}
              aria-label="Previous calendar month"
              onClick={() => {
                if (calendarMonth === 0) {
                  setCalendarMonth(11);
                  setCalendarYear(calendarYear - 1);
                } else {
                  setCalendarMonth(calendarMonth - 1);
                }
              }}
            >
              Prev
            </button>

            <div aria-live="polite" style={monthLabel}>{monthName}</div>

            <button
              style={{ ...button, width: 105 }}
              aria-label="Next calendar month"
              onClick={() => {
                if (calendarMonth === 11) {
                  setCalendarMonth(0);
                  setCalendarYear(calendarYear + 1);
                } else {
                  setCalendarMonth(calendarMonth + 1);
                }
              }}
            >
              Next
            </button>
          </div>
        </div>

        <div className="pnl-days" role="region" aria-label="Trading days" tabIndex={0}>
          <div style={calendarGrid}>
          {["Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat"].map((day) => (
            <div key={day} style={calendarHeaderCell}>
              {day}
            </div>
          ))}

          {calendarDays.map((calendarDay, index) => {
            const pnlDay = calendarDay.date ? dailyPnlByDate.get(calendarDay.date) : undefined;
            const pnl = pnlDay?.winRate == null ? null : pnlDay.totalPnl;
            const totalR = pnlDay?.totalR ?? null;
            const hasTrades = Boolean(pnlDay);
            const signBasis = displayMode === "R" ? totalR : pnl;
            const tone = financialTone(signBasis);
            const isWin = tone === "positive";
            const isLoss = tone === "negative";
            const partial = displayMode === "R" ? pnlDay?.measuredRiskTrades !== pnlDay?.tradeCount : Boolean(pnlDay?.unpriced);
            const primaryValue = displayMode === "R"
              ? totalR === null ? "N/A" : formatR(totalR)
              : formatCompactCurrency(pnl);
            const coverage = [
              pnlDay?.unpriced ? `${pnlDay.tradeCount - pnlDay.unpriced} of ${pnlDay.tradeCount} priced` : "",
              displayMode !== "DOLLARS" && pnlDay && totalR != null && pnlDay.measuredRiskTrades !== pnlDay.tradeCount
                ? `R data · ${pnlDay.measuredRiskTrades ?? "?"} of ${pnlDay.tradeCount}` : "",
            ].filter(Boolean).join(" · ");
            const fullValue = pnlDay ? [calendarDay.date, `Recorded P&L ${financial(pnl)}`,
              totalR == null ? "R unavailable" : formatR(totalR), coverage].filter(Boolean).join(" · ") : undefined;
            const secondaryValue = displayMode === "BOTH"
              ? totalR === null ? "R unavailable" : formatR(totalR)
              : null;

            return (
              <div
                key={`${calendarDay.date}-${index}`}
                title={fullValue}
                aria-label={fullValue}
                role={hasTrades ? "button" : undefined}
                tabIndex={hasTrades ? 0 : undefined}
                onKeyDown={event => {
                  if (hasTrades && (event.key === "Enter" || event.key === " ")) {
                    event.preventDefault();
                    event.currentTarget.click();
                  }
                }}
                onMouseEnter={() => calendarDay.date && setHoveredDate(calendarDay.date)}
                onMouseLeave={() => setHoveredDate(null)}
                onClick={() => {
                  if (calendarDay.date && pnlDay) {
                    setPage(0);
                    setSelectedDate(calendarDay.date);
                  }
                }}
                style={{
                  ...calendarCellBase,
                  scrollMarginBlock: 110,
                  cursor: pnlDay ? "pointer" : "default",
                  opacity: calendarDay.dayNumber ? 1 : 0.25,
                  background: !calendarDay.dayNumber
                    ? "rgba(15,23,42,0.35)"
                    : isWin
                      ? "linear-gradient(180deg, rgba(20,83,45,0.72), rgba(6,78,59,0.56))"
                      : isLoss
                        ? "linear-gradient(180deg, rgba(127,29,29,0.68), rgba(76,29,55,0.52))"
                        : "rgba(30,41,59,0.72)",
                  border: isWin
                    ? "1px solid rgba(52,211,153,0.38)"
                    : isLoss
                      ? "1px solid rgba(251,113,133,0.38)"
                      : "1px solid rgba(148,163,184,0.14)",
                }}
              >
                {calendarDay.dayNumber && (
                  <>
                    <div style={calendarDayNumber}>{calendarDay.dayNumber}</div>

                    {hasTrades && (
                      <div
                        style={{
                          ...calendarBadge,
                          color: isWin ? "#34d399" : isLoss ? "#fb7185" : "#94a3b8",
                        }}
                      >
                        {signBasis == null ? "N/A" : partial ? "Partial" : isWin ? "Win" : isLoss ? "Loss" : "Flat"}
                      </div>
                    )}

                    {hasTrades ? (
                      <div style={calendarPnlWrap}>
                        <div
                          style={{
                            ...calendarPnlAmount,
                            color: displayMode === "R" && totalR === null
                              ? "#facc15"
                              : isWin
                                ? "#6ee7b7"
                                : isLoss
                                  ? "#fda4af"
                                  : "#cbd5e1",
                            fontSize: primaryValue.length > 6 ? 13 : displayMode === "BOTH" ? 17 : calendarPnlAmount.fontSize,
                            fontVariantNumeric: "tabular-nums",
                          }}
                        >
                          {primaryValue}
                        </div>

                        {secondaryValue && (
                          <div
                            style={{
                              marginTop: 2,
                              color: financialColor(totalR),
                              fontSize: 11,
                              fontWeight: 800,
                            }}
                          >
                            {secondaryValue}
                          </div>
                        )}

                        <div style={calendarTradeCount}>
                          {pnlDay!.tradeCount} {pnlDay!.tradeCount === 1 ? "trade" : "trades"} · {financial(pnlDay!.winRate, "percent")} win
                          {coverage && <div>{coverage}</div>}
                        </div>
                      </div>
                    ) : (
                      <div style={{ ...calendarPnlWrap, color: "#64748b", fontSize: 13 }}>
                        No trades
                      </div>
                    )}

                    {hoveredDate === calendarDay.date && pnlDay && (
                      <div style={hoverPopup} aria-hidden="true">
                        <div style={{ fontWeight: 900, marginBottom: 8 }}>{calendarDay.date}</div>
                        <div>Recorded P&amp;L: {pnlDay.winRate == null ? "N/A" : formatCurrency(pnlDay.totalPnl)}</div>
                        <div>R: {totalR === null ? "N/A" : formatR(totalR)}</div>
                        <div>Trades: {pnlDay.tradeCount}</div>
                        <div>Win Rate: {financial(pnlDay.winRate, "percent")}</div>
                        <div style={{ marginTop: 8, color: "#94a3b8" }}>Click to view trades + journal</div>
                      </div>
                    )}
                  </>
                )}
              </div>
            );
          })}
          </div>
        </div>

        {month.unpriced > 0 && <p role="status">{month.trades - month.unpriced} of {month.trades} trades priced. {month.unpriced} missing P&L. Totals include priced trades only.</p>}
        {displayMode !== "DOLLARS" && monthlyR != null && riskCoverage !== month.trades &&
          <p role="status">Monthly R includes only available results ({riskCoverage ?? "unknown count"} of {month.trades}).</p>}
        <div style={{ ...calendarMonthlyFooter, flexWrap: "wrap" }}>
          <strong>{displayMode === "R" ? "Monthly R" : "Monthly PnL"}</strong>
          <strong
            style={{
              color: financialColor(displayMode === "R" ? monthlyR : monthlyPnl),
              display: "inline-flex",
              gap: 10,
              alignItems: "baseline",
            }}
          >
            {displayMode === "R"
              ? monthlyR === null ? "N/A" : formatR(monthlyR)
              : monthlyPnl == null ? "No recorded P&L" : financial(monthlyPnl)}
            {displayMode === "BOTH" && (
              <span style={{ color: monthlyR === null ? "#facc15" : "#94a3b8", fontSize: 13 }}>
                {monthlyR === null ? "R unavailable" : formatR(monthlyR)}
              </span>
            )}
          </strong>
        </div>
      </div>

      {selectedDate && (
        <WorkspaceDialog label={`Trading day ${selectedDate}`} onClose={() => setSelectedDate(null)}>
          <div className="pnl-detail" style={modalCard} onClick={(e) => e.stopPropagation()}>
            <div style={{ display: "flex", justifyContent: "space-between", gap: 16 }}>
              <div>
                <h2 style={{ ...sectionTitle, marginTop: 0 }}>Trades on <span style={{ whiteSpace: "nowrap" }}>{selectedDate}</span></h2>
                {changed && !failed && <p role="status" style={mutedText}>{result
                  ? "Your trading history changed. This day was refreshed."
                  : "Your trading history changed. Refreshing this day."}</p>}
                {selectedDayStats && result && <p style={mutedText}>
                  {selectedDayStats.tradeCount} {selectedDayStats.tradeCount === 1 ? "trade" : "trades"} · {financial(selectedDayStats.winRate, "percent")} win rate ·{" "}
                  <strong style={{ color: financialColor(selectedDayStats.winRate == null ? null : selectedDayStats.totalPnl) }}>
                    {selectedDayStats.winRate == null ? "N/A" : formatCurrency(selectedDayStats.totalPnl)}
                  </strong>
                  {" "}· R{" "}
                  <strong
                    style={{
                      color: financialColor(selectedDayStats.totalR),
                    }}
                  >
                    {selectedDayStats.totalR == null ? "unavailable" : formatR(selectedDayStats.totalR)}
                    {selectedDayStats.totalR != null && selectedDayStats.measuredRiskTrades !== selectedDayStats.tradeCount &&
                      ` (${selectedDayStats.measuredRiskTrades ?? "?"} of ${selectedDayStats.tradeCount})`}
                  </strong>
                  {" "}· {selectedDayStats.winningTrades} {selectedDayStats.winningTrades === 1 ? "win" : "wins"} · {selectedDayStats.losingTrades} {selectedDayStats.losingTrades === 1 ? "loss" : "losses"} · Qty {result.quantity}
                  {!!selectedDayStats.unpriced && ` · ${selectedDayStats.tradeCount - selectedDayStats.unpriced} of ${selectedDayStats.tradeCount} priced`}
                </p>}
              </div>

              <button
                type="button"
                onClick={() => setSelectedDate(null)}
                style={{ ...button, width: "auto", alignSelf: "flex-start", background: "#334155" }}
              >
                Close
              </button>
            </div>

            {failed ? (
              <p role="alert">Trade details unavailable or incomplete. Reload if totals changed.{" "}
                <button type="button" style={button} onClick={() => {
                  revision.current = undefined;
                  setChanged(false);
                  setPage(0);
                  retry(n => n + 1);
                }}>Retry trades</button>
              </p>
            ) : !result ? <p role="status">Loading saved trades…</p>
              : !result.totalElements ? <p>No saved trades for this day.</p>
              : <>
              <div style={{ ...tableCard, ...journalTradesTableCard, marginTop: 20 }}>
                <table style={table} className="journal-trades-table">
                  <thead><tr>
                    {["Analyze", "Symbol", "Direction", "Qty", "Entry", "Exit", "Duration", "P&L"].map(title =>
                      <th key={title} style={th}>{title}</th>)}
                  </tr></thead>
                  <tbody>
                    {result.content.map(trade => (
                      <tr key={trade.id} data-testid={`trade-row-${trade.id}`}
                        onClick={() => { setSelectedDate(null); onTradeSelect?.(trade.id); }}
                        style={{ cursor: "pointer" }}>
                        <td style={td} data-label="Analyze" onClick={e => e.stopPropagation()}>
                          <label style={{ cursor: "pointer" }}>
                            <input type="radio" name="analysisTrade" checked={selectedId === trade.id}
                              onChange={() => select(trade.id)} /> #{trade.id}
                          </label>
                        </td>
                        <td style={td} data-label="Symbol">
                          <button type="button" aria-label={`Open trade ${trade.id} · ${trade.symbol} · ${trade.accountName ?? trade.accountId}`} style={{ background: "none", border: 0, color: "#7dd3fc", cursor: "pointer" }}>
                            {trade.symbol} · {trade.accountName ?? trade.accountId}
                          </button>
                        </td>
                        <td style={td} data-label="Direction" className="journal-direction-cell">
                          <DirectionBadge side={trade.side ?? "UNKNOWN"} />
                        </td>
                        <td style={td} data-label="Qty">{trade.quantity ?? "—"}</td>
                        <td style={td} data-label="Entry">{trade.entryPrice ?? "—"}<br />{trade.entryTime?.replace("T", " ")}</td>
                        <td style={td} data-label="Exit">{trade.exitPrice ?? "—"}<br />{trade.exitTime?.replace("T", " ")}</td>
                        <td style={td} data-label="Duration">{tradeDuration(trade)}</td>
                        <td style={{ ...td, color: financialColor(trade.pnlAmount) }} data-label="P&L">
                          {financial(trade.pnlAmount)}
                        </td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
              {result.totalPages > 1 && <div style={{ ...sectionHeader, flexWrap: "wrap", gap: 8 }}>
                <button type="button" style={button} disabled={page === 0} onClick={() => setPage(page - 1)}>Previous trades</button>
                <span>Page {page + 1} of {result.totalPages} · {result.totalElements} trades</span>
                <button type="button" style={button} disabled={page + 1 >= result.totalPages} onClick={() => setPage(page + 1)}>Next trades</button>
              </div>}
            </>}

            <div style={{ marginTop: 24 }}>
              <h3 style={{ ...sectionTitle, marginBottom: 6 }}>
                Journal for {selectedDate} · {selectedAccountId === "ALL" ? "All Accounts" : `Account #${selectedAccountId}`}
              </h3>
              <p style={mutedText}>
                Capture your mindset, mistakes, lessons, and execution notes for this trading day.
              </p>

              <div role="status" style={{ color: "#bae6fd", marginBottom: 12 }}>
                {{
                  loading: "Loading journal…",
                  failed: "Could not load your journal. Saving is disabled to protect your notes. Retry or refresh the application.",
                  new: "No saved journal yet. Create an entry for this day.",
                  existing: "Editing the existing journal for this day.",
                  saving: "Saving journal…",
                  saved: "Journal saved.",
                  uncertain: "Save not confirmed. Check the saved journal before retrying.",
                  conflict: "The saved journal changed. Copy your draft below before discarding it.",
                }[journal.status]}
                {["failed", "uncertain", "conflict"].includes(journal.status) && (
                  <button type="button" style={button} onClick={journal.reload}>
                    {journal.status === "conflict" ? "Discard draft and reload" : "Retry journal"}
                  </button>
                )}
              </div>
              <fieldset disabled={!journal.editable && journal.status !== "conflict"} style={{ border: 0, padding: 0, margin: 0, minWidth: 0 }}>
              <div style={journalGrid}>
                <div>
                  <label htmlFor="day-journal-date" style={label}>Journal Date</label>
                  <input id="day-journal-date" type="date" value={selectedDate} readOnly style={input} />
                </div>

                <div>
                  <label htmlFor="day-mood" style={label}>Mood</label>
                  <select id="day-mood"
                    disabled={!journal.editable} value={journal.draft.mood}
                    onChange={(e) => journal.edit("mood", e.target.value)}
                    style={input}
                  >
                    <option value="Focused">Focused</option>
                    <option value="Calm">Calm</option>
                    <option value="Anxious">Anxious</option>
                    <option value="Greedy">Greedy</option>
                    <option value="Revenge Trading">Revenge Trading</option>
                    <option value="Disciplined">Disciplined</option>
                  </select>
                </div>

                <div>
                  <label htmlFor="day-setup-quality" style={label}>Setup Quality</label>
                  <select id="day-setup-quality"
                    disabled={!journal.editable} value={journal.draft.setupQuality}
                    onChange={(e) => journal.edit("setupQuality", e.target.value)}
                    style={input}
                  >
                    <option value="A+">A+</option>
                    <option value="A">A</option>
                    <option value="Good">Good</option>
                    <option value="Average">Average</option>
                    <option value="Poor">Poor</option>
                    <option value="Forced Trade">Forced Trade</option>
                  </select>
                </div>
              </div>

              <div style={{ marginTop: 16 }}>
                <label htmlFor="day-mistakes" style={label}>Mistakes</label>
                <textarea id="day-mistakes"
                  readOnly={!journal.editable} value={journal.draft.mistakes}
                  onChange={(e) => journal.edit("mistakes", e.target.value)}
                  style={textarea}
                  placeholder="What mistakes did you make today?"
                />
              </div>

              <div style={{ marginTop: 16 }}>
                <label htmlFor="day-lesson-learned" style={label}>Lesson Learned</label>
                <textarea id="day-lesson-learned"
                  readOnly={!journal.editable} value={journal.draft.lessonLearned}
                  onChange={(e) => journal.edit("lessonLearned", e.target.value)}
                  style={textarea}
                  placeholder="What did the market teach you today?"
                />
              </div>

              <div style={{ marginTop: 16 }}>
                <label htmlFor="day-notes" style={label}>Notes</label>
                <textarea id="day-notes"
                  readOnly={!journal.editable} value={journal.draft.notes}
                  onChange={(e) => journal.edit("notes", e.target.value)}
                  style={textarea}
                  placeholder="Session notes..."
                />
              </div>

              <div style={{ display: "flex", justifyContent: "flex-end", marginTop: 18 }}>
                <button
                  type="button"
                  disabled={!journal.editable} onClick={journal.save}
                  style={{ ...button, width: 180, opacity: journal.editable ? 1 : 0.55 }}
                >
                  Save Journal
                </button>
              </div>

              </fieldset>

              {selected && !aiTrade && <p>Trade details incomplete. Analysis is unavailable.</p>}
              {result && result.totalElements > 1 && !selected && <p>Select a trade above for analysis.</p>}
              {aiTrade && journal.editable && (
                <div style={{ marginTop: 24 }}>
                  <strong>Selected trade #{aiTrade.id} · {aiTrade.symbol} · {aiTrade.side}</strong>
                  <AiTradeAnalysisPanel key={aiTrade.id} trade={aiTrade}
                    journalText={`Mood: ${journal.draft.mood}\nSetup Quality: ${journal.draft.setupQuality}\nMistakes: ${journal.draft.mistakes}\nLesson Learned: ${journal.draft.lessonLearned}\nNotes: ${journal.draft.notes}`} />
                </div>
              )}
            </div>
          </div>
        </WorkspaceDialog>
      )}
    </>
  );
}

function DirectionBadge({ side }: { side: "LONG" | "SHORT" | "UNKNOWN" }) {
  return (
    <span style={directionBadge(side)} title={directionTooltip(side)} data-testid={`trade-direction-${side.toLowerCase()}`}>
      <span aria-hidden="true" style={directionIcon(side)}>
        {side === "LONG" ? "↑" : side === "SHORT" ? "↓" : "?"}
      </span>
      {side}
    </span>
  );
}

function directionTooltip(side: "LONG" | "SHORT" | "UNKNOWN") {
  if (side === "LONG") return "Position direction recorded as long.";
  if (side === "SHORT") return "Position direction recorded as short.";
  return "Trade direction was not available in the imported trade data.";
}

function directionBadge(side: "LONG" | "SHORT" | "UNKNOWN"): CSSProperties {
  if (side === "LONG") {
    return {
      ...directionBadgeBase,
      borderColor: "rgba(45,212,191,0.46)",
      background: "linear-gradient(135deg, rgba(20,184,166,0.18), rgba(34,197,94,0.13))",
      color: "#99f6e4",
    };
  }
  if (side === "SHORT") {
    return {
      ...directionBadgeBase,
      borderColor: "rgba(251,113,133,0.48)",
      background: "linear-gradient(135deg, rgba(244,63,94,0.17), rgba(245,158,11,0.09))",
      color: "#fda4af",
    };
  }
  return {
    ...directionBadgeBase,
    borderColor: "rgba(148,163,184,0.28)",
    background: "rgba(100,116,139,0.14)",
    color: "#cbd5e1",
  };
}

function directionIcon(side: "LONG" | "SHORT" | "UNKNOWN"): CSSProperties {
  const accent = side === "LONG" ? "#2dd4bf" : side === "SHORT" ? "#fb7185" : "#94a3b8";
  return {
    display: "inline-flex",
    alignItems: "center",
    justifyContent: "center",
    width: 18,
    height: 18,
    borderRadius: 999,
    background: side === "UNKNOWN" ? "rgba(148,163,184,0.13)" : "rgba(255,255,255,0.08)",
    color: accent,
    fontSize: 13,
    fontWeight: 950,
    lineHeight: 1,
  };
}

const journalTradesTableCard: CSSProperties = {
  overflowX: "auto",
  overflowY: "hidden",
};

const directionBadgeBase: CSSProperties = {
  display: "inline-flex",
  alignItems: "center",
  justifyContent: "center",
  gap: 8,
  width: "fit-content",
  minWidth: 96,
  padding: "8px 12px",
  borderRadius: 999,
  border: "1px solid",
  fontSize: 12,
  lineHeight: 1,
  fontWeight: 950,
  letterSpacing: 0,
  whiteSpace: "nowrap",
};
