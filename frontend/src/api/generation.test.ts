import { afterEach, describe, expect, it, vi } from "vitest";
import { api } from "./axios";
import { generate, quoteBalance, validBalance } from "./generation";
import type { BillingUsage } from "../types/billing";

vi.mock("./axios", () => ({ api: { get: vi.fn(), post: vi.fn() } }));
vi.mock("./authStorage", () => ({ getAuthItem: () => "synthetic-owner", TOKEN_STORAGE_KEY: "key" }));

vi.mock("./authApi", () => ({ getStoredSession: () => ({ user: { id: 5 }, token: "synthetic-owner" }) }));
const plan = {
  ownerId: 5, plan: "PRO", subscriptionStatus: "ACTIVE", managed: false, cancelAtPeriodEnd: false,
  entitlementEndsAt: null, activationCycle: null, checkedAt: "2026-01-01T00:00:00Z", checkoutPending: false,
};
const usage: BillingUsage = {
  ownerId: 5, checkedAt: "2026-01-01T00:00:00Z", allowanceEndsAt: "2026-02-01T00:00:00Z",
  resetDate: "2026-02-01", cancelAtPeriodEnd: false, entitlementEndsAt: null,
  plan: "PRO", subscriptionStatus: "ACTIVE", usageThisMonth: { AI_CREDITS: 99 }, limits: { AI_CREDITS: 100 }, remaining: { AI_CREDITS: 18 },
  monthlyAiCredits: 100, monthlyAiCreditsUsed: 99, monthlyAiCreditsRemaining: 1,
  purchasedAiCreditsBalance: 17, totalAiCreditsAvailable: 18, featureCosts: { DAILY_COACH: 2 },
};

afterEach(() => {
  sessionStorage.clear();
  vi.resetAllMocks();
});

describe("paid generation", () => {
  it("distinguishes exhausted credits from unavailable usage across a plan transition", () => {
    const afterExpiry = { ...usage, plan: "FREE" as const, subscriptionStatus: "NONE" as const,
      monthlyAiCredits: 10, monthlyAiCreditsUsed: 35, monthlyAiCreditsRemaining: 0,
      purchasedAiCreditsBalance: 0, totalAiCreditsAvailable: 0 };
    expect(quoteBalance(afterExpiry, "DAILY_COACH")).toBe(0);
    expect(quoteBalance(undefined, "DAILY_COACH")).toBeUndefined();
    expect(quoteBalance({ ...afterExpiry, purchasedAiCreditsBalance: 17, totalAiCreditsAvailable: 17 }, "DAILY_COACH")).toBe(17);
  });

  it("preserves the split and refuses a mismatched displayed price", () => {
    expect(quoteBalance(usage, "DAILY_COACH")).toBe(18);
    expect(quoteBalance({ ...usage, featureCosts: { DAILY_COACH: 3 } }, "DAILY_COACH")).toBeUndefined();
    expect(quoteBalance(usage, "WEEKLY_COACH")).toBeUndefined();
    expect(quoteBalance({ ...usage, monthlyAiCreditsUsed: 100, monthlyAiCreditsRemaining: 0,
      purchasedAiCreditsBalance: 0, totalAiCreditsAvailable: 0 }, "DAILY_COACH")).toBe(0);
  });

  it.each([{ plan: "UNKNOWN" }, { subscriptionStatus: "UNKNOWN" }, { monthlyAiCredits: 10 },
    { monthlyAiCreditsUsed: undefined }, { totalAiCreditsAvailable: 17 }, { purchasedAiCreditsBalance: -1 }])
  ("blocks incomplete or contradictory usage %o", async patch => {
    const data = { ...usage, ...patch } as BillingUsage;
    expect(validBalance(data)).toBe(false);
    vi.mocked(api.get).mockResolvedValueOnce({ data: plan }).mockResolvedValueOnce({ data });
    await expect(generate("DAILY_COACH", "/example")).rejects.toThrow(/unavailable/);
    expect(api.post).not.toHaveBeenCalled();
  });

  it("requires a fresh matching subscription before spending even with a valid balance", async () => {
    for (const data of [null, { ...plan, ownerId: 7 }, { ...plan, plan: "FREE" }]) {
      vi.mocked(api.get).mockResolvedValueOnce({ data }).mockResolvedValueOnce({ data: usage });
      await expect(generate("DAILY_COACH", "/example")).rejects.toThrow(/unavailable/);
    }
    expect(api.post).not.toHaveBeenCalled();
  });

  it("reuses a lost-response intent but gives a new confirmed action a new key", async () => {
    vi.mocked(api.get).mockImplementation(async path => ({ data: path.endsWith("subscription") ? plan : usage }));
    const post = vi.mocked(api.post).mockRejectedValueOnce(new Error("lost")).mockResolvedValue({ data: {} });
    const send = () => generate("DAILY_COACH", "/example", { accountId: 1 }, 7);
    await expect(send()).rejects.toThrow(/confirmed/);
    expect(JSON.stringify(sessionStorage)).not.toMatch(/synthetic-owner|accountId/);
    await send();
    await send();
    const ids = post.mock.calls.map(c => c[2]?.headers?.["Idempotency-Key"]);
    expect(ids[0]).toBeTruthy();
    expect(ids[0]).toEqual(ids[1]);
    expect(ids[2]).not.toEqual(ids[1]);
    expect(post.mock.calls[0][2]?.headers?.["Previous-Report-Id"]).toBe(7);
  });
});
