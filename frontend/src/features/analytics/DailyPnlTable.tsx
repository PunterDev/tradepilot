import { financialColor } from "../../utils/financial";
import { financial } from "../../utils/performance";
import { formatCurrency, type DailyPnl } from "../../utils/dashboardUtils";
import { table, tableCard, td, th } from "../../styles/dashboardStyles";

type Props = {
  dailyPnl: DailyPnl[];
};

export default function DailyPnlTable({ dailyPnl }: Props) {
  return (
    <div role="region" aria-label="Daily performance" tabIndex={0} style={tableCard}>
      <table style={{ ...table, minWidth: 740 }}>
        <thead>
          <tr>
            <th style={th}>Date</th>
            <th style={th}>Trades</th>
            <th style={th}>Wins</th>
            <th style={th}>Losses</th>
            <th style={th}>BE</th>
            <th style={th}>Win Rate</th>
            <th style={th}>Daily P&L</th>
            <th style={th}>Equity</th>
          </tr>
        </thead>
        <tbody>
          {dailyPnl.length === 0 ? (
            <tr>
              <td colSpan={8} style={td}>Select an account and import trades.</td>
            </tr>
          ) : (
            dailyPnl.map((day) => (
              <tr key={day.date}>
                <td style={td}>{day.date}</td>
                <td style={td}>{day.tradeCount}{!!day.unpriced && ` (${day.tradeCount - day.unpriced} priced)`}</td>
                <td style={td}>{day.winningTrades}</td>
                <td style={td}>{day.losingTrades}</td>
                <td style={td}>{day.breakevenTrades}</td>
                <td style={td}>{financial(day.winRate, "percent")}</td>
                <td style={{ ...td, color: financialColor(day.winRate == null ? null : day.totalPnl), fontWeight: 900 }}>
                  {day.winRate == null ? "N/A" : formatCurrency(day.totalPnl)}
                </td>
                <td style={{ ...td, color: financialColor(day.winRate == null ? null : day.cumulativePnl), fontWeight: 900 }}>
                  {day.winRate == null ? "N/A" : formatCurrency(day.cumulativePnl)}
                </td>
              </tr>
            ))
          )}
        </tbody>
      </table>
    </div>
  );
}
