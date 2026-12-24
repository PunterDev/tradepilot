import axios from "axios";
import { api } from "./axios";
import { getAuthItem, TOKEN_STORAGE_KEY } from "./authStorage";
import type { BillingUsage } from "../types/billing";

// Display quotes. The debit amount always comes from the server.
const quotes = {
  DAILY_COACH: 2, WEEKLY_COACH: 4, AI_TRADE_REVIEW: 1, SESSION_REVIEW: 2,
  AI_LEAK_DETECTOR: 3, TRADING_DNA: 3, PERFORMANCE_TIMELINE: 3, PLAYBOOK_DRAFT: 1,
};
type Action = keyof typeof quotes;
const pending = new Set<string>();

export function validBalance(u?: BillingUsage | null): u is BillingUsage {
  return !!u && (u.plan === "PRO" || u.plan === "FREE") &&
    ["NONE", "ACTIVE", "TRIALING", "PAST_DUE", "CANCELED"].includes(u.subscriptionStatus) &&
    u.monthlyAiCredits === (u.plan === "FREE" ? 10 : 100) &&
    [u.monthlyAiCredits, u.monthlyAiCreditsRemaining, u.monthlyAiCreditsUsed,
      u.purchasedAiCreditsBalance, u.totalAiCreditsAvailable].every(x => x != null && Number.isSafeInteger(x) && x >= 0)
    && u.totalAiCreditsAvailable === u.monthlyAiCreditsRemaining! + u.purchasedAiCreditsBalance!
    && u.monthlyAiCreditsRemaining === Math.max(0, u.monthlyAiCredits! - u.monthlyAiCreditsUsed!);
}

export function quoteBalance(u: BillingUsage | null | undefined, action: Action) {
  if (!validBalance(u) || u.featureCosts?.[action] !== quotes[action]) return undefined;
  return u.totalAiCreditsAvailable;
}

export function refreshCredits() {
  window.dispatchEvent(new Event("tradepilot:credits-changed"));
}

async function hash(data: string | ArrayBuffer) {
  const bytes = typeof data === "string" ? new TextEncoder().encode(data) : data;
  return Array.from(new Uint8Array(await crypto.subtle.digest("SHA-256", bytes)), b => b.toString(16).padStart(2, "0")).join("");
}

// Keep only an opaque operation ID and a digest across a lost response. No chart, journal or token is stored here.
export async function generate<T>(action: Action, path: string, input?: unknown, previous?: number) {
  const owner = getAuthItem(TOKEN_STORAGE_KEY);
  if (!owner) throw new Error("Please sign in again.");
  const fields = input instanceof FormData ? await Promise.all(Array.from(input.entries(), async ([name, value]) =>
    [name, await hash(typeof value === "string" ? value : await value.arrayBuffer())])) : input;
  const slot = "tp:intent:" + await hash(JSON.stringify([owner, action, previous, path, fields]));
  if (pending.has(slot)) throw new Error("Generation is already in progress.");
  pending.add(slot);
  try {
    const usage = (await api.get<BillingUsage>("/billing/usage")).data;
    const available = quoteBalance(usage, action);
    if (available === undefined || getAuthItem(TOKEN_STORAGE_KEY) !== owner) throw new Error("Credits unavailable. Refresh before generating.");
    const retry = sessionStorage.getItem(slot);
    // An interrupted draft can be recovered at zero balance. A new charge is still checked by the server.
    if (!(action === "PLAYBOOK_DRAFT" && retry) && available < quotes[action]) throw new Error(`Requires ${quotes[action]} credits. ${available} available.`);
    if (action !== "AI_TRADE_REVIEW" && usage.plan !== "PRO") throw new Error("Requires Pro.");
    const key = retry || crypto.randomUUID();
    sessionStorage.setItem(slot, key);
    try {
      const result = await api.post<T>(path, input, { headers: { "Idempotency-Key": key, "Previous-Report-Id": previous } });
      sessionStorage.removeItem(slot);
      return result;
    } catch (error) {
      if (axios.isAxiosError(error) && error.response && [400, 403, 404, 409, 429].includes(error.response.status)) {
        sessionStorage.removeItem(slot);
      }
      if (!axios.isAxiosError(error) || !error.response || error.response.status >= 500) {
        throw new Error("No new result confirmed. Check your saved report and balance before retrying.");
      }
      throw error;
    }
  } finally {
    pending.delete(slot);
    refreshCredits();
  }
}
