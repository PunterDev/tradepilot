import { expect, test, type Page } from "@playwright/test";

const disabledAvailability = {
  v2FeaturesEnabled: false,
  features: {
    playbook: false,
    tradingDna: false,
    journey: false,
    tradingMemory: false,
    coach: true,
  },
};

const enabledAvailability = {
  v2FeaturesEnabled: true,
  features: {
    playbook: true,
    tradingDna: true,
    journey: true,
    tradingMemory: true,
    coach: true,
  },
};

async function mockFeatureAvailability(page: Page, body: unknown) {
  await page.route("**/api/v1/features", async (route) => {
    await route.fulfill({
      status: 200,
      contentType: "application/json",
      body: JSON.stringify(body),
    });
  });
}

test("homepage fails closed to V1 content when V2 features are disabled", async ({ page }) => {
  await mockFeatureAvailability(page, disabledAvailability);

  await page.goto("/");

  await expect(page.getByRole("heading", { level: 1, name: "Your P&L shows the result. Understand the behavior behind it." })).toBeVisible();
  await expect(page.getByText("Leak Detector").first()).toBeVisible();
  await expect(page.getByRole("heading", { name: "Coaching based on your trades, not generic advice." })).toBeVisible();
  await expect(page.getByText("Trading DNA")).toHaveCount(0);
  await expect(page.getByText("Performance Journey")).toHaveCount(0);
  await expect(page.getByText("Playbook")).toHaveCount(0);
  await expect(page.getByText("TradePilot Coach remembers how you trade.")).toHaveCount(0);
  await expect(page.getByText("AI Trading Memory")).toHaveCount(0);
  await expect(page.getByText("$249/year")).toBeVisible();

  const disabledRouteLinks = await page.locator("a").evaluateAll((links) =>
    links
      .map((link) => link.getAttribute("href") ?? "")
      .filter((href) => /trading-dna|journey|performance-timeline|playbook/i.test(href))
  );
  expect(disabledRouteLinks).toEqual([]);
});

test("homepage publishes the canonical TradePilot Coach entity graph", async ({ page }) => {
  await mockFeatureAvailability(page, disabledAvailability);
  await page.goto("/");
  await expect(page.getByRole("heading", { level: 1, name: "Your P&L shows the result. Understand the behavior behind it." })).toBeVisible();

  const scripts = await page.locator('script[type="application/ld+json"]').allTextContents();
  const documents = scripts.map((script) => JSON.parse(script));
  const graph = documents.flatMap((document) => document["@graph"] ?? [document]);
  const organization = graph.find((node) => node["@type"] === "Organization");
  const website = graph.find((node) => node["@type"] === "WebSite");
  const webPage = graph.find((node) => node["@type"] === "WebPage");

  expect(organization).toMatchObject({
    "@id": "https://www.tradepilotcoach.com/#organization",
    name: "TradePilot Coach",
    url: "https://www.tradepilotcoach.com",
  });
  expect(website).toMatchObject({
    "@id": "https://www.tradepilotcoach.com/#website",
    publisher: { "@id": "https://www.tradepilotcoach.com/#organization" },
  });
  expect(webPage).toMatchObject({
    url: "https://www.tradepilotcoach.com",
    isPartOf: { "@id": "https://www.tradepilotcoach.com/#website" },
    publisher: { "@id": "https://www.tradepilotcoach.com/#organization" },
  });
  expect(JSON.stringify(graph)).not.toContain("SoftwareApplication");
});

test("homepage keeps the Trading Memory preview gated behind its feature flag", async ({ page }) => {
  await mockFeatureAvailability(page, enabledAvailability);

  await page.goto("/");

  await expect(page.getByRole("heading", { level: 1, name: "Your P&L shows the result. Understand the behavior behind it." })).toBeVisible();
  await expect(page.getByLabel("TradePilot Coach product highlights").getByText("Trading Memory")).toBeVisible();
  await expect(page.getByText("Have you made this trade before?")).toBeVisible();
  await expect(page.getByText("Yes — TradePilot found a recurring pattern.")).toBeVisible();
  await expect(page.getByText("TradePilot detects first. AI explains second.")).toBeVisible();
  await expect(page.getByText("AI Trading Memory")).toBeVisible();
  await expect(page.getByText("Trading DNA")).toBeVisible();
  await expect(page.getByText("Performance Journey")).toBeVisible();
  await expect(page.getByText("Trading Playbook")).toBeVisible();
});

test("homepage feature availability failure hides V2 content and preserves coach marketing", async ({ page }) => {
  await page.route("**/api/v1/features", async (route) => {
    await route.abort();
  });

  await page.goto("/");

  await expect(page.getByText("Coaching based on your trades, not generic advice.")).toBeVisible();
  await expect(page.getByText("AI Trading Memory")).toHaveCount(0);
  await expect(page.getByText("Trading DNA")).toHaveCount(0);
  await expect(page.getByText("Performance Journey")).toHaveCount(0);
  await expect(page.getByText("Trading Playbook")).toHaveCount(0);
});

test("homepage navigation anchors and CTAs target valid public destinations", async ({ page }) => {
  await mockFeatureAvailability(page, disabledAvailability);
  await page.goto("/");

  for (const id of ["features", "how-it-works", "ai-coach", "pricing", "faq"]) {
    await expect(page.locator(`#${id}`)).toHaveCount(1);
  }

  await expect(page.getByRole("link", { name: "Sign In" }).first()).toHaveAttribute("href", "/login");
  await expect(page.getByRole("link", { name: "Try Free" }).first()).toHaveAttribute("href", "/register");
  await expect(page.getByRole("link", { name: "Try TradePilot Free" }).first()).toHaveAttribute("href", "/register");
  await expect(page.getByRole("link", { name: "See Sample Demo" }).first()).toHaveAttribute("href", "/demo");
  await expect(page.getByRole("heading", { name: "See what TradePilot Coach finds in your trading." })).toBeVisible();
  await expect(page.locator(".final-cta").getByRole("link", { name: "Try TradePilot Free" })).toHaveAttribute("href", "/register");
  await expect(page.locator(".final-cta").getByRole("link", { name: "See Sample Demo" })).toHaveAttribute("href", "/demo");
});

test("homepage uses the canonical public post-loss sample", async ({ page }) => {
  await mockFeatureAvailability(page, disabledAvailability);
  await page.goto("/");

  const sampleProof = page.locator(".sample-proof-section");
  await expect(sampleProof.getByText("42 trades analyzed. 9 qualifying occurrences. Weak evidence.")).toBeVisible();
  await expect(sampleProof.getByText("-0.62R after the trigger versus -0.11R baseline: 0.51R worse on average.")).toBeVisible();
  await expect(sampleProof.getByText("Illustrative sample data.")).toBeVisible();
  const report = page.getByLabel("AI Leak Detector report preview").first();
  await expect(report.getByText("42", { exact: true })).toBeVisible();
  await expect(report.getByText("Weak evidence")).toBeVisible();
  await expect(report.getByText("0.51R worse")).toBeVisible();
  await expect(page.getByText("8 qualifying occurrences")).toHaveCount(0);
  await expect(page.getByText("89", { exact: true })).toHaveCount(0);
  await expect(page.getByText("Strong evidence")).toHaveCount(0);
});

test("homepage makes retrospective analysis, supported CSV imports, and evidence limits explicit", async ({ page }) => {
  await mockFeatureAvailability(page, disabledAvailability);
  await page.goto("/");

  await expect(page.getByText("Review your completed trades. Understand recurring execution mistakes. Improve your next session. Post-session analysis. No live trade signals or predictions.")).toBeVisible();
  await expect(page.getByLabel("Supported CSV imports")).toHaveText("CSV imports:Tradovate and Topstep");
  await expect(page.getByRole("heading", { name: "TradePilot detects first. AI explains second." })).toBeVisible();
  await expect(page.getByText("How is TradePilot different from uploading a CSV into ChatGPT?")).toBeVisible();
  await expect(page.getByText("How many trades do I need for useful analysis?")).toBeVisible();
});

test("homepage keeps the current five-step workflow readable", async ({ page }) => {
  await mockFeatureAvailability(page, disabledAvailability);
  await page.goto("/");

  const howItWorks = page.locator("#how-it-works");
  const processStrip = howItWorks.getByLabel("TradePilot Coach workflow");
  for (const step of ["Import", "Verify", "Detect", "Explain", "Improve"]) {
    await expect(processStrip.getByRole("heading", { name: step, exact: true })).toBeVisible();
  }
});

for (const width of [375, 390, 768, 1440]) {
  test(`homepage remains readable without horizontal overflow at ${width}px`, async ({ page }) => {
    await mockFeatureAvailability(page, disabledAvailability);
    await page.setViewportSize({ width, height: 900 });
    await page.goto("/");

    const overflow = await page.evaluate(() => document.documentElement.scrollWidth - document.documentElement.clientWidth);
    expect(overflow).toBeLessThanOrEqual(1);
    await expect(page.getByRole("link", { name: "Try Free" }).first()).toBeVisible();
    await expect(page.getByText("TradePilot detects first. AI explains second.")).toBeVisible();
    await expect(page.getByRole("heading", { name: "Built from problems futures traders actually face." })).toBeVisible();
  });
}

test("homepage pricing presents monthly V1 benefits clearly", async ({ page }) => {
  await mockFeatureAvailability(page, disabledAvailability);
  await page.goto("/");

  const pricing = page.locator("#pricing");
  await expect(pricing.getByText("$29.99/mo")).toBeVisible();
  await expect(pricing.getByText("$249/year")).toBeVisible();
  await expect(pricing.getByText("Save $110.88/year")).toBeVisible();
  await expect(pricing.getByRole("link", { name: "Start Pro" })).toHaveAttribute("href", "/register");
  await expect(pricing.getByText(/payments are being prepared/i)).toHaveCount(0);
  await expect(pricing.getByText(/waitlist/i)).toHaveCount(0);
  await expect(pricing.getByText("100 monthly AI credits")).toBeVisible();
  await expect(pricing.getByText("Trading DNA")).toHaveCount(0);
});

test("stacked homepage shows the post-loss example before the badges", async ({ page }) => {
  await mockFeatureAvailability(page, disabledAvailability);
  for (const [width, height] of [[390, 844], [320, 568], [430, 932], [768, 1024]]) {
    await page.setViewportSize({ width, height });
    await page.goto("/");
    await page.evaluate(() => document.fonts.ready);
    const hero = page.locator(".marketing-hero");
    const register = hero.getByRole("link", { name: "Try TradePilot Free" });
    const demo = hero.getByRole("link", { name: "See Sample Demo" });
    const finding = hero.getByRole("heading", {
      name: "After two straight losses, trades averaged 0.51R worse than the baseline.",
    });
    const rule = hero.getByText("Pause 20 minutes after two consecutive losses.", { exact: true }).filter({ visible: true });
    const label = hero.getByText("Illustrative review", { exact: true });
    const evidence = hero.getByText("Weak evidence", { exact: true }).filter({ visible: true });
    const counts = hero.getByText("42 trades analyzed · 9 qualifying cases");
    await expect(register).toHaveAttribute("href", "/register");
    await expect(demo).toHaveAttribute("href", "/demo");
    await expect(register).toBeInViewport({ ratio: 1 });
    if (width > 320) await expect(rule).toBeInViewport({ ratio: 1 });
    await expect(label).toBeInViewport({ ratio: 1 });
    await expect(evidence).toBeInViewport({ ratio: 1 });
    await expect(finding).toBeInViewport({ ratio: width === 320 ? 0.1 : 1 });
    if (width > 320) {
      for (const item of [counts, demo]) await expect(item).toBeInViewport({ ratio: 1 });
    }
    let previousBottom = 0;
    for (const item of [register, label, finding, counts, rule, demo, hero.locator(".marketing-proof-item").first()]) {
      await expect(item).toBeVisible();
      const { top, bottom } = await item.evaluate(el => el.getBoundingClientRect().toJSON());
      expect(top).toBeGreaterThanOrEqual(previousBottom);
      previousBottom = bottom;
    }
    expect(await page.evaluate(() => window.scrollY)).toBe(0);
  }
});

test("desktop hero keeps the sample report beside registration", async ({ page }) => {
  await mockFeatureAvailability(page, disabledAvailability);
  await page.setViewportSize({ width: 1440, height: 900 });
  await page.goto("/");
  await page.evaluate(() => document.fonts.ready);
  const hero = page.locator(".marketing-hero");
  const report = hero.getByLabel("AI Leak Detector report preview");
  const title = hero.getByRole("heading", { level: 1 });
  const register = hero.getByRole("link", { name: "Try TradePilot Free" });
  const demo = hero.getByRole("link", { name: "See Sample Demo" });
  await expect(register).toHaveAttribute("href", "/register");
  await expect(demo).toHaveAttribute("href", "/demo");
  for (const item of [title, register, demo, report.getByRole("heading"), report.getByText("Pause 20 minutes after two consecutive losses.")]) {
    await expect(item).toBeInViewport({ ratio: 1 });
  }
  expect(await report.evaluate(el => el.getBoundingClientRect().left))
    .toBeGreaterThan(await title.evaluate(el => el.getBoundingClientRect().right));
});
