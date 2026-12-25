import type { BillingUsage, Subscription } from "../src/types/billing";

// A complete non-provider Pro grant. Both GETs must belong to the signed-in test owner.
export function proBilling(ownerId: number) {
  const now = Date.now();
  const reset = new Date(now + 86400000).toISOString();
  const subscription: Subscription = {
    ownerId, plan: "PRO", subscriptionStatus: "ACTIVE", managed: false,
    cancelAtPeriodEnd: false, entitlementEndsAt: null, activationCycle: null,
    checkoutPending: false, checkedAt: new Date(now).toISOString(),
  };
  const usage: BillingUsage = {
    ...subscription, limits: { AI_CREDITS: 100 }, usageThisMonth: { AI_CREDITS: 0 },
    remaining: { AI_CREDITS: 100 }, resetDate: reset.slice(0, 10), allowanceEndsAt: reset,
    monthlyAiCredits: 100, monthlyAiCreditsUsed: 0, monthlyAiCreditsRemaining: 100,
    purchasedAiCreditsBalance: 0, totalAiCreditsAvailable: 100,
    featureCosts: { SESSION_REVIEW: 2, AI_LEAK_DETECTOR: 3 },
  };
  return { subscription, usage };
}
