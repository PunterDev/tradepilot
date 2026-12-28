import { proBilling } from "./billingFixture";
import { mobileFixture, tradingDay } from "./mobileFixture";
import { expect, test } from "@playwright/test";
import { expectAppShell, getDevSession, installSession, requireBackend, seedDemoData } from "./helpers";

test("login form authenticates a local dev user", async ({ page, request }) => {
  const email = process.env.E2E_LOGIN_EMAIL;
  const password = process.env.E2E_LOGIN_PASSWORD;
  test.skip(
    !email || !password,
    "Set E2E_LOGIN_EMAIL and E2E_LOGIN_PASSWORD for the real login-form smoke test."
  );
  if (!email || !password) return;

  const backendReady = await requireBackend(request);
  test.skip(
    !backendReady,
    "Backend is unavailable; start Spring Boot before running the login-form smoke test."
  );
  if (!backendReady) return;

  await page.goto("/login");
  await page.getByLabel("Email").fill(email);
  await page.getByLabel("Password").fill(password);
  await page.getByRole("button", { name: "Log in" }).click();

  await expect(page).toHaveURL(/\/dashboard|\/admin/);
  await expectAppShell(page);
});

test("dashboard loads for an authenticated user", async ({ page, request }) => {
  const session = await getDevSession(request);
  test.skip(
    !session,
    "Local dev auth is unavailable. Start backend with DEV_AUTH_ENABLED=true."
  );
  if (!session) return;

  await installSession(page, session);
  await page.goto("/dashboard");

  await expect(page).not.toHaveURL(/\/login/);
  await expectAppShell(page);
  await expect(
    page
      .getByRole("heading", { name: "Dashboard", level: 1 })
      .or(page.getByRole("heading", { name: "Welcome to TradePilot", level: 2 }))
      .first()
  ).toBeVisible();
});

test("normal user cannot access the admin route", async ({ page, request }) => {
  const session = await getDevSession(request);
  test.skip(
    !session,
    "Local dev auth is unavailable. Start backend with DEV_AUTH_ENABLED=true."
  );
  if (!session) return;

  if (session.user.role === "ADMIN") {
    test.skip(true, "Dev auth returned an ADMIN user; use a normal user token for this access-control smoke.");
  }

  await installSession(page, session);
  await page.goto("/admin");

  await expect(page).not.toHaveURL(/\/login/);
  await expect(page.getByText("Admin access required")).toBeVisible();
});

test("analytics heatmap renders seeded demo data", async ({ page, request }) => {
  const session = await getDevSession(request);
  test.skip(
    !session,
    "Local dev auth is unavailable. Start backend with DEV_AUTH_ENABLED=true."
  );
  if (!session) return;

  const seeded = await seedDemoData(request, session);
  test.skip(
    !seeded,
    "Demo data seeding is unavailable. Start backend with spring profile dev or app.dev-tools-enabled=true."
  );
  await installSession(page, session);
  await page.goto("/analytics");

  await expect(page.getByRole("heading", { name: "Performance Heatmap" })).toBeVisible();
  await expect(page.getByText("No heatmap data yet")).toHaveCount(0);
  await expect(page.getByText(/trades/i).first()).toBeVisible();
});

test("expired or invalid auth redirects to login with a session message", async ({ page, request }) => {
  const backendReady = Boolean(await getDevSession(request)) || (await requireBackend(request));
  test.skip(!backendReady, "Backend is unavailable; start Spring Boot before running auth-expiry E2E.");

  await page.addInitScript(() => {
    window.localStorage.setItem("tradepilot_token", "expired.invalid.jwt");
    window.localStorage.setItem(
      "tradepilot_user",
      JSON.stringify({ id: 999, name: "Expired User", email: "expired@example.com", role: "USER", plan: "FREE" })
    );
  });

  await page.goto("/dashboard");

  await expect(page).toHaveURL(/\/login/);
  await expect(page.getByText("Your session expired. Please log in again.")).toBeVisible();
});


function gate() {
  let release!: () => void;
  const wait = new Promise<void>(resolve => { release = resolve; });
  return { wait, release };
}

const releaseFlags = { v2FeaturesEnabled: true, features: { journey: true, coach: true } };

test("Journey preserves direct entry while release flags are unresolved", async ({ page }) => {
  const state = await mobileFixture(page);
  const flags = gate();
  await page.route("**/api/v1/features", async route => {
    await flags.wait;
    await route.fulfill({ json: releaseFlags });
  });
  await page.route("**/api/v1/ai/performance-timeline**", r => r.fulfill({ json: { months: [], milestones: [] } }));
  await page.goto("/journey");
  await expect(page.getByText("Checking Journey access…")).toBeVisible();
  await expect(page).toHaveURL(/\/journey$/);
  flags.release();
  await expect(page.getByText("AI Performance Timeline", { exact: true })).toBeVisible();
  await page.reload();
  await expect(page.getByText("AI Performance Timeline", { exact: true })).toBeVisible();
  expect(state.generations).toBe(0);
});

test("Journey retries unavailable flags and honors a confirmed disabled feature", async ({ page }) => {
  await mobileFixture(page);
  let failed = true;
  await page.route("**/api/v1/features", r => failed ? r.fulfill({ status: 503, json: {} }) : r.fulfill({ json: { features: { journey: false } } }));
  await page.goto("/journey");
  await expect(page.getByText(/Journey access unavailable/)).toBeVisible();
  failed = false;
  await page.getByRole("button", { name: "Retry access" }).click();
  await expect(page).toHaveURL(/\/dashboard$/);
});

test("Dashboard keeps first import pending until saved and exposes broker help", async ({ page }) => {
  const state = await mobileFixture(page);
  await page.route("**/api/**", r => {
    if (state.imports) return r.fallback();
    const path = new URL(r.request().url()).pathname;
    if (path.endsWith("/calendar-summary")) return r.fulfill({ json: [] });
    if (path.endsWith("/trades")) return r.fulfill({ json: { content: [], totalElements: 0 } });
    if (path.endsWith("/stats/summary")) return r.fulfill({ json: { totalTrades: 0 } });
    return r.fallback();
  });
  await page.goto("/dashboard");
  const empty = page.getByText(/get your first trading insight/);
  await expect(empty).toBeVisible();
  await page.getByText("How to export your trades").click();
  await expect(page.getByText(/buyPrice/)).toBeVisible();
  await expect(page.getByText(/ExecutePrice/)).toBeVisible();
  await page.getByTestId("import-file-input").setInputFiles({ name: "demo.csv", mimeType: "text/csv", buffer: Buffer.from("synthetic") });
  await expect(page.getByTestId("import-preview")).toBeVisible();
  await expect(empty).toBeVisible();
  await expect(page.getByLabel("Period performance")).toHaveCount(0);
  await page.getByTestId("import-confirm-button").click();
  await expect(page.getByLabel("Latest performance")).toContainText(tradingDay);
  await expect(empty).toHaveCount(0);
  expect(state.generations).toBe(0);
});

test("Dashboard separates period inactivity from saved history and excludes unpriced outcomes", async ({ page }) => {
  const state = await mobileFixture(page);
  await page.route("**/api/v1/features", r => r.fulfill({ json: releaseFlags }));
  await page.route("**/api/v1/analytics/calendar-summary**", r => r.fulfill({ json: [{
    date: "2020-10-12", tradeCount: 5, winningTrades: 1, losingTrades: 2, breakevenTrades: 1,
    unpricedTrades: 1, netPnl: 0, assessedTrades: 3, planFollowed: 2,
  }] }));
  await page.goto("/dashboard");
  const brief = page.getByLabel("Latest performance");
  for (const text of ["25.00%", "4 of 5 priced", "66.67%", "60%", "No confirmed turning point"]) {
    await expect(brief).toContainText(text);
  }
  await expect(brief.getByText("Review session")).toHaveAttribute("href", "/session-review?accountId=7&date=2020-10-12");
  await page.getByLabel("Performance period").selectOption("today");
  await expect(page.getByText(/No saved trades in this period/)).toBeVisible();
  await expect(page.getByLabel("Performance period")).toHaveValue("today");
  await page.getByText("Show latest session").click();
  await expect(page.getByLabel("Performance period")).toHaveValue("latest");
  expect(state.requests.filter(r => r.startsWith("POST "))).toEqual([]);
});

test("Dashboard ignores late history on scope change and withholds combined advice", async ({ page }) => {
  await mobileFixture(page);
  const held = gate();
  const received = gate();
  const delivered = gate();
  await page.route("**/api/v1/analytics/calendar-summary**", async r => {
    if (new URL(r.request().url()).searchParams.get("accountId") !== "7") return r.fallback();
    received.release();
    await held.wait;
    await r.fulfill({ json: [{ date: tradingDay, tradeCount: 1, netPnl: 999, winningTrades: 1 }] });
    delivered.release();
  });
  await page.goto("/dashboard");
  await received.wait;
  const selector = page.getByTestId("import-account-select");
  await selector.selectOption("8");
  const brief = page.getByLabel("Latest performance");
  await expect(brief).toContainText("$-200.00");
  held.release();
  await delivered.wait;
  await expect(brief.getByText("Review session")).toHaveAttribute("href", /accountId=8/);
  await expect(brief).not.toContainText("999");
  await selector.selectOption("ALL");
  await expect(brief).toContainText("Select one account");
  await expect(brief.getByText("Review session")).toHaveCount(0);
});

test("Dashboard retries saved history without misclassifying an established account", async ({ page }) => {
  await mobileFixture(page);
  let fail = true;
  await page.route("**/api/v1/analytics/calendar-summary**", r => fail ? r.fulfill({ status: 503, json: {} }) : r.fallback());
  await page.goto("/dashboard");
  await expect(page.getByText(/Saved performance unavailable/)).toBeVisible();
  await expect(page.getByText(/get your first trading insight/)).toHaveCount(0);
  fail = false;
  await page.getByRole("button", { name: "Retry history" }).click();
  await expect(page.getByLabel("Latest performance")).toContainText(tradingDay);
});

test("Dashboard keeps retrospective evidence and accepted commitments separate", async ({ page }) => {
  const state = await mobileFixture(page);
  await page.route("**/api/v1/accounts/7/survival?**", r => r.fulfill({ json: {
    accountId: 7, sessionDate: tradingDay, turningPoint: {
      detected: true, observableFacts: ["Size increased after a loss."],
      finalSessionPnl: -200, stopBeforeActionPnl: -320, netImpact: -120,
    },
  } }));
  await page.goto("/dashboard");
  const brief = page.getByLabel("Latest performance");
  await expect(brief).toContainText("Size increased after a loss.");
  await expect(brief).toContainText("Hypothetical difference $-120.00");
  await expect(brief).not.toContainText("Accepted for");
  expect(state.generations).toBe(0);
});

for (const fixture of [
  { name: "acceptance after close", terms: { maxAttempts: 2, postLossPauseMinutes: 20 }, expected: "Pause after loss 20 min" },
  { name: "window only", terms: { allowedWindowStart: "09:30:00", allowedWindowEnd: "11:00:00" }, expected: "Trading window 09:30–11:00" },
]) {
  test(`Dashboard shows saved next-session protection for ${fixture.name}`, async ({ page }) => {
    const state = await mobileFixture(page);
    await page.route("**/api/v1/accounts/7/survival/commitment?**", route => route.fulfill({ json: {
      id: 48, accountId: 7, effectiveSessionDate: tradingDay, status: "ACCEPTED",
      acceptedAt: tradingDay + "T17:30:00", source: "USER_MODIFIED", ...fixture.terms,
    } }));
    await page.goto("/dashboard");
    const brief = page.getByLabel("Latest performance");
    await expect(brief).toContainText("$-200.00");
    await expect(brief).toContainText("Accepted 2026-10-12 17:30");
    await expect(brief).toContainText(fixture.expected);
    await expect(brief).toContainText("Eligible session unconfirmed");
    await expect(brief).not.toContainText("Accepted for");
    await page.reload();
    await expect(brief).toContainText(fixture.expected);
    await brief.getByText("Review session").click();
    await expect(page.getByText("A measurable next-session commitment")).toBeVisible();
    if (fixture.terms.allowedWindowStart) await expect(page.getByText("Trading window 09:30–11:00")).toBeVisible();
    await page.goBack();
    await expect(brief).toContainText(fixture.expected);
    expect(state.generations).toBe(0);
  });
}

test("Dashboard and review retain a recorded outcome when evaluation lookup fails", async ({ page }) => {
  const state = await mobileFixture(page);
  await page.route("**/api/v1/accounts/7/survival/commitment?**", route => route.fulfill({ json: {
    id: 48, accountId: 7, effectiveSessionDate: tradingDay, maxAttempts: 2, status: "BROKEN",
    acceptedAt: tradingDay + "T17:30:00", source: "USER_MODIFIED",
  } }));
  await page.route("**/survival/commitment/*/evaluation", route => route.fulfill({ status: 503, json: {} }));
  const brief = page.getByLabel("Latest performance");
  await page.goto("/dashboard");
  const outcome = "Recorded outcome · Broken. Session unconfirmed";
  await expect(brief).toContainText(outcome);
  await brief.getByText("Review session").click();
  await expect(page.getByText("Unable to load the commitment evaluation.")).toBeVisible();
  await expect(page.getByText(outcome)).toBeVisible();
  await expect(page.getByRole("button", { name: "Accept commitment" })).toHaveCount(0);
  await expect(page.getByText("No evaluation has been recorded yet.")).toHaveCount(0);
  expect(state.generations).toBe(0);
});

test("First import and account management expose support and exit guidance", async ({ page }) => {
  const state = await mobileFixture(page, { empty: true });
  await page.setViewportSize({ width: 320, height: 568 });
  await page.goto("/dashboard");
  await expect(page.getByText("Contact support", { exact: true })).toHaveAttribute("href", "/contact");
  await expect(page.getByRole("button", { name: "Create Trading Account" })).toBeVisible();
  expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(320);
  await page.goto("/billing");
  await expect(page.getByText(/Signing out ends/)).toContainText("does not cancel billing");
  await expect(page.getByText(/request account deletion/)).toBeVisible();
  await expect(page.getByText("Contact billing support")).toHaveAttribute("href", "/contact");
  expect(state.generations).toBe(0);
  expect(state.imports).toBe(0);
});

test("Keyboard skip and Journey score dialog preserve focus", async ({ page }) => {
  const state = await mobileFixture(page);
  await page.route("**/api/v1/features", route => route.fulfill({ json: releaseFlags }));
  await page.route("**/api/v1/ai/performance-timeline**", r => r.fulfill({ json: { accountId: 7, months: [], milestones: [] } }));
  await page.goto("/journey");
  const explain = page.getByRole("button", { name: "How the score works" });
  await expect(explain).toBeVisible();
  await page.keyboard.press("Tab");
  await expect(page.getByRole("button", { name: "Skip to main content" })).toBeFocused();
  await page.keyboard.press("Enter");
  const account = page.getByRole("combobox", { name: "Account" });
  for (let i = 0; i < 3 && !await account.evaluate(n => n === document.activeElement); i++) {
    await page.keyboard.press("Tab");
  }
  await expect(account).toBeFocused();
  for (let i = 0; i < 5 && !await explain.evaluate(n => n === document.activeElement); i++) {
    await page.keyboard.press("Tab");
  }
  await expect(explain).toBeFocused();
  await page.keyboard.press("Space");
  const dialog = page.getByRole("dialog", { name: "Evolution Score explanation" });
  await expect(dialog.getByRole("button", { name: "Close" })).toBeFocused();
  await page.keyboard.press("Escape");
  await expect(explain).toBeFocused();
  expect(state.generations).toBe(0);
});

test("Keyboard cancellation discards only the unsaved CSV preview", async ({ page }) => {
  const state = await mobileFixture(page);
  await page.goto("/dashboard");
  const picker = page.getByTestId("import-file-button");
  await expect(picker).toBeEnabled();
  const cancel = page.getByRole("button", { name: "Cancel preview" });
  const tabTo = async (control: typeof picker) => {
    for (let i = 0; i < 50 && !await control.evaluate(n => n === document.activeElement); i++) {
      await page.keyboard.press("Tab");
    }
    await expect(control).toBeFocused();
  };

  // Arm interception before tabbing so Enter cannot race the chooser subscription.
  const [chooser] = await Promise.all([
    page.waitForEvent("filechooser"),
    tabTo(picker).then(() => page.keyboard.press("Enter")),
  ]);
  expect(await chooser.element().getAttribute("data-testid")).toBe("import-file-input");
  await chooser.setFiles({
    name: "sample.csv", mimeType: "text/csv", buffer: Buffer.from("symbol,quantity,side\nNQ,1,Long\n"),
  });
  await expect(page.getByRole("region", { name: "CSV preview" })).toContainText("sample.csv");
  await tabTo(cancel);
  await page.keyboard.press("Space");
  await expect(picker).toBeFocused();
  await expect(page.getByTestId("import-preview")).toHaveCount(0);
  await expect(page.getByTestId("import-confirm-button")).toBeDisabled();
  expect(state.imports).toBe(0);
});

test("Keyboard usage drawer focuses close and returns without a purchase", async ({ page }) => {
  const state = await mobileFixture(page);
  await page.goto("/billing");
  const opener = page.getByRole("button", { name: /View usage details/ });
  await expect(opener).toBeVisible();
  for (let i = 0; i < 40 && !await opener.evaluate(n => n === document.activeElement); i++) {
    await page.keyboard.press("Tab");
  }
  await expect(opener).toBeFocused();
  await page.keyboard.press("Enter");
  const dialog = page.getByRole("dialog", { name: "Usage details" });
  await expect(dialog.getByRole("button", { name: "Close usage details" })).toBeFocused();
  await page.keyboard.press("Escape");
  await expect(dialog).toHaveCount(0);
  await expect(opener).toBeFocused();
  expect(state.requests.filter(r => /^(POST|PUT|PATCH|DELETE) \/billing/.test(r))).toEqual([]);
});

test("CSV preview separates saved trades and repeats from eligible additions", async ({ page }) => {
  const state = await mobileFixture(page);
  await page.route("**/trades/import/preview**", route => route.fulfill({ json: {
    detectedFormat: "TRADOVATE", sourceAccountNames: [], warnings: [], trades: [],
    completedTrades: 6, duplicateTrades: 5, repeatedTrades: 1, invalidRows: 0,
    totalRows: 6, filledRows: 6, cancelledRowsIgnored: 0, incompletePositions: 0,
  } }));
  await page.goto("/dashboard");
  await expect(page.getByTestId("import-file-button")).toBeEnabled();
  await page.getByTestId("import-file-input").setInputFiles({
    name: "overlap.csv", mimeType: "text/csv", buffer: Buffer.from("symbol,quantity,side\nNQ,1,Long\n"),
  });
  const preview = page.getByTestId("import-preview");
  await expect(preview).toContainText("Already stored: 4");
  await expect(preview).toContainText("Repeats in file: 1");
  await expect(preview).toContainText("Estimated new trades: 1");
  expect(state.imports).toBe(0);
});

test("Journal represents saved Reclaim and Counter trend identifiers", async ({ page }) => {
  await mobileFixture(page, { setup: "COUNTER_TREND" });
  await page.goto("/trades/31");
  const setup = page.locator("dialog select").first();
  await expect(setup).toHaveValue("COUNTER_TREND");
  await expect(setup.locator("option:checked")).toHaveText("Counter trend");
  await setup.selectOption({ label: "Reclaim" });
  await expect(setup).toHaveValue("RECLAIM");
});

test("Fresh direct trade preserves the requested journal without a saved account", async ({ page }) => {
  const state = await mobileFixture(page, { fresh: true, setup: "RECLAIM" });
  await page.goto("/trades/31");
  const dialog = page.getByRole("dialog", { name: "Trade detail" });
  await expect(dialog.getByText("Morning Futures", { exact: true })).toBeVisible();
  await expect(dialog.locator("select").first()).toHaveValue("RECLAIM");
  await expect(dialog.locator("textarea").first()).toHaveValue("Opening plan");
  await expect(dialog.getByText("Plan followed")).toBeVisible();
  await expect(dialog.getByRole("button", { name: "Close trade detail" })).toBeFocused();
  await page.keyboard.press("Escape");
  await expect(page).toHaveURL(/\/dashboard$/);
  expect(state.requests.filter(r => !r.startsWith("GET "))).toEqual([]);
});

test("Delayed accounts resolve before a direct trade can retry a failed read", async ({ page }) => {
  const state = await mobileFixture(page, { fresh: true });
  await page.setViewportSize({ width: 320, height: 568 });
  const accounts = gate();
  await page.route("**/api/v1/accounts", async route => {
    await accounts.wait;
    await route.fallback();
  });
  let unavailable = true;
  await page.route("**/trades/31/detail", route => unavailable ? route.fulfill({ status: 503 }) : route.fallback());
  await page.goto("/trades/31");
  try {
    await expect(page.getByText("Preparing your private workspace.")).toBeVisible();
    expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(320);
    expect(state.requests.some(r => r.endsWith("/detail"))).toBe(false);
  } finally {
    accounts.release();
  }
  const retry = page.getByRole("button", { name: "Retry trade" });
  await expect(retry).toBeVisible();
  await page.keyboard.press("Tab");
  await expect(retry).toBeFocused();
  unavailable = false;
  await page.keyboard.press("Enter");
  await expect(page.getByRole("heading", { name: "NQ LONG" })).toBeVisible();
  expect(state.requests.filter(r => !r.startsWith("GET "))).toEqual([]);
});

for (const action of ["replace", "dismiss", "switch account"] as const) {
  test(`Pending direct trade cannot reopen after ${action}`, async ({ page }) => {
    const state = await mobileFixture(page);
    const held = gate();
    const seen = gate();
    const done = gate();
    await page.route("**/trades/31/detail", async route => {
      seen.release();
      await held.wait;
      await route.fallback();
      done.release();
    });
    await page.route("**/trades/32/detail", route => route.fulfill({ json: {
      trade: { id: 32, accountId: 8, accountName: "Practice", symbol: "ES", side: "LONG",
        tradeDate: tradingDay, notes: "Other account", setup: "COUNTER_TREND" },
      journalRevision: "b".repeat(64), relatedBehavioralInsights: [], disciplineViolations: [],
    } }));
    await page.goto("/trades/31");
    await seen.wait;
    try {
      if (action === "replace") {
        await page.evaluate(() => {
          history.pushState({}, "", "/trades/32");
          dispatchEvent(new PopStateEvent("popstate"));
        });
        await expect(page.getByRole("heading", { name: "ES LONG" })).toBeVisible();
      } else {
        // The native modal makes the account selector inert until dismissal.
        await page.getByRole("button", { name: "Close trade detail" }).click();
        await expect(page).toHaveURL(/\/dashboard$/);
        if (action === "switch account") await page.locator("#quick-viewing").selectOption("8");
      }
    } finally {
      held.release();
    }
    await done.wait;
    await page.waitForLoadState("networkidle");
    if (action === "replace") {
      await expect(page.locator("dialog textarea").first()).toHaveValue("Other account");
      await expect(page.locator("dialog select").first()).toHaveValue("COUNTER_TREND");
    } else {
      await expect(page.getByRole("dialog")).toHaveCount(0);
      if (action === "switch account") await expect(page.locator("#quick-viewing")).toHaveValue("8");
    }
    expect(state.requests.filter(r => !r.startsWith("GET "))).toEqual([]);
  });
}

test("Credit window separates carried credits from previous plan usage", async ({ page }) => {
  await mobileFixture(page);
  await page.route(/\/api\/(v1\/)?billing\/(usage|subscription)$/, route => {
    const { subscription, usage } = proBilling(33);
    const plan = { ...subscription, plan: "FREE", subscriptionStatus: "NONE" };
    return route.fulfill({ json: route.request().url().endsWith("/subscription") ? plan : {
      ...usage, ...plan, monthlyAiCredits: 10, monthlyAiCreditsUsed: 35, monthlyAiCreditsRemaining: 0,
      purchasedAiCreditsBalance: 17, totalAiCreditsAvailable: 17, limits: { AI_CREDITS: 10 },
      remaining: { AI_CREDITS: 17 }, usageThisMonth: { AI_CREDITS: 35 },
    } });
  });
  await page.goto("/billing");
  await expect(page.getByText(/35.*previous plan/)).toBeVisible();
  await expect(page.getByText("0 of 10", { exact: true })).toBeVisible();
  await expect(page.getByText(/17 AI credits/).first()).toBeVisible();
  await expect(page.getByText(/35\/10/)).toHaveCount(0);
});

test("Rule-based draft quotes cost before activation and cancel is free", async ({ page }) => {
  const state = await mobileFixture(page);
  await page.route("**/features", route => route.fulfill({ json: { v2FeaturesEnabled: true, features: { playbook: true } } }));
  await page.route("**/billing/usage", route => route.fulfill({ json: {
    ...proBilling(33).usage, featureCosts: { PLAYBOOK_DRAFT: 1 },
  } }));
  await page.route("**/api/v1/playbook**", route => route.fulfill({ json: route.request().url().includes("overview") ? {} : [] }));
  await page.goto("/playbook");
  await page.getByRole("button", { name: "Build a rule-based draft · 1 credit" }).click();
  await page.getByLabel("Setup description", { exact: true }).fill("Morning pullback");
  await expect(page.getByRole("button", { name: "Build a rule-based draft · 1 credit" })).toBeEnabled();
  await page.getByRole("button", { name: "Cancel", exact: true }).click();
  expect(state.requests.filter(x => x.startsWith("POST /ai/"))).toEqual([]);
});

test("Interrupted Timeline checks saved chapters without a second charge request", async ({ page }) => {
  await mobileFixture(page);
  await page.route("**/features", route => route.fulfill({ json: { v2FeaturesEnabled: true, features: { journey: true } } }));
  await page.route("**/billing/usage", route => route.fulfill({ json: {
    ...proBilling(33).usage, featureCosts: { PERFORMANCE_TIMELINE: 3 },
  } }));
  let posts = 0;
  let reads = 0;
  let saved = false;
  await page.route("**/ai/performance-timeline**", route => {
    if (route.request().method() === "POST") {
      posts++;
      return route.abort();
    }
    reads++;
    return route.fulfill({ json: { accountId: 7, overallTrend: "STABLE", milestones: [], months: [{
      status: "READY", month: "October", year: 2026, tradeCount: 6, evolutionScore: 76,
      periodStart: "2026-10-01", periodEnd: "2026-10-31", narrative: { aiGenerated: saved },
    }] } });
  });
  await page.goto("/journey");
  await page.getByRole("button", { name: "Generate AI Coaching · 3 credits" }).click();
  await expect(page.getByText(/couldn't confirm whether.*may cost 3 credits/)).toBeVisible();
  await page.reload();
  const check = page.getByRole("button", { name: /Check saved chapters/ });
  await expect(check).toBeEnabled();
  const previous = reads;
  saved = true;
  await check.click();
  await expect(page.getByRole("button", { name: /Saved coaching/ })).toBeDisabled();
  expect(reads).toBeGreaterThan(previous);
  expect(posts).toBe(1);
  await expect(page.getByText(/refunded|credits restored/i)).toHaveCount(0);
});

test("Review prompts and saved analysis have distinct origins", async ({ page }) => {
  const state = await mobileFixture(page);
  await page.goto("/session-review");
  await expect(page.getByText(/session story and review prompt are rule-based/)).toBeVisible();
  await page.goto("/trades/31");
  await expect(page.getByText("Previously generated analysis")).toBeVisible();
  await expect(page.locator("dialog time[datetime='2026-10-12T15:00:00Z']")).toBeVisible();
  expect(state.generations).toBe(0);
});

test("Pending payment checks never start another checkout", async ({ page }) => {
  await mobileFixture(page);
  const { subscription } = proBilling(33);
  const calls: string[] = [];
  let state = "UNKNOWN";
  await page.route("**/billing/subscription", route =>
    route.fulfill({ json: { ...subscription, checkoutPending: true } }));
  await page.route(/\/billing\/[^?]*checkout/, route => {
    calls.push(route.request().method() + " " + new URL(route.request().url()).pathname.split("/").pop());
    return route.fulfill({ json: { state, product: "ELITE_200", checkoutUrl: "/unexpected" } });
  });
  await page.goto("/billing");
  const check = page.getByRole("button", { name: "Check payment status" });
  await expect(check).toBeVisible();
  await expect(page.getByRole("button", { name: /Buy 200|Start Monthly/ })).toHaveCount(0);
  expect(calls).toEqual([]);
  await check.press("Enter");
  await expect(page.getByText(/couldn’t confirm your payment/)).toBeVisible();
  await expect(check).toBeFocused();
  state = "OPEN";
  await check.press("Enter");
  const resume = page.getByRole("button", { name: "Continue checkout" });
  await expect(resume).toBeVisible();
  state = "FULFILLING";
  await resume.press("Enter");
  await expect(page.getByText(/Payment received. Your credits/)).toBeVisible();
  await expect(resume).toHaveCount(0);
  await expect(page).toHaveURL(/billing$/);
  expect(calls).toEqual(Array(3).fill("GET checkout-status"));
});
