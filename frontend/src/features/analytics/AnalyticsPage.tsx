import type { SelectedAccountId } from "../../types/dashboard";
import { useEffect } from "react";
import { trackFeatureUsage } from "../../api/featureUsageApi";
import type { DashboardStats } from "../../api/statsApi";
import AnalyticsDashboard from "../../components/analytics/AnalyticsDashboard";
import PageHeader from "../../layout/PageHeader";
import type { DailyPnl } from "../../utils/dashboardUtils";
import BreakdownTables from "./BreakdownTables";
import DailyPnlTable from "./DailyPnlTable";
import PerformanceCharts from "./PerformanceCharts";

type Props = {
  dailyPnl: DailyPnl[];
  selection: SelectedAccountId;
  scopeLabel: string;
  dashboardStats: DashboardStats | null;
  onTradeSelect: (tradeId: number) => void;
};

export default function AnalyticsPage({ dailyPnl, selection, scopeLabel, dashboardStats, onTradeSelect }: Props) {
  useEffect(() => {
    void trackFeatureUsage("ANALYTICS_VIEW").catch(() => undefined);
  }, []);

  const missing = dailyPnl.reduce((n, day) => n + (day.unpriced ?? 0), 0);
  const trades = dailyPnl.reduce((n, day) => n + day.tradeCount, 0);
  return (
    <>
      <PageHeader
        label="Analytics"
        title="Performance Analytics"
        description={`${scopeLabel} · All saved dates · Recorded USD. Topstep is gross. Fees are not tracked separately.`}
      />
      {missing > 0 && <p role="status">{trades - missing} of {trades} trades priced. Missing results are excluded from amounts and rates.</p>}
      <BreakdownTables dashboardStats={dashboardStats} />
      <PerformanceCharts dailyPnl={dailyPnl} />
      <div style={{ marginTop: 28 }}>
        <DailyPnlTable dailyPnl={dailyPnl} />
      </div>
      <AnalyticsDashboard selection={selection} onTradeSelect={onTradeSelect} />
    </>
  );
}
