import { formatBillingInstant } from "../../utils/subscription";
import { Link } from "react-router-dom";
import type { CSSProperties } from "react";
import { useBillingUsage } from "../../hooks/useBillingUsage";
import { card, mutedText, sectionTitle } from "../../styles/dashboardStyles";

export default function CompactUsageWidget() {
  const { balance: usage, title, error, reload } = useBillingUsage();

  return (
    <section style={{ ...card, padding: 18, marginTop: 18 }}>
      <div style={header}>
        <div>
          <h2 style={{ ...sectionTitle, fontSize: 20 }}>
            {title}
          </h2>
          {usage?.showWindowEnd && usage.allowanceEndsAt && <p style={{ ...mutedText, margin: 0 }}>
            Monthly window ends {formatBillingInstant(usage.allowanceEndsAt)}
          </p>}
        </div>
        <Link to="/billing" style={viewButton}>View Billing</Link>
      </div>

      {error && <p role="status" style={{ color: "#fecaca" }}>{error} <button type="button" style={viewButton} onClick={reload}>Retry</button></p>}
      {usage && (
        <div style={usageGrid}>
          <MiniUsage label="Monthly credits remaining" remaining={usage.monthlyAiCreditsRemaining!} limit={usage.monthlyAiCredits!} />
          <div>
            <strong>{usage.totalAiCreditsAvailable} AI credits available</strong>
            <div style={mutedText}>{usage.monthlyAiCreditsRemaining} monthly + {usage.purchasedAiCreditsBalance} purchased</div>
          </div>
        </div>
      )}
    </section>
  );
}

function MiniUsage({ label, remaining, limit }: { label: string; remaining: number; limit: number }) {
  const unlimited = limit === -1;
  const percent = unlimited || limit <= 0 ? 0 : Math.min(100, Math.round((remaining / limit) * 100));

  return (
    <div>
      <div style={miniTop}>
        <span>{label}</span>
        <strong>{unlimited ? "Unlimited" : `${remaining}/${limit}`}</strong>
      </div>
      <div style={track}>
        <div style={{ ...fill, width: `${percent}%` }} />
      </div>
    </div>
  );
}

const header: CSSProperties = {
  display: "flex",
  justifyContent: "space-between",
  alignItems: "center",
  gap: 14,
  flexWrap: "wrap",
};

const usageGrid: CSSProperties = {
  display: "grid",
  gridTemplateColumns: "repeat(auto-fit, minmax(160px, 1fr))",
  gap: 14,
  marginTop: 16,
};

const miniTop: CSSProperties = {
  display: "flex",
  justifyContent: "space-between",
  gap: 10,
  color: "#cbd5e1",
  fontSize: 13,
  fontWeight: 850,
};

const track: CSSProperties = {
  height: 7,
  borderRadius: 999,
  background: "rgba(51,65,85,0.82)",
  overflow: "hidden",
  marginTop: 8,
};

const fill: CSSProperties = {
  height: "100%",
  borderRadius: 999,
  background: "linear-gradient(90deg, #22c55e, #38bdf8)",
};

const viewButton: CSSProperties = {
  padding: "10px 12px",
  borderRadius: 12,
  border: "1px solid rgba(56,189,248,0.28)",
  background: "rgba(56,189,248,0.1)",
  color: "#bae6fd",
  textDecoration: "none",
  fontWeight: 900,
};
