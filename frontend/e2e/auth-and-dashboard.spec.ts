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
