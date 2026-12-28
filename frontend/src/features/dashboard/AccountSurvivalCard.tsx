import { useEffect, useState } from "react";
import { Link } from "react-router-dom";
import { getSurvivalAssessment, type SurvivalAssessment } from "../../api/accountSurvivalApi";
import { card, mutedText, sectionTitle } from "../../styles/dashboardStyles";

export default function AccountSurvivalCard({ accountId, name, pro }: { accountId?: number; name?: string; pro?: boolean }) {
  const [assessment, setAssessment] = useState<SurvivalAssessment | null>(null);
  const [failed, setFailed] = useState(false);
  useEffect(() => {
    let cancelled = false;
    if (!accountId) return;
    getSurvivalAssessment(accountId).then(value => {
      if (cancelled) return;
      if (value?.accountId !== accountId || !value.state) setFailed(true);
      else setAssessment(value);
    }).catch(() => { if (!cancelled) setFailed(true); });
    return () => { cancelled = true; };
  }, [accountId]);
  if (!accountId || failed || assessment?.accountId !== accountId) {
    return <section style={{ ...card, marginTop: 20 }}>
      <h2 style={sectionTitle}>Account Survival</h2>
      <p role="status" style={mutedText}>{!accountId
        ? "Select one trading account to see its risk assessment. All Accounts has no combined assessment."
        : failed ? "Risk assessment unavailable for this account. Reload to try again." : "Loading account assessment…"}</p>
    </section>;
  }
  const incomplete = !assessment || assessment.state === "INSUFFICIENT_DATA";
  return <section style={{ ...card, marginTop: 20 }} aria-labelledby="account-survival-title">
    <div style={{ display: "flex", justifyContent: "space-between", gap: 16, alignItems: "start", flexWrap: "wrap" }}>
      <div><p style={{ ...mutedText, margin: 0, fontSize: 12, textTransform: "uppercase" }}>Account Survival · {name} (#{accountId})</p><h2 id="account-survival-title" style={sectionTitle}>{incomplete ? "Setup needed" : humanize(assessment.state)}</h2></div>
      {pro && <Link to="/session-review" style={linkStyle}>Review account</Link>}
    </div>
    <p style={mutedText}>{assessment.sessionDate ? `Session ${assessment.sessionDate}`
      : assessment.calculatedAt ? `Calculated ${assessment.calculatedAt}` : "Assessment date unavailable"}</p>
    {incomplete ? <><p style={mutedText}>{pro ? "Complete your account risk profile to calculate account survival."
      : pro === false ? "Insufficient risk data. Risk profile setup in Session Review requires Pro."
      : "Insufficient risk data. Check Billing for plan access."}</p>{pro && <Link to="/session-review" style={linkStyle}>Complete risk profile</Link>}</> : <div style={grid}>
      <Metric label="Remaining buffer" value={assessment.remainingBuffer == null ? "Unavailable" : money(assessment.remainingBuffer)} /><Metric label="Typical-loss use" value={assessment.typicalLossBufferPercent == null ? "Unavailable" : `${number(assessment.typicalLossBufferPercent).toFixed(1)}%`} /><Metric label="Normal-loss capacity" value={assessment.normalLossCapacity == null ? "Unavailable" : `${number(assessment.normalLossCapacity).toFixed(1)} losses`} /><Metric label="Primary threat" value={assessment.primaryThreat} />
    </div>}
  </section>;
}
function Metric({ label, value }: { label: string; value: string }) { return <div style={{ minWidth: 0 }}><span style={{ ...mutedText, display: "block", fontSize: 12 }}>{label}</span><strong style={{ color: "#f8fafc", display: "block", marginTop: 4, overflowWrap: "anywhere" }}>{value}</strong></div>; }
const grid = { display: "grid", gridTemplateColumns: "repeat(auto-fit, minmax(150px, 1fr))", gap: 14 } as const;
const linkStyle = { color: "#5eead4", fontWeight: 700, textDecoration: "none" };
const number = (value: unknown) => { const parsed = Number(value ?? 0); return Number.isFinite(parsed) ? parsed : 0; };
const money = (value: unknown) => new Intl.NumberFormat("en-US", { style: "currency", currency: "USD" }).format(number(value));
const humanize = (value: string) => value.toLowerCase().replace(/_/g, " ").replace(/\b\w/g, (letter: string) => letter.toUpperCase());
