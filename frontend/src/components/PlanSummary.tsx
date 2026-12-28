type Counts = { tradeCount: number; assessedTrades?: number; planFollowed?: number };

const percent = new Intl.NumberFormat("en-US", { style: "percent", maximumFractionDigits: 2 });

// Sum the underlying counts before dividing. A missing measurement from an older
// response is not evidence that a customer left every trade unassessed.
export default function PlanSummary({ counts }: { counts: Counts[] }) {
  let total = 0, assessed = 0, followed = 0;
  for (const { tradeCount, assessedTrades, planFollowed } of counts) {
    if (assessedTrades == null || planFollowed == null ||
        planFollowed < 0 || planFollowed > assessedTrades || assessedTrades > tradeCount) {
      return <p role="status">Plan assessment data unavailable.</p>;
    }
    total += tradeCount;
    assessed += assessedTrades;
    followed += planFollowed;
  }
  if (!total) return null; // The enclosing period or session owns the empty state.
  const unknown = total - assessed;
  return (
    <section aria-label="Plan assessment" style={{
      display: "grid", gap: 6, padding: 16, marginBlock: 16, background: "#0f1d32",
      color: "#cbd5e1", border: "1px solid #334155", borderRadius: 14, lineHeight: 1.5,
    }}>
      <strong style={{ color: "#f1f5f9" }}>Plan adherence · {assessed ? percent.format(followed / assessed) : "Not assessed"}</strong>
      {assessed > 0 && <span>{followed} of {assessed} assessed {assessed === 1 ? "trade" : "trades"} followed the plan.</span>}
      <span>Assessment coverage · {percent.format(assessed / total)} · {assessed} of {total} assessed.</span>
      {unknown > 0 && <span>{unknown} {unknown === 1 ? "trade" : "trades"} not assessed.</span>}
    </section>
  );
}
