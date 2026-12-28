import type { BillingUsage, Subscription } from "../types/billing";

export function validBalance(u?: BillingUsage | null): u is BillingUsage {
  return !!u && (u.plan === "PRO" || u.plan === "FREE") &&
    ["NONE", "ACTIVE", "TRIALING", "PAST_DUE", "CANCELED"].includes(u.subscriptionStatus) &&
    u.monthlyAiCredits === (u.plan === "FREE" ? 10 : 100) &&
    [u.monthlyAiCredits, u.monthlyAiCreditsRemaining, u.monthlyAiCreditsUsed,
      u.purchasedAiCreditsBalance, u.totalAiCreditsAvailable].every(x => x != null && Number.isSafeInteger(x) && x >= 0)
    && u.totalAiCreditsAvailable === u.monthlyAiCreditsRemaining! + u.purchasedAiCreditsBalance!
    && u.monthlyAiCreditsRemaining === Math.max(0, u.monthlyAiCredits! - u.monthlyAiCreditsUsed!);
}

// The server clock is UTC. Legacy usage timestamps are UTC LocalDateTime without a suffix.
function instant(value: unknown, local = false) {
  if (typeof value !== "string" || !/^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d(\.\d{1,9})?Z?$/.test(value)) return NaN;
  if (!local && !value.endsWith("Z")) return NaN;
  const time = Date.parse(value.endsWith("Z") ? value : value + "Z");
  return Number.isFinite(time) && new Date(time).toISOString().slice(0, 19) === value.slice(0, 19) ? time : NaN;
}

export function verifySubscription(s: Subscription | null, owner: number, started: number) {
  if (!s || !Number.isSafeInteger(owner) || owner < 1 || s.ownerId !== owner || !["PRO", "FREE"].includes(s.plan) ||
      !["ACTIVE", "PAST_DUE", "TRIALING", "CANCELED", "NONE"].includes(s.subscriptionStatus) ||
      typeof s.checkoutPending !== "boolean" || typeof s.cancelAtPeriodEnd !== "boolean" ||
      typeof s.managed !== "boolean" || ![null, "MONTHLY", "YEARLY"].includes(s.activationCycle)) return null;
  const checked = instant(s.checkedAt);
  const end = s.entitlementEndsAt === null ? null : instant(s.entitlementEndsAt);
  if (!Number.isFinite(checked) || (end !== null && !Number.isFinite(end))) return null;
  const pro = s.plan === "PRO";
  const ongoing = ["ACTIVE", "PAST_DUE", "TRIALING"].includes(s.subscriptionStatus);
  if (s.subscriptionStatus === "CANCELED" && end !== null && end > checked) return null;
  if (s.managed) {
    if (s.subscriptionStatus === "NONE" || (pro && !ongoing) ||
        (ongoing && (end === null || pro !== (end > checked)))) return null;
  } else if ((!pro && s.subscriptionStatus === "NONE" && end !== null) || s.cancelAtPeriodEnd || s.activationCycle !== null || s.subscriptionStatus === "PAST_DUE" ||
      (pro && s.subscriptionStatus !== "ACTIVE") || (!pro && ongoing && (end === null || end > checked))) return null;
  if (pro && end !== null && end <= checked) return null;
  // Charge transit time against the remaining interval, never add time for a slow response.
  const until = pro && end !== null ? started + (end - checked) : Infinity;
  if (until <= Date.now()) return null;
  return { ...s, until, expired: !pro && end !== null && end <= checked };
}

export type VerifiedSubscription = NonNullable<ReturnType<typeof verifySubscription>>;

export function readBilling(owner: number, started: number, s: Subscription | null, u: BillingUsage | null) {
  const subscription = verifySubscription(s, owner, started);
  const contradiction = subscription && u && u.ownerId === owner && (
    (u.plan != null && u.plan !== subscription.plan) ||
    (u.subscriptionStatus != null && u.subscriptionStatus !== subscription.subscriptionStatus) ||
    (u.cancelAtPeriodEnd != null && u.cancelAtPeriodEnd !== subscription.cancelAtPeriodEnd) ||
    (subscription.plan === "PRO" && u.entitlementEndsAt != null &&
      instant(u.entitlementEndsAt, true) !== instant(subscription.entitlementEndsAt)));
  if (contradiction) return { subscription: null, balance: null };
  const checked = instant(u?.checkedAt);
  const reset = instant(u?.allowanceEndsAt);
  const cutoff = instant(u?.entitlementEndsAt, true);
  const expires = u?.entitlementEndsAt === null ? reset : Math.min(reset, cutoff);
  const until = started + (expires - checked);
  if (!Number.isSafeInteger(owner) || owner < 1 || u?.ownerId !== owner || !validBalance(u) || !Number.isFinite(until) || until <= Date.now() ||
      u.resetDate !== u.allowanceEndsAt?.slice(0, 10) || typeof u.cancelAtPeriodEnd !== "boolean" ||
      u.limits?.AI_CREDITS !== u.monthlyAiCredits || u.usageThisMonth?.AI_CREDITS !== u.monthlyAiCreditsUsed ||
      u.remaining?.AI_CREDITS !== u.totalAiCreditsAvailable ||
      (u.plan === "PRO" && (!["ACTIVE", "PAST_DUE", "TRIALING"].includes(u.subscriptionStatus) ||
        (subscription?.managed && u.entitlementEndsAt === null) ||
        (subscription && !subscription.managed && u.entitlementEndsAt === null && subscription.entitlementEndsAt !== null))) ||
      (u.plan === "FREE" && u.entitlementEndsAt !== null)) {
    return { subscription, balance: null };
  }
  // A cancellation can end access before the nominal monthly allowance window closes.
  return { subscription, balance: { ...u, until, showWindowEnd: expires === reset } };
}

export function maySubscribe(s: VerifiedSubscription | null) {
  return s?.plan === "FREE" && !s.checkoutPending && (s.subscriptionStatus === "NONE" ||
    s.subscriptionStatus === "CANCELED" || (!s.managed && s.expired));
}

export function planTitle(s: VerifiedSubscription | null, loading: boolean) {
  if (!s) return loading ? "Checking subscription…" : "Subscription unavailable";
  return (s.plan === "PRO" ? "Pro Plan" : "Free Plan") + (loading ? " · Refreshing…" : "");
}

export function formatBillingInstant(value: string) {
  return new Date(value).toLocaleString(undefined, {
    month: "short", day: "numeric", year: "numeric", hour: "numeric", minute: "2-digit", timeZoneName: "short",
  });
}
