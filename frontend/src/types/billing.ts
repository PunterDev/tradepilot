export type BillingUsage = {
  ownerId?: number;
  checkedAt?: string;
  allowanceEndsAt?: string;
  plan: "FREE" | "PRO";
  subscriptionStatus: "ACTIVE" | "TRIALING" | "PAST_DUE" | "CANCELED" | "NONE";
  limits: Record<string, number>;
  usageThisMonth: Record<string, number>;
  remaining: Record<string, number>;
  resetDate?: string;
  entitlementEndsAt?: string | null;
  cancelAtPeriodEnd?: boolean;
  monthlyAiCredits?: number;
  monthlyAiCreditsUsed?: number;
  monthlyAiCreditsRemaining?: number;
  purchasedAiCreditsBalance?: number;
  totalAiCreditsAvailable?: number;
  featureCosts?: Record<string, number>;
};

export type Subscription = Pick<BillingUsage, "plan" | "subscriptionStatus"> & {
  ownerId: number;
  checkedAt: string;
  managed: boolean;
  cancelAtPeriodEnd: boolean;
  entitlementEndsAt: string | null;
  checkoutPending: boolean;
  checkoutReference?: string | null;
  activationCycle: "MONTHLY" | "YEARLY" | null;
};
