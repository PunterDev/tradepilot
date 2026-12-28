import WorkspaceDialog from "./WorkspaceDialog";
import { formatBillingInstant } from "../utils/subscription";
import { useState, type CSSProperties } from "react";
import { useBillingUsage } from "../hooks/useBillingUsage";
import { button, card, mutedText, sectionTitle } from "../styles/dashboardStyles";

const usageRows = [
  ["AI_CREDITS", "Monthly AI Credits"],
  ["AI_TRADE_REVIEW", "AI Reviews"],
  ["DAILY_COACH", "Daily Coach"],
  ["WEEKLY_COACH", "Weekly Coach"],
  ["TRADING_DNA", "Trading DNA"],
  ["AI_LEAK_DETECTOR", "AI Leak Detector"],
  ["SESSION_REVIEW", "Session Review"],
  ["PERFORMANCE_TIMELINE", "Performance Timeline"],
  // Both Playbook counters represent the same underlying feature.
  ["PLAYBOOK_AI_DRAFT", "Playbook"],
  ["TRADING_ACCOUNTS", "Trading Accounts"],
  ["IMPORTED_TRADES", "Imported Trades"],
] as const;

const visibleRows = usageRows.slice(0, 1);

export default function BillingUsageCard() {
  const { balance: usage, title, loading, error, reload } = useBillingUsage();
  const [drawerOpen, setDrawerOpen] = useState(false);
  const anyLimitReached = usage?.totalAiCreditsAvailable === 0;

  return (
    <section
      style={{
        ...card,
        overflowWrap: "anywhere",
        marginBottom: 24,
        border: anyLimitReached
          ? "1px solid rgba(250,204,21,0.36)"
          : "1px solid rgba(52,211,153,0.22)",
      }}
    >
      <style>
        {`
          .billing-tooltip:hover .billing-tooltip-bubble,
          .billing-tooltip:focus .billing-tooltip-bubble {
            opacity: 1 !important;
            transform: translateY(0) !important;
          }
        `}
      </style>

      <div style={headerRow}>
        <button type="button" aria-haspopup="dialog" onClick={() => setDrawerOpen(true)} style={guardButton}>
          <span style={eyebrow}>View usage details</span>
          <span style={planTitle}>
            {title}
          </span>
        </button>

        <div style={headerActions}>
          {usage?.showWindowEnd && usage.allowanceEndsAt && (
            <div style={resetPill}>Monthly window ends {formatBillingInstant(usage.allowanceEndsAt)}</div>
          )}
          <button
            type="button" onClick={reload} disabled={loading} style={{ ...button, width: "auto" }}
          >
            {loading ? "Checking…" : error ? "Retry" : "Refresh billing"}
          </button>
        </div>
      </div>

      <p style={{ ...mutedText, position: "relative", maxWidth: 780, lineHeight: 1.6, marginTop: 12 }}>
        Monthly AI credits are tracked below. AI Trade Review costs 1 credit, Session Review and Daily Coach cost 2, Trading DNA costs 3, and Weekly Coach costs 4.
        <span className="billing-tooltip" style={tooltipWrap} tabIndex={0}>
          Usage rules
          <span className="billing-tooltip-bubble" style={tooltipBubble}>
            Cached results do not count against usage. New AI analyses and rule-based drafts can use credits.
          </span>
        </span>
      </p>

      <div role="status" style={{ color: "#fecaca" }}>{error}</div>

      {usage && (
        <div style={progressGrid}>
          {visibleRows.map(([key, label]) => (
            <UsageProgress
              key={key}
              label={label}
              remaining={usage.monthlyAiCreditsRemaining!}
              limit={usage.limits[key]}
            />
          ))}
        </div>
      )}

      {usage && (
        <div style={creditBreakdownGrid}>
          <CreditStat
            label="Monthly credits remaining"
            value={`${usage.monthlyAiCreditsRemaining} of ${usage.monthlyAiCredits}`}
            detail="Used before purchased credits"
          />
          <CreditStat
            label="Purchased balance"
            value={`${usage.purchasedAiCreditsBalance}`}
            detail="Never resets"
          />
          <CreditStat
            label="Total available"
            value={`${usage.totalAiCreditsAvailable}`}
            detail="Monthly plus purchased"
            accent
          />
        </div>
      )}

      {usage && <WindowActivity used={usage.monthlyAiCreditsUsed!} />}
      {usage && (
        <p style={creditPackNote}>
          Monthly credits are used first. Purchased credits carry over across monthly resets.
        </p>
      )}

      <UsageDetailsDrawer
        open={drawerOpen}
        onClose={() => setDrawerOpen(false)}
      />
    </section>
  );
}

function WindowActivity({ used }: { used: number }) {
  return <p style={creditPackNote}>Monthly credits used in this window: {used}. Activity may include usage under a previous plan.</p>;
}

function UsageProgress({
  label,
  remaining,
  limit,
}: {
  label: string;
  remaining: number;
  limit: number;
}) {
  const unlimited = limit === -1;
  const reached = !unlimited && remaining === 0;
  const percent = unlimited || limit <= 0 ? 0 : Math.min(100, Math.round((remaining / limit) * 100));

  return (
    <div style={progressCard(reached)}>
      <div style={progressTopRow}>
        <span style={{ color: "#e2e8f0", fontSize: 13, fontWeight: 900 }}>{label}</span>
        <span style={{ color: reached ? "#fde68a" : "#94a3b8", fontSize: 12, fontWeight: 800 }}>
          {unlimited ? "Unlimited" : `${remaining} of ${limit} left`}
        </span>
      </div>
      <div style={barTrack}>
        <div style={{ ...barFill, width: `${percent}%`, background: reached ? "#f59e0b" : "#34d399" }} />
      </div>
      <div style={{ color: reached ? "#fde68a" : "#64748b", fontSize: 12, marginTop: 7 }}>
        {unlimited ? "No monthly cap" : `Monthly allowance`}
      </div>
    </div>
  );
}

function CreditStat({
  label,
  value,
  detail,
  accent = false,
}: {
  label: string;
  value: string;
  detail: string;
  accent?: boolean;
}) {
  return (
    <div style={{ ...creditStatCard, ...(accent ? creditStatAccent : null) }}>
      <span style={creditStatLabel}>{label}</span>
      <strong style={{ ...creditStatValue, color: accent ? "#6ee7b7" : "#f8fafc" }}>{value}</strong>
      <span style={creditStatDetail}>{detail}</span>
    </div>
  );
}

function UsageDetailsDrawer({
  open,
  onClose,
}: {
  open: boolean;
  onClose: () => void;
}) {
  const { balance: usage, title, loading, error, reload } = useBillingUsage();
  if (!open) return null;

  return (
    <WorkspaceDialog label="Usage details" dismissOutside={false} onClose={onClose}>
      <aside style={drawer}>
        <div style={drawerHeader}>
          <div>
            <div style={eyebrow}>Usage details</div>
            <h3 style={{ ...sectionTitle, marginTop: 8 }}>
              {title}
            </h3>
          </div>
          <button type="button" onClick={onClose} style={closeButton} aria-label="Close usage details">
            ×
          </button>
        </div>

        {loading && <p role="status">Checking credit balance…</p>}
        {error && <p role="status">{error} <button type="button" style={button} onClick={reload}>Retry</button></p>}
        {usage?.showWindowEnd && usage.allowanceEndsAt && <div style={drawerReset}>Monthly window ends {formatBillingInstant(usage.allowanceEndsAt)}</div>}

        {usage && <>
          <p>{usage.monthlyAiCreditsRemaining} monthly + {usage.purchasedAiCreditsBalance} purchased · {usage.totalAiCreditsAvailable} available</p>
          <WindowActivity used={usage.monthlyAiCreditsUsed!} />
        </>}
        <div style={{ display: "grid", gap: 12, marginTop: 18 }}>
          {usage && usageRows.filter(([key]) =>
            [usage.limits[key], usage.usageThisMonth[key], usage.remaining[key]].every(Number.isSafeInteger)
          ).map(([key, label]) => !["AI_CREDITS", "TRADING_ACCOUNTS", "IMPORTED_TRADES"].includes(key) ? (
            <div style={drawerRow} key={key}>
              <strong>{label}</strong>
              <div style={drawerMeta}>{usage.usageThisMonth[key]} monthly credits used</div>
            </div>
          ) : key === "AI_CREDITS" ? <strong key={key}>{usage.monthlyAiCreditsRemaining} of {usage.monthlyAiCredits} monthly credits remaining</strong> : (
            <DrawerUsageRow
              key={key}
              label={label}
              limit={usage.limits[key]}
              used={usage.usageThisMonth[key]}
              remaining={usage.remaining[key]}
            />
          ))}
        </div>
      </aside>
    </WorkspaceDialog>
  );
}

function DrawerUsageRow({
  used,
  label,
  limit,
  remaining,
}: {
  used: number;
  label: string;
  limit: number;
  remaining: number;
}) {
  const unlimited = limit === -1;
  return (
    <div style={drawerRow}>
      <div style={{ color: "#e2e8f0", fontWeight: 900 }}>{label}</div>
      <div style={drawerMeta}>
        <span>Limit: {unlimited ? "Unlimited" : limit}</span>
        <span>Used: {used}</span>
        <span>Remaining: {unlimited ? "Unlimited" : remaining}</span>
      </div>
    </div>
  );
}

const headerRow: CSSProperties = {
  display: "flex",
  justifyContent: "space-between",
  gap: 18,
  alignItems: "flex-start",
  flexWrap: "wrap",
};

const headerActions: CSSProperties = {
  display: "flex",
  alignItems: "center",
  gap: 12,
  flexWrap: "wrap",
};

const guardButton: CSSProperties = {
  border: "none",
  padding: 0,
  background: "transparent",
  textAlign: "left",
  cursor: "pointer",
};

const eyebrow: CSSProperties = {
  color: "#6ee7b7",
  fontSize: 12,
  fontWeight: 900,
  textTransform: "uppercase",
  letterSpacing: "0.08em",
};

const planTitle: CSSProperties = {
  ...sectionTitle,
  display: "block",
  marginTop: 8,
  color: "#f8fafc",
  textShadow: "0 1px 18px rgba(15,23,42,0.5)",
};

const resetPill: CSSProperties = {
  padding: "10px 12px",
  borderRadius: 999,
  border: "1px solid rgba(148,163,184,0.2)",
  background: "rgba(15,23,42,0.72)",
  color: "#cbd5e1",
  fontSize: 13,
  fontWeight: 800,
};

const tooltipWrap: CSSProperties = {
  display: "inline-flex",
  marginLeft: 10,
  padding: "3px 8px",
  borderRadius: 999,
  border: "1px solid rgba(148,163,184,0.22)",
  color: "#bae6fd",
  cursor: "help",
};

const tooltipBubble: CSSProperties = {
  position: "absolute",
  left: 0,
  bottom: "calc(100% + 10px)",
  width: "min(280px, 100%)",
  padding: 12,
  borderRadius: 12,
  border: "1px solid rgba(148,163,184,0.22)",
  background: "#020617",
  color: "#e2e8f0",
  boxShadow: "0 18px 50px rgba(0,0,0,0.45)",
  opacity: 0,
  pointerEvents: "none",
  transform: "translateY(4px)",
};

const progressGrid: CSSProperties = {
  display: "grid",
  gridTemplateColumns: "repeat(auto-fit, minmax(min(100%, 180px), 1fr))",
  gap: 14,
  marginTop: 18,
};

const creditBreakdownGrid: CSSProperties = {
  display: "grid",
  gridTemplateColumns: "repeat(auto-fit, minmax(min(100%, 180px), 1fr))",
  gap: 12,
  marginTop: 14,
};

const creditStatCard: CSSProperties = {
  minWidth: 0,
  containerType: "inline-size",
  padding: 14,
  borderRadius: 16,
  border: "1px solid rgba(148,163,184,0.16)",
  background: "rgba(2,6,23,0.34)",
  display: "grid",
  gap: 5,
};

const creditStatAccent: CSSProperties = {
  borderColor: "rgba(52,211,153,0.42)",
  background: "linear-gradient(135deg, rgba(16,185,129,0.16), rgba(2,6,23,0.4))",
  boxShadow: "0 18px 54px rgba(16,185,129,0.1)",
};

const creditStatLabel: CSSProperties = {
  color: "#94a3b8",
  fontSize: 11,
  fontWeight: 900,
  textTransform: "uppercase",
  letterSpacing: "0.08em",
};

const creditStatValue: CSSProperties = {
  fontSize: "clamp(16px, 15cqi, 28px)",
  fontVariantNumeric: "tabular-nums",
  lineHeight: 1.05,
};

const creditStatDetail: CSSProperties = {
  color: "#64748b",
  fontSize: 12,
};

const creditPackNote: CSSProperties = {
  margin: "12px 0 0",
  color: "#94a3b8",
  fontSize: 12,
  lineHeight: 1.55,
};

function progressCard(reached: boolean): CSSProperties {
  return {
    padding: 14,
    borderRadius: 16,
    border: reached
      ? "1px solid rgba(250,204,21,0.36)"
      : "1px solid rgba(148,163,184,0.18)",
    background: "rgba(2,6,23,0.45)",
  };
}

const progressTopRow: CSSProperties = {
  display: "flex",
  justifyContent: "space-between",
  gap: 10,
  alignItems: "center",
};

const barTrack: CSSProperties = {
  height: 10,
  borderRadius: 999,
  background: "rgba(51,65,85,0.72)",
  overflow: "hidden",
  marginTop: 10,
};

const barFill: CSSProperties = {
  height: "100%",
  borderRadius: 999,
  transition: "width 180ms ease",
};

const drawer: CSSProperties = {
  margin: "0 0 0 auto",
  minHeight: 0,
  width: "min(460px, 100%)",
  height: "100%",
  padding: 24,
  overflowY: "auto",
  borderLeft: "1px solid rgba(148,163,184,0.22)",
  background: "linear-gradient(180deg, rgba(15,23,42,0.99), rgba(2,6,23,0.98))",
  boxShadow: "-24px 0 80px rgba(0,0,0,0.42)",
};

const drawerHeader: CSSProperties = {
  display: "flex",
  justifyContent: "space-between",
  gap: 16,
  alignItems: "flex-start",
};

const closeButton: CSSProperties = {
  width: 38,
  height: 38,
  borderRadius: 10,
  border: "1px solid rgba(148,163,184,0.24)",
  background: "rgba(15,23,42,0.82)",
  color: "#cbd5e1",
  cursor: "pointer",
  fontSize: 24,
};

const drawerReset: CSSProperties = {
  marginTop: 18,
  padding: 12,
  borderRadius: 14,
  border: "1px solid rgba(52,211,153,0.22)",
  background: "rgba(16,185,129,0.1)",
  color: "#bbf7d0",
  fontWeight: 900,
};

const drawerRow: CSSProperties = {
  padding: 14,
  borderRadius: 14,
  border: "1px solid rgba(148,163,184,0.16)",
  background: "rgba(15,23,42,0.72)",
};

const drawerMeta: CSSProperties = {
  display: "grid",
  gridTemplateColumns: "repeat(auto-fit, minmax(110px, 1fr))",
  gap: 8,
  marginTop: 10,
  color: "#94a3b8",
  fontSize: 12,
  fontWeight: 800,
};
