import axios from "axios";
import { createContext, useCallback, useContext, useEffect, useRef, useState } from "react";
import { getBillingUsage, getSubscription } from "../api/billingApi";
import { getStoredSession } from "../api/authApi";
import { maySubscribe, planTitle, readBilling } from "../utils/subscription";

type Snapshot = ReturnType<typeof readBilling>;
type Purchase = "subscription" | "credits" | "management";
const empty: Snapshot = { subscription: null, balance: null };

function eligible(state: Snapshot, action: Purchase) {
  const s = state.subscription;
  if (!s || s.until <= Date.now()) return false;
  if (action === "management") return s.managed;
  if (!state.balance || state.balance.until <= Date.now() || s.checkoutPending) return false;
  // Creating a billing customer would break the no-provider-IDs condition of a manual grant.
  return action === "subscription" ? maySubscribe(s) : s.plan === "PRO" && s.managed;
}

// One coordinator per authenticated session. A trading-account change is not a customer change.
export function useCustomerBilling(owner: number, token: string) {
  const [record, setRecord] = useState<{ owner: number; token: string; value: Snapshot } | null>(null);
  const data = record?.owner === owner && record.token === token ? record.value : empty;
  const [loading, setLoading] = useState(true);
  const [opening, setOpening] = useState(false);
  const busy = useRef(false);
  const lastAttempt = useRef(0);
  const active = useRef<AbortController | null>(null);
  const current = useCallback(() => {
    const session = getStoredSession();
    return session?.user.id === owner && session.token === token;
  }, [owner, token]);

  const load = useCallback(async () => {
    if (!current()) return null;
    active.current?.abort();
    const request = new AbortController();
    active.current = request;
    setLoading(true);
    const started = Date.now();
    lastAttempt.current = started;
    const [s, u] = await Promise.allSettled([
      getSubscription(request.signal), getBillingUsage(request.signal),
    ]);
    if (request.signal.aborted || !current()) return null;
    const next = readBilling(owner, started, s.status === "fulfilled" ? s.value : null,
      u.status === "fulfilled" ? u.value : null);
    setRecord({ owner, token, value: next });
    setLoading(false);
    return { next, request };
  }, [current, owner, token]);
  const reload = useCallback(async () => { await load(); }, [load]);

  useEffect(() => {
    const update = () => void reload();
    const restored = (event: PageTransitionEvent) => { if (event.persisted) update(); };
    const returned = () => {
      if (!document.hidden && !busy.current && Date.now() - lastAttempt.current >= 45_000) update();
    };
    update();
    window.addEventListener("tradepilot:credits-changed", update);
    window.addEventListener("pageshow", restored);
    document.addEventListener("visibilitychange", returned);
    return () => {
      active.current?.abort();
      window.removeEventListener("tradepilot:credits-changed", update);
      window.removeEventListener("pageshow", restored);
      document.removeEventListener("visibilitychange", returned);
    };
  }, [reload]);

  const until = Math.min(data.subscription?.until ?? Infinity, data.balance?.until ?? Infinity);
  useEffect(() => {
    if (!Number.isFinite(until)) return;
    let timer: number;
    function checkEnd() {
      clearTimeout(timer);
      const remaining = until - Date.now();
      if (remaining > 0) {
        timer = window.setTimeout(checkEnd, Math.min(remaining, 2_147_000_000));
      } else {
        setRecord(null);
        if (lastAttempt.current < until) void reload();
      }
    }
    checkEnd();
    document.addEventListener("visibilitychange", checkEnd);
    return () => {
      clearTimeout(timer);
      document.removeEventListener("visibilitychange", checkEnd);
    };
  }, [until, reload]);

  const snapshot = until > Date.now() && current() ? data : empty;
  const { subscription, balance } = snapshot;
  const error = loading ? "" : [
    !subscription && "We couldn't load your subscription details.",
    !balance && "Credit balance temporarily unavailable.",
  ].filter(Boolean).join(" ");

  // One purchase boundary across the plan card, modal and pack controls. Confirm immediately
  // before leaving for billing. A response from a retired login cannot redirect a new owner.
  async function openBilling(action: Purchase, create: () => Promise<string>) {
    if (busy.current || loading || !current() || !eligible(snapshot, action)) return;
    busy.current = true;
    setOpening(true);
    try {
      const fresh = await load();
      if (!fresh || fresh.request.signal.aborted || !current() || !eligible(fresh.next, action)) return;
      try {
        const url = await create();
        if (current() && !fresh.request.signal.aborted && eligible(fresh.next, action)) window.location.assign(url);
      } catch (error) {
        if (!axios.isAxiosError(error) || error.response?.status !== 403 ||
            error.response.data?.code !== "MANUAL_PRO_MANAGED") throw error;
        // A grant can replace the last verified offer while the request is in flight.
        // Withdraw that offer and let fresh owner-scoped reads supply the support panel.
        if (current() && !fresh.request.signal.aborted) {
          setRecord(null);
          await load();
        }
      }
    } finally {
      busy.current = false;
      setOpening(false);
    }
  }

  return {
    subscription, balance: loading ? null : balance,
    // Historical access uses the verified subscription. New paid actions require both reads.
    usage: !loading && subscription ? balance : null,
    title: planTitle(subscription, loading), loading, error, reload, openBilling, opening,
    canSubscribe: !loading && eligible(snapshot, "subscription"),
    canManage: !loading && eligible(snapshot, "management"),
    canBuy: !loading && eligible(snapshot, "credits"),
  };
}

export const BillingContext = createContext<ReturnType<typeof useCustomerBilling> | null>(null);

export function useBillingUsage() {
  const billing = useContext(BillingContext);
  if (!billing) throw new Error("Customer billing provider required");
  return billing;
}
