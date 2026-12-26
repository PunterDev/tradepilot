import TradingDates from "../../components/TradingDates";
import { useEffect } from "react";
import { trackFeatureUsage } from "../../api/featureUsageApi";
import type React from "react";
import PnlCalendar from "../../components/PnlCalendar";
import PageHeader from "../../layout/PageHeader";
import type { SelectedAccountId } from "../../types/dashboard";
import type { DailyPnl } from "../../utils/dashboardUtils";

type Props = {
  historyMessage: string | null;
  dailyPnl: DailyPnl[];
  selectedAccountId: SelectedAccountId;
  calendarYear: number;
  calendarMonth: number;
  setCalendarYear: React.Dispatch<React.SetStateAction<number>>;
  setCalendarMonth: React.Dispatch<React.SetStateAction<number>>;
  onTradeSelect: (tradeId: number) => void;
};

export default function CalendarPage(props: Props) {
  useEffect(() => {
    void trackFeatureUsage("CALENDAR_VIEW").catch(() => undefined);
  }, []);

  return (
    <>
      <PageHeader
        label="Calendar"
        title="P&L Calendar"
        description="Review monthly P&L, click a trading day, and open trades directly from the calendar."
      />
      <TradingDates />
      <PnlCalendar {...props} />
    </>
  );
}
