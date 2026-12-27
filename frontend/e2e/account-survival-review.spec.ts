import { expect, test, type Page, type Route } from "@playwright/test";
import { proBilling } from "./billingFixture";

const accountA = { id: 1, name: "Topstep 50K A", propFirm: "TOPSTEP", accountType: "FUNDED", status: "ACTIVE" };
const accountB = { id: 2, name: "Apex 50K B", propFirm: "APEX", accountType: "FUNDED", status: "ACTIVE" };
const incompleteAccount = { id: 3, name: "Setup needed account", propFirm: "TOPSTEP", accountType: "FUNDED", status: "ACTIVE" };
const user = { id: 101, name: "Account Survival E2E", email: "survival@example.com", plan: "PRO", role: "USER" };

const profile = {
  accountId: 1, currentBalance: "50000.00", failureThreshold: "48000.00", dailyLossLimit: "500.00", plannedRiskPerTrade: "150.00",
  personalMaxContracts: 2, firmMaxContracts: 5, primaryWindowStart: "09:30", primaryWindowEnd: "12:00", timezone: "America/New_York", accountStage: "FUNDED", effectiveDate: "2026-10-01",
};

const crossAssessment = {
  accountId: 1, sessionDate: "2026-10-01", state: "FRAGILE", currentBalance: "50000.00", failureThreshold: "48000.00", remainingBuffer: "2000.00",
  plannedRiskPerTrade: "150.00", typicalLoss: "400.00", typicalLossSampleSize: 5, plannedRiskBufferPercent: "7.50", typicalLossBufferPercent: "20.00", normalLossCapacity: "5.00",
  firmMaxContracts: 5, personalMaxContracts: 2, sustainableMaxContracts: 1, primaryThreat: "Cross account continuation", evidenceStrength: "STRONG", missingDataReasons: [], calculatedAt: "2026-10-01T16:00:00", calculationVersion: "account-survival-v1",
  turningPoint: {
    detected: true, type: "CROSS_ACCOUNT_CONTINUATION", timestamp: "2026-10-01T10:12:05", observableFacts: ["Cross-account continuation detected."],
    previousNormalizedExposure: "20", newNormalizedExposure: "40", minutesSincePriorLoss: 8, pnlBefore: "-240.00", finalSessionPnl: "-780.00", stopBeforeActionPnl: "-240.00", lossesAvoided: "630.00", winnersForgone: "90.00", netImpact: "540.00", evidenceStrength: "MODERATE",
    limitations: ["This is an observed sequence; it does not infer intent."], engineVersion: "account-survival-v1",
    crossAccountEvidence: {
      sourceAccounts: ["Topstep 50K A"], laterAccounts: ["Apex 50K B"], sourceSymbols: ["NQ"], laterSymbols: ["MNQ"], instrumentFamily: "NASDAQ", direction: "SHORT", elapsedSeconds: 480,
      previousRealizedLoss: "-240.00", previousNormalizedExposure: "20", newNormalizedExposure: "40", exposureDifference: "20", exposureMultiplier: "2", timestampPrecision: "SECOND", confidence: "MODERATE",
      limitations: ["Near-synchronous account activity is grouped as one synchronized action; no copier relationship is inferred."], engineVersion: "account-survival-v1",
    },
  },
};

const incompleteAssessment = {
  ...crossAssessment, accountId: 3, state: "INSUFFICIENT_DATA", remainingBuffer: null, plannedRiskPerTrade: null, typicalLoss: null,
  normalLossCapacity: null, primaryThreat: "Configuration or observed-loss evidence is incomplete.", missingDataReasons: ["Complete your account risk profile to calculate account survival."],
  turningPoint: { detected: false, observableFacts: [], evidenceStrength: "INSUFFICIENT", limitations: ["No imported trades are available for this session."] },
};

const review = {
  accountId: 1, date: "2026-10-01", sessionDate: "2026-10-01", account: accountA,
  trades: [{ id: 31, accountId: 1, symbol: "NQ", side: "SHORT", tradeDate: "2026-10-01", entryTime: "2026-10-01T10:00:05", exitTime: "2026-10-01T10:04:05", quantity: 2, pnlAmount: -240 }],
  timelineTrades: [{ tradeId: 31, symbol: "NQ", side: "SHORT", entryTime: "2026-10-01T10:00:05", exitTime: "2026-10-01T10:04:05", quantity: 2, pnl: -240, outcome: "LOSS" }],
  totalTrades: 1, winners: 0, losers: 1, totalPnl: -240, netPnl: -240, winRate: 0, profitFactor: 0, sessionGrade: "C", sessionStory: "Deterministic fixture session.", bestTradeWhy: "—", worstTradeWhy: "Observed loss.", bestTrade: null, worstTrade: null, mistakeSummary: {}, detectedMistakes: [], replayInsights: null, sessionDisciplineScore: 60, aiSessionReview: null, noTrades: false, previousTradingDay: null, nextTradingDay: "2026-10-02",
};

const completedEvaluation = {
  available: true, evaluatedSessionDate: "2026-10-02", overallStatus: "BROKEN", evaluationVersion: "account-survival-v1",
  rules: [
    { rule: "MAX_ATTEMPTS", status: "FOLLOWED", configuredValue: "3", observedValue: "2", message: "Two completed attempts were observed." },
    { rule: "MAX_NORMALIZED_EXPOSURE", status: "FOLLOWED", configuredValue: "20", observedValue: "10", message: "Maximum normalized exposure remained within the commitment." },
    { rule: "MAX_SESSION_LOSS", status: "BROKEN", configuredValue: "200", observedValue: "-250", message: "Realized session loss exceeded the configured maximum." },
    { rule: "POST_LOSS_PAUSE", status: "FOLLOWED", configuredValue: "20", observedValue: "26", message: "The shortest post-loss pause was 26 minutes." },
    { rule: "TRADING_WINDOW", status: "FOLLOWED", configuredValue: "09:30–12:00", observedValue: "10:00", message: "All completed attempts opened inside the configured window." },
    { rule: "FRESH_CONFIRMATION", status: "NOT_EVALUABLE", configuredValue: "Enabled", observedValue: null, message: "Completed-trade data does not prove contemporaneous confirmation." },
  ],
};

type FixtureOptions = { evaluationError?: boolean; access?: { rolloutMode: string; rolloutAvailable: boolean; premiumAccess: boolean; readOnly: boolean; upgradeRequired: boolean; message: string } };

async function installFixture(page: Page, options: FixtureOptions = {}) {
  await page.clock.setFixedTime(new Date("2026-10-02T16:00:00Z"));
  const savedProfiles: Record<number, Record<string, unknown>> = { 1: { ...profile } };
  let commitment = { id: 41, accountId: 1, effectiveSessionDate: "2026-10-01", maxNormalizedExposure: "20", maxAttempts: 2, maxSessionLoss: "200", postLossPauseMinutes: 20, allowedWindowStart: "09:30", allowedWindowEnd: "12:00", requireFreshSetupConfirmation: true, source: "SYSTEM_RECOMMENDED", status: "DRAFT", acceptedAt: null as string | null };
  const draftB = { ...commitment, id: 42, accountId: 2, maxAttempts: 4 };
  let evaluation: unknown = { available: false, overallStatus: "ACCEPTED", rules: [], limitation: "No durable evaluation exists yet." };

  await page.route("**/api/**", async route => {
    const url = new URL(route.request().url());
    if (url.port === new URL(page.url() || "http://localhost:5174").port) return route.continue();
    const path = url.pathname.replace(/^\/api(?:\/v1)?/, "");
    const method = route.request().method();
    if (path === "/auth/me") return fulfill(route, user);
    if (path === "/accounts") return fulfill(route, [accountA, accountB, incompleteAccount]);
    if (path === "/billing/subscription") return fulfill(route, proBilling(user.id).subscription);
    if (path === "/billing/usage") return fulfill(route, proBilling(user.id).usage);
    if (path === "/features") return fulfill(route, { v2FeaturesEnabled: false, v3FeaturesEnabled: false, features: { coach: true, sessionReview: true } });
    if (path === "/activation/status") return fulfill(route, { complete: true, steps: [] });
    if (path === "/pre-analysis/access") return fulfill(route, { allowed: false });
    if (path === "/trades") return fulfill(route, { content: review.trades, totalElements: 1, totalPages: 1, number: 0, size: 100 });
    if (path === "/analytics/calendar-summary") return fulfill(route, [
      { date: review.date, tradeCount: 1, netPnl: -240, winningTrades: 0, losingTrades: 1, breakevenTrades: 0 },
    ]);
    if (path === "/stats/summary") return fulfill(route, { totalTrades: 1, winRate: 0, totalPnl: -240, bestWinStreak: 0, worstDay: -240 });
    if (path === "/sessions/review") return fulfill(route, { ...review, accountId: Number(url.searchParams.get("accountId") ?? 1) });

    const survivalMatch = path.match(/^\/accounts\/(\d+)\/survival(?:\/(.*))?$/);
    if (survivalMatch) {
      const accountId = Number(survivalMatch[1]); const suffix = survivalMatch[2] ?? "";
      if (suffix === "access") return fulfill(route, options.access ?? { rolloutMode: "GENERAL_AVAILABILITY", rolloutAvailable: true, premiumAccess: true, readOnly: false, upgradeRequired: false, message: "Account Survival premium actions are available." });
      if (suffix === "profile") {
        if (method === "PUT") savedProfiles[accountId] = { ...savedProfiles[accountId], ...route.request().postDataJSON(), accountId };
        return fulfill(route, savedProfiles[accountId] ?? null);
      }
      if (suffix === "commitment") {
        if (method === "PUT") commitment = { ...commitment, ...route.request().postDataJSON(), status: "DRAFT" };
        return fulfill(route, accountId === 3 ? null : accountId === 2 ? draftB : commitment);
      }
      if (suffix.endsWith("/accept") && method === "POST") { commitment = { ...commitment, status: "ACCEPTED", acceptedAt: "2026-10-01T16:05:00" }; return fulfill(route, commitment); }
      if (suffix.endsWith("/evaluate") && method === "POST") { evaluation = completedEvaluation; return fulfill(route, completedEvaluation); }
      if (suffix.endsWith("/evaluation")) {
        if (options.evaluationError) return route.fulfill({ status: 500, contentType: "application/json", body: JSON.stringify({ message: "evaluation unavailable" }) });
        return fulfill(route, evaluation);
      }
      return fulfill(route, accountId === 3 ? incompleteAssessment : { ...crossAssessment, accountId });
    }
    return fulfill(route, {});
  });
  await page.addInitScript((storedUser) => {
    localStorage.setItem("tradepilot_token", "survival-e2e-token");
    localStorage.setItem("tradepilot_user", JSON.stringify(storedUser));
    sessionStorage.setItem("tradepilot_token", "survival-e2e-token");
    sessionStorage.setItem("tradepilot_user", JSON.stringify(storedUser));
    localStorage.setItem("tradepilot_selected_account_id", "1");
  }, user);
}

async function openSessionReview(page: Page) {
  await page.goto("/session-review");
  await expectSessionReview(page);
}

async function expectSessionReview(page: Page) {
  await expect(page).toHaveURL(/\/session-review$/);
  await expect(page.getByTestId("session-review-heading")).toBeVisible();
  await expect(page.getByLabel("Trading Date")).toHaveValue(review.date);
  await expect(page.getByRole("heading", { name: "Cross-account continuation" })).toBeVisible();
}

async function expectNoHorizontalOverflow(page: Page) {
  await expect.poll(() => page.evaluate(() => document.documentElement.scrollWidth <= document.documentElement.clientWidth)).toBe(true);
}

test("Account Survival review completes the deterministic cross-account commitment journey", async ({ page }, testInfo) => {
  await installFixture(page);
  await page.goto("/dashboard");
  await expect(page.getByRole("heading", { name: "Fragile" })).toBeVisible();
  await expect(page.getByText("Remaining buffer")).toBeVisible();
  await expect(page.getByText("$2,000.00")).toBeVisible();
  const reviewLink = page.getByRole("link", { name: "Review account", exact: true });
  await expect(reviewLink).toHaveAttribute("href", "/session-review");
  // The URL changes before the lazy review page mounts. Check its first account read too.
  const reviewResponse = page.waitForResponse(response =>
    response.request().method() === "GET" && new URL(response.url()).pathname.endsWith("/sessions/review")
  );
  await reviewLink.click();
  const response = await reviewResponse;
  expect(response.ok()).toBe(true);
  const query = new URL(response.url()).searchParams;
  expect(query.get("accountId")).toBe("1");
  expect(query.get("date")).toBe(review.date);
  await expectSessionReview(page);
  await expect(page.getByRole("combobox", { name: "Account", exact: true })).toHaveValue("1");

  await expect(page.getByText("Planned / typical loss")).toBeVisible();
  await expect(page.getByText("Size limits")).toBeVisible();
  const evidenceButton = page.getByRole("button", { name: "Cross-account evidence" });
  const evidencePanel = evidenceButton.locator("xpath=..");
  await expect(evidenceButton).toHaveAttribute("aria-expanded", "false");
  await evidenceButton.click();
  await expect(evidenceButton).toHaveAttribute("aria-expanded", "true");
  await expect(evidencePanel.getByText("Topstep 50K A")).toBeVisible();
  await expect(evidencePanel.getByText("Apex 50K B")).toBeVisible();
  await expect(evidencePanel.getByText("8 min 0s")).toBeVisible();
  await expect(evidencePanel.getByText("NASDAQ SHORT")).toBeVisible();
  await expect(evidencePanel.getByText("20.00 units")).toBeVisible();
  await expect(evidencePanel.getByText("40.00 units")).toBeVisible();
  await expect(page.getByText(/If trading had stopped before this action/)).toHaveText(/-?\$240\.00/);
  await expect(page.getByText("Account Survival Review")).not.toHaveText(/revenge|tilt|evasion|copier violation/i);
  await evidenceButton.click();
  await evidenceButton.focus();
  await page.keyboard.press("Enter");
  await expect(evidenceButton).toHaveAttribute("aria-expanded", "true");

  await page.getByRole("button", { name: "Edit commitment" }).click();
  await page.getByLabel("Maximum attempts").fill("3");
  await page.getByRole("button", { name: "Save commitment" }).click();
  await expect(page.getByRole("button", { name: "Accept commitment" })).toBeVisible();
  await page.getByRole("button", { name: "Accept commitment" }).click();
  await expect(page.getByText("Accepted").first()).toBeVisible();
  await page.reload();
  await expect(page.getByText("Accepted").first()).toBeVisible();
  await page.getByRole("button", { name: "Evaluate commitment" }).click();
  await expect(page.getByText("Max Session Loss — Broken")).toBeVisible();
  await expect(page.getByText("Fresh Confirmation — Not Evaluable")).toBeVisible();
  await expect(page.getByText("Configured: $200.00 · Observed: -$250.00")).toBeVisible();
  await page.reload();
  await expect(page.getByText("Max Session Loss — Broken")).toBeVisible();
  await expectNoHorizontalOverflow(page);
  await page.screenshot({ path: testInfo.outputPath("account-survival-desktop.png"), fullPage: true });
});

test("Account Survival renders an insufficient-data setup path without fabricated values", async ({ page }) => {
  await installFixture(page);
  await openSessionReview(page);
  await page.getByLabel("Account").selectOption("3");
  await expect(page.getByRole("heading", { name: "Insufficient data" })).toBeVisible();
  await expect(page.getByRole("button", { name: "Complete risk profile" })).toBeVisible();
  await expect(page.getByText("No evidence-backed turning point was detected for this session.")).toBeVisible();
  await expect(page.getByText("Plan adherence · Not assessed")).toBeVisible();
  await expect(page.getByText(/Assessment coverage · 0% · 0 of 1 assessed/)).toBeVisible();
  await expect(page.getByText("Remaining buffer")).toHaveCount(0);
  await page.getByRole("button", { name: "Complete risk profile" }).click();
  await page.getByLabel("Current account balance").fill("50000");
  await page.getByLabel("Failure / drawdown threshold").fill("48000");
  await page.getByLabel("Planned risk per trade (1R)").fill("150");
  await page.getByLabel("Personal maximum contracts").fill("2");
  await page.getByLabel("Firm-permitted maximum contracts").fill("5");
  await page.getByRole("button", { name: "Save risk profile" }).click();
  await expect(page.getByText("Risk preferences saved.", { exact: true }).first()).toBeVisible();
  await page.reload();
  await page.getByLabel("Account").selectOption("3");
  await expect(page.getByLabel("Current account balance")).toHaveValue("50000");
});

test("Account Survival keeps profile and commitment visible when evaluation retrieval fails", async ({ page }) => {
  await installFixture(page, { evaluationError: true });
  await openSessionReview(page);
  await expect(page.getByRole("alert")).toHaveText("Unable to load the commitment evaluation.");
  await expect(page.getByText("Remaining buffer")).toBeVisible();
  await expect(page.getByRole("button", { name: "Edit commitment" })).toBeVisible();
});

test("Account Survival downgrade keeps preserved evidence visible and premium actions read-only", async ({ page }) => {
  await installFixture(page, { access: { rolloutMode: "GENERAL_AVAILABILITY", rolloutAvailable: true, premiumAccess: false, readOnly: true, upgradeRequired: true, message: "Upgrade to Pro to create commitments and evaluations. Existing records remain read-only." } });
  await openSessionReview(page);
  await expect(page.getByText("Read-only access")).toBeVisible();
  await expect(page.getByText("Max exposure")).toBeVisible();
  await expect(page.getByRole("button", { name: "Edit commitment" })).toHaveCount(0);
  await expect(page.getByRole("button", { name: "Accept commitment" })).toHaveCount(0);
  await expect(page.getByRole("button", { name: "Evaluate commitment" })).toHaveCount(0);
  await expectNoHorizontalOverflow(page);
});

test("delayed account A evaluation cannot refresh or overwrite account B", async ({ page }) => {
  await installFixture(page);
  let releaseEvaluation!: () => void;
  const evaluationReleased = new Promise<void>(resolve => { releaseEvaluation = resolve; });
  let accountAReads = 0;
  await page.route("**/api/**", async route => {
    const url = new URL(route.request().url());
    if (/\/accounts\/1\/survival/.test(url.pathname) && route.request().method() === "GET") accountAReads += 1;
    await route.fallback();
  });
  await page.route("**/accounts/1/survival/commitment/2026-10-01/evaluate", async route => {
    await evaluationReleased;
    await fulfill(route, completedEvaluation);
  });
  await openSessionReview(page);
  await page.getByRole("button", { name: "Edit commitment" }).click();
  await page.getByRole("button", { name: "Save commitment" }).click();
  await page.getByRole("button", { name: "Accept commitment" }).click();
  await page.getByRole("button", { name: "Evaluate commitment" }).click();
  await page.getByLabel("Account").selectOption("2");
  await expect(page.getByLabel("Account")).toHaveValue("2");
  await expect(page.getByRole("button", { name: "Edit commitment" })).toBeVisible();
  await expect(page.getByText(/Draft · not accepted/)).toBeVisible();
  const readsAfterAccountBLoaded = accountAReads;

  releaseEvaluation();
  await expect.poll(() => accountAReads).toBe(readsAfterAccountBLoaded);
  await expect(page.getByLabel("Account")).toHaveValue("2");
  await expect(page.getByRole("button", { name: "Edit commitment" })).toBeVisible();
  await expect(page.getByText("Max Session Loss — Broken")).toHaveCount(0);
});

for (const viewport of [{ width: 375, height: 812 }, { width: 390, height: 844 }, { width: 768, height: 1024 }, { width: 1440, height: 900 }]) {
  test(`Account Survival stays usable at ${viewport.width}x${viewport.height}`, async ({ page }, testInfo) => {
    await page.setViewportSize(viewport);
    await installFixture(page);
    await openSessionReview(page);
    const evidenceButton = page.getByRole("button", { name: "Cross-account evidence" });
    await evidenceButton.click();
    await expect(evidenceButton.locator("xpath=..").getByText("Apex 50K B")).toBeVisible();
    await expect(page.getByRole("button", { name: "Edit commitment" })).toBeVisible();
    await page.getByRole("button", { name: "Edit commitment" }).click();
    await expect(page.getByLabel("Maximum attempts")).toBeVisible();
    await expectNoHorizontalOverflow(page);
    if (viewport.width !== 390) await page.screenshot({ path: testInfo.outputPath(`account-survival-${viewport.width}.png`), fullPage: true });
  });
}

async function fulfill(route: Route, body: unknown) {
  await route.fulfill({ status: 200, contentType: "application/json", body: JSON.stringify(body) });
}

test("Trading dates explain overnight attribution across browser zones", async ({ page }) => {
  await installFixture(page);
  await openSessionReview(page);
  const summary = page.getByText("How trading dates work");
  await expect(summary).toBeVisible(); await summary.focus();
  await page.keyboard.press("Enter");
  await expect(page.getByText(/Tradovate uses the exit date/)).toBeVisible();
  await expect(page.getByText(/Topstep uses TradeDay/)).toBeVisible();
  await expect(page.getByText(/Tradovate Performance entries as Chicago time/)).toBeVisible();
  await page.setViewportSize({ width: 390, height: 844 });
  const entry = page.getByText("Entry · 2026-10-01 10:00:05");
  await expect(entry).toBeVisible();
  const instrument = page.getByText("1. NQ SHORT", { exact: true });
  await expect(instrument).toBeVisible();
  expect(await instrument.evaluate(el => el.getBoundingClientRect().height)).toBeLessThan(36);
});

test("Saved coaching and draft limits stay separate from current preferences", async ({ page }) => {
  await installFixture(page);
  await page.route("**/sessions/review?**", route => route.fulfill({ json: {
    ...review, aiReviewCached: true, aiSessionReview: { oneRuleForTomorrow: "Stop at $200." },
  } }));
  await openSessionReview(page);
  await expect(page.getByText("Saved coaching suggestion")).toBeVisible();
  await expect(page.getByText("Stop at $200.")).toBeVisible();
  await expect(page.getByText(/Draft · not accepted/)).toBeVisible();
  await expect(page.getByText(/Daily loss limit \$500.00/)).toBeVisible();
});

test("Evaluation read failure keeps accepted terms and retries without writes", async ({ page }) => {
  await installFixture(page, { evaluationError: true });
  const writes: string[] = [];
  page.on("request", req => {
    if (req.method() !== "GET" && req.url().includes("/survival/")) writes.push(req.url());
  });
  await page.route("**/survival/commitment?**", route => route.fulfill({ json: {
    id: 41, accountId: 1, effectiveSessionDate: review.date, status: "ACCEPTED",
    maxSessionLoss: 300, acceptedAt: "2026-10-01T17:30:00",
  } }));
  await openSessionReview(page);
  await expect(page.getByText("Evaluation details unavailable")).toBeVisible();
  await expect(page.getByText("No evaluation has been recorded yet.")).toHaveCount(0);
  await expect(page.getByRole("button", { name: "Accept commitment" })).toHaveCount(0);
  await page.route("**/commitment/*/evaluation", route => route.fulfill({ contentType: "application/json", body: "null" }));
  await page.getByRole("button", { name: "Retry evaluation lookup" }).click();
  await expect(page.getByText("No evaluation has been recorded yet.")).toBeVisible();
  await expect(page.getByText("$300.00", { exact: true })).toBeVisible();
  expect(writes).toEqual([]);
});

async function preferenceFixture(page: Page) {
  await installFixture(page);
  const state = { saved: { accountId: 1, dailyLossLimit: 300, personalMaxContracts: 2 }, puts: 0 };
  await page.route(/\/accounts\/1\/survival\?/, route => route.fulfill({ json: { ...incompleteAssessment, accountId: 1 } }));
  await page.route("**/accounts/1/survival/commitment?**", route => route.fulfill({ json: {
    accountId: 1, id: 91, effectiveSessionDate: review.date, maxSessionLoss: 500,
    acceptedAt: "2026-10-01T12:00:00", status: "BROKEN",
  } }));
  await page.route("**/accounts/1/survival/commitment/*/evaluation", route => route.fulfill({ json: {
    available: true, evaluatedSessionDate: "2026-10-03", overallStatus: "BROKEN",
    rules: [{ rule: "MAX_SESSION_LOSS", status: "BROKEN", configuredValue: "500", observedValue: "-550" }],
  } }));
  const endpoint = "**/accounts/1/survival/profile";
  await page.route(endpoint, route => {
    if (route.request().method() === "PUT") {
      state.puts++;
      const body = route.request().postDataJSON();
      if (body.personalMaxContracts === 0) return route.fulfill({ status: 400, json: { message: "Maximum contracts must be greater than zero" } });
      state.saved = { ...body, accountId: 1 };
    }
    return route.fulfill({ json: state.saved });
  });
  const summary = page.getByText("Current risk preferences", { exact: true }).locator("..");
  const daily = page.getByLabel("Daily loss limit", { exact: true });
  const size = page.getByLabel("Personal maximum contracts");
  const save = page.getByRole("button", { name: "Save risk profile" });
  async function confirmed(amount = 300, contracts = 2) {
    await expect(summary).toContainText("Daily loss limit $" + amount + ".00");
    await expect(summary).toContainText("Personal maximum " + contracts + " contracts");
    await expect(page.getByText(/Configured: \$500.00/)).toBeVisible();
    await expect(page.getByRole("button", { name: "Accept commitment" })).toHaveCount(0);
  }
  return { endpoint, state, daily, size, save, confirmed, summary };
}

test("Risk preferences keep rejected edits separate through correction and reload", async ({ page }) => {
  const { daily, size, save, confirmed, state } = await preferenceFixture(page);
  await page.goto("/session-review");
  await confirmed();
  await daily.fill("925");
  await size.fill("0");
  await save.click();
  await expect(page.getByText(/Maximum contracts must be greater than zero/).first()).toBeVisible();
  await confirmed();
  await expect(daily).toHaveValue("925");
  await expect(size).toHaveValue("0");
  expect(state.puts).toBe(1);
  await size.fill("3");
  await save.click();
  await confirmed(925, 3);
  expect(state.puts).toBe(2);
  await page.reload();
  await confirmed(925, 3);
  await expect(size).toHaveValue("3");
});

test("Risk preferences preserve the original snapshot during editing and client validation", async ({ page }) => {
  const { daily, size, save, confirmed, state } = await preferenceFixture(page);
  await page.goto("/session-review");
  await expect(daily).toHaveValue("300");
  await daily.fill("925");
  await confirmed();
  await size.fill("1.5");
  await save.click();
  await expect(size).toHaveValue("1.5");
  expect(await size.evaluate((el: HTMLInputElement) => el.validity.stepMismatch)).toBe(true);
  expect(state.puts).toBe(0);
  await confirmed();
  await size.fill("0");
  await save.click();
  await expect(page.getByText(/Maximum contracts must be greater than zero/).first()).toBeVisible();
  await page.reload();
  await expect(daily).toHaveValue("300");
  await expect(size).toHaveValue("2");
  await confirmed();
});

function preferenceGate() {
  let release!: () => void;
  const pending = new Promise<void>(resolve => { release = resolve; });
  return { pending, release };
}

test("Risk preferences promote only the normalized response and retain newer edits", async ({ page }) => {
  const { daily, size, save, confirmed, endpoint } = await preferenceFixture(page);
  const gate = preferenceGate();
  const submissions: number[] = [];
  await page.route(endpoint, async route => {
    if (route.request().method() !== "PUT") return route.fallback();
    submissions.push(route.request().postDataJSON().dailyLossLimit);
    await gate.pending;
    await route.fulfill({ json: { accountId: 1, dailyLossLimit: 920, personalMaxContracts: 3 } });
  });
  await page.goto("/session-review");
  await daily.fill("925");
  await size.fill("3");
  await save.click();
  const busy = page.getByRole("button", { name: "Saving..." });
  await expect(busy).toBeDisabled();
  await busy.evaluate((el: HTMLButtonElement) => el.click());
  await daily.fill("980");
  await confirmed();
  gate.release();
  await confirmed(920, 3);
  await expect(daily).toHaveValue("980");
  await expect(page.getByText(/Unsaved changes/).first()).toBeVisible();
  expect(submissions).toEqual([925]);
});

test("Risk preferences recheck uncertain outcomes without resubmitting after a failed read", async ({ page }) => {
  const { daily, save, confirmed, endpoint, state, summary } = await preferenceFixture(page);
  let readsFail = false;
  await page.route(endpoint, route => {
    if (route.request().method() === "PUT") {
      state.puts++;
      state.saved.dailyLossLimit = 925;
      readsFail = true;
      return route.abort("timedout");
    }
    return readsFail ? route.fulfill({ status: 503 }) : route.fallback();
  });
  await page.goto("/session-review");
  await daily.fill("925");
  await save.click();
  await expect(page.getByText(/confirm whether/).first()).toBeVisible();
  await confirmed();
  const retry = page.getByRole("button", { name: "Refresh risk preferences" });
  await retry.click();
  await expect(retry).toBeEnabled();
  await confirmed();
  await expect(daily).toHaveValue("925");
  readsFail = false;
  await retry.click();
  await confirmed(925);
  await expect(summary).not.toContainText("Unsaved");
  expect(state.puts).toBe(1);
});

test("Risk preferences handle unavailable initial reads, optional fields and service failure", async ({ page }) => {
  const { daily, save, summary, endpoint } = await preferenceFixture(page);
  await page.route(endpoint, route => route.request().method() === "GET"
    ? route.fulfill({ json: { accountId: 1 } }) : route.fulfill({ status: 503 }));
  const offline = (route: Route) => route.abort();
  await page.route(endpoint, offline);
  await page.goto("/session-review");
  await expect(summary).toContainText("unavailable");
  await page.unroute(endpoint, offline);
  await page.getByRole("button", { name: "Refresh risk preferences" }).click();
  await expect(summary).toContainText("Daily loss limit —");
  await daily.fill("925");
  await save.click();
  await expect(page.getByText(/confirm whether/).first()).toBeVisible();
  await expect(summary).toContainText("Daily loss limit —");
  await expect(daily).toHaveValue("925");
});

test("Risk preferences ignore an older account read after a newer save", async ({ page }) => {
  const { daily, save, confirmed, endpoint } = await preferenceFixture(page);
  const gate = preferenceGate();
  const started = preferenceGate();
  await page.route(endpoint, async route => {
    started.release();
    await gate.pending;
    await route.fulfill({ json: { accountId: 1, dailyLossLimit: 101, personalMaxContracts: 1 } });
  }, { times: 1 });
  await page.goto("/session-review");
  await started.pending;
  await page.getByRole("combobox", { name: /^Account/ }).selectOption("2");
  await expect(page.getByRole("heading", { name: "Cross-account continuation" })).toBeVisible();
  await page.getByRole("combobox", { name: /^Account/ }).selectOption("1");
  await daily.fill("925");
  await save.click();
  await confirmed(925);
  const late = page.waitForResponse(r => r.url().endsWith("/survival/profile"));
  gate.release();
  await late;
  await confirmed(925);
});

test("Risk preferences discard late saves after an account switch", async ({ page }) => {
  const { daily, save, summary, endpoint } = await preferenceFixture(page);
  const gate = preferenceGate();
  await page.route(endpoint, async route => {
    if (route.request().method() !== "PUT") return route.fallback();
    await gate.pending;
    await route.fulfill({ json: { accountId: 1, dailyLossLimit: 925 } });
  });
  await page.goto("/session-review");
  await daily.fill("925");
  const sent = page.waitForRequest(r => r.method() === "PUT" && r.url().endsWith("/survival/profile"));
  await save.click();
  await sent;
  await page.getByRole("combobox", { name: /^Account/ }).selectOption("2");
  await expect(summary).toContainText("No saved risk profile");
  const late = page.waitForResponse(r => r.request().method() === "PUT");
  gate.release();
  await late;
  await expect(summary).toContainText("No saved risk profile");
  await expect(summary).not.toContainText("925");
});

test("Keyboard risk rejection links only the invalid field and preserves confirmed limits", async ({ page }) => {
  const { size, confirmed, state } = await preferenceFixture(page);
  await page.goto("/session-review");
  await confirmed();
  for (let i = 0; i < 80 && !await size.evaluate(n => n === document.activeElement); i++) {
    await page.keyboard.press("Tab");
  }
  await expect(size).toBeFocused();
  await page.keyboard.press("ControlOrMeta+a");
  await page.keyboard.type("0");
  await page.keyboard.press("Enter");
  await expect(size).toHaveAccessibleDescription("Personal maximum contracts must be at least 1.");
  await expect(size).toBeFocused();
  await expect(size).toHaveAttribute("aria-invalid", "true");
  await confirmed();
  await page.keyboard.press("ArrowUp");
  await page.keyboard.press("Enter");
  await confirmed(300, 1);
  expect(state.puts).toBe(2);
});
