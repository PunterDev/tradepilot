import { financialColor, riskMultiple } from "../utils/financial";
import { financial } from "../utils/performance";
import type { MetricItem } from "../api/statsApi";
import {
  card,
  sectionTitle,
  table,
  td,
  th,
} from "../styles/dashboardStyles";
import { formatCurrency } from "../utils/dashboardUtils";

type BreakdownSectionProps = {
  title: string;
  items: MetricItem[];
  formatLabel?: (value: string) => string;
};

export default function BreakdownSection({
  title,
  items,
  formatLabel,
}: BreakdownSectionProps) {
  return (
    <div style={card}>
      <h2 style={sectionTitle}>{title}</h2>
      <div role="region" aria-label={title} tabIndex={0} style={{ overflowX: "auto" }}>
        <table style={{ ...table, minWidth: 580 }}>
          <thead>
            <tr>
              <th style={th}>Group</th>
              <th style={th}>Trades</th>
              <th style={th}>Win Rate</th>
              <th style={th}>Avg R</th>
              <th style={th}>PnL</th>
            </tr>
          </thead>
          <tbody>
            {items.length === 0 ? (
              <tr>
                <td colSpan={5} style={td}>
                  No trades in this view yet.
                </td>
              </tr>
            ) : (
              items.map((item) => {
                const pnl = item.winRate == null ? null : item.totalPnl;

                return (
                  <tr key={item.label}>
                    <td style={td}>{formatLabel ? formatLabel(item.label) : formatMetricLabel(item.label)}</td>
                    <td style={td}>{item.totalTrades}</td>
                    <td style={td}>{financial(item.winRate, "percent")}</td>
                    <td style={td}>{riskMultiple(item.averageR)}</td>
                    <td
                      style={{
                        ...td,
                        color: financialColor(pnl),
                        fontWeight: 900,
                      }}
                    >
                      {item.winRate == null ? "N/A" : formatCurrency(pnl)}
                    </td>
                  </tr>
                );
              })
            )}
          </tbody>
        </table>
      </div>
    </div>
  );
}

function formatMetricLabel(value: string): string {
  return value
    .split("_")
    .map((part) => part.charAt(0).toUpperCase() + part.slice(1).toLowerCase())
    .join(" ");
}
