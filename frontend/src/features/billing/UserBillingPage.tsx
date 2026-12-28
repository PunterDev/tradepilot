import SupportLinks from "../../components/SupportLinks";
import { formatBillingInstant } from "../../utils/subscription";
import { useEffect, useRef, useState, type CSSProperties } from "react";
import { getStoredSession } from "../../api/authApi";
import { Link, useLocation } from "react-router-dom";
import { checkCheckout, type CheckoutStatus, createCheckoutSession, createCreditPackCheckoutSession, createPortalSession, isCreditPackFulfilled, type CreditPackId } from "../../api/billingApi";
import { useBillingUsage } from "../../hooks/useBillingUsage";
import BillingUsageCard from "../../components/BillingUsageCard";
import { creditPacks, formatCreditPackPrice } from "../../config/creditPacks";
import type { FeatureAvailability } from "../../config/featureFlags";
import { marketingPricing } from "../../config/marketingPricing";
import { getEnabledProBenefits } from "../../config/planBenefits";
import PageHeader from "../../layout/PageHeader";
import { button, card, mutedText, sectionTitle } from "../../styles/dashboardStyles";
import { trackBillingPageViewed } from "../../api/featureUsageApi";

type Props = { featureAvailability: FeatureAvailability };

export default function UserBillingPage({ featureAvailability }: Props) {
  const billing = useBillingUsage();
  const { subscription, canSubscribe, canManage, canBuy, opening, reload } = billing;
  const location = useLocation();
  const [checkoutLoading, setCheckoutLoading] = useState<"monthly" | "yearly" | null>(null);
  const [portalLoading, setPortalLoading] = useState(false);
  const [creditPackLoading, setCreditPackLoading] = useState<CreditPackId | null>(null);
  const [notice, setNotice] = useState("");
  const returnState = location.state as { creditCheckoutResult?: string; creditCheckoutSessionId?: string } | null;
  const creditCheckoutResult = returnState?.creditCheckoutResult;
  const sessionId = returnState?.creditCheckoutSessionId;
  const [confirmedSession, setConfirmedSession] = useState<string | null>(null);
  const fulfillmentCheck = useRef<{ id: string; result: Promise<boolean> } | null>(null);
  const pro = subscription?.plan === "PRO";
  const pastDue = subscription?.subscriptionStatus === "PAST_DUE";
  const end = subscription?.entitlementEndsAt;
  const cycle = subscription?.activationCycle;
  const freeBenefits = marketingPricing.free.benefits;
  const proBenefits = getEnabledProBenefits(featureAvailability);

  useEffect(() => {
    void trackBillingPageViewed().catch(() => undefined);
  }, []);

  useEffect(() => {
    if (creditCheckoutResult !== "success" || !sessionId) return;
    if (fulfillmentCheck.current?.id !== sessionId) {
      fulfillmentCheck.current = { id: sessionId, result: isCreditPackFulfilled(sessionId).catch(() => false) };
    }
    let active = true;
    void fulfillmentCheck.current.result.then(fulfilled => {
      if (!active) return;
      setConfirmedSession(fulfilled ? sessionId : null);
      if (fulfilled) void reload();
    });
    return () => { active = false; };
  }, [creditCheckoutResult, sessionId, reload]);

  async function startCheckout(plan: "monthly" | "yearly") {
    setCheckoutLoading(plan);
    setNotice("");
    try {
      await billing.openBilling("subscription", async () => (await createCheckoutSession(plan)).checkoutUrl);
    } catch {
      void reload();
      setNotice("We couldn't confirm the billing request. Check your billing status before trying again.");
    } finally {
      setCheckoutLoading(null);
    }
  }

  async function manageBilling() {
    setPortalLoading(true);
    setNotice("");
    try {
      await billing.openBilling("management", async () => (await createPortalSession()).portalUrl);
    } catch {
      void reload();
      setNotice("We couldn't confirm the billing request. Check your billing status before trying again.");
    } finally {
      setPortalLoading(false);
    }
  }

  async function buyCreditPack(packId: CreditPackId) {
    setCreditPackLoading(packId);
    setNotice("");
    try {
      await billing.openBilling("credits", async () => (await createCreditPackCheckoutSession(packId, subscription?.checkoutReference)).checkoutUrl);
    } catch {
      void reload();
      setNotice("We couldn't confirm the billing request. Check your billing status before trying again.");
    } finally {
      setCreditPackLoading(null);
    }
  }

  return (
    <>
      <PageHeader
        label="Billing"
        title="Plan & Usage"
        description="Review your subscription, monthly AI credits and purchased balance."
      />

      {subscription?.checkoutPending && <PendingCheckout key={subscription.ownerId} refreshed={async () => {
        await reload();
        if (sessionId && await isCreditPackFulfilled(sessionId)) setConfirmedSession(sessionId);
      }} />}
      <BillingUsageCard />
      {notice && <div role="alert" style={noticeBox}>{notice}</div>}
      {subscription && (pro || pastDue || subscription.managed || subscription.checkoutPending || subscription.expired) && (
        <section style={{ ...currentPlanPanel, marginBottom: 18 }}>
          <div>
            <span style={currentPlanBadge}>
              {pastDue ? "Payment past due" : pro && subscription.cancelAtPeriodEnd ? "Renewal canceled"
                : subscription.expired ? "Pro access ended" : pro && subscription.subscriptionStatus === "TRIALING"
                ? "Trial active" : "Current plan"}
            </span>
            {pro && !subscription.managed && <p>Your Pro access is managed outside subscription billing. Contact support about credit packs.</p>}
            {pro && cycle && <p>Activated as Pro {cycle === "MONTHLY" ? "Monthly" : "Yearly"}. Credits reset monthly.</p>}
            <p style={{ ...mutedText, margin: "8px 0 0" }}>
              {pro && end ? `Pro access until ${formatBillingInstant(end)}. `
                : pro ? "Pro access is active. " : subscription.expired ? "Your verified Pro period has ended. " : ""}
              {pro && pastDue && subscription.cancelAtPeriodEnd && "Renewal canceled. "}
              {pastDue && "Review your payment method in Manage Billing. "}
            </p>
          </div>
          {canManage && <button type="button" onClick={manageBilling} disabled={opening} style={{ ...button, width: "auto" }}>
            {portalLoading ? "Opening..." : "Manage Billing"}
          </button>}
        </section>
      )}
      {canSubscribe && <section style={pricingGrid}>
        <article style={freeCard}>
          <span style={eyebrow}>Free</span>
          <h2 style={priceTitle}>$0</h2>
          <p style={mutedText}>For getting your journal out of spreadsheets.</p>
          <FeatureList items={freeBenefits} />
        </article>

        <article style={proCard}>
          <div style={cardTop}>
            <span style={eyebrow}>Pro</span>
            <span style={popularBadge}>Most Popular</span>
          </div>
          <div style={priceRow}>
            <div>
              <h2 style={priceTitle}>{marketingPricing.pro.price}</h2>
              <p style={mutedText}>For traders who want feedback loops, not just records.</p>
            </div>
            <div style={yearlyBox}>
              <strong>{marketingPricing.pro.yearlyPrice}</strong>
              <span>Save {marketingPricing.pro.yearlySavings}</span>
            </div>
          </div>
          <FeatureList items={proBenefits} />
          <div style={ctaRow}>
            <button type="button" onClick={() => startCheckout("monthly")} disabled={opening} style={{ ...button, width: "auto" }}>
              {checkoutLoading === "monthly" ? "Opening..." : "Start Monthly"}
            </button>
            <button type="button" onClick={() => startCheckout("yearly")} disabled={opening} style={secondaryButton}>
              {checkoutLoading === "yearly" ? "Opening..." : "Start Yearly"}
            </button>
          </div>
          <p style={{ ...mutedText, fontSize: 12 }}>Cancel anytime. Taxes may apply. Stripe-secured checkout.</p>
        </article>
      </section>}

      {!subscription?.checkoutPending && creditCheckoutResult === "success" && (
        <div style={successNotice}>
          {sessionId && confirmedSession === sessionId
            ? "Your credit purchase is confirmed. Refresh billing to see the latest balance."
            : "Credit purchase confirmation is pending. Check your billing balance after Stripe confirms the purchase."}
        </div>
      )}
      {!subscription?.checkoutPending && creditCheckoutResult === "cancelled" && (
        <div style={noticeBox}>
          Returned from checkout. Check your payment status before paying again.
        </div>
      )}

      {canBuy && (creditCheckoutResult !== "success" || (sessionId && confirmedSession === sessionId)) && (
        <section style={creditPackSection}>
          <div>
            <span style={eyebrow}>AI credit packs</span>
            <h2 style={{ ...sectionTitle, color: "#f8fafc", marginTop: 8 }}>Buy extra credits</h2>
            <p style={{ ...mutedText, maxWidth: 720, lineHeight: 1.6 }}>
              Purchased credits never reset and are used only after your monthly Pro credits are exhausted.
            </p>
          </div>
          <div style={packGrid}>
            {creditPacks.map((pack) => (
              <article key={pack.id} style={packCard}>
                <div>
                  <span style={packName}>{pack.name}</span>
                  <strong style={packCredits}>{pack.credits} credits</strong>
                  <p style={{ ...mutedText, marginTop: 6 }}>{pack.copy}</p>
                </div>
                <button
                  type="button"
                  onClick={() => buyCreditPack(pack.id)}
                  disabled={opening}
                  style={{ ...button, width: "100%", opacity: creditPackLoading ? 0.72 : 1 }}
                >
                  {creditPackLoading === pack.id ? "Opening..." : `Buy ${pack.credits} — ${formatCreditPackPrice(pack.amountCents)}`}
                </button>
              </article>
            ))}
          </div>
        </section>
      )}
      <section style={{ ...card, marginTop: 20 }} aria-labelledby="account-help">
        <h2 id="account-help" style={sectionTitle}>Account and support</h2>
        <p>Signing out ends this session. It does not cancel billing.</p>
        {canManage && <p>Use Manage Billing to review renewal options. Canceling renewal does not close your account. Paid access continues through the paid period.</p>}
        <p>Trading accounts below hold your trading history. Removing one does not close your TradePilot account.</p>
        <p>For personal information or to request account deletion, contact support. Review any subscription separately. See the privacy policy for retention exceptions.</p>
        <SupportLinks billing />
      </section>
    </>
  );
}

function PendingCheckout({ refreshed }: { refreshed: () => Promise<void> }) {
  const [status, setStatus] = useState<CheckoutStatus | null>(null);
  const [busy, setBusy] = useState(false);
  const active = useRef<AbortController | null>(null);
  const check = useRef<HTMLButtonElement>(null);
  useEffect(() => () => active.current?.abort(), []);

  async function inspect(action: "check" | "resume" | "refresh") {
    if (active.current) return;
    const token = getStoredSession()?.token;
    if (!token) return;
    const request = new AbortController();
    active.current = request;
    const current = () => !request.signal.aborted && getStoredSession()?.token === token;
    setBusy(true);
    try {
      const result = await checkCheckout(action === "refresh", request.signal);
      if (!current()) return;
      if (result.state === "REFRESH") {
        await refreshed();
        return;
      }
      // Recheck the original session at activation. Never navigate from a status check.
      if (action === "resume" && result.state === "OPEN" && result.checkoutUrl &&
          result.checkoutUrl === status?.checkoutUrl && result.product === status.product) {
        window.location.assign(result.checkoutUrl);
        return;
      }
      setStatus(result);
    } catch {
      if (current()) setStatus({ state: "UNKNOWN" });
    } finally {
      active.current = null;
      if (current()) {
        setBusy(false);
        if (action !== "check") check.current?.focus();
      }
    }
  }

  const pack = creditPacks.find(item => item.id === status?.product);
  const item = pack ? pack.credits + " credits" : status?.product === "monthly" ? "Monthly Pro"
    : status?.product === "yearly" ? "Yearly Pro" : "Checkout";
  const state = status?.state;
  return (
    <section aria-labelledby="pending-title" style={{ ...card, marginBottom: 18, lineHeight: 1.55 }}>
      <h2 id="pending-title" style={sectionTitle}>{item} · Confirmation pending</h2>
      <p role="status" aria-live="polite" style={{ color: "#e2e8f0" }}>
        {busy ? "Checking your previous checkout…" :
          state === "OPEN" ? "Your checkout is still open. Continue that checkout to finish your purchase." :
          state === "EXPIRED" ? "This checkout expired without payment. Refresh your account before starting again." :
          state === "PAID" ? "Your subscription is confirmed. Refresh your account to update access." :
          state === "FULFILLING" ? (pack ? "Payment received. Your credits are still being confirmed." :
            "Payment received. Your subscription is still being confirmed.") :
          state === "PROCESSING" ? "Payment confirmation is pending. Check again later before making another payment." :
          state ? "We couldn’t confirm your payment status. Check again or contact billing support before paying again." :
          "Check your previous checkout before paying again. Checking status won’t start another purchase."}
      </p>
      <div style={{ display: "flex", flexWrap: "wrap", gap: 12, alignItems: "center" }}>
        <button type="button" ref={check} aria-disabled={busy} onClick={() => inspect("check")}
          style={{ ...button, width: "auto" }}>Check payment status</button>
        {state === "OPEN" && <button type="button" aria-disabled={busy} onClick={() => inspect("resume")}
          style={secondaryButton}>Continue checkout</button>}
        {(state === "EXPIRED" || state === "PAID") && <button type="button" aria-disabled={busy}
          onClick={() => inspect("refresh")} style={secondaryButton}>Refresh account status</button>}
        <Link to="/contact" style={{ color: "#5eead4", paddingBlock: 10 }}>Contact billing support</Link>
      </div>
    </section>
  );
}

function FeatureList({ items }: { items: string[] }) {
  return (
    <ul style={featureList}>
      {items.map((item) => (
        <li key={item}>{item}</li>
      ))}
    </ul>
  );
}

const pricingGrid: CSSProperties = { display: "grid", gridTemplateColumns: "repeat(auto-fit, minmax(min(100%, 280px), 1fr))", gap: 18, marginBottom: 24 };
const freeCard: CSSProperties = { ...card, display: "grid", gap: 12 };
const proCard: CSSProperties = { ...card, display: "grid", gap: 14, border: "1px solid rgba(52,211,153,0.36)", boxShadow: "0 28px 90px rgba(20,184,166,0.18)" };
const eyebrow: CSSProperties = { color: "#34d399", fontSize: 12, fontWeight: 950, textTransform: "uppercase", letterSpacing: "0.1em" };
const priceTitle: CSSProperties = { ...sectionTitle, color: "#f8fafc", fontSize: "clamp(26px, 8vw, 34px)", margin: 0 };
const cardTop: CSSProperties = { display: "flex", flexWrap: "wrap", justifyContent: "space-between", gap: 12, alignItems: "center" };
const popularBadge: CSSProperties = { padding: "7px 10px", borderRadius: 999, color: "#022c22", background: "linear-gradient(135deg,#34d399,#22d3ee)", fontSize: 12, fontWeight: 950 };
const priceRow: CSSProperties = { display: "grid", gridTemplateColumns: "repeat(auto-fit, minmax(min(100%, 180px), 1fr))", gap: 16, alignItems: "center" };
const yearlyBox: CSSProperties = { padding: 14, borderRadius: 18, background: "rgba(2,6,23,0.55)", border: "1px solid rgba(52,211,153,0.24)", display: "grid", gap: 4, color: "#bbf7d0", minWidth: 150 };
const featureList: CSSProperties = { margin: 0, paddingLeft: 18, color: "#cbd5e1", lineHeight: 1.8 };
const ctaRow: CSSProperties = { display: "flex", gap: 10, flexWrap: "wrap" };
const secondaryButton: CSSProperties = { ...button, width: "auto", background: "rgba(15,23,42,0.85)", border: "1px solid rgba(148,163,184,0.2)", boxShadow: "none" };
const noticeBox: CSSProperties = { padding: 12, borderRadius: 14, color: "#fde68a", background: "rgba(245,158,11,0.12)", border: "1px solid rgba(245,158,11,0.25)" };
const successNotice: CSSProperties = { padding: 12, borderRadius: 14, color: "#bbf7d0", background: "rgba(16,185,129,0.12)", border: "1px solid rgba(52,211,153,0.32)", marginBottom: 18, fontWeight: 850 };
const currentPlanPanel: CSSProperties = { display: "flex", justifyContent: "space-between", gap: 14, alignItems: "center", flexWrap: "wrap", padding: 14, borderRadius: 18, border: "1px solid rgba(52,211,153,0.24)", background: "rgba(2,6,23,0.45)" };
const currentPlanBadge: CSSProperties = { display: "inline-flex", padding: "7px 10px", borderRadius: 999, color: "#bbf7d0", background: "rgba(16,185,129,0.14)", border: "1px solid rgba(52,211,153,0.28)", fontSize: 12, fontWeight: 950, textTransform: "uppercase", letterSpacing: "0.08em" };
const creditPackSection: CSSProperties = { ...card, display: "grid", gap: 18, border: "1px solid rgba(52,211,153,0.24)", marginBottom: 24 };
const packGrid: CSSProperties = { display: "grid", gridTemplateColumns: "repeat(auto-fit, minmax(min(100%, 220px), 1fr))", gap: 14 };
const packCard: CSSProperties = { padding: 16, borderRadius: 18, border: "1px solid rgba(148,163,184,0.18)", background: "rgba(2,6,23,0.42)", display: "grid", gap: 16 };
const packName: CSSProperties = { color: "#6ee7b7", fontSize: 12, fontWeight: 950, textTransform: "uppercase", letterSpacing: "0.08em" };
const packCredits: CSSProperties = { display: "block", color: "#f8fafc", fontSize: 28, lineHeight: 1.05, marginTop: 8 };
