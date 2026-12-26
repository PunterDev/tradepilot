import { useEffect, useState } from "react";
import TradingDates from "../../components/TradingDates";
import { Link } from "react-router-dom";
import { acceptance, applicability, savedTerms } from "../../utils/protectionTerms";
import { getCommitmentEvaluation, type CommitmentEvaluation, getProtectionCommitment, getSurvivalAssessment, type ProtectionCommitment, type TurningPoint } from "../../api/accountSurvivalApi";
import PlanSummary from "../../components/PlanSummary";
import type { DailyPnl } from "../../utils/dashboardUtils";
import { financial, summarizeDays } from "../../utils/performance";
import { measurement } from "../../utils/financial";

type Props = {
  day: DailyPnl;
  accountId?: number;
  pro: boolean;
  showPlan: boolean;
  journey: boolean;
  dna: boolean;
  tradeId?: number;
  onTrade: (id: number) => void;
};

export default function SessionBrief({ day, accountId, pro, showPlan, journey, dna, tradeId, onTrade }: Props) {
  const { date } = day;
  const stats = summarizeDays([day]);
  const [point, setPoint] = useState<TurningPoint | null>();
  const [commitmentFailed, setCommitmentFailed] = useState(false);
  const [commitment, setCommitment] = useState<ProtectionCommitment | null>();
  const [evaluation, setEvaluation] = useState<CommitmentEvaluation | null>(null);
  const [attempt, retry] = useState(0);
  useEffect(() => {
    if (!pro || !accountId) return;
    let active = true;
    setPoint(undefined);
    setCommitment(undefined);
    setEvaluation(null);
    setCommitmentFailed(false);
    getSurvivalAssessment(accountId, date).then(result => {
      if (active) setPoint(result.accountId === accountId && result.sessionDate === date ? result.turningPoint ?? null : null);
    }).catch(() => { if (active) setPoint(null); });
    getProtectionCommitment(accountId, date).then(result => {
      if (!active || !result || result.accountId !== accountId || result.effectiveSessionDate !== date) return;
      setCommitment(result);
      if (result.status && !["ACCEPTED", "DRAFT"].includes(result.status)) {
        getCommitmentEvaluation(accountId, date).then(value => {
          if (active) setEvaluation(value);
        }).catch(() => { /* Preserve saved terms and leave the session unconfirmed. */ });
      }
    }).catch(() => { if (active) setCommitmentFailed(true); });
    return () => { active = false; };
  }, [accountId, date, pro, attempt]);

  const scoped = pro && !!accountId;
  // Never mix a cross-account counterfactual or a different revision with this day's totals.
  const supported = point?.detected && !point.crossAccountEvidence && !stats.unpriced &&
    stats.total != null && measurement(point.finalSessionPnl) === stats.total;
  const impact = supported ? measurement(point.netImpact) : null;
  const hypothetical = supported ? measurement(point.stopBeforeActionPnl) : null;
  return <section className="brief" aria-label="Latest performance">
    <div className="brief-grid">
      <div>
        <h2>{accountId ? "Latest session" : "Latest trading day"} · {date}</h2>
        <div className="brief-metrics">
          <div><span>Recorded P&amp;L</span><strong>{financial(stats.total)}</strong></div>
          <div><span>Trades</span><strong>{stats.trades}</strong></div>
          <div><span>Win rate</span><strong>{financial(stats.rate, "percent")}</strong></div>
        </div>
        <p>{stats.unpriced > 0 && <>{stats.trades - stats.unpriced} of {stats.trades} priced. Missing P&amp;L excluded. </>}USD · Topstep gross, fees unknown.</p>
        {showPlan && <PlanSummary counts={[day]} />}
      </div>
      <div>
        <h2>What stood out</h2>
        {!accountId ? <p>Select one account to review its trading behavior and commitments.</p>
          : !pro ? <p>Compare the entries and exits in your journal with your trading plan.</p>
          : point === undefined ? <p role="status">Checking session evidence…</p>
          : point === null ? <p>Session comparison unavailable. <button onClick={() => retry(n => n + 1)}>Retry comparison</button></p>
          : supported ? <>
            <p>{point.observableFacts?.[0] || "Review the turning point in Session Review."}</p>
            {impact !== null && hypothetical !== null ?
              <p>Stopping before that action would have left <b>{financial(hypothetical)}</b>. Hypothetical difference <b>{impact > 0 ? "+" : ""}{financial(impact)}</b> vs actual, not realized savings.</p>
              : <p>Comparison unavailable.</p>}
          </> : <p>{point.limitations?.find(l => l.startsWith("Comparison unavailable")) ||
              (point.detected ? "Comparison unavailable for this account view." : "No confirmed turning point. Review the day against your plan.")}</p>}
        {scoped ? <Link className="brief-action" to={`/session-review?accountId=${accountId}&date=${date}`}>Review session</Link>
          : tradeId && accountId ? <button className="brief-action" onClick={() => onTrade(tradeId)}>Review trade</button>
          : <Link className="brief-action" to="/calendar">Open calendar</Link>}
        {scoped && commitmentFailed && <p>Commitment details unavailable for this session.</p>}
        {scoped && commitment?.status && commitment.status !== "DRAFT" &&
          <section aria-label="Next-session protection">
            <p><b>Next-session protection</b> · {acceptance(commitment)}<br />
              {applicability(commitment, evaluation)}</p>
            <p>{savedTerms(commitment)}</p>
            <small>Saved terms from the {date} review. Self-directed, without broker enforcement.</small>
          </section>}
      </div>
    </div>
    <TradingDates />
    <nav aria-label="Continue reviewing">
      {scoped && tradeId && <button onClick={() => onTrade(tradeId)}>{stats.trades === 1 ? "Review first trade" : "Review trade"}</button>}
      {(scoped || tradeId && accountId) && <Link to="/calendar">Calendar &amp; journal</Link>}
      {scoped && <Link to="/coach">Saved daily &amp; weekly coaching</Link>}
      {scoped && journey && <Link to="/journey">Performance Journey</Link>}
      {scoped && dna && <Link to="/trading-dna">Trading DNA</Link>}
    </nav>
  </section>;
}
