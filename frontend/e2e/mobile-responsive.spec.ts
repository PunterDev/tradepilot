import { test, expect, type Page } from "@playwright/test";
import { mobileFixture, tradingDay } from "./mobileFixture";

test.use({ viewport: { width: 390, height: 844 }, isMobile: true, hasTouch: true, deviceScaleFactor: 3 });
test.beforeEach(async ({ page }) => {
  await page.route("**/*", route => {
    const url = new URL(route.request().url());
    return ["127.0.0.1", "localhost"].includes(url.hostname) && !url.pathname.startsWith("/api/")
      ? route.continue() : route.fulfill({ status: 204 });
  });
});

async function fits(page: Page) {
  await expect(page.locator("meta[name=viewport]")).toHaveCount(1);
  await expect(page.locator("meta[name=viewport]")).toHaveAttribute("content", "width=device-width, initial-scale=1");
  const width = page.viewportSize()!.width;
  await expect.poll(() => page.evaluate(() => {
    const main = document.querySelector(".tradepilot-content");
    const root = document.documentElement;
    return [innerWidth, root.clientWidth, root.scrollWidth, main?.scrollWidth ?? innerWidth];
  })).toEqual([width, width, width, width]);
}

async function login(page: Page) {
  await page.goto("/login");
  await page.getByTestId("login-email").fill("mobile@example.test");
  await page.getByTestId("login-password").fill("local-fixture-only");
  await page.getByTestId("login-submit").tap();
  await expect(page.getByTestId("login-submit")).toHaveCount(0);
}

async function navigate(page: Page, label: string) {
  await page.locator(".tradepilot-mobile-toggle").tap();
  const menu = page.getByRole("dialog", { name: "Workspace menu" });
  await menu.getByRole("link", { name: label, exact: true }).tap();
  await expect(menu).toHaveCount(0);
  await expect(page.locator(".tradepilot-mobile-nav strong")).toHaveText(label);
  await fits(page);
}

test("mobile prospect can calculate, reset, inspect pricing and reach signup", async ({ page }) => {
  await page.goto("/");
  await fits(page);
  const toggle = page.getByLabel("Toggle navigation");
  await toggle.tap();
  await page.keyboard.press("Escape");
  await expect(toggle).toBeFocused();
  await toggle.tap();
  await page.locator("#marketing-mobile-navigation").getByText("Free Tools").tap();
  await page.locator('a[href="/tools/futures-position-size-calculator"]').first().tap();
  await page.reload();
  await fits(page);
  await page.locator("#fixed").fill("100");
  await expect(page.locator(".tool-result > strong")).toContainText("1");
  await page.getByRole("button", { name: "Reset", exact: true }).tap();
  await expect(page.locator(".tool-result > strong")).toContainText("2");
  await toggle.tap();
  await page.locator("#marketing-mobile-navigation").getByText("Pricing").tap();
  await page.locator("#pricing").getByText("Start Free", { exact: true }).tap();
  await expect(page.getByTestId("login-submit")).toHaveText(/Create account/i);
  await fits(page);
});

test("first account creation works in a short landscape dialog", async ({ page }) => {
  const state = await mobileFixture(page, { login: true, empty: true });
  await page.setViewportSize({ width: 844, height: 390 });
  await login(page);
  const create = page.getByRole("button", { name: "Create Trading Account" });
  await create.tap();
  await page.keyboard.press("Escape");
  await expect(create).toBeFocused();
  await create.tap();
  const dialog = page.getByRole("dialog");
  await dialog.getByLabel("Account name").fill("Morning Futures");
  await dialog.getByPlaceholder("50000").fill("50000");
  await dialog.getByText("Create Account", { exact: true }).tap();
  await expect(page.getByTestId("import-account-select")).toContainText("Morning Futures");
  expect(state.created).toBe(1);
  await fits(page);
});

test("mobile account import, saved trades, pagination and daily journal", async ({ page }) => {
  const state = await mobileFixture(page, { login: true, history: true });
  await login(page);
  await page.getByTestId("import-account-select").selectOption("7");
  await page.getByTestId("import-file-input").setInputFiles({
    name: "opening-session-execution-history-for-october.csv", mimeType: "text/csv",
    buffer: Buffer.from("symbol,quantity,side\nNQ,1,Long\n"),
  });
  await expect(page.getByTestId("import-preview")).toBeVisible();
  await fits(page);
  expect(state.imports).toBe(0);
  await page.getByTestId("import-confirm-button").tap();
  await expect.poll(() => state.imports).toBe(1);
  await navigate(page, "Calendar");
  const days = page.getByRole("region", { name: "Trading days" });
  await expect(days.locator(":scope > div > div").nth(6)).toHaveText("Sat");
  await days.getByRole("button", { name: new RegExp(tradingDay) }).tap();
  const dialog = page.getByRole("dialog");
  await expect(dialog.getByTestId("trade-row-31")).toContainText("NQ");
  await dialog.getByText("Next trades").tap();
  await expect(dialog.getByTestId("trade-row-131")).toBeVisible();
  await dialog.locator("textarea").first().fill("Followed the exit plan. ".repeat(50));
  await dialog.getByText("Save Journal", { exact: true }).tap();
  await expect(dialog.getByText(/Journal saved/)).toBeVisible();
  expect(state.journalWrites).toBe(1);
  await page.keyboard.press("Escape");
  await expect(dialog).toHaveCount(0);
  await fits(page);
});

test("mobile trade review opens saved commentary and only regenerates explicitly", async ({ page }) => {
  const state = await mobileFixture(page);
  await page.goto("/dashboard");
  const opener = page.getByRole("button", { name: "Review first trade" });
  await opener.tap();
  const modal = page.getByRole("dialog");
  await expect(modal.getByText(/Saved review\. The original/)).toBeVisible();
  expect(state.generations).toBe(0);
  await expect(modal.getByText("Plan · Not assessed", { exact: true })).toBeVisible();
  await expect(modal.getByText(/Plan followed|Plan broken/)).toHaveCount(0);
  const regenerate = modal.getByTestId("generate-trade-review");
  await expect(regenerate).toContainText("1 credit");
  await regenerate.tap();
  await expect(modal.getByText(/Updated review\./)).toBeVisible();
  await page.keyboard.press("Escape");
  await expect(opener).toBeFocused();
  await opener.tap();
  await expect(modal.getByText(/Updated review\./)).toBeVisible();
  expect(state.generations).toBe(1);
  await fits(page);
});

test("mobile survival link opens the selected account protection information", async ({ page }) => {
  await mobileFixture(page);
  await page.goto("/dashboard");
  await page.getByTestId("import-account-select").selectOption("8");
  await expect(page.getByText(/Account Survival.*Practice/i)).toBeVisible();
  await page.getByRole("link", { name: "Review account" }).tap();
  await expect(page.getByText("Max attempts")).toBeVisible();
  await expect(page.getByText("Post-loss pause")).toBeVisible();
  await expect(page.getByText("$2,000.00", { exact: true }).first()).toBeVisible();
  await fits(page);
});

test("mobile returning user can change scope, visit analytics and account settings, and log out", async ({ page }) => {
  await mobileFixture(page, { login: true });
  await login(page);
  await page.getByTestId("import-account-select").selectOption("8");
  await expect(page.locator(".account-selection")).toContainText("afternoon review");
  await page.getByLabel("Performance period").selectOption("latest");
  await expect(page.locator(".financial-stat").filter({ hasText: /Total P&L/i })).toContainText("$-200.00");
  await navigate(page, "Analytics");
  await expect(page.getByText("Setup Breakdown").first()).toBeVisible();
  await navigate(page, "Billing");
  await expect(page.getByText("Existing Accounts")).toBeVisible();
  await page.getByTestId("app-logout-button").tap();
  await expect(page.locator(".tradepilot-content")).toHaveCount(0);
  await expect.poll(() => page.evaluate(() => sessionStorage.getItem("tradepilot_token") ?? localStorage.getItem("tradepilot_token"))).toBeNull();
});

test("small phone financial values and drawer survive orientation changes", async ({ page }) => {
  await mobileFixture(page, { large: true });
  await page.setViewportSize({ width: 320, height: 568 });
  await page.goto("/dashboard");
  const amount = page.locator(".financial-stat").filter({hasText:/Total P&L/i}).getByText("$-12345678.91", { exact: true });
  await expect(amount).toBeVisible();
  expect(await amount.evaluate(el => el.scrollWidth <= el.clientWidth && el.clientHeight < 40)).toBe(true);
  await fits(page);
  const opener = page.locator(".tradepilot-mobile-toggle");
  await opener.tap();
  await expect(page.locator('.workspace-links [aria-current="page"]')).toHaveText("Dashboard");
  await page.keyboard.press("Escape");
  await expect(opener).toBeFocused();
  await opener.tap();
  await page.setViewportSize({ width: 1024, height: 768 });
  await expect(page.getByRole("dialog")).toHaveCount(0);
  await expect(page.locator(".tradepilot-sidebar")).toBeVisible();
});
