import { expect, test, type Locator, type Page } from "@playwright/test";

const founderUser = { id: 99, name: "Founder", email: "founder@tradepilot.local", role: "USER", plan: "FREE" };
const adminUser = { id: 100, name: "Admin", email: "admin@tradepilot.local", role: "ADMIN", plan: "PRO" };
const user = { id: 42, name: "Trader", email: "trader@tradepilot.local", role: "USER", plan: "FREE" };
const corsHeaders = { "Access-Control-Allow-Origin": "*", "Access-Control-Allow-Headers": "authorization, content-type", "Access-Control-Allow-Methods": "GET, POST, PUT, OPTIONS" };
const completedRun = { id: 7, instrument: "NQ", startDate: "2026-09-07", endDate: "2026-09-10", status: "COMPLETED", createdAt: "2026-09-11T12:00:00Z", resultJson: JSON.stringify(result()) };

test("founder backtest renders configuration and completed model results", async ({ page }) => {
  const pageErrors: string[] = [];
  const consoleErrors: string[] = [];
  page.on("pageerror", (error) => pageErrors.push(error.message));
  page.on("console", (message) => { if (message.type() === "error") consoleErrors.push(message.text()); });
  await mockWorkspace(page, founderUser, [completedRun], trades(), [{ id: 1, name: "Research" }], true);
  await openFounderBacktest(page);
  await expect(page.getByRole("heading", { name: "Playbook Backtest" })).toBeVisible();
  await expect(page.getByText("Private Research", { exact: true })).toBeVisible();
  await expect(page.getByText("Founder only", { exact: true })).toBeVisible();
  for (const label of ["Instrument", "Start date", "End date", "Direction", "Context start", "Entry start", "Entry end", "Max trades / session", "IFVG confirmation", "Ambiguity policy"])
    await expect(page.getByLabel(label)).toBeVisible();
  await expect(page.getByLabel("Ambiguity policy")).toHaveValue("CONSERVATIVE_STOP_FIRST");
  await page.getByRole("button", { name: "Advanced Rules" }).click();
  for (const label of ["Minimum target R", "Target lookback (trading days)", "Runner additional R", "Runner lookback (trading days)"])
    await expect(page.getByLabel(label)).toBeVisible();

  await openCompletedRun(page);
  await expect(page.getByText("1 trade from 12 candidates", { exact: true })).toBeVisible();
  await expect(page.getByRole("heading", { name: "Performance Summary" })).toBeVisible();
  for (const label of ["Trades", "Win rate", "Expectancy", "Total R", "Weighted R", "Max drawdown", "Profit factor"])
    await expect(page.getByText(label, { exact: true }).first()).toBeVisible();
  await expect(page.getByRole("paragraph").filter({ hasText: "Model A" })).toBeVisible();
  await expect(page.getByRole("paragraph").filter({ hasText: "Model B" })).toBeVisible();

  await expect(page.getByRole("heading", { name: "Equity Curve" })).toBeVisible();
  await page.getByRole("button", { name: "Raw R" }).click();
  await page.getByRole("button", { name: "Weighted R" }).click();
  const breakdownSection = page.getByRole("heading", { name: "Performance Breakdowns" }).locator("../..");
  await page.getByRole("tab", { name: "Weekday" }).click();
  await expect(breakdownSection.getByRole("cell", { name: "MONDAY", exact: true })).toBeVisible();
  await page.getByRole("tab", { name: "Direction" }).click();
  await expect(breakdownSection.getByRole("cell", { name: "LONG", exact: true })).not.toHaveCount(0);
  await page.getByRole("tab", { name: "Entry Time" }).click();
  await expect(breakdownSection.getByRole("cell", { name: "09:45-09:59", exact: true })).toBeVisible();
  await page.getByRole("tab", { name: "Month" }).click();
  await expect(breakdownSection.getByRole("cell", { name: "2026-09", exact: true })).toBeVisible();
  await expect(page.getByText("No valid swing target", { exact: true })).toBeVisible();
  await expect(page.getByText("12", { exact: true })).toBeVisible();
  expect(pageErrors).toEqual([]);
  expect(consoleErrors).toEqual([]);
});

test("founder backtest explorer filters, paginates, and exposes deterministic trade detail", async ({ page }) => {
  await mockWorkspace(page, founderUser, [completedRun], trades(), [{ id: 1, name: "Research" }], true);
  await openFounderBacktest(page);
  await openCompletedRun(page);

  await expect(page.getByRole("heading", { name: "Trade Explorer" })).toBeVisible();
  const reviewQueue = page.getByRole("heading", { name: "Manual Review Queue" }).locator("..");
  await expect(reviewQueue.getByText(/representative trades selected/i)).toBeVisible();
  await expect(reviewQueue.getByRole("button", { name: "Review Trade" }).first()).toBeVisible();
  const explorer = page.getByRole("heading", { name: "Trade Explorer" }).locator("../..");
  await page.getByLabel("Explorer direction").selectOption("LONG");
  await expect(page.getByText("2026-09-09", { exact: true }).first()).toBeVisible();
  await page.getByLabel("Explorer direction").selectOption("SHORT");
  await expect(page.getByText("2026-09-10", { exact: true }).first()).toBeVisible();
  await page.getByLabel("Explorer direction").selectOption("BOTH");

  await page.getByLabel("Explorer outcome").selectOption("WIN");
  await expect(page.getByText("2026-09-09", { exact: true }).first()).toBeVisible();
  await page.getByLabel("Explorer outcome").selectOption("LOSS");
  await expect(page.getByText("2026-09-10", { exact: true }).first()).toBeVisible();
  await page.getByLabel("Explorer outcome").selectOption("BE");
  await expect(page.getByText("2026-09-16", { exact: true }).first()).toBeVisible();
  await page.getByLabel("Explorer outcome").selectOption("ALL");
  await page.getByLabel("Explorer weekday").selectOption("WEDNESDAY");
  await expect(page.getByText("2026-09-09", { exact: true }).first()).toBeVisible();
  await page.getByLabel("Explorer weekday").selectOption("ALL");
  await page.getByLabel("Explorer month").selectOption("2026-10");
  await expect(page.getByText("2026-10-01", { exact: true }).first()).toBeVisible();
  await page.getByLabel("Explorer month").selectOption("ALL");

  await page.getByRole("button", { name: "Next" }).click();
  await expect(page.getByText("2026-10-01", { exact: true }).first()).toBeVisible();
  await page.getByRole("button", { name: "Previous" }).click();
  await expect(page.getByRole("button", { name: "Open Chart" }).first()).toBeVisible();
  await page.getByRole("button", { name: "Open Chart" }).first().click();
  await expect(page.getByRole("heading", { name: /NQ .* LONG/ })).toBeVisible();
  await expect(page.getByRole("img", { name: "Backtest trade candlestick chart" })).toBeVisible();
  await expect(page.getByRole("button", { name: "Previous Trade" })).toHaveCount(0);
  await expect(page.getByRole("button", { name: "Next Trade" })).toHaveCount(0);
  for (const label of ["Direction", "Entry", "Stop", "TP1", "Runner", "Instrument ID", "Ambiguous intrabar"])
    await expect(page.getByText(label, { exact: true })).not.toHaveCount(0);
  await expect(page.getByText("5m IFVG", { exact: true })).toBeVisible();
  const workspace = page.getByLabel("Chart Review workspace");
  await expect(workspace).toBeFocused();
  await expect(page).toHaveURL(/\/backtest$/);
  await workspace.getByRole("button", { name: "Long Position", exact: true }).click();
  await expect(page.getByRole("heading", { name: "Manual Long Position" })).toBeVisible();
  await expect(page.getByRole("slider", { name: "Manual entry price drag handle" })).toBeVisible();
  await page.getByRole("spinbutton", { name: "Manual entry price" }).fill("29548");
  await page.getByRole("spinbutton", { name: "Manual stop price" }).fill("29538");
  await page.getByRole("spinbutton", { name: "Manual target price" }).fill("29568");
  await expect(page.getByText("+2R", { exact: true })).toBeVisible();
  await page.getByRole("button", { name: "Load Backtest Levels" }).click();
  await expect(page.getByRole("spinbutton", { name: "Manual entry price" })).toHaveValue("29547.25");
  await expect(page.getByRole("spinbutton", { name: "Manual stop price" })).toHaveValue("29530.75");
  await expect(page.getByRole("spinbutton", { name: "Manual target price" })).toHaveValue("29555.75");
  await page.getByRole("button", { name: "5m" }).click();
  await expect(page.getByRole("button", { name: "5m" })).toBeVisible();
  await expect(page.getByRole("spinbutton", { name: "Manual entry price" })).toHaveValue("29547.25");
  await page.getByRole("button", { name: "Reset Manual Position" }).click();
  await expect(page.getByRole("heading", { name: "Manual Long Position" })).toHaveCount(0);
  await expect(page.getByRole("slider", { name: "Manual entry price drag handle" })).toHaveCount(0);
  await expect(page.getByText("5m IFVG", { exact: true })).toBeVisible();
  await page.getByRole("button", { name: "Close Chart" }).click();
  await expect(page.getByRole("heading", { name: /NQ .* LONG/ })).toHaveCount(0);
  await page.getByRole("row").filter({ hasText: "2026-09-09" }).first().click();
  await expect(page.getByRole("heading", { name: "Trade Detail" })).toBeVisible();
  const detail = page.getByRole("heading", { name: "Trade Detail" }).locator("../../..");
  for (const label of ["Instrument", "Instrument ID", "Direction", "Entry", "Stop", "TP1", "Runner", "Model A", "Model B"])
    await expect(detail.getByText(label, { exact: true })).toBeVisible();
  await expect(detail.getByText("42004177", { exact: true })).toBeVisible();

  // Exercise the same founder route when account data wins the race on refresh.
  let releaseAccess!: () => void;
  const pending = new Promise<void>(resolve => { releaseAccess = resolve; });
  await page.route(apiPath("backtests/access"), async route => {
    await pending;
    await route.fallback();
  });
  try {
    await page.reload();
    await expect(page.getByText("Checking backtest access…")).toBeVisible();
    await expect(page.getByRole("link", { name: "Playbook Backtest" })).toHaveCount(0);
    await expect(page.getByRole("heading", { name: "Playbook Backtest" })).toHaveCount(0);
  } finally {
    releaseAccess();
  }
  await expect(page.getByRole("heading", { name: "Playbook Backtest" })).toBeVisible();
  await expect(page).toHaveURL(/\/backtest$/);
  await openCompletedRun(page);
});

test("founder backtest renders running and failed run states safely", async ({ page }) => {
  const running = { ...completedRun, id: 8, status: "RUNNING", resultJson: undefined };
  await mockWorkspace(page, founderUser, [running], [], [{ id: 1, name: "Research" }], true);
  await openFounderBacktest(page);
  await page.getByRole("button", { name: /#8/ }).click();
  await expect(page.locator("span").filter({ hasText: "Running" })).toBeVisible();
  await expect(page.getByRole("heading", { name: "Performance Summary" })).toHaveCount(0);

  const failed = { ...completedRun, id: 9, status: "FAILED", errorMessage: "Historical data is incomplete for this range.", resultJson: undefined };
  await mockWorkspace(page, founderUser, [failed], [], [{ id: 1, name: "Research" }], true);
  await openFounderBacktest(page);
  await page.getByRole("button", { name: /#9/ }).click();
  await expect(page.getByText("Historical data is incomplete for this range.", { exact: true })).toBeVisible();
  await expect(page.getByText(/Exception|at com\./)).toHaveCount(0);
});

test("admin users without the private entitlement cannot see or open backtest", async ({ page }) => {
  await mockWorkspace(page, adminUser, [], [], [], false);
  await signInAndOpen(page, adminUser, "/dashboard");
  await expect(page.getByRole("link", { name: "Playbook Backtest" })).toHaveCount(0);
  await page.goto("/backtest");
  await expect(page).toHaveURL(/\/dashboard$/);
  await expect(page.getByText("Playbook Backtest", { exact: true })).toHaveCount(0);
});

test("normal users without the private entitlement cannot open backtest directly", async ({ page }) => {
  await mockWorkspace(page, user, [], [], [{ id: 1, name: "Primary" }], false);
  await signInAndOpen(page, user, "/backtest");
  await expect(page).toHaveURL(/\/dashboard$/);
  await expect(page.getByRole("link", { name: "Playbook Backtest" })).toHaveCount(0);
  await expect(page.getByText("Playbook Backtest", { exact: true })).toHaveCount(0);
});

test("founder backtest keeps research panels inside laptop viewports", async ({ page }) => {
  await page.setViewportSize({ width: 1440, height: 900 });
  await mockWorkspace(page, founderUser, [completedRun], trades(), [{ id: 1, name: "Research" }], true);
  await openFounderBacktest(page);
  await openCompletedRun(page);
  for (const viewport of [{ width: 1440, height: 900 }, { width: 1280, height: 800 }, { width: 1180, height: 800 }, { width: 1024, height: 768 }, { width: 900, height: 768 }, { width: 768, height: 900 }]) {
    await page.setViewportSize(viewport);
    await expect(page.getByRole("heading", { name: "Playbook Backtest" })).toBeVisible();
    await expect(page.getByRole("heading", { name: "Backtest Configuration" })).toBeVisible();
    await expect(page.getByText("Completed", { exact: true }).first()).toBeVisible();
    await expect(page.getByRole("paragraph").filter({ hasText: "Model A" })).toBeVisible();
    await expect(page.getByRole("paragraph").filter({ hasText: "Model B" })).toBeVisible();
    await expect.poll(() => page.evaluate(() => document.documentElement.scrollWidth <= document.documentElement.clientWidth)).toBe(true);
  }
});

test("one chart workspace switches between explorer and manual review without refetching the same trade", async ({ page }) => {
  await page.setViewportSize({ width: 1280, height: 800 });
  await mockWorkspace(page, founderUser, [completedRun], trades(), [{ id: 1, name: "Research" }], true);
  const chartRequests: string[] = [];
  page.on("request", request => {
    if (/\/api(?:\/v1)?\/backtests\/7\/trades\/\d+\/chart\?timeframe=/.test(request.url())) chartRequests.push(request.url());
  });
  await openFounderBacktest(page);
  await openCompletedRun(page);
  await page.getByRole("heading", { name: "Manual Review Queue" }).scrollIntoViewIfNeeded();
  const request = page.waitForRequest(value => /\/api(?:\/v1)?\/backtests\/7\/trades\/\d+\/chart\?timeframe=1m/.test(value.url()));
  await page.getByRole("button", { name: "Review Trade" }).first().click();
  await request;
  await expect(page.getByLabel("Chart Review workspace")).toBeVisible();
  await expect(page.getByRole("img", { name: "Backtest trade candlestick chart" })).toBeVisible();
  await expect(page.getByText("Manual Review", { exact: true })).toBeVisible();
  await expect(page.getByRole("button", { name: "Previous Trade" })).toBeVisible();
  await expect(page.getByRole("button", { name: "Next Trade" })).toBeVisible();
  await expect.poll(() => page.getByLabel("Chart Review workspace").evaluate(node => node.getBoundingClientRect().top < window.innerHeight * .35)).toBe(true);
  await page.getByRole("button", { name: "Long Position" }).click();
  await page.getByRole("spinbutton", { name: "Manual target price" }).fill("29568");
  await page.waitForTimeout(150);
  const initialChartRequestCount = chartRequests.length;

  const explorerOpener = page.getByRole("button", { name: "Open Chart" }).first();
  await explorerOpener.click();
  await expect(page.getByText("Manual Review", { exact: true })).toHaveCount(0);
  await expect(page.getByRole("button", { name: "Previous Trade" })).toHaveCount(0);
  await expect(page.getByRole("button", { name: "Next Trade" })).toHaveCount(0);
  await expect.poll(() => page.evaluate(() => document.activeElement?.getAttribute("aria-label"))).toBe("Chart Review workspace");
  await expect.poll(() => page.getByLabel("Chart Review workspace").evaluate(node => node.getBoundingClientRect().top < window.innerHeight * .35)).toBe(true);
  await page.waitForTimeout(150);
  expect(chartRequests).toHaveLength(initialChartRequestCount);
  await expect(page.getByRole("spinbutton", { name: "Manual target price" })).toHaveValue("29568");
  const hourlyRequest = page.waitForRequest(value => /\/api(?:\/v1)?\/backtests\/7\/trades\/1\/chart\?timeframe=1h/.test(value.url()));
  await page.getByRole("button", { name: "1H" }).click();
  await hourlyRequest;
  await expect(page.getByRole("img", { name: "Backtest trade candlestick chart" })).toBeVisible();
  await expect.poll(() => chartRequests.length).toBe(initialChartRequestCount + 1);
  await expect(page.getByText("Trade Entry", { exact: true })).toBeVisible();
  await expect(page.getByRole("spinbutton", { name: "Manual target price" })).toHaveValue("29568");

  const fourHourRequest = page.waitForRequest(value => /\/api(?:\/v1)?\/backtests\/7\/trades\/1\/chart\?timeframe=4h/.test(value.url()));
  await page.getByRole("button", { name: "4H" }).click();
  await fourHourRequest;
  await expect(page.getByRole("img", { name: "Backtest trade candlestick chart" })).toBeVisible();
  await expect.poll(() => chartRequests.length).toBe(initialChartRequestCount + 2);
  await expect(page.getByRole("spinbutton", { name: "Manual target price" })).toHaveValue("29568");

  await page.getByRole("button", { name: "1m" }).click();
  await expect(page.getByRole("img", { name: "Backtest trade candlestick chart" })).toBeVisible();
  await page.waitForTimeout(150);
  expect(chartRequests).toHaveLength(initialChartRequestCount + 2);
  const fiveMinuteRequest = page.waitForRequest(value => /\/api(?:\/v1)?\/backtests\/7\/trades\/1\/chart\?timeframe=5m/.test(value.url()));
  await page.getByRole("button", { name: "5m" }).click();
  await fiveMinuteRequest;
  await expect.poll(() => chartRequests.length).toBe(initialChartRequestCount + 3);

  await page.setViewportSize({ width: 1024, height: 768 });
  await page.getByRole("button", { name: "Review Trade" }).first().click();
  await expect(page.getByText("Manual Review", { exact: true })).toBeVisible();
  await expect(page.getByRole("button", { name: "Previous Trade" })).toBeVisible();
  await expect.poll(() => page.evaluate(() => document.activeElement?.getAttribute("aria-label"))).toBe("Chart Review workspace");
  await expect.poll(() => page.getByLabel("Chart Review workspace").evaluate(node => node.getBoundingClientRect().top < window.innerHeight * .35)).toBe(true);
  await page.waitForTimeout(150);
  expect(chartRequests).toHaveLength(initialChartRequestCount + 3);
  await expect(page.getByRole("spinbutton", { name: "Manual target price" })).toHaveValue("29568");
  await expect(page.getByRole("img", { name: "Backtest trade candlestick chart" })).toBeVisible();
  const nextRequest = page.waitForRequest(value => /\/api(?:\/v1)?\/backtests\/7\/trades\/2\/chart\?timeframe=5m/.test(value.url()));
  await page.getByRole("button", { name: "Next Trade" }).click();
  await nextRequest;
  await expect(page.getByRole("img", { name: "Backtest trade candlestick chart" })).toBeVisible();
  await expect.poll(() => chartRequests.length).toBe(initialChartRequestCount + 4);

  const thirdExplorerOpener = page.getByRole("button", { name: "Open Chart" }).nth(2);
  const differentTradeRequest = page.waitForRequest(value => /\/api(?:\/v1)?\/backtests\/7\/trades\/3\/chart\?timeframe=5m/.test(value.url()));
  await thirdExplorerOpener.click();
  await differentTradeRequest;
  await expect(page.getByText("Manual Review", { exact: true })).toHaveCount(0);
  await page.getByRole("button", { name: "Close Chart" }).click();
  await expect(page.getByLabel("Chart Review workspace")).toHaveCount(0);
  await expect(thirdExplorerOpener).toBeFocused();
});

test("manual review chart reports a retryable inline loading failure", async ({ page }) => {
  let failChart = true;
  await mockWorkspace(page, founderUser, [completedRun], trades(), [{ id: 1, name: "Research" }], true, () => failChart);
  await openFounderBacktest(page);
  await openCompletedRun(page);
  await page.getByRole("button", { name: "Review Trade" }).first().click();
  const region = page.getByRole("region", { name: "Historical Trade Chart" });
  const error = region.getByText("Unable to load trade chart.", { exact: true });
  const retry = region.getByRole("button", { name: "Retry", exact: true });
  await expect(error).toBeVisible();
  await expect(retry).toBeVisible();

  // Keep the unrelated credit recovery action present throughout both retries.
  const creditRetry = page.getByRole("button", { name: "Credit balance temporarily unavailable. Retry", exact: true });
  await expect(creditRetry).toBeVisible();
  const billingRequests: string[] = [];
  page.on("request", request => {
    if (apiPath("billing/usage").test(request.url()) || apiPath("billing/subscription").test(request.url())) billingRequests.push(request.url());
  });
  const retryChart = async (status: number) => {
    const response = page.waitForResponse(r => r.request().method() === "GET" &&
      /\/backtests\/7\/trades\/1\/chart\?timeframe=1m$/.test(r.url()));
    await retry.click();
    expect((await response).status()).toBe(status);
  };
  await retryChart(500);
  await expect(error).toBeVisible();
  await expect(retry).toBeEnabled();
  failChart = false;
  await retryChart(200);
  await expect(region.getByRole("img", { name: "Backtest trade candlestick chart" })).toBeVisible();
  await expect(region.getByText("Manual Review", { exact: true })).toBeVisible();
  await expect(region.getByRole("button", { name: "Next Trade" })).toBeEnabled();
  await expect(error).toHaveCount(0);
  await expect(retry).toHaveCount(0);
  await expect(creditRetry).toBeVisible();
  expect(billingRequests).toEqual([]);
});

test("interactive chart maximizes, preserves review navigation and restores with Escape", async ({ page }) => {
  await page.setViewportSize({ width: 1440, height: 900 });
  await mockWorkspace(page, founderUser, [completedRun], trades(), [{ id: 1, name: "Research" }], true);
  await openFounderBacktest(page);
  await openCompletedRun(page);
  await page.getByRole("button", { name: "Review Trade" }).first().click();
  const workspace = page.getByLabel("Historical Trade Chart");
  await expect(workspace).toHaveAttribute("data-maximized", "false");
  await page.getByRole("button", { name: "Long Position" }).click();
  await page.getByRole("spinbutton", { name: "Manual target price" }).fill("29568");
  await page.getByRole("button", { name: "Maximize chart" }).click();
  await expect(workspace).toHaveAttribute("data-maximized", "true");
  await expect(page.getByRole("img", { name: "Backtest trade candlestick chart" })).toBeVisible();
  await expect(page.getByRole("button", { name: "Previous Trade" })).toBeVisible();
  await expect(page.getByRole("button", { name: "Next Trade" })).toBeVisible();
  const manualEntry = page.getByRole("spinbutton", { name: "Manual entry price" });
  const entryBeforeDrag = await manualEntry.inputValue();
  const entryHandle = page.getByRole("slider", { name: "Manual entry price drag handle" });
  const handleBox = await actionableBox(entryHandle);
  await page.mouse.down();
  await expect.poll(() => entryHandle.evaluate((element) => element.hasPointerCapture(1))).toBe(true);
  await page.mouse.move(handleBox.x + handleBox.width * .5, handleBox.y - 36, { steps: 5 });
  await page.mouse.up();
  await expect(manualEntry).not.toHaveValue(entryBeforeDrag);
  for (const label of ["5m", "1H", "4H", "1m"]) {
    await page.getByRole("button", { name: label }).click();
    await expect(workspace).toHaveAttribute("data-maximized", "true");
    await expect(page.getByRole("img", { name: "Backtest trade candlestick chart" })).toBeVisible();
  }
  const chartBox = await page.getByRole("img", { name: "Backtest trade candlestick chart" }).boundingBox();
  if (chartBox) {
    await page.mouse.move(chartBox.x + chartBox.width * .7, chartBox.y + chartBox.height * .5);
    await page.mouse.down(); await page.mouse.move(chartBox.x + chartBox.width * .3, chartBox.y + chartBox.height * .5); await page.mouse.up();
    await page.mouse.wheel(0, -160);
  }
  await expect(page.getByRole("spinbutton", { name: "Manual target price" })).toHaveValue("29568");
  const nextTradeChart = page.waitForResponse(response => /\/api(?:\/v1)?\/backtests\/7\/trades\/2\/chart\?timeframe=1m$/.test(response.url()) && response.ok());
  await page.getByRole("button", { name: "Next Trade" }).click();
  await nextTradeChart;
  await expect(workspace).toHaveAttribute("data-maximized", "true");
  await expect(page.getByText("Manual Review", { exact: true })).toBeVisible();
  await expect(page.getByRole("heading", { name: /NQ .* SHORT/ })).toBeVisible();
  const escapeTarget = page.getByRole("spinbutton", { name: "Manual target price" });
  await escapeTarget.focus();
  await expect(escapeTarget).toBeFocused();
  await escapeTarget.press("Escape");
  await expect(workspace).toHaveAttribute("data-maximized", "false");
  await expect(page.getByRole("button", { name: "Maximize chart" })).toBeVisible();
});

async function openCompletedRun(page: Page) {
  await page.getByRole("button", { name: /#7/ }).click();
  await expect(page.getByRole("heading", { name: "Trade Explorer" })).toBeVisible();
}

async function openFounderBacktest(page: Page) {
  await signInAndOpen(page, founderUser, "/dashboard");
  const backtestLink = page.getByRole("link", { name: "Playbook Backtest" });
  await expect(backtestLink).toBeVisible();
  await backtestLink.click();
  await expect(page).toHaveURL(/\/backtest$/);
}

async function mockWorkspace(page: Page, currentUser: typeof adminUser, runs: unknown[], backtestTrades: unknown[], accounts: unknown[] = [], backtestAllowed = false, chartFailure: () => boolean = () => false) {
  await page.route(apiPath("auth/me"), (route) => route.fulfill(json(currentUser)));
  await page.route(apiPath("accounts"), (route) => route.fulfill(json(accounts)));
  await page.route(apiPath("billing/subscription"), route => route.fulfill(json({
    ownerId: currentUser.id, plan: currentUser.plan, managed: false, checkoutPending: false,
    subscriptionStatus: currentUser.plan === "PRO" ? "ACTIVE" : "NONE",
    cancelAtPeriodEnd: false, entitlementEndsAt: null, activationCycle: null, checkedAt: new Date().toISOString(),
  })));
  await page.route(apiPath("billing/usage"), (route) => route.fulfill(json({ plan: currentUser.plan, usageThisMonth: {}, limits: {}, remaining: {} })));
  await page.route(apiPath("features"), (route) => route.fulfill(json({ v2FeaturesEnabled: true, v3FeaturesEnabled: true, features: { playbook: true, tradingDna: true, journey: true, tradingMemory: true, tradeReplay: true, coach: true } })));
  await page.route(apiPath("activation/status"), (route) => route.fulfill(json({})));
  await page.route(apiPath("pre-analysis/access"), (route) => route.fulfill(json({ allowed: false })));
  await page.route(apiPath("manual-backtests/access"), (route) => route.fulfill(json({ allowed: false })));
  await page.route(apiPath("backtests/access"), (route) => route.fulfill(json({ allowed: backtestAllowed, entitlementKey: "PLAYBOOK_BACKTEST_BETA", label: "Playbook Backtest", badge: "Private Research" })));
  await page.route(/.*\/api(?:\/v1)?\/accounts\/\d+\/survival\/?(?:\?.*)?$/, (route) => route.fulfill(json({ state: "INSUFFICIENT_DATA" })));
  await page.route(apiPath("trades"), (route) => route.fulfill(json({ content: [], totalElements: 0, totalPages: 0, number: 0, size: 100 })));
  await page.route(apiPath("analytics/calendar-summary"), (route) => route.fulfill(json([])));
  await page.route(apiPath("stats/summary"), (route) => route.fulfill(json({ totalTrades: 0, winRate: 0, totalPnl: 0 })));
  await page.route(apiPath("stats/by-setup"), (route) => route.fulfill(json([])));
  await page.route(apiPath("stats/by-session"), (route) => route.fulfill(json([])));
  await page.route(apiPath("stats/by-symbol"), (route) => route.fulfill(json([])));
  await page.route(apiPath("stats/by-weekday"), (route) => route.fulfill(json([])));
  await page.route(/.*\/api(?:\/v1)?\/execution\/accounts\/\d+\/summary\/?(?:\?.*)?$/, (route) => route.fulfill(json({})));
  await page.route(apiPath("admin/dashboard/summary"), (route) => route.fulfill(json({})));
  await page.route(/.*\/api(?:\/v1)?\/backtests\/\d+\/trades\/(\d+)\/chart\/?(?:\?.*)?$/, (route) => {
    const url = new URL(route.request().url());
    const tradeId = Number(url.pathname.match(/\/trades\/(\d+)\/chart\/?$/)?.[1] ?? 1);
    return chartFailure() ? route.fulfill({ status: 500, headers: corsHeaders, contentType: "application/json", body: JSON.stringify({ message: "Chart unavailable" }) }) : route.fulfill(json(chart(url.searchParams.get("timeframe") ?? "1m", tradeId)));
  });
  await page.route(/.*\/api(?:\/v1)?\/backtests\/\d+\/trades\/?(?:\?.*)?$/, (route) => route.fulfill(json(backtestTrades)));
  await page.route(/.*\/api(?:\/v1)?\/backtests\/\d+\/?(?:\?.*)?$/, (route) => route.fulfill(json(runs[0] ?? {})));
  await page.route(apiPath("backtests"), (route) => route.fulfill(json(runs)));
}

async function signInAndOpen(page: Page, currentUser: typeof adminUser, path: string) {
  await page.goto("/login", { waitUntil: "domcontentloaded" });
  await page.evaluate((storedUser) => {
    window.localStorage.setItem("tradepilot_token", "e2e-token");
    window.localStorage.setItem("tradepilot_user", JSON.stringify(storedUser));
    window.sessionStorage.setItem("tradepilot_token", "e2e-token");
    window.sessionStorage.setItem("tradepilot_user", JSON.stringify(storedUser));
  }, currentUser);
  await page.goto(path);
}

function result() {
  const metrics = (totalTrades: number, weightedTotalR: number) => ({ totalTrades, wins: 1, losses: 1, breakEvens: 1, winRate: .5, winRateExcludingBe: .5, averageWinner: .526718, averageLoser: -.25, expectancy: .138359, profitFactor: 2.106872, totalRawR: .526718, weightedTotalR, maxDrawdownR: .25, maxConsecutiveLosses: 1, equityCurve: [{ tradeIndex: 1, tradeDate: "2026-09-09", tradeR: .526718, weightedTradeR: .526718, cumulativeRawR: .526718, cumulativeWeightedR: .526718 }] });
  return { candidateSetups: 12, acceptedCanonicalTrades: 1, modelA: metrics(3, .526718), modelB: metrics(3, .671756), breakdowns: {
    weekday: { "MONDAY|MODEL_A": metrics(1, .1), "MONDAY|MODEL_B": metrics(1, .2), "WEDNESDAY|MODEL_A": metrics(1, .526718), "WEDNESDAY|MODEL_B": metrics(1, .671756) },
    direction: { "LONG|MODEL_A": metrics(1, .526718), "LONG|MODEL_B": metrics(1, .671756), "SHORT|MODEL_A": metrics(1, -.25), "SHORT|MODEL_B": metrics(1, -.2) },
    entryTime: { "09:45-09:59|MODEL_A": metrics(1, .1), "09:45-09:59|MODEL_B": metrics(1, .2), "10:00-10:14|MODEL_A": metrics(1, .526718), "10:00-10:14|MODEL_B": metrics(1, .671756) },
    month: { "2026-09|MODEL_A": metrics(1, .526718), "2026-09|MODEL_B": metrics(1, .671756) },
  }, rejectionCounts: { OUTSIDE_SESSION: 2397, NO_DISPLACEMENT: 2398, NO_ZONE_TOUCH: 206, NO_CONFIRMATION_ZONE: 36, CHASE_FILTER: 2, NO_RETRACE: 1, NO_CAUSAL_STOP: 1, NO_VALID_SWING_TARGET: 12, MAX_TRADES_REACHED: 1 } };
}

function trades() {
  const dates = ["2026-09-09", "2026-09-10", "2026-09-16", "2026-09-17", "2026-09-18", "2026-09-21", "2026-09-22", "2026-09-23", "2026-09-24", "2026-09-25", "2026-10-01", "2026-10-02"];
  return dates.map((tradeDate, index) => {
    const modelAR = index % 3 === 0 ? .526718 : index % 3 === 1 ? -.25 : 0;
    return { id: index + 1, tradeDate, instrument: "NQ", instrumentId: 42004177, direction: index % 2 ? "SHORT" : "LONG", entryTime: `${tradeDate}T14:12:00Z`, entryPrice: 29547.25 + index, stopPrice: 29530.75, tp1Price: 29555.75, runnerTargetPrice: 29560.5, modelAR, modelBR: modelAR === 0 ? 0 : modelAR + .145038, modelAWeightedR: modelAR, modelBWeightedR: modelAR === 0 ? 0 : modelAR + .145038, setupMetadataJson: JSON.stringify({ setupZoneDirection: "BULLISH", setupZone: "29353.750000-29358.750000", ifvgConfirmationTime: "2026-09-09T12:35:00Z", confirmationZone: "29543.750000-29550.500000", targetSwingTimestamp: "2026-09-07T22:49:00Z", runnerObjectivePrice: 29560.5, runnerObjectiveType: "FVG_5M", runnerObjectiveTimeframe: "5m", modelAExitPrice: 29555.75, modelBExitPrice: 29558, ambiguousIntrabar: false }) };
  });
}

function chart(timeframe = "1m", tradeId = 1) {
  const start = Date.parse("2026-09-09T13:27:00Z");
  const bars = Array.from({ length: 8 }, (_, index) => ({ timestamp: new Date(start + index * 60_000).toISOString(), open: 29544 + index, high: 29545 + index, low: 29543 + index, close: 29544.5 + index, volume: 100 + index }));
  return { instrument: "NQ", continuousSymbol: "NQ.v.0", instrumentId: 42004177, timezone: "America/New_York", timeframe, bars,
    overlays: { setupZone: { label: "5m IFVG", low: 29540, high: 29544, availableAt: "2026-09-09T14:05:00Z", inversionConfirmedAt: "2026-09-09T14:10:00Z" }, confirmationZone: { label: "1m confirmation", low: 29543.75, high: 29550.5, availableAt: "2026-09-09T14:11:00Z", inversionConfirmedAt: null }, entry: { label: "Entry", price: 29547.25, timestamp: "2026-09-09T14:12:00Z", detail: "Entry fill" }, stop: { label: "Stop", price: 29530.75, timestamp: "2026-09-09T14:12:00Z", detail: "Initial stop" }, tp1: { label: "TP1", price: 29555.75, timestamp: "2026-09-09T14:12:00Z", detail: "0.515152R" }, runner: { label: "Runner", price: 29560.5, timestamp: "2026-09-09T14:12:00Z", detail: "FVG_5M 5m" }, stopSwing: { label: "Stop swing", price: 29530.75, timestamp: "2026-09-09T13:55:00Z", confirmedAt: "2026-09-09T14:00:00Z" }, targetSwing: { label: "TP1 target swing", price: 29555.75, timestamp: "2026-09-09T13:49:00Z", confirmedAt: "2026-09-09T13:54:00Z" } },
    facts: { direction: tradeId % 2 === 0 ? "SHORT" : "LONG", entryTime: "2026-09-09T14:12:00Z", entryPrice: 29547.25, stopPrice: 29530.75, riskPoints: 16.5, tp1Price: 29555.75, tp1R: .515152, runnerPrice: 29560.5, runnerR: .80303, runnerObjectiveType: "FVG_5M", modelAR: .515152, modelBR: .651515, instrumentId: 42004177, ambiguousIntrabar: false } };
}

async function actionableBox(locator: Locator) {
  await expect(locator).toBeVisible();
  await locator.hover();
  const box = await locator.boundingBox();
  expect(box).not.toBeNull();
  return box!;
}

function json(body: unknown) { return { status: 200, headers: corsHeaders, contentType: "application/json", body: JSON.stringify(body) }; }
function apiPath(path: string) { return new RegExp(`.*\\/api(?:\\/v1)?\\/${path.replace(/\//g, "\\/")}\\/?(?:\\?.*)?$`); }

// The controls below hold real browser responses, including responses which finish
// after the user has selected a different run. No client-side cancellation is assumed.
const runEight = { ...completedRun, id: 8, instrument: "ES" };
const runNine = { ...completedRun, id: 9 };
const nqTrade = trades()[0];
const esTrade = { ...trades()[1], id: 82, instrument: "ES", instrumentId: 275121,
  entryPrice: 5500, stopPrice: 5502, tp1Price: 5498, runnerTargetPrice: 5497 };

async function runWorkspace(page: Page, first = completedRun) {
  await mockWorkspace(page, founderUser, [first, runEight, runNine], [nqTrade], [{ id: 1, name: "Research" }], true);
  await page.route(apiPath("backtests/8/trades"), r => r.fulfill(json([esTrade])));
  await page.route(apiPath("backtests/8/trades/82/chart"), r => {
    const data = chart("1m", 82);
    return r.fulfill(json({ ...data, instrument: "ES", instrumentId: esTrade.instrumentId,
      facts: { ...data.facts, entryTime: esTrade.entryTime, entryPrice: esTrade.entryPrice } }));
  });
  await openFounderBacktest(page);
  await expect(page.getByRole("button", { name: /#7/ })).toBeVisible();
}

const chooseRun = (page: Page, id: number) => page.getByRole("button", { name: new RegExp("#" + id + "\\b") }).click();
const openCharts = (page: Page) => page.getByRole("button", { name: "Open Chart", exact: true });
const tradeRow = (page: Page) => page.getByRole("row").filter({ has: openCharts(page) });
const tradeLoading = (page: Page) => page.getByText("Loading backtest trades…", { exact: true });

async function holdResponse(page: Page, path: string, method = "GET") {
  let release!: (response: ReturnType<typeof json>) => void;
  const gate = new Promise<ReturnType<typeof json>>(resolve => { release = resolve; });
  let arrived = false;
  let released = false;
  await page.route(apiPath(path), async route => {
    if (route.request().method() !== method || arrived) return route.fallback();
    arrived = true;
    await route.fulfill(await gate);
  });
  return {
    started: () => expect.poll(() => arrived).toBe(true),
    finish: async (body: unknown, status = 200) => {
      expect(arrived).toBe(true);
      expect(released).toBe(false);
      released = true;
      const response = page.waitForResponse(r => apiPath(path).test(r.url()) && r.request().method() === method);
      release({ ...json(body), status });
      const result = await response;
      expect(result.status()).toBe(status);
      await result.finished();
      // Allow the response handler and React commit to run before checking absence of stale content.
      await page.evaluate(() => new Promise<void>(resolve => requestAnimationFrame(() => requestAnimationFrame(() => resolve()))));
    },
  };
}

async function expectEight(page: Page) {
  await expect(page.getByRole("heading", { name: /^ES ·/ }).first()).toBeVisible();
  await expect(tradeRow(page)).toHaveCount(1);
  await expect(tradeRow(page)).toContainText(esTrade.tradeDate);
  await expect(tradeRow(page)).toContainText("5500");
  await expect(page.getByText("Unable to load backtest trades.")).toHaveCount(0);
}

test("run ownership A keeps run 8 after a late run 7 success", async ({ page }) => {
  await runWorkspace(page);
  const old = await holdResponse(page, "backtests/7/trades");
  await chooseRun(page, 7);
  await old.started();
  await chooseRun(page, 8);
  await expectEight(page);
  await old.finish([nqTrade]);
  await expectEight(page);
  const request = page.waitForRequest(r => /\/backtests\/\d+\/trades\/\d+\/chart\?/.test(r.url()));
  await openCharts(page).click();
  expect((await request).url()).toMatch(/\/backtests\/8\/trades\/82\/chart\?timeframe=1m$/);
  await expect(page.getByRole("heading", { name: /^ES · .*SHORT/ })).toBeVisible();
});

test("run ownership B ignores a late failure after newer success", async ({ page }) => {
  await runWorkspace(page);
  const old = await holdResponse(page, "backtests/7/trades");
  await chooseRun(page, 7);
  await old.started();
  await chooseRun(page, 8);
  await expectEight(page);
  await old.finish({}, 500);
  await expectEight(page);
  await expect(page.getByRole("alert").filter({ hasText: "trades" })).toHaveCount(0);
});

test("run ownership C distinguishes two visits to run 7", async ({ page }) => {
  await runWorkspace(page);
  const old = await holdResponse(page, "backtests/7/trades");
  await chooseRun(page, 7);
  await old.started();
  await chooseRun(page, 8);
  await expectEight(page);
  await chooseRun(page, 7);
  await expect(tradeRow(page)).toContainText(nqTrade.tradeDate);
  await old.finish([trades()[1]]);
  await expect(tradeRow(page)).toContainText(nqTrade.tradeDate);
  await expect(tradeRow(page)).toContainText("LONG");
});

test("run ownership D retains the last of three rapid selections", async ({ page }) => {
  await runWorkspace(page);
  const first = await holdResponse(page, "backtests/7/trades");
  const second = await holdResponse(page, "backtests/8/trades");
  await page.route(apiPath("backtests/9/trades"), r => r.fulfill(json([trades()[2]])));
  await chooseRun(page, 7);
  await first.started();
  await chooseRun(page, 8);
  await second.started();
  await chooseRun(page, 9);
  await expect(tradeRow(page)).toContainText(trades()[2].tradeDate);
  await second.finish([esTrade]);
  await first.finish([nqTrade]);
  await expect(tradeRow(page)).toContainText(trades()[2].tradeDate);
});

test("run ownership E keeps the newer chart while the previous trade finishes", async ({ page }) => {
  await runWorkspace(page);
  await page.route(apiPath("backtests/7/trades"), r => r.fulfill(json(trades().slice(0, 2))));
  await openCompletedRun(page);
  // Warm the workspace first so the controlled switch uses one mounted chart.
  await openCharts(page).first().click();
  await expect(page.getByRole("heading", { name: /^NQ · .*LONG/ })).toBeVisible();
  const delayed = await holdResponse(page, "backtests/7/trades/2/chart");
  await openCharts(page).last().click();
  await delayed.started();
  await expect(page.getByRole("img", { name: "Backtest trade candlestick chart" })).toHaveCount(0);
  await openCharts(page).first().click();
  await expect(page.getByRole("heading", { name: /^NQ · .*LONG/ })).toBeVisible();
  await delayed.finish(chart("1m", 2));
  await expect(page.getByRole("heading", { name: /^NQ · .*LONG/ })).toBeVisible();
  await expect(page.getByRole("img", { name: "Backtest trade candlestick chart" })).toBeVisible();
});

test("run ownership F ignores a response after navigation away and return", async ({ page }) => {
  await runWorkspace(page);
  const old = await holdResponse(page, "backtests/7/trades");
  await chooseRun(page, 7);
  await old.started();
  await page.getByRole("link", { name: "Dashboard", exact: true }).first().click();
  await expect(page).toHaveURL(/\/dashboard$/);
  await page.getByRole("link", { name: "Playbook Backtest" }).click();
  await chooseRun(page, 8);
  await expectEight(page);
  await old.finish([nqTrade]);
  await expectEight(page);
});

test("run ownership G clears the detail and chart for an empty run", async ({ page }) => {
  await runWorkspace(page);
  await page.route(apiPath("backtests/8/trades"), r => r.fulfill(json([])));
  await openCompletedRun(page);
  await tradeRow(page).getByText(nqTrade.tradeDate).click();
  await expect(page.getByRole("heading", { name: "Trade Detail" })).toBeVisible();
  await openCharts(page).click();
  await expect(page.getByLabel("Chart Review workspace")).toBeVisible();
  await chooseRun(page, 8);
  await expect(page.getByText("No trades for this run.")).toBeVisible();
  await expect(page.getByRole("heading", { name: "Trade Detail" })).toHaveCount(0);
  await expect(page.getByLabel("Chart Review workspace")).toHaveCount(0);
  await expect(openCharts(page)).toHaveCount(0);
  await expect(page.getByRole("button", { name: "Review Trade" })).toHaveCount(0);
});

test("run ownership H explicitly retries a failed trades request", async ({ page }) => {
  await runWorkspace(page);
  const failure = await holdResponse(page, "backtests/8/trades");
  await chooseRun(page, 8);
  await failure.started();
  await failure.finish({}, 500);
  await expect(page.getByText("Unable to load backtest trades.")).toBeVisible();
  const retried = page.waitForResponse(apiPath("backtests/8/trades"));
  await page.getByRole("button", { name: "Retry trades" }).click();
  expect((await retried).status()).toBe(200);
  await expectEight(page);
});

test("run ownership I keeps loading until the selected request completes", async ({ page }) => {
  await runWorkspace(page);
  const old = await holdResponse(page, "backtests/7/trades");
  const current = await holdResponse(page, "backtests/8/trades");
  await chooseRun(page, 7);
  await old.started();
  await chooseRun(page, 8);
  await current.started();
  await old.finish([nqTrade]);
  await expect(tradeLoading(page)).toBeVisible();
  await expect(openCharts(page)).toHaveCount(0);
  await current.finish([esTrade]);
  await expectEight(page);
  await expect(tradeLoading(page)).toHaveCount(0);
});

test("run ownership J blocks prior trade actions and uses the selected review pair", async ({ page }) => {
  await runWorkspace(page);
  await openCompletedRun(page);
  const current = await holdResponse(page, "backtests/8/trades");
  await chooseRun(page, 8);
  await current.started();
  await expect(openCharts(page)).toHaveCount(0);
  const review = page.getByRole("button", { name: "Review Trade" });
  await expect(review).toHaveCount(0);
  await current.finish([esTrade]);
  await expectEight(page);
  const request = page.waitForRequest(r => r.url().includes("/chart?"));
  await review.click();
  expect((await request).url()).toMatch(/\/backtests\/8\/trades\/82\/chart\?timeframe=1m$/);
  await expect(page.getByText("Manual Review", { exact: true })).toBeVisible();
  await expect(page.getByRole("heading", { name: /^ES · .*SHORT/ })).toBeVisible();
});

test("run ownership K ignores a superseded running status poll", async ({ page }) => {
  await runWorkspace(page, { ...completedRun, status: "RUNNING" });
  const poll = await holdResponse(page, "backtests/7");
  await chooseRun(page, 7);
  await poll.started();
  await chooseRun(page, 8);
  await expectEight(page);
  await poll.finish(completedRun);
  await expectEight(page);
});

test("run ownership L adds a submitted run without overriding a later selection", async ({ page }) => {
  await runWorkspace(page);
  const submitted = await holdResponse(page, "backtests", "POST");
  await page.getByRole("button", { name: "Run Backtest", exact: true }).click();
  await submitted.started();
  await chooseRun(page, 8);
  await expectEight(page);
  await submitted.finish({ ...completedRun, id: 10 });
  await expect(page.getByRole("button", { name: /#10/ })).toBeVisible();
  await expectEight(page);
});
