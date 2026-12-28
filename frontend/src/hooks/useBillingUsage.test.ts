import { act, renderHook, waitFor } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { getStoredSession } from "../api/authApi";
import { getBillingUsage, getSubscription } from "../api/billingApi";
import type { BillingUsage, Subscription } from "../types/billing";
import { readBilling } from "../utils/subscription";
import { useCustomerBilling } from "./useBillingUsage";

vi.mock("../api/authApi", () => ({ getStoredSession: vi.fn() }));
vi.mock("../api/billingApi", () => ({ getSubscription: vi.fn(), getBillingUsage: vi.fn() }));

const checkedAt = "2026-01-01T00:00:00Z";
const end = "2026-02-01T00:00:00Z";
const paid: Subscription = {
  ownerId: 1, plan: "PRO", subscriptionStatus: "ACTIVE", managed: true,
  cancelAtPeriodEnd: false, entitlementEndsAt: end, activationCycle: "YEARLY",
  checkoutPending: false, checkedAt,
};
const free: Subscription = {
  ...paid, ownerId: 2, plan: "FREE", subscriptionStatus: "NONE", managed: false,
  entitlementEndsAt: null, activationCycle: null,
};
function usage(s = paid, used = 0, purchased = 17): BillingUsage {
  const limit = s.plan === "FREE" ? 10 : 100;
  const remaining = Math.max(0, limit - used);
  const total = remaining + purchased;
  return {
    ...s, resetDate: "2026-02-01", allowanceEndsAt: end,
    limits: { AI_CREDITS: limit }, remaining: { AI_CREDITS: total }, usageThisMonth: { AI_CREDITS: used },
    monthlyAiCredits: limit, monthlyAiCreditsUsed: used, monthlyAiCreditsRemaining: remaining,
    purchasedAiCreditsBalance: purchased, totalAiCreditsAvailable: total,
  };
}

function customer(s = paid, token = "one") {
  vi.mocked(getStoredSession).mockReturnValue({
    token, user: { id: s.ownerId, name: "Test", email: "fixture@example.invalid" },
  });
  vi.mocked(getSubscription).mockResolvedValue(s);
  vi.mocked(getBillingUsage).mockResolvedValue(usage(s));
}
function delay<T>() {
  let deliver!: (response: T) => void;
  let fail!: (error: Error) => void;
  const promise = new Promise<T>((res, rej) => { deliver = res; fail = rej; });
  return { promise, deliver, fail };
}

beforeEach(() => customer());
afterEach(() => { vi.useRealTimers(); vi.resetAllMocks(); });

describe("customer billing", () => {
  it("does not flash Free or zero while a paid response is pending", async () => {
    const pending = delay<Subscription>();
    vi.mocked(getSubscription).mockReturnValueOnce(pending.promise);
    const { result } = renderHook(() => useCustomerBilling(1, "one"));
    expect(result.current.title).toMatch(/Checking/);
    expect(result.current.balance).toBeNull();
    expect(result.current.canSubscribe).toBe(false);
    await act(async () => pending.deliver(paid));
    expect(result.current.balance?.totalAiCreditsAvailable).toBe(117);
  });

  it("distinguishes a failed balance from zero and recovers without replacing the customer", async () => {
    vi.mocked(getBillingUsage).mockRejectedValueOnce(new Error("offline"));
    const { result } = renderHook(() => useCustomerBilling(1, "one"));
    await waitFor(() => expect(result.current.error).toMatch(/balance/));
    expect(result.current.title).toBe("Pro Plan");
    expect(result.current.canManage).toBe(true);
    expect(result.current.canBuy).toBe(false);
    expect(result.current.usage).toBeNull();
    vi.mocked(getBillingUsage).mockResolvedValueOnce(usage(paid, 100, 0));
    await act(result.current.reload);
    expect(result.current.balance?.totalAiCreditsAvailable).toBe(0);
    expect(result.current.canBuy).toBe(true);
    expect(result.current.canSubscribe).toBe(false);
  });

  it("a balance alone cannot grant Pro or a billing action", async () => {
    vi.mocked(getSubscription).mockRejectedValueOnce(new Error("unavailable"));
    const { result } = renderHook(() => useCustomerBilling(1, "one"));
    await waitFor(() => expect(result.current.error).toMatch(/subscription/));
    expect(result.current.balance?.totalAiCreditsAvailable).toBe(117);
    expect(result.current.usage).toBeNull();
    const create = vi.fn();
    for (const action of ["subscription", "credits", "management"] as const) {
      await result.current.openBilling(action, create);
    }
    expect(create).not.toHaveBeenCalled();
  });

  it("separates Free with purchased credits from Pro with exhausted monthly credits", () => {
    const a = readBilling(2, Date.now(), free, usage(free, 10));
    const b = readBilling(1, Date.now(), paid, usage(paid, 100));
    expect(a.balance?.totalAiCreditsAvailable).toBe(17);
    expect(b.balance?.totalAiCreditsAvailable).toBe(17);
    expect(a.subscription?.plan).toBe("FREE");
    expect(b.subscription?.plan).toBe("PRO");
  });

  it("rejects contradictory decisions and missing, malformed or misattributed amounts", () => {
    const read = (u: Partial<BillingUsage>) => readBilling(1, Date.now(), paid, { ...usage(), ...u });
    for (const patch of [{ ownerId: 2 }, { remaining: {} }, { limits: {} }, { usageThisMonth: {} },
      { entitlementEndsAt: undefined }, { allowanceEndsAt: "invalid" }, { checkedAt: end },
      { cancelAtPeriodEnd: undefined }, { purchasedAiCreditsBalance: undefined },
      { totalAiCreditsAvailable: 0 }, { monthlyAiCreditsUsed: -1 }, { monthlyAiCreditsRemaining: 99 }]) {
      expect(read(patch).balance).toBeNull();
      expect(read(patch).subscription?.plan).toBe("PRO");
    }
    for (const patch of [{ plan: "FREE" }, { cancelAtPeriodEnd: true },
      { subscriptionStatus: "CANCELED" }, { entitlementEndsAt: checkedAt }] as const) {
      expect(read(patch)).toEqual({ subscription: null, balance: null });
    }
  });

  it("requires positive owner, status, timing, binding and pending evidence for a plan", () => {
    for (const patch of [{ ownerId: 2 }, { subscriptionStatus: undefined }, { managed: undefined },
      { checkoutPending: undefined }, { entitlementEndsAt: null }, { cancelAtPeriodEnd: undefined },
      { checkedAt: "2026-02-30T00:00:00Z" }, { entitlementEndsAt: checkedAt }]) {
      expect(readBilling(1, Date.now(), { ...paid, ...patch } as Subscription, usage()).subscription).toBeNull();
    }
  });

  it("retires a late success after failure and a late failure after recovery", async () => {
    const old = delay<BillingUsage>();
    vi.mocked(getBillingUsage).mockReturnValueOnce(old.promise).mockRejectedValueOnce(new Error("offline"));
    const { result } = renderHook(() => useCustomerBilling(1, "one"));
    await act(result.current.reload);
    await act(async () => old.deliver(usage()));
    expect(result.current.balance).toBeNull();
    const later = delay<BillingUsage>();
    vi.mocked(getBillingUsage).mockReturnValueOnce(later.promise);
    act(() => { void result.current.reload(); });
    expect(result.current.title).toMatch(/Pro Plan.*Refreshing/);
    expect(result.current.usage).toBeNull();
    await act(result.current.reload);
    await act(async () => later.fail(new Error("obsolete")));
    expect(result.current.error).toBe("");
    expect(result.current.balance?.totalAiCreditsAvailable).toBe(117);
  });

  it("cannot inherit prior data across customer or token changes", async () => {
    const { result, rerender } = renderHook(({ id, token }) => useCustomerBilling(id, token),
      { initialProps: { id: 1, token: "one" } });
    await waitFor(() => expect(result.current.title).toBe("Pro Plan"));
    const old = delay<Subscription>();
    vi.mocked(getSubscription).mockReturnValueOnce(old.promise);
    act(() => { void result.current.reload(); });
    vi.mocked(getStoredSession).mockReturnValue(null);
    customer(free, "two");
    rerender({ id: 2, token: "two" });
    expect(result.current.balance).toBeNull();
    await waitFor(() => expect(result.current.title).toBe("Free Plan"));
    await act(async () => old.deliver(paid));
    expect(result.current.usage?.totalAiCreditsAvailable).toBe(27);
    customer(free, "three");
    rerender({ id: 2, token: "three" });
    expect(result.current.balance).toBeNull();
    await waitFor(() => expect(result.current.canSubscribe).toBe(true));
    customer();
    rerender({ id: 1, token: "one" });
    expect(result.current.subscription).toBeNull();
    await waitFor(() => expect(result.current.title).toBe("Pro Plan"));
  });

  it("withdraws paid access at the cutoff before the next response", async () => {
    vi.useFakeTimers();
    const expiring = { ...paid, entitlementEndsAt: "2026-01-01T00:00:01Z", cancelAtPeriodEnd: true };
    customer(expiring);
    const { result } = renderHook(() => useCustomerBilling(1, "one"));
    await act(async () => { await vi.advanceTimersByTimeAsync(999); });
    expect(result.current.title).toBe("Pro Plan");
    expect(result.current.balance?.showWindowEnd).toBe(false);
    const pending = delay<Subscription>();
    vi.mocked(getSubscription).mockReturnValueOnce(pending.promise);
    await act(async () => { await vi.advanceTimersByTimeAsync(1); });
    expect(result.current.subscription).toBeNull();
    expect(result.current.usage).toBeNull();
    expect(result.current.canBuy).toBe(false);
    await act(async () => pending.fail(new Error("offline")));
    expect(result.current.canSubscribe).toBe(false);
    expect(getSubscription).toHaveBeenCalledTimes(2);
  });

  it("preserves manual grants without creating a billing customer and refreshes on return", async () => {
    vi.useFakeTimers();
    const grant = { ...paid, activationCycle: null, managed: false };
    customer(grant);
    const { result } = renderHook(() => useCustomerBilling(1, "one"));
    await act(async () => { await vi.advanceTimersByTimeAsync(1); });
    expect(result.current.title).toBe("Pro Plan");
    expect(result.current.usage?.totalAiCreditsAvailable).toBe(117);
    const create = vi.fn();
    await result.current.openBilling("credits", create);
    expect(create).not.toHaveBeenCalled();
    expect(result.current.canSubscribe || result.current.canBuy || result.current.canManage).toBe(false);
    vi.mocked(getBillingUsage).mockResolvedValue({ ...usage(grant), entitlementEndsAt: null });
    await act(result.current.reload);
    expect(result.current.balance).toBeNull();
    customer(paid);
    await act(async () => {
      await vi.advanceTimersByTimeAsync(46_000);
      document.dispatchEvent(new Event("visibilitychange"));
    });
    expect(result.current.canBuy).toBe(true);
    expect(getSubscription).toHaveBeenCalledTimes(3);
  });

  it("cannot reuse a response whose paid interval elapsed in transit", () => {
    const elapsed = { ...paid, entitlementEndsAt: "2026-01-01T00:00:01Z" };
    expect(readBilling(1, Date.now() - 1001, elapsed, usage(elapsed))).toEqual({ subscription: null, balance: null });
  });

  it("withdraws a stale Free offer on a manual grant refusal and reads both balances again", async () => {
    customer(free);
    const { result } = renderHook(() => useCustomerBilling(2, "one"));
    await waitFor(() => expect(result.current.canSubscribe).toBe(true));
    const grant = { ...paid, ownerId: 2, managed: false, activationCycle: null };
    const create = vi.fn(async () => {
      customer(grant);
      throw { isAxiosError: true, response: { status: 403, data: { code: "MANUAL_PRO_MANAGED" } } };
    });
    await act(async () => result.current.openBilling("subscription", create));
    expect(create).toHaveBeenCalledTimes(1);
    expect(getSubscription).toHaveBeenCalledTimes(3);
    expect(getBillingUsage).toHaveBeenCalledTimes(3);
    expect(result.current.subscription).toMatchObject({ ownerId: 2, plan: "PRO", managed: false });
    expect(result.current.usage?.totalAiCreditsAvailable).toBe(117);
    expect(result.current.canSubscribe || result.current.canBuy || result.current.canManage).toBe(false);
  });

  it("never infers a plan or credits from a manual refusal when fresh reads fail", async () => {
    const { result } = renderHook(() => useCustomerBilling(1, "one"));
    await waitFor(() => expect(result.current.canBuy).toBe(true));
    await act(async () => result.current.openBilling("credits", async () => {
      vi.mocked(getSubscription).mockRejectedValue(new Error("offline"));
      vi.mocked(getBillingUsage).mockRejectedValue(new Error("offline"));
      throw { isAxiosError: true, response: { status: 403, data: { code: "MANUAL_PRO_MANAGED" } } };
    }));
    expect(result.current.subscription).toBeNull();
    expect(result.current.balance).toBeNull();
    expect(result.current.canSubscribe || result.current.canBuy || result.current.canManage).toBe(false);
  });

  it("coalesces competing purchase actions and rejects a newly pending checkout", async () => {
    customer(free);
    const { result } = renderHook(() => useCustomerBilling(2, "one"));
    await waitFor(() => expect(result.current.canSubscribe).toBe(true));
    const create = vi.fn().mockRejectedValue(new Error("intercepted"));
    await act(async () => {
      const first = result.current.openBilling("subscription", create);
      await result.current.openBilling("subscription", create);
      await expect(first).rejects.toThrow("intercepted");
    });
    expect(create).toHaveBeenCalledTimes(1);
    vi.mocked(getSubscription).mockResolvedValueOnce({ ...free, checkoutPending: true });
    await act(async () => result.current.openBilling("subscription", create));
    expect(create).toHaveBeenCalledTimes(1);
    expect(result.current.canSubscribe).toBe(false);
  });
});
