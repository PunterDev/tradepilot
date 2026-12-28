import { expect, test } from "@playwright/test";
import { catalog, tools } from "../src/features/marketing/tools/catalog";

test("public directory links and anonymous calculator navigation", async ({ page }) => {
  await page.goto("/");
  await page.locator(".marketing-nav-links").getByText("Free Tools").click();
  await expect(page).toHaveURL(/\/tools$/);
  await expect(page.locator(".tool-card")).toHaveCount(5);
  await expect(page.locator("footer").getByText("Free Tools")).toHaveAttribute("href", "/tools");
  for (const key of tools) {
    await expect(page.locator(".tool-card").filter({ hasText: catalog[key].title })).toHaveAttribute("href", catalog[key].path);
  }
  await page.locator(".tool-card").first().click();
  await page.getByRole("navigation", { name: "Related calculators" }).getByText(catalog.pnl.title).click();
  await expect(page.locator("h1")).toHaveText(catalog.pnl.title);
  await expect(page.locator("link[rel=canonical]")).toHaveAttribute("href", "https://www.tradepilotcoach.com" + catalog.pnl.path);
  await page.getByText("Explore TradePilot Coach", { exact: true }).click();
  await expect(page).toHaveURL(/\/how-tradepilot-works$/);
});

for (const key of tools) {
  const { path, title } = catalog[key];
  test(`${title} supports anonymous mobile refresh, reset and private events`, async ({ page }) => {
    await page.setViewportSize({ width: 390, height: 844 });
    await page.goto(path);
    await expect(page.locator("h1")).toHaveText(title);
    await page.reload();
    await expect(page.locator("h1")).toHaveText(title);
    await expect(page.locator('meta[name="viewport"]')).toHaveAttribute("content", /width=device-width/);
    await expect(page.locator('meta[property="og:url"]')).toHaveAttribute("content", "https://www.tradepilotcoach.com" + path);
    await expect(page.locator(".tool-related a")).toHaveCount(4);
    const input = page.locator(key === "size" || key === "pnl" || key === "reward" ? "#commission" : "input").first();
    const initial = await input.inputValue();
    if (key === "expectancy") await page.getByText("Use example").click();
    const value = key === "expectancy" ? "61.23" : "45678.12";
    await input.fill(value);
    expect(page.url()).not.toContain(value);
    await page.getByRole("button", { name: "Reset", exact: true }).press("Enter");
    await expect(input).toHaveValue(initial);
    expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(390);
    await page.getByText("Get Started Free", { exact: true }).click();
    await expect(page).toHaveURL(/\/register\?source=[a-z-]+$/);
    const events = await page.evaluate(() => JSON.parse(localStorage.getItem("tradepilot_seo_events") ?? "[]") as {event:string; tool:string}[]);
    const publicEvents = events.filter(e => e.event.startsWith("public_calculator_"));
    expect(publicEvents.map(e => e.event)).toEqual(expect.arrayContaining([
      "public_calculator_viewed", "public_calculator_used", "public_calculator_cta_clicked",
    ]));
    expect(publicEvents.every(e => e.tool === path.slice(7).replaceAll("-", "_"))).toBe(true);
    expect(JSON.stringify(publicEvents)).not.toContain(value);
  });
}

test("example positions, commissions, invalid values and percentages", async ({ page }) => {
  await page.goto(catalog.size.path);
  const primary = page.locator(".tool-result > strong");
  await expect(primary).toHaveText("2");
  await page.locator("#commission").fill("0.01");
  await expect(primary).toHaveText("1");
  await page.locator("#method").selectOption("percent");
  await expect(page.getByRole("alert")).toContainText("balance");
  await page.locator("#balance").fill("10,000");
  await expect(primary).toHaveText("0");
  await expect(page.locator(".tool-warning")).toContainText("exceeds");
  await page.locator("#distance").fill("");
  await expect(primary).toHaveCount(0);
  await page.locator("#distance").fill("2.5");
  await expect(primary).toHaveText("1");
});

test("long, short and invalid directional levels", async ({ page }) => {
  await page.goto(catalog.pnl.path);
  const primary = page.locator(".tool-result > strong");
  await expect(primary).toHaveText("$400.00");
  await page.locator("#direction").selectOption("short");
  await expect(primary).toHaveText("-$400.00");
  await page.goto(catalog.reward.path);
  await expect(primary).toHaveText("3:1");
  await expect(page.locator(".tool-result")).toContainText("25%");
  await page.locator("#direction").selectOption("short");
  await expect(page.getByRole("alert")).toContainText("above");
  await page.locator("#stop").fill("105");
  await page.locator("#target").fill("85");
  await expect(primary).toHaveText("3:1");
});

test("drawdown thresholds and equity", async ({ page }) => {
  await page.goto(catalog.drawdown.path);
  const primary = page.locator(".tool-result > strong");
  await expect(primary).toHaveText("$1,200.00");
  await page.locator("#model").selectOption("intraday");
  await page.locator("#equity").fill("50000");
  await expect(primary).toHaveText("$0.00");
  await expect(page.locator(".tool-warning")).toContainText("threshold");
  await page.locator("#model").selectOption("static");
  await expect(page.locator("#high")).toHaveCount(0);
  await expect(primary).toHaveText("$2,000.00");
});

test.describe("built calculator pages", () => {
  test.use({ javaScriptEnabled: false });
  test("HTML includes unique metadata, calculator content and cross-links before React runs", async ({ page }) => {
    const { existsSync, readFileSync } = await import("node:fs");
    expect(existsSync("dist/index.html"), "Build the public HTML first.").toBe(true);
    const titles = new Set<string>();
    const descriptions = new Set<string>();
    for (const path of ["/tools", ...tools.map(key => catalog[key].path)]) {
      const html = readFileSync(`dist${path}/index.html`, "utf8");
      await page.setContent(html);
      const url = "https://www.tradepilotcoach.com" + path;
      await expect(page.locator("h1")).toHaveCount(1);
      await expect(page.locator("link[rel=canonical]")).toHaveAttribute("href", url);
      await expect(page.locator('meta[property="og:url"]')).toHaveAttribute("content", url);
      await expect(page.locator('meta[property="og:title"]')).toHaveAttribute("content", await page.title());
      await expect(page.locator('meta[property="og:image"]')).toHaveAttribute("content", /^https:/);
      await expect(page.locator('meta[name=description]')).toHaveAttribute("content", /.+/);
      titles.add(await page.title());
      descriptions.add((await page.locator('meta[name=description]').getAttribute("content"))!);
      if (path === "/tools") await expect(page.locator(".tool-card")).toHaveCount(5);
      else {
        await expect(page.locator(".tool-related a")).toHaveCount(4);
        await expect(page.locator("body")).toContainText(/Frequently asked questions|Trading Expectancy Questions/);
        await expect(page.locator("body")).toContainText(/How it’s calculated|Trading Expectancy Formula/);
      }
    }
    expect(titles.size).toBe(6);
    expect(descriptions.size).toBe(6);
  });
});

for (const example of [
  { slug: "overtrading", days: "12", daily: "$291.67/day", fractional: "$175.04/day",
    groups: { early: [36, 21, 4200, 1950], later: [28, 11, 2100, 3850] } },
  { slug: "revenge-trading", days: "17", daily: "$197.65/day", fractional: "$168.05/day",
    groups: { baseline: [40, 24, 4800, 2400], after1: [24, 12, 2040, 1800], after2: [18, 6, 1080, 2160] } },
]) {
  test(`${example.slug} renders fractional gaps and recovers from invalid days`, async ({ page }) => {
    const errors: Error[] = [];
    page.on("pageerror", error => errors.push(error));
    const query = new URLSearchParams();
    for (const [prefix, values] of Object.entries(example.groups)) {
      ["Trades", "Wins", "WinPnl", "LossPnl"].forEach((field, i) => query.set(prefix + field, String(values[i])));
    }
    await page.goto(`/tools/${example.slug}-calculator?${query}`);
    const revenge = example.slug === "revenge-trading";
    const win = page.locator(revenge ? "#baselineWinPnl" : "#earlyWinPnl");
    await expect(win).toHaveValue(revenge ? "4800" : "4200");
    const days = page.locator("#days");
    const daily = page.locator(".overtrading-day-gap strong");
    async function calculate(value: string) {
      await days.fill(value);
      await days.press("Tab");
      if (revenge) await page.getByRole("button", { name: "Analyze Post-Loss Performance" }).press("Enter");
    }
    await calculate(example.days);
    await expect(daily).toHaveText(example.daily);
    await calculate("0");
    await expect(page.locator("#days-error")).toBeVisible();
    await win.fill(revenge ? "4801" : "4201");
    await calculate("20");
    await expect(daily).toHaveText(example.fractional);
    await page.getByRole("button", { name: "Reset", exact: true }).click();
    await expect(days).toHaveValue("");
    expect(errors).toEqual([]);
  });
}
