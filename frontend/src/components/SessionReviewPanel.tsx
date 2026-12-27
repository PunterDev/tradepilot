import TradingDates from "./TradingDates";
import PlanSummary from "./PlanSummary";
import { useBillingUsage } from "../hooks/useBillingUsage";
import { quoteBalance } from "../api/generation";
import { financialTone, measurement, riskMultiple } from "../utils/financial";
import SavedAnalysisNote from "./SavedAnalysisNote";
import { useEffect, useLayoutEffect, useRef, useMemo, useState, type CSSProperties } from "react";
import {
  generateSessionReview,
  getSessionReview,
  type SessionReview,
  type SessionReviewTrade,
  type SessionTimelineTrade,
} from "../api/sessionReviewApi";
import { getExecutionSession, type ExecutionSessionSummary, type PlanComparisonItem } from "../api/executionApi";
import { trackFeatureUsage } from "../api/featureUsageApi";
import type { TradingAccount } from "../api/accountApi";
import type { SelectedAccountId } from "../types/dashboard";
import type { DailyPnl } from "../utils/dashboardUtils";
import { financial, latestDay, marketDate } from "../utils/performance";
import { useSearchParams } from "react-router-dom";
import AccountSurvivalReview from "./AccountSurvivalReview";

type Props = {
  accounts: TradingAccount[];
  selectedAccountId: SelectedAccountId;
  days: DailyPnl[];
  onTradeSelect: (tradeId: number) => void;
  v2FeaturesEnabled: boolean;
};

export default function SessionReviewPanel({ accounts, selectedAccountId, days, onTradeSelect, v2FeaturesEnabled }: Props) {
  const credits = quoteBalance(useBillingUsage().usage, "SESSION_REVIEW");
  const cannotGenerate = credits === undefined || credits < 2;
  const defaultAccountId = typeof selectedAccountId === "number" ? selectedAccountId : "";
  const [params] = useSearchParams();
  const defaultDate = useMemo(() => {
    const today = marketDate();
    const linked = params.get("date");
    if (defaultAccountId && params.get("accountId") === String(defaultAccountId) &&
        linked && linked <= today && days.some(d => d.date === linked)) return linked;
    return defaultAccountId ? latestDay(days, today)?.date ?? today : today;
  }, [days, defaultAccountId, params]);

  const [accountId, setAccountId] = useState<number | "">(defaultAccountId);
  const [date, setDate] = useState(defaultDate);
  const [review, setReview] = useState<SessionReview | null>(null);
  const [execution, setExecution] = useState<ExecutionSessionSummary | null>(null);
  const [loading, setLoading] = useState(false);
  const [generating, setGenerating] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [trackedExecutionKey, setTrackedExecutionKey] = useState("");

  const request = useRef(0);
  const selectedManually = useRef(false);
  useLayoutEffect(() => {
    selectedManually.current = false;
    setAccountId(defaultAccountId);
    setDate(defaultDate);
  }, [defaultAccountId]);

  useLayoutEffect(() => {
    if (!selectedManually.current) setDate(defaultDate);
  }, [defaultDate]);

  useLayoutEffect(() => {
    setReview(null);
    setExecution(null);
    setGenerating(false);
    setLoading(false);
    setError(null);
    if (accountId && date) void loadReview(accountId, date);
    return () => { ++request.current; };
  }, [accountId, date, v2FeaturesEnabled]);

  useEffect(() => {
    if (!v2FeaturesEnabled || !execution || !accountId || !date) return;
    const key = `${accountId}:${date}`;
    if (trackedExecutionKey === key) return;
    setTrackedExecutionKey(key);
    void trackFeatureUsage("EXECUTION_ENGINE").catch(() => undefined);
  }, [accountId, date, execution, trackedExecutionKey, v2FeaturesEnabled]);

  async function loadReview(nextAccountId: number, nextDate: string) {
    const id = ++request.current;
    setLoading(true);
    setError(null);
    try {
      const [nextReview, nextExecution] = await Promise.all([
        getSessionReview(nextAccountId, nextDate),
        v2FeaturesEnabled ? getExecutionSession(nextAccountId, nextDate).catch(() => null) : Promise.resolve(null),
      ]);
      if (id !== request.current) return;
      if (nextReview.accountId !== nextAccountId || nextReview.date !== nextDate) throw new Error();
      setReview(nextReview);
      setExecution(nextExecution?.accountId === nextAccountId && nextExecution.date === nextDate ? nextExecution : null);
    } catch {
      if (id !== request.current) return;
      setReview(null);
      setExecution(null);
      setError("Unable to load this session review.");
    } finally {
      if (id === request.current) setLoading(false);
    }
  }

  async function handleGenerate(forceRefresh: boolean) {
    if (!accountId || !date || !review || loading || generating) return;
    const id = ++request.current;
    setGenerating(true);
    setError(null);
    try {
      const nextReview = await generateSessionReview({ accountId, date, forceRefresh });
      if (id !== request.current) return;
      if (nextReview.accountId !== accountId || nextReview.date !== date) throw new Error();
      const summary = v2FeaturesEnabled ? await getExecutionSession(accountId, date).catch(() => null) : null;
      if (id !== request.current) return;
      setReview(nextReview);
      setExecution(summary?.accountId === accountId && summary.date === date ? summary : null);
    } catch (err: any) {
      if (id !== request.current) return;
      setError(err?.response?.data?.message || "No new result confirmed. Check your saved review and balance before retrying.");
    } finally {
      if (id === request.current) setGenerating(false);
    }
  }

  const timelineTrades: SessionTimelineTrade[] = review?.timelineTrades?.length
    ? review.timelineTrades
    : review?.trades.map((trade) => ({
        tradeId: trade.id,
        symbol: trade.symbol,
        side: trade.side,
        entryTime: trade.entryTime,
        exitTime: trade.exitTime,
        quantity: trade.quantity,
        pnl: trade.pnlAmount,
        setup: trade.setup,
        outcome: timelineOutcome(measurement(trade.pnlAmount)),
      })) ?? [];
  const hasTrades = timelineTrades.length > 0;
  const priced = timelineTrades.filter(trade => measurement(trade.pnl) != null).length;
  const ruleForTomorrow = review?.aiSessionReview?.oneRuleForTomorrow || review?.worstTradeWhy || "Review the timeline, then define one rule before the next session.";

  return (
    <section style={shell}>
      <div style={topDeck}>
        <div style={controlGrid}>
          <Control label="Account">
            <select value={accountId} onChange={event => { selectedManually.current = true; setAccountId(Number(event.target.value)); }} style={input}>
              <option value="" disabled>Select one trading account</option>
              {accounts.map((account) => <option key={account.id} value={account.id}>{account.name}</option>)}
            </select>
          </Control>
          <Control label="Trading Date">
            <input type="date" value={date} onChange={event => { selectedManually.current = true; setDate(event.target.value); }} style={input} />
          </Control>
          <button type="button" disabled={!review?.previousTradingDay} onClick={() => { selectedManually.current = true; if (review?.previousTradingDay) setDate(review.previousTradingDay); }} style={subtleButton(!review?.previousTradingDay)}>Previous Day</button>
          <button type="button" disabled={!review?.nextTradingDay} onClick={() => { selectedManually.current = true; if (review?.nextTradingDay) setDate(review.nextTradingDay); }} style={subtleButton(!review?.nextTradingDay)}>Next Day</button>
          {review?.aiSessionReview ? <span>Saved review · Free to read</span> :
            <button type="button" disabled={!hasTrades || generating || cannotGenerate} onClick={() => void handleGenerate(false)}
              style={primaryButton(!hasTrades || generating || cannotGenerate)}>
              {generating ? "Generating..." : credits === undefined ? "Credits unavailable" : cannotGenerate
                ? `Need 2 credits · ${credits} available` : "Generate Review · 2 credits"}
            </button>}
        </div>

        <TradingDates />
        {!accountId && <p role="status" style={loadingBox}>Select one trading account to review its session and risk.</p>}
        {error && <div style={errorBox}>{error}</div>}
        {loading && <div style={loadingBox}>Loading session film...</div>}
        {review?.noTrades && (
          <div style={loadingBox}>
            Import trades for this session to generate AI review. No AI credits were used.
          </div>
        )}

        {review && (
          <>
            <div style={headlineGrid}>
              <div style={gradeCard(review.sessionGrade)}>
                <span style={smallLabel}>Session Grade</span>
                <strong style={{ fontSize: 52, lineHeight: 1 }}>{review.sessionGrade ?? "N/A"}</strong>
              </div>
              <Metric label="Recorded P&L" value={financial(review.netPnl ?? review.totalPnl)} tone={financialTone(review.netPnl ?? review.totalPnl)} />
              <Metric label="Trades" value={String(review.totalTrades ?? review.trades.length)} />
              <Metric label="Win Rate" value={financial(review.winRate, "percent")} />
              <Metric label="Profit Factor" value={financial(review.profitFactorExact ?? review.profitFactor, "ratio")} />
              <Metric label="Average Win" value={financial(review.averageWinner)} />
              <Metric label="Average Loss" value={financial(review.averageLoser)} />
              <Metric label="Expectancy / trade" value={financial(review.expectancy)} />
              {review.sessionDisciplineScore == null
                ? <Metric label="Discipline score" value="N/A" />
                : <Metric label="Discipline" value={review.sessionDisciplineScore + "/100"} tone={review.sessionDisciplineScore >= 80 ? "positive" : "negative"} />}
            </div>

            <p style={{ color: "#94a3b8" }}>Recorded USD · Topstep gross, fees unknown.
              Flats count in win rate. Profit factor needs a loss. Replay highlights treat ±$5 as scratch.
              {priced < timelineTrades.length && ` ${priced} of ${timelineTrades.length} trades priced.`}</p>
            <PlanSummary counts={review.trades.map(trade => ({
              tradeCount: 1,
              assessedTrades: typeof trade.followedPlan === "boolean" ? 1 : 0,
              planFollowed: trade.followedPlan === true ? 1 : 0,
            }))} />
            {review.aiSessionReview && <SavedAnalysisNote generatedAt={review.aiSessionReview.generatedAt} />}
            {execution && <SessionExecutionCard execution={execution} />}
            {accountId && <AccountSurvivalReview accountId={accountId} date={date} />}

            {!hasTrades ? (
              <EmptyFilm />
            ) : (
              <div style={filmLayout}>
                <main>
                  <section style={panel}>
                    <div style={sectionHeader}>
                      <div>
                        <div style={eyebrow}>Game Film</div>
                        <h2 style={sectionTitle}>Session Timeline</h2>
                      </div>
                      <span style={muted}>{timelineTrades.length} executions</span>
                    </div>
                    <div style={timeline}>
                      {timelineTrades.map((trade, index) => (
                        <TimelineTrade key={trade.tradeId} trade={trade} index={index} onTradeSelect={onTradeSelect} />
                      ))}
                    </div>
                  </section>

                  <section style={panel}>
                    <div style={eyebrow}>Session Story · Trading observation</div>
                    <p style={storyText}>{review.sessionStory}</p>
                  </section>

                  <div style={twoCol}>
                    <TradeSpotlight title="Best Trade" trade={review.bestTrade} why={review.bestTradeWhy} emptyLabel="No meaningful winner" positive />
                    <TradeSpotlight title="Worst Trade" trade={review.worstTrade} why={review.worstTradeWhy} emptyLabel="No meaningful loser" />
                  </div>

                  <section style={panel}>
                    <div style={sectionHeader}>
                      <div>
                        <div style={eyebrow}>Mistake Detector</div>
                        <h2 style={sectionTitle}>Detected Issues</h2>
                      </div>
                    </div>
                    {review.detectedMistakes?.length ? (
                      <div style={mistakeGrid}>
                        {review.detectedMistakes.map((mistake) => (
                          <div key={mistake.type} style={mistakeCard(mistake.severity)}>
                            <strong>{mistake.title}</strong>
                            <p>{mistake.description}</p>
                          </div>
                        ))}
                      </div>
                    ) : (
                      <p style={muted}>No major session mistakes detected from the available trade data.</p>
                    )}
                  </section>

                  <section style={panel}>
                    <div style={eyebrow}>Replay Insights</div>
                    <div style={insightGrid}>
                      <Insight label="First Trade" value={tradeLabel(review.replayInsights?.firstTrade)} />
                      <Insight label="Last Trade" value={tradeLabel(review.replayInsights?.lastTrade)} />
                      <Insight label="Largest Winner" value={tradeLabel(review.replayInsights?.largestWinner, "No meaningful winner")} />
                      <Insight label="Largest Loser" value={tradeLabel(review.replayInsights?.largestLoser, "No meaningful loser")} />
                      <Insight label="Longest Hold" value={holdLabel(review.replayInsights?.longestHold, review.replayInsights?.longestHoldMinutes)} />
                      <Insight label="Shortest Hold" value={holdLabel(review.replayInsights?.shortestHold, review.replayInsights?.shortestHoldMinutes)} />
                      <Insight label="Best Hour" value={hourLabel(review.replayInsights?.bestTradingHour, review.replayInsights?.bestTradingHourPnl, "No profitable hour")} />
                      <Insight label="Worst Hour" value={hourLabel(review.replayInsights?.worstTradingHour, review.replayInsights?.worstTradingHourPnl, "No losing hour")} />
                    </div>
                  </section>
                </main>

                <aside style={sideRail}>
                  <section style={ruleCard}>
                    <div style={eyebrow}>{review.aiSessionReview?.oneRuleForTomorrow ? "Saved coaching suggestion" : "Review prompt"}</div>
                    <p>{ruleForTomorrow}</p>
                    <p style={{ ...muted, fontSize: 14, fontWeight: 500 }}>Guidance only. See Account Survival for accepted commitments.</p>
                  </section>

                  <section style={panel}>
                    <div style={sectionHeader}>
                      <div>
                        <div style={eyebrow}>{review.aiSessionReview ? "Saved AI coaching" : generating ? "Generating AI coaching…" : "Session review"}</div>
                        <h2 style={sectionTitle}>{review.aiSessionReview ? "Coach Notes" : "AI coaching"}</h2>
                      </div>
                    </div>
                    {review.aiSessionReview && <p style={muted}>Saved commentary for {review.date}. Current figures use the latest records and may differ from the original review.</p>}
                    {review.aiReviewCached && <p style={cached}>Cached review. No credits used.</p>}
                    {review.aiSessionReview ? (
                      <div style={coachGrid}>
                        <CoachBlock title="Session Summary" value={review.aiSessionReview.summary} />
                        <CoachBlock title="What Went Well" value={review.aiSessionReview.whatWentWell} />
                        <CoachBlock title="What Hurt Performance" value={review.aiSessionReview.whatHurtPerformance} />
                        <CoachBlock title="Emotional Pattern" value={review.aiSessionReview.emotionalPattern} />
                        <CoachBlock title="Execution Pattern" value={review.aiSessionReview.executionPattern} />
                        <CoachBlock title="Risk Management" value={review.aiSessionReview.riskManagementPattern} />
                      </div>
                    ) : (
                      <p style={muted}>No AI review is displayed. The session story and review prompt are rule-based. Generate a review to add AI coaching.</p>
                    )}
                  </section>
                </aside>
              </div>
            )}
          </>
        )}
      </div>
    </section>
  );
}

function SessionExecutionCard({ execution }: { execution: ExecutionSessionSummary }) {
  return (
    <section style={executionPanel}>
      <div style={sectionHeader}>
        <div>
          <div style={eyebrow}>Execution Engine</div>
          <h2 style={sectionTitle}>Process Review</h2>
        </div>
        <strong style={{ color: "#f8fafc", fontSize: 24 }}>{execution.sessionExecutionScore ?? "N/A"} / 100</strong>
      </div>
      <div style={executionMetricGrid}>
        <ExecutionMiniMetric label="Clean Wins" value={String(execution.cleanWins)} />
        <ExecutionMiniMetric label="Clean Losses" value={String(execution.cleanLosses)} />
        <ExecutionMiniMetric label="Undisciplined Wins" value={String(execution.undisciplinedWins)} warning />
        <ExecutionMiniMetric label="Undisciplined Losses" value={String(execution.undisciplinedLosses)} warning />
        <ExecutionMiniMetric label="Avoidable Impact" value={riskMultiple(execution.avoidableImpactR)} warning={toNumber(execution.avoidableImpactR) < 0} />
      </div>
      <p style={{ ...muted, marginTop: 12 }}>{execution.processBreakPoint}</p>
      {execution.evidenceCoveragePercent != null && (
        <p style={{ ...muted, marginTop: 8 }}>
          {execution.evidenceConfidence === "LOW" || execution.evidenceConfidence === "VERY_LOW"
            ? "Based on limited execution evidence"
            : `Evidence coverage: ${execution.evidenceCoveragePercent}%`}
        </p>
      )}
      {execution.preAnalysisComparison?.planAvailable && (
        <div style={planAlignmentBox}>
          <strong>Plan vs Execution</strong>
          <div style={{ display: "grid", gap: 7, marginTop: 9 }}>
            {execution.preAnalysisComparison.comparisons.slice(0, 5).map((item) => (
              <PlanAlignmentLine key={item.type} item={item} />
            ))}
          </div>
        </div>
      )}
      {execution.noTradeEvaluation && execution.noTradeEvaluation.status !== "NOT_APPLICABLE" && (
        <div style={noTradeBox(execution.noTradeEvaluation.status)}>
          <strong>Session Decision: {humanize(execution.noTradeEvaluation.status)}</strong>
          <p>{execution.noTradeEvaluation.message}</p>
        </div>
      )}
      {execution.lossResponse && (
        <div style={lossResponseBox}>
          <strong>Loss Response: {humanize(execution.lossResponse.classification)}</strong>
          <p>{execution.lossResponse.message}</p>
        </div>
      )}
    </section>
  );
}

function PlanAlignmentLine({ item }: { item: PlanComparisonItem }) {
  return (
    <div style={{ display: "flex", justifyContent: "space-between", gap: 12, color: "#cbd5e1", fontSize: 13 }}>
      <span>{humanize(item.type)}</span>
      <strong style={{ color: item.status === "VIOLATED" ? "#fda4af" : item.status === "PARTIAL" ? "#fde68a" : item.status === "ALIGNED" ? "#bbf7d0" : "#94a3b8" }}>
        {humanize(item.status)}
      </strong>
    </div>
  );
}

function ExecutionMiniMetric({ label, value, warning }: { label: string; value: string; warning?: boolean }) {
  return (
    <div style={executionMiniMetric}>
      <span style={smallLabel}>{label}</span>
      <strong style={{ color: warning ? "#fda4af" : "#e0f2fe" }}>{value}</strong>
    </div>
  );
}

function Control({ label, children }: { label: string; children: React.ReactNode }) {
  return <label style={{ display: "grid", gap: 7 }}><span style={smallLabel}>{label}</span>{children}</label>;
}

function Metric({ label, value, tone }: { label: string; value: string; tone?: "positive" | "negative" }) {
  return <div style={metricCard}><span style={smallLabel}>{label}</span><strong style={{ overflowWrap: "anywhere", color: tone === "positive" ? "#6ee7b7" : tone === "negative" ? "#fda4af" : "#f8fafc" }}>{value}</strong></div>;
}

function TimelineTrade({ trade, index, onTradeSelect }: { trade: SessionTimelineTrade; index: number; onTradeSelect: (tradeId: number) => void }) {
  const pnl = toNumber(trade.pnl);
  return (
    <button type="button" onClick={() => onTradeSelect(trade.tradeId)} style={timelineCard(pnl)}>
      <div style={{ flex: "1 1 150px", display: "grid", gap: 5 }}>
        <span style={timeBlock}>Entry · {formatTime(trade.entryTime)}</span>
        <strong>{index + 1}. {trade.symbol} {trade.side}</strong>
        <span>{humanize(trade.setup)} · {measurement(trade.pnl) == null ? "N/A" : humanize(timelineOutcome(pnl)) + (pnl !== 0 && Math.abs(pnl) <= 5 ? " · Scratch" : "")}</span>
      </div>
      <strong style={{ color: pnl > 0 ? "#6ee7b7" : pnl < 0 ? "#fda4af" : "#cbd5e1", fontSize: 20 }}>{financial(trade.pnl)}</strong>
    </button>
  );
}

function TradeSpotlight({
  title,
  trade,
  why,
  emptyLabel,
  positive,
}: {
  title: string;
  trade?: SessionReviewTrade | null;
  why?: string;
  emptyLabel: string;
  positive?: boolean;
}) {
  return (
    <section style={spotlight(positive, !trade)}>
      <div style={smallLabel}>{title}</div>
      {trade ? (
        <>
          <h3>{trade.symbol} {trade.side}</h3>
          <strong>{financial(trade.pnlAmount)}</strong>
          <p>{humanize(trade.setup)} · {why}</p>
        </>
      ) : <p style={neutralEmptyText}>{emptyLabel}</p>}
    </section>
  );
}

function CoachBlock({ title, value }: { title: string; value?: string }) {
  return <div style={coachBlock}><span style={smallLabel}>{title}</span><p>{value || "Not available yet."}</p></div>;
}

function Insight({ label, value }: { label: string; value: string }) {
  return <div style={metricCard}><span style={smallLabel}>{label}</span><strong>{value}</strong></div>;
}

function EmptyFilm() {
  return <div style={emptyState}><strong>No trades on this date.</strong><span>Select a trading day with imported trades to review the session film.</span></div>;
}

function toNumber(value: number | string | null | undefined) { const parsed = Number(value ?? 0); return Number.isFinite(parsed) ? parsed : 0; }
function timelineOutcome(pnl: number | null) {
  if (pnl == null) return null;
  if (pnl === 0) return "BREAKEVEN";
  return pnl > 0 ? "WIN" : "LOSS";
}
function humanize(value?: string | null) { return value ? value.replace(/_/g, " ").toLowerCase().replace(/\b\w/g, (m) => m.toUpperCase()) : "Untagged"; }
function formatTime(value?: string) { if (!value) return "-"; return value.replace("T", " "); }
function tradeLabel(trade?: SessionTimelineTrade | null, fallback = "-") { return trade ? `${trade.symbol} ${trade.side ?? "UNKNOWN"} · ${financial(trade.pnl)}` : fallback; }
function holdLabel(trade?: SessionTimelineTrade | null, minutes?: number | null) { return trade ? `${trade.symbol} · ${minutes ?? 0}m` : "-"; }
function hourLabel(hour?: number | null, pnl?: number | string | null, fallback = "-") { return hour == null ? fallback : `${String(hour).padStart(2, "0")}:00 · ${financial(pnl)}`; }

const shell: CSSProperties = { marginTop: 8 };
const topDeck: CSSProperties = { display: "grid", gap: 18 };
const controlGrid: CSSProperties = { display: "grid", gridTemplateColumns: "repeat(auto-fit, minmax(150px, 1fr))", gap: 12, alignItems: "end" };
const input: CSSProperties = { width: "100%", padding: "12px 13px", borderRadius: 14, border: "1px solid rgba(148,163,184,0.24)", background: "rgba(2,6,23,0.72)", color: "#f8fafc", colorScheme: "dark" };
const headlineGrid: CSSProperties = { display: "grid", gridTemplateColumns: "repeat(auto-fit, minmax(130px, 1fr))", gap: 12 };
const filmLayout: CSSProperties = { display: "grid", gridTemplateColumns: "repeat(auto-fit, minmax(min(100%, 360px), 1fr))", gap: 24, alignItems: "start", overflow: "visible" };
const panel: CSSProperties = { padding: 20, borderRadius: 24, border: "1px solid rgba(56,189,248,0.18)", background: "linear-gradient(180deg, rgba(15,23,42,0.86), rgba(2,6,23,0.68))", boxShadow: "0 24px 80px rgba(0,0,0,0.24)", marginBottom: 18, minHeight: "auto", overflow: "visible" };
const executionPanel: CSSProperties = { ...panel, borderRadius: 8, borderColor: "rgba(96,165,250,0.28)", background: "rgba(15,23,42,0.86)" };
const sideRail: CSSProperties = { minWidth: 0, display: "flex", flexDirection: "column", gap: 24, minHeight: "auto", overflow: "visible" };
const sectionHeader: CSSProperties = { display: "flex", justifyContent: "space-between", gap: 12, alignItems: "center", flexWrap: "wrap" };
const sectionTitle: CSSProperties = { margin: "4px 0 0", color: "#f8fafc", fontSize: 24, letterSpacing: "-0.02em" };
const eyebrow: CSSProperties = { color: "#38bdf8", fontSize: 12, fontWeight: 950, textTransform: "uppercase", letterSpacing: "0.08em" };
const muted: CSSProperties = { color: "#94a3b8", lineHeight: 1.6 };
const smallLabel: CSSProperties = { color: "#94a3b8", fontSize: 11, fontWeight: 950, letterSpacing: "0.07em", textTransform: "uppercase" };
const metricCard: CSSProperties = { padding: 15, borderRadius: 18, border: "1px solid rgba(148,163,184,0.16)", background: "rgba(2,6,23,0.5)", display: "grid", gap: 8, color: "#f8fafc" };
const timeline: CSSProperties = { display: "grid", gap: 12, marginTop: 18 };
const timeBlock: CSSProperties = { overflowWrap: "anywhere", color: "#bae6fd", fontWeight: 950, fontSize: 13 };
const twoCol: CSSProperties = { display: "grid", gridTemplateColumns: "repeat(auto-fit, minmax(260px, 1fr))", gap: 18, marginBottom: 18 };
const storyText: CSSProperties = { color: "#dbeafe", fontSize: 19, lineHeight: 1.75, margin: "12px 0 0" };
const mistakeGrid: CSSProperties = { display: "grid", gap: 10, marginTop: 14 };
const insightGrid: CSSProperties = { display: "grid", gridTemplateColumns: "repeat(auto-fit, minmax(150px, 1fr))", gap: 12, marginTop: 16 };
const coachGrid: CSSProperties = { display: "grid", gap: 12, marginTop: 14 };
const cached: CSSProperties = { color: "#86efac", fontSize: 13, fontWeight: 800 };
const coachBlock: CSSProperties = { padding: 14, borderRadius: 16, border: "1px solid rgba(148,163,184,0.14)", background: "rgba(2,6,23,0.42)", color: "#cbd5e1" };
const ruleCard: CSSProperties = { ...panel, marginBottom: 0, borderColor: "rgba(147,197,253,0.36)", background: "linear-gradient(180deg, rgba(30,58,138,0.32), rgba(2,6,23,0.78))", fontSize: 20, lineHeight: 1.35, color: "#dbeafe", fontWeight: 900 };
const errorBox: CSSProperties = { padding: 13, borderRadius: 14, border: "1px solid rgba(251,113,133,0.28)", background: "rgba(127,29,29,0.22)", color: "#fecdd3", fontWeight: 800 };
const loadingBox: CSSProperties = { padding: 18, color: "#cbd5e1", borderRadius: 16, border: "1px solid rgba(56,189,248,0.18)", background: "rgba(8,47,73,0.22)" };
const emptyState: CSSProperties = { display: "grid", gap: 8, padding: 20, borderRadius: 18, border: "1px solid rgba(56,189,248,0.22)", background: "rgba(8,47,73,0.22)", color: "#cbd5e1" };
const neutralEmptyText: CSSProperties = { color: "#cbd5e1", fontWeight: 850, margin: "12px 0 0" };
const executionMetricGrid: CSSProperties = { display: "grid", gridTemplateColumns: "repeat(auto-fit, minmax(140px, 1fr))", gap: 10, marginTop: 16 };
const executionMiniMetric: CSSProperties = { padding: 12, borderRadius: 8, border: "1px solid rgba(148,163,184,0.16)", background: "rgba(2,6,23,0.42)", display: "grid", gap: 6 };
const lossResponseBox: CSSProperties = { marginTop: 14, padding: 14, borderRadius: 8, border: "1px solid rgba(251,191,36,0.26)", background: "rgba(113,63,18,0.14)", color: "#fde68a" };
const planAlignmentBox: CSSProperties = { marginTop: 14, padding: 14, borderRadius: 8, border: "1px solid rgba(56,189,248,0.22)", background: "rgba(8,47,73,0.2)", color: "#e0f2fe" };

function noTradeBox(status: string): CSSProperties {
  const positive = status === "SUCCESSFUL_NO_TRADE";
  const warning = status === "PLAN_VIOLATED_BY_TRADE";
  return {
    marginTop: 14,
    padding: 14,
    borderRadius: 8,
    border: positive ? "1px solid rgba(52,211,153,0.3)" : warning ? "1px solid rgba(251,113,133,0.3)" : "1px solid rgba(148,163,184,0.2)",
    background: positive ? "rgba(6,78,59,0.22)" : warning ? "rgba(127,29,29,0.2)" : "rgba(15,23,42,0.42)",
    color: positive ? "#dcfce7" : warning ? "#fecdd3" : "#cbd5e1",
  };
}

function gradeCard(grade?: string | null): CSSProperties {
  const color = !grade ? "#cbd5e1" : grade === "A+" || grade === "A" ? "#6ee7b7" : grade === "B" ? "#bae6fd" : grade === "C" ? "#fde68a" : "#fda4af";
  return { ...metricCard, borderColor: color, color, justifyContent: "center" };
}
function timelineCard(pnl: number): CSSProperties {
  const color = pnl > 0 ? "rgba(52,211,153,0.26)" : pnl < 0 ? "rgba(251,113,133,0.26)" : "rgba(148,163,184,0.18)";
  return { width: "100%", display: "flex", flexWrap: "wrap", alignItems: "center", gap: 10, padding: 16, borderRadius: 20, border: `1px solid ${color}`, background: "rgba(2,6,23,0.52)", color: "#f8fafc", textAlign: "left", cursor: "pointer" };
}
function spotlight(positive?: boolean, neutral?: boolean): CSSProperties {
  if (neutral) {
    return { padding: 20, borderRadius: 24, border: "1px solid rgba(148,163,184,0.22)", background: "rgba(15,23,42,0.42)", color: "#f8fafc" };
  }
  return { padding: 20, borderRadius: 24, border: `1px solid ${positive ? "rgba(52,211,153,0.28)" : "rgba(251,113,133,0.28)"}`, background: positive ? "rgba(6,78,59,0.24)" : "rgba(127,29,29,0.2)", color: "#f8fafc" };
}
function mistakeCard(severity: string): CSSProperties {
  return { padding: 15, borderRadius: 16, border: `1px solid ${severity === "HIGH" ? "rgba(251,113,133,0.32)" : "rgba(251,191,36,0.28)"}`, background: severity === "HIGH" ? "rgba(127,29,29,0.22)" : "rgba(113,63,18,0.18)", color: "#f8fafc" };
}
function primaryButton(disabled: boolean): CSSProperties {
  return { padding: "12px 15px", borderRadius: 14, border: "1px solid rgba(52,211,153,0.3)", background: "linear-gradient(135deg, #10b981, #38bdf8)", color: "#020617", fontWeight: 900, cursor: disabled ? "not-allowed" : "pointer", opacity: disabled ? 0.55 : 1 };
}
function subtleButton(disabled: boolean): CSSProperties {
  return { padding: "12px 14px", borderRadius: 14, border: "1px solid rgba(148,163,184,0.22)", background: "rgba(2,6,23,0.42)", color: "#cbd5e1", fontWeight: 850, cursor: disabled ? "not-allowed" : "pointer", opacity: disabled ? 0.45 : 1 };
}
