import { useEffect, useMemo, useRef, useState, type CSSProperties, type ReactNode } from "react";
import PageHeader from "../../../layout/PageHeader";
import { getBacktest, getBacktestTrades, listBacktests, startBacktest, type BacktestConfig, type BacktestRun, type BacktestTrade } from "../../../api/backtestApi";
import BacktestTradeChart from "./BacktestTradeChart";
import BacktestReviewQueue from "./BacktestReviewQueue";
import { reviewQueue } from "./reviewQueue";
import { formatDateRange, formatNumber, formatPrice, formatR, humanize } from "./backtestDisplay";
import { Breakdowns, EquityCurve, PerformanceSummary, SetupDiagnostics, TradeExplorer, neutralButton, sectionHeading, subtext } from "./BacktestResearchSections";
import type { BacktestResult } from "./backtestTypes";

type ChartMode = "EXPLORE" | "REVIEW";

const today = new Date().toISOString().slice(0, 10);
const defaults: BacktestConfig = { instrument:"NQ",startDate:"2026-09-07",endDate:"2026-09-10",direction:"BOTH",contextStart:"09:30",entryStart:"09:45",entryEnd:"11:00",maxTradesPerSession:1,mondayRisk:.5,fridayRisk:.5,minFvgTicks:4,displacementLookback:20,bodyMultiplier:1.5,rangeMultiplier:1.5,closeLocationThreshold:.7,swingLeftBars:2,swingRightBars:2,stopBufferTicks:2,maxChaseTicks:24,slippageTicks:0,commissionRoundTrip:0,ambiguityPolicy:"CONSERVATIVE_STOP_FIRST",runnerStopAfterTp1:"BREAK_EVEN",debugMode:false,requireIfvgConfirmation:true,minimumTargetR:.5,targetSwingLookbackTradingDays:5,minimumRunnerAdditionalR:.25,runnerObjectiveLookbackTradingDays:5 };

export default function BacktestPage() {
  const [config, setConfig] = useState(defaults), [run, setRun] = useState<BacktestRun | null>(null), [runs, setRuns] = useState<BacktestRun[]>([]);
  const [trades, setTrades] = useState<BacktestTrade[] | null>(null);
  const [error, setError] = useState("");
  const [listFailed, setListFailed] = useState(false);
  const [submitting, setSubmitting] = useState(false);
  const selection = useRef(0);
  const [advanced, setAdvanced] = useState(false), [equityMode, setEquityMode] = useState<"raw" | "weighted">("weighted"), [breakdown, setBreakdown] = useState("weekday"), [direction, setDirection] = useState("BOTH"), [outcome, setOutcome] = useState("ALL"), [weekday, setWeekday] = useState("ALL"), [month, setMonth] = useState("ALL"), [selected, setSelected] = useState<BacktestTrade | null>(null), [chartTrade, setChartTrade] = useState<BacktestTrade | null>(null), [chartMode, setChartMode] = useState<ChartMode | null>(null), [chartOpenRequest, setChartOpenRequest] = useState(0), [page, setPage] = useState(0);
  const chartReviewRef = useRef<HTMLDivElement>(null), chartTriggerRef = useRef<HTMLButtonElement | null>(null);
  const update = <K extends keyof BacktestConfig>(key: K, value: BacktestConfig[K]) => setConfig(current => ({ ...current, [key]: value }));
  // Every selection, including a retry or A → B → A, owns a distinct request.
  function selectRun(item: BacktestRun | null) {
    selection.current++;
    setRun(item && { ...item });
    setTrades(null);
    setError("");
    setSelected(null);
    setChartTrade(null);
    setChartMode(null);
    chartTriggerRef.current = null;
    setPage(0);
    setDirection("BOTH");
    setOutcome("ALL");
    setMonth("ALL");
    setWeekday("ALL");
  }

  useEffect(() => {
    let active = true;
    void listBacktests().then(items => {
      // A submitted run can arrive before the initial list.
      if (active) setRuns(existing => [...existing, ...items.filter(item => !existing.some(r => r.id === item.id))]);
    }).catch(() => { if (active) setListFailed(true); });
    return () => { active = false; };
  }, []);

  useEffect(() => {
    if (!run) return;
    const revision = selection.current;
    let active = true;
    const current = () => active && revision === selection.current;
    let timer: number | undefined;

    if (run.status === "COMPLETED") {
      void getBacktestTrades(run.id).then(data => {
        if (current()) setTrades(data);
      }).catch(() => {
        if (current()) setError("Unable to load backtest trades.");
      });
    } else if (["QUEUED", "RUNNING"].includes(run.status)) {
      // Schedule one request at a time. A newer selection invalidates even an in-flight poll.
      const poll = async () => {
        try {
          const updated = await getBacktest(run.id);
          if (!current()) return;
          setError("");
          setRun(updated);
          setRuns(items => items.map(item => item.id === updated.id ? updated : item));
        } catch {
          if (!current()) return;
          setError("Unable to refresh backtest status.");
          timer = window.setTimeout(poll, 1500);
        }
      };
      timer = window.setTimeout(poll, 1500);
    }
    return () => {
      active = false;
      window.clearTimeout(timer);
    };
  }, [run]);
  const result = useMemo<BacktestResult | undefined>(() => { try { return run?.resultJson ? JSON.parse(run.resultJson) : undefined; } catch { return undefined; } }, [run]);
  const reviewTrades = useMemo(() => reviewQueue(trades ?? []), [trades]);
  useEffect(() => {
    if (!chartTrade || !chartOpenRequest) return;
    const frame = requestAnimationFrame(() => {
      chartReviewRef.current?.scrollIntoView({ behavior: "smooth", block: "start" });
      chartReviewRef.current?.focus({ preventScroll: true });
    });
    return () => cancelAnimationFrame(frame);
  }, [chartTrade, chartOpenRequest]);
  const resetPage = (setter: (value: string) => void) => (value: string) => { setter(value); setPage(0); };
  const openTradeChart = (trade: BacktestTrade, mode: ChartMode, trigger?: HTMLButtonElement) => { chartTriggerRef.current = trigger ?? chartTriggerRef.current; setChartTrade(trade); setChartMode(mode); setChartOpenRequest(current => current + 1); };
  const closeChart = () => { setChartTrade(null); setChartMode(null); requestAnimationFrame(() => chartTriggerRef.current?.focus()); };
  async function submit() {
    selectRun(null);
    const revision = selection.current;
    setSubmitting(true);
    try {
      const next = await startBacktest(config);
      setRuns(existing => [next, ...existing.filter(item => item.id !== next.id)]);
      if (revision === selection.current) selectRun(next);
    } catch {
      if (revision === selection.current) setError("Historical data is incomplete for this range. Update Market Data first.");
    } finally {
      setSubmitting(false);
    }
  }
  return <div style={wrap}>
    <style>{`
      .backtest-top-grid { grid-template-columns: minmax(0, 1.65fr) minmax(0, .8fr) !important; }
      .backtest-panel, .backtest-top-grid > *, .backtest-page-wrap { min-width: 0; }
      .backtest-model-grid { grid-template-columns: repeat(2, minmax(0, 1fr)) !important; }
      @media (max-width: 1100px) { .backtest-top-grid { grid-template-columns: minmax(0, 1fr) !important; } }
      @media (max-width: 680px) { .backtest-model-grid { grid-template-columns: minmax(0, 1fr) !important; } }
    `}</style>
    <PageHeader label="Private Research" title="Playbook Backtest" description="My Playbook V1 - Conservative" actions={<span style={founderBadge}>Founder only</span>}/>
    {listFailed && <div role="alert" style={errorStyle}>Unable to load prior backtests.</div>}
    {error && <div role="alert" style={errorStyle}>
      {error} {run && <button style={neutralButton()} onClick={() => selectRun(run)}>Retry {run.status === "COMPLETED" ? "trades" : "status"}</button>}
    </div>}
    <div className="backtest-top-grid" style={topGrid}><Configuration config={config} update={update} advanced={advanced} setAdvanced={setAdvanced} onSubmit={submit} running={submitting || (!!run && ["QUEUED", "RUNNING"].includes(run.status))}/><RunStatus run={run} result={result}/></div>
    {result && <><Panel><PerformanceSummary result={result}/></Panel><Panel><EquityCurve a={result.modelA?.equityCurve ?? []} b={result.modelB?.equityCurve ?? []} mode={equityMode} onMode={setEquityMode}/></Panel><Panel><Breakdowns data={result.breakdowns ?? {}} active={breakdown} onActive={setBreakdown}/></Panel><Panel><SetupDiagnostics result={result}/></Panel></>}
    {run?.status === "COMPLETED" && !error && trades === null && <p role="status">Loading backtest trades…</p>}
    {trades?.length === 0 && <p role="status">No trades for this run.</p>}
    {trades && trades.length > 0 && <Panel><TradeExplorer trades={trades} direction={direction} outcome={outcome} weekday={weekday} month={month} setDirection={resetPage(setDirection)} setOutcome={resetPage(setOutcome)} setWeekday={resetPage(setWeekday)} setMonth={resetPage(setMonth)} page={page} setPage={setPage} onSelect={setSelected} onChart={(trade, trigger) => openTradeChart(trade, "EXPLORE", trigger)}/></Panel>}
    <BacktestReviewQueue trades={reviewTrades} onView={(trade, trigger) => openTradeChart(trade, "REVIEW", trigger)}/>
    {chartTrade && chartMode && run && <div ref={chartReviewRef} tabIndex={-1} aria-label="Chart Review workspace" style={chartReview}><BacktestTradeChart runId={run.id} tradeId={chartTrade.id} chartMode={chartMode} reviewTrades={reviewTrades} onNavigate={trade => openTradeChart(trade, "REVIEW")} onClose={closeChart}/></div>} {selected && <TradeDetail trade={selected} onClose={() => setSelected(null)}/>}<RecentRuns runs={runs} onSelect={selectRun}/>
  </div>;
}

function Configuration({ config, update, advanced, setAdvanced, onSubmit, running }: { config: BacktestConfig; update: <K extends keyof BacktestConfig>(key: K, value: BacktestConfig[K]) => void; advanced: boolean; setAdvanced: (value: boolean) => void; onSubmit: () => void; running: boolean }) { return <Panel><h2 style={sectionHeading}>Backtest Configuration</h2><p style={subtext}>Stored 1-minute data only. No live market-data request is made.</p><div style={grid}><Field label="Instrument"><select value={config.instrument} onChange={e => update("instrument", e.target.value as "NQ" | "ES")}><option>NQ</option><option>ES</option></select></Field><Field label="Start date"><input type="date" value={config.startDate} onChange={e => update("startDate", e.target.value)}/></Field><Field label="End date"><input type="date" max={today} value={config.endDate} onChange={e => update("endDate", e.target.value)}/></Field><Field label="Direction"><select value={config.direction} onChange={e => update("direction", e.target.value as BacktestConfig["direction"])}><option>BOTH</option><option>LONG</option><option>SHORT</option></select></Field></div><h3 style={groupTitle}>Execution Rules</h3><div style={grid}><Field label="Context start"><input type="time" value={config.contextStart} onChange={e => update("contextStart", e.target.value)}/></Field><Field label="Entry start"><input type="time" value={config.entryStart} onChange={e => update("entryStart", e.target.value)}/></Field><Field label="Entry end"><input type="time" value={config.entryEnd} onChange={e => update("entryEnd", e.target.value)}/></Field><Field label="Max trades / session"><input type="number" min="1" value={config.maxTradesPerSession} onChange={e => update("maxTradesPerSession", Number(e.target.value))}/></Field><Field label="IFVG confirmation"><select value={String(config.requireIfvgConfirmation)} onChange={e => update("requireIfvgConfirmation", e.target.value === "true")}><option value="true">Required</option><option value="false">Not required</option></select></Field><Field label="Ambiguity policy"><select value={config.ambiguityPolicy} onChange={e => update("ambiguityPolicy", e.target.value as BacktestConfig["ambiguityPolicy"])}><option value="CONSERVATIVE_STOP_FIRST">{humanize("CONSERVATIVE_STOP_FIRST")}</option></select></Field></div><button style={{ ...neutralButton(advanced), marginTop: 16 }} aria-expanded={advanced} onClick={() => setAdvanced(!advanced)}>Advanced Rules</button>{advanced && <div style={grid}><Field label="Minimum target R"><input type="number" min="0" step=".05" value={config.minimumTargetR} onChange={e => update("minimumTargetR", Number(e.target.value))}/></Field><Field label="Target lookback (trading days)"><input type="number" min="1" value={config.targetSwingLookbackTradingDays} onChange={e => update("targetSwingLookbackTradingDays", Number(e.target.value))}/></Field><Field label="Runner additional R"><input type="number" min="0" step=".05" value={config.minimumRunnerAdditionalR} onChange={e => update("minimumRunnerAdditionalR", Number(e.target.value))}/></Field><Field label="Runner lookback (trading days)"><input type="number" min="1" value={config.runnerObjectiveLookbackTradingDays} onChange={e => update("runnerObjectiveLookbackTradingDays", Number(e.target.value))}/></Field></div>}<button style={primaryButton} onClick={onSubmit} disabled={running}>{running ? "Running Backtest..." : "Run Backtest"}</button></Panel>; }
function Field({ label, children }: { label: string; children: ReactNode }) { return <label style={field}><span>{label}</span>{children}</label>; }
function RunStatus({ run, result }: { run: BacktestRun | null; result?: BacktestResult }) { if (!run) return <Panel><h2 style={sectionHeading}>Run Status</h2><p style={subtext}>Choose a bounded research window, then inspect the completed deterministic run.</p></Panel>; const completed = run.status === "COMPLETED"; return <Panel><span style={statusPill(completed ? "complete" : run.status === "FAILED" ? "failed" : "running")}>{completed ? "Completed" : humanize(run.status)}</span><h2 style={{ ...sectionHeading, marginTop: 12 }}>{run.instrument} · {formatDateRange(run.startDate, run.endDate)}</h2><p style={subtext}>Playbook V1 Conservative</p>{completed ? <p style={{ color: "#e2e8f0", marginTop: 20 }}>{formatNumber(result?.acceptedCanonicalTrades ?? 0)} trade{(result?.acceptedCanonicalTrades ?? 0) === 1 ? "" : "s"} from {formatNumber(result?.candidateSetups ?? 0)} candidate{(result?.candidateSetups ?? 0) === 1 ? "" : "s"}</p> : <p style={{ ...subtext, color: run.status === "FAILED" ? "#fecaca" : "#cbd5e1" }}>{run.errorMessage ?? "Preparing the deterministic research run."}</p>}</Panel>; }
function RecentRuns({ runs, onSelect }: { runs: BacktestRun[]; onSelect: (run: BacktestRun) => void }) { return <Panel><h2 style={sectionHeading}>Recent Runs</h2><div style={{ display: "grid", gap: 8, marginTop: 12 }}>{runs.map(item => <button key={item.id} style={runRow} onClick={() => onSelect(item)}><span>#{item.id}</span><span>{item.instrument} · {item.startDate} to {item.endDate}</span><strong>{humanize(item.status)}</strong></button>)}</div></Panel>; }
function TradeDetail({ trade, onClose }: { trade: BacktestTrade; onClose: () => void }) { return <Panel><div style={heading}><div><h2 style={sectionHeading}>Trade Detail</h2><p style={subtext}>Deterministic setup facts</p></div><button style={neutralButton()} onClick={onClose}>Close</button></div><div style={facts}>{[["Date",trade.tradeDate],["Instrument",trade.instrument ?? "-"],["Instrument ID",String(trade.instrumentId ?? "-")],["Direction",trade.direction],["Entry",formatPrice(trade.entryPrice)],["Stop",formatPrice(trade.stopPrice)],["TP1",formatPrice(trade.tp1Price)],["Runner",formatPrice(trade.runnerTargetPrice)],["Model A",formatR(trade.modelAR)],["Model B",formatR(trade.modelBR)]].map(([label,value]) => <div key={label}><span>{label}</span><strong>{value}</strong></div>)}</div></Panel>; }
function Panel({ children }: { children: ReactNode }) { return <section className="backtest-panel" style={panel}>{children}</section>; }

const wrap: CSSProperties = { display: "grid", gap: 24, maxWidth: 1440, width: "100%", minWidth: 0, margin: "0 auto" }; const chartReview: CSSProperties = { minWidth: 0, outline: "none", scrollMarginTop: 18 }; const topGrid: CSSProperties = { display: "grid", gridTemplateColumns: "minmax(0, 1.65fr) minmax(0, .8fr)", gap: 20, minWidth: 0 }; const panel: CSSProperties = { minWidth: 0, border: "1px solid rgba(148,163,184,.18)", borderRadius: 10, padding: 22, background: "rgba(15,23,42,.62)", boxShadow: "0 14px 36px rgba(0,0,0,.16)" }; const founderBadge: CSSProperties = { border: "1px solid rgba(45,212,191,.42)", borderRadius: 999, padding: "6px 10px", color: "#99f6e4", background: "rgba(13,148,136,.12)", fontSize: 12, fontWeight: 800 }; const errorStyle: CSSProperties = { ...panel, padding: 12, color: "#fecaca", borderColor: "rgba(248,113,113,.5)" }; const grid: CSSProperties = { display: "grid", gridTemplateColumns: "repeat(auto-fit,minmax(min(100%,145px),1fr))", gap: 12, marginTop: 14, minWidth: 0 }; const groupTitle: CSSProperties = { margin: "20px 0 0", fontSize: 13, color: "#e2e8f0" }; const field: CSSProperties = { display: "grid", gap: 6, minWidth: 0, color: "#94a3b8", fontSize: 12 }; const primaryButton: CSSProperties = { marginTop: 20, border: "1px solid #14b8a6", borderRadius: 6, padding: "10px 14px", background: "#0f766e", color: "white", fontWeight: 800, cursor: "pointer" }; const statusPill = (kind: string): CSSProperties => ({ display: "inline-flex", borderRadius: 999, padding: "4px 8px", fontSize: 11, fontWeight: 800, color: kind === "complete" ? "#99f6e4" : kind === "failed" ? "#fecaca" : "#bfdbfe", background: kind === "complete" ? "rgba(13,148,136,.16)" : kind === "failed" ? "rgba(190,24,93,.16)" : "rgba(37,99,235,.16)" }); const runRow: CSSProperties = { display: "grid", gridTemplateColumns: "48px minmax(0, 1fr) auto", gap: 10, alignItems: "center", textAlign: "left", padding: "10px 12px", borderRadius: 6, border: "1px solid rgba(148,163,184,.15)", background: "rgba(2,6,23,.22)", color: "#cbd5e1", cursor: "pointer" }; const heading: CSSProperties = { display: "flex", justifyContent: "space-between", gap: 12, flexWrap: "wrap" }; const facts: CSSProperties = { display: "grid", gridTemplateColumns: "repeat(auto-fit,minmax(140px,1fr))", gap: 12, marginTop: 16, minWidth: 0 };
