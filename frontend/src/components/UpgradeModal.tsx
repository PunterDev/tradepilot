import type { CSSProperties } from "react";
import WorkspaceDialog from "./WorkspaceDialog";
import { Link } from "react-router-dom";
import { useBillingUsage } from "../hooks/useBillingUsage";
import { button, mutedText, sectionTitle } from "../styles/dashboardStyles";

type Props = { open: boolean; onClose: () => void };

export default function UpgradeModal({ open, onClose }: Props) {
  const { title, error, canBuy, canSubscribe } = useBillingUsage();
  if (!open) return null;

  return (
    <WorkspaceDialog dismissOutside={false} onClose={onClose} labelledBy="credits-title">
      <section style={modal}>
        <button type="button" onClick={onClose} style={closeButton} aria-label="Close upgrade modal">×</button>
        <div style={badge}>{title}</div>
        <h2 id="credits-title" style={{ ...sectionTitle, marginTop: 16 }}>AI credits</h2>
        <p style={{ ...mutedText, lineHeight: 1.65 }}>
          {error || (canBuy ? "Choose a credit pack or wait for your monthly reset."
            : canSubscribe ? "Compare plans and monthly allowances in Billing."
            : "Check your latest plan and available credits in Billing.")}
        </p>
        <Link to="/billing" onClick={onClose} style={{ ...button, display: "inline-block", textDecoration: "none" }}>
          View billing
        </Link>
      </section>
    </WorkspaceDialog>
  );
}

const modal: CSSProperties = {
  position: "relative",
  width: "min(620px, 100%)",
  padding: "clamp(16px, 5vw, 30px)",
  borderRadius: 24,
  border: "1px solid rgba(52,211,153,0.28)",
  background: "linear-gradient(180deg, rgba(15,23,42,0.99), rgba(2,6,23,0.96))",
  boxShadow: "0 30px 100px rgba(0,0,0,0.55)",
};

const closeButton: CSSProperties = {
  position: "absolute",
  top: 16,
  right: 16,
  width: 38,
  height: 38,
  borderRadius: 10,
  border: "1px solid rgba(148,163,184,0.22)",
  background: "rgba(15,23,42,0.82)",
  color: "#cbd5e1",
  cursor: "pointer",
  fontSize: 24,
};

const badge: CSSProperties = {
  display: "inline-flex",
  maxWidth: "calc(100% - 46px)",
  overflowWrap: "anywhere",
  padding: "7px 11px",
  borderRadius: 999,
  border: "1px solid rgba(52,211,153,0.35)",
  color: "#6ee7b7",
  background: "rgba(16,185,129,0.12)",
  fontSize: 12,
  fontWeight: 900,
  textTransform: "uppercase",
  letterSpacing: "0.08em",
};
