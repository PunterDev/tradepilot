import { useMemo, useState } from "react";
import PlanSummary from "../../components/PlanSummary";
import StatCard from "../../components/StatCard";
import type { DailyPnl } from "../../utils/dashboardUtils";
import { financial, periodDays, periods, summarizeDays, type Period } from "../../utils/performance";
import { statsGrid } from "../../styles/dashboardStyles";

export default function DashboardKpiGrid({ dailyPnl, today, showPlan }: { showPlan?: boolean; dailyPnl: DailyPnl[]; today: string }) {
  const [period, setPeriod] = useState<Period>("history");
  const days = useMemo(() => periodDays(dailyPnl, period, today), [dailyPnl, period, today]);
  const dates = days.map(day => day.date).sort();
  const stats = useMemo(() => summarizeDays(days), [days]);
  return (
    <section aria-label="Period performance">
      <label style={{ color: "#cbd5e1" }}>Performance period{" "}
        <select value={period} onChange={e => setPeriod(e.target.value as Period)}
          style={{ padding: 9, color: "#e2e8f0", background: "#0f172a", borderRadius: 8 }}>
          {Object.entries(periods).map(([key, label]) => <option key={key} value={key}>{label}</option>)}
        </select>
      </label>
      <p style={{ color: "#94a3b8" }}>
        {periods[period]} · {period === "history" ? "All saved dates" : "New York as of " + today}
        {dates.length > 1 && " · Saved dates " + dates[0] + " – " + dates[dates.length - 1]}
        {days.length === 1 && " · " + days[0].date} · Recorded USD · Topstep gross, fees unknown.
      </p>
      {!stats.trades && <p role="status">No saved trades in this period. <button className="brief-action" onClick={() => setPeriod("latest")}>Show latest session</button></p>}
      {stats.unpriced > 0 && <p role="status">{stats.trades - stats.unpriced} of {stats.trades} trades priced. {stats.unpriced} missing P&L. Amounts and rates use priced trades. Only complete days rank.</p>}
      <div className="dashboard-metrics" style={{ ...statsGrid, gridTemplateColumns: "repeat(auto-fit, minmax(150px, 1fr))" }}>
        <StatCard title="Total P&L" value={financial(stats.total)} positive={(stats.total ?? 0) > 0} negative={(stats.total ?? 0) < 0} />
        <StatCard title="Win Rate" value={financial(stats.rate, "percent")} />
        <StatCard title="Total Trades" value={String(stats.trades)} />
        <StatCard title="Trading Days" value={String(days.length)} />
        <StatCard title="Best Day" value={financial(stats.best?.totalPnl)} />
        <StatCard title="Worst Day" value={financial(stats.worst?.totalPnl)} negative={(stats.worst?.totalPnl ?? 0) < 0} />
        <StatCard title="Profit Factor" value={financial(stats.factor, "ratio")} />
        <StatCard title="Expectancy / trade" value={financial(stats.expectancy)} />
        <StatCard title="Average Win" value={financial(stats.averageWinner)} />
        <StatCard title="Average Loss" value={financial(stats.averageLoser)} />
      </div>
      <p style={{ color: "#cbd5e1" }}>
        {stats.wins} {stats.wins === 1 ? "win" : "wins"} · {stats.losses} {stats.losses === 1 ? "loss" : "losses"} · {stats.flat} flat · Flats count in win rate.
        {" "}Profit factor needs a loss. {stats.trades > 0 && stats.winStreak != null &&
          `Longest streaks · ${stats.winStreak} winning ${stats.winStreak === 1 ? "day" : "days"} · ${stats.lossStreak} losing ${stats.lossStreak === 1 ? "day" : "days"}.`}
      </p>
      {showPlan && <PlanSummary counts={days} />}
    </section>
  );
}
