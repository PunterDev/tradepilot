import SessionReviewPanel from "../../components/SessionReviewPanel";
import PageHeader from "../../layout/PageHeader";
import type { TradingAccount } from "../../api/accountApi";
import type { SelectedAccountId } from "../../types/dashboard";
import type { DailyPnl } from "../../utils/dashboardUtils";

type Props = {
  accounts: TradingAccount[];
  selectedAccountId: SelectedAccountId;
  days: DailyPnl[];
  onTradeSelect: (tradeId: number) => void;
  v2FeaturesEnabled: boolean;
};

export default function SessionReviewPage({ accounts, selectedAccountId, days, onTradeSelect, v2FeaturesEnabled }: Props) {
  return (
    <>
      <PageHeader
        label="Trade Replay"
        title="Session Review"
        titleTestId="session-review-heading"
        description="Replay a full trading day, inspect the execution timeline, and generate day-level AI coaching."
      />
      <SessionReviewPanel
        accounts={accounts}
        selectedAccountId={selectedAccountId}
        days={days}
        onTradeSelect={onTradeSelect}
        v2FeaturesEnabled={v2FeaturesEnabled}
      />
    </>
  );
}
