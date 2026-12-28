import { Link } from "react-router-dom";
import type { CSSProperties } from "react";
import type { DailyPnl } from "../../utils/dashboardUtils";
import { formatCurrency } from "../../utils/dashboardUtils";
import { financial, periodDays, summarizeDays } from "../../utils/performance";
import { useMemo } from "react";
import { card, mutedText, sectionTitle } from "../../styles/dashboardStyles";

type Props = {
  dailyPnl: DailyPnl[];
  today: string;
  accountId?: number;
  latest?: DailyPnl;
  totalTrades: number;
  winRate: number | null;
  worstDay: number;
  showTradingDnaEntryPoint: boolean;
};

export default function DashboardPreviewCards({
  dailyPnl,
  latest,
  today,
  accountId,
  totalTrades,
  winRate,
  worstDay,
  showTradingDnaEntryPoint,
}: Props) {
  const month = useMemo(() => summarizeDays(periodDays(dailyPnl, "month", today)), [dailyPnl, today]);

  return (
    <div style={grid}>
      <PreviewCard
        title="Latest Session"
        body={latest ? `${latest.date} · ${latest.tradeCount} trades · ${latest.unpriced ? "Incomplete" : formatCurrency(latest.totalPnl)}` : "No saved trading day through today."}
        meta={accountId ? "Replay the full day" : "Select one account for replay"}
        to={accountId && latest ? `/session-review?accountId=${accountId}&date=${latest.date}` : "/session-review"}
      />
      {showTradingDnaEntryPoint && (
        <PreviewCard
          title="Trading DNA Snapshot"
          body={totalTrades >= 5 ? `${totalTrades} trades available for behavior analysis.` : "Import at least 5 trades for stronger DNA."}
          meta={totalTrades && winRate != null ? `All-time win rate ${winRate}%` : "No history yet"}
          to="/trading-dna"
        />
      )}
      <PreviewCard
        title="Calendar Preview"
        body={latest?.unpriced ? "Latest day has missing P&L." : latest ? `Latest day: ${formatCurrency(latest.totalPnl)} across ${latest.tradeCount} trades.` : "No calendar data yet."}
        meta={`Month P&L · ${today.slice(0, 7)} through today (New York) · ${financial(month.total)}${month.unpriced ? ` · ${month.trades - month.unpriced} of ${month.trades} priced` : ""}`}
        to="/calendar"
      />
      <PreviewCard
        title="Coach Preview"
        body={worstDay < 0 ? `All-time worst day is ${formatCurrency(worstDay)}. Coach can turn that into tomorrow's rule.` : "Daily and weekly coaching snapshots live on the Coach page."}
        meta="Cached reviews stay viewable"
        to="/coach"
      />
    </div>
  );
}

function PreviewCard({ title, body, meta, to }: { title: string; body: string; meta: string; to: string }) {
  return (
    <section style={card}>
      <h3 style={{ ...sectionTitle, fontSize: 20 }}>{title}</h3>
      <p style={{ ...mutedText, minHeight: 52, lineHeight: 1.55 }}>{body}</p>
      <div style={metaStyle}>{meta}</div>
      <Link to={to} aria-label={`View ${title}`} style={linkStyle}>View</Link>
    </section>
  );
}

const grid: CSSProperties = {
  display: "grid",
  gridTemplateColumns: "repeat(auto-fit, minmax(230px, 1fr))",
  gap: 18,
  marginTop: 18,
};

const metaStyle: CSSProperties = {
  color: "#bae6fd",
  fontWeight: 850,
  fontSize: 13,
  marginBottom: 14,
};

const linkStyle: CSSProperties = {
  color: "#6ee7b7",
  fontWeight: 900,
  textDecoration: "none",
};
