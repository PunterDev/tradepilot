import { expect, test } from "@playwright/test";

const siteUrl = "https://www.tradepilotcoach.com";
const socialImage = `${siteUrl}/assets/tradepilot-coach-og.png`;

test("public auth routes use the TradePilot Coach wordmark and noindex metadata", async ({ page }) => {
  await page.goto("/login");

  await expect(page).toHaveTitle("Login to TradePilot Coach | AI Trading Journal and Futures Analytics");
  await expect(page.locator('meta[name="robots"]')).toHaveAttribute("content", "noindex,nofollow");
  await expect(page.getByAltText("TradePilot Coach")).toBeVisible();
  await expect(page.getByRole("heading", { name: "Build a better trading review process." })).toBeVisible();

  await page.goto("/forgot-password");
  await expect(page).toHaveTitle("Reset Your TradePilot Coach Password");
  await expect(page.locator('meta[name="robots"]')).toHaveAttribute("content", "noindex,nofollow");
});

test("public support and legal pages use TradePilot Coach route-specific metadata", async ({ page }) => {
  for (const [path, title] of [
    ["/contact", "Contact TradePilot Coach | AI Trading Journal Support"],
    ["/privacy", "TradePilot Coach Privacy Policy | AI Trading Journal Data Privacy"],
    ["/terms", "TradePilot Coach Terms of Service | AI Trading Journal"],
  ]) {
    await page.goto(path);
    await expect(page).toHaveTitle(title);
    await expect(page.getByText("TradePilot Coach", { exact: true }).first()).toBeVisible();
  }
});

test("homepage uses the TradePilot Coach social preview metadata", async ({ page }) => {
  await page.goto("/");

  await expect(page.locator('meta[property="og:image"]')).toHaveAttribute("content", socialImage);
  await expect(page.locator('meta[property="og:image:width"]')).toHaveAttribute("content", "1200");
  await expect(page.locator('meta[property="og:image:height"]')).toHaveAttribute("content", "630");
  await expect(page.locator('meta[property="og:image:alt"]')).toHaveAttribute(
    "content",
    "TradePilot Coach AI execution intelligence dashboard preview"
  );
  await expect(page.locator('meta[name="twitter:card"]')).toHaveAttribute("content", "summary_large_image");
  await expect(page.locator('meta[name="twitter:image"]')).toHaveAttribute("content", socialImage);
  await expect(page.locator('meta[name="twitter:image:alt"]')).toHaveAttribute(
    "content",
    "TradePilot Coach AI execution intelligence dashboard preview"
  );
});

test("Registration offers verification and a deliberate resend", async ({ page }) => {
  let count = 0;
  await page.route("**/auth/register", r => r.fulfill({ json: { message: "Account created." } }));
  await page.route("**/auth/resend-verification", r => {
    count++;
    return r.fulfill({ json: {} });
  });
  await page.goto("/register");
  await page.getByLabel("Name", { exact: true }).fill("Test Trader");
  await page.getByTestId("login-email").fill("trader@example.invalid");
  await page.getByTestId("login-password").fill("synthetic-only");
  await page.getByTestId("login-submit").click();
  await expect(page.getByRole("heading", { name: "Check your email" })).toBeVisible();
  expect(count).toBe(0);
  await page.getByRole("button", { name: "Resend verification email" }).click();
  await expect(page.getByText(/Request accepted/)).toBeVisible();
  expect(count).toBe(1);
});

test("Recovery exposes support and policies before login", async ({ page }) => {
  for (const path of ["/login", "/register", "/forgot-password", "/reset-password", "/verify-email"]) {
    await page.goto(path);
    const links = page.getByRole("navigation", { name: "Help and policies" });
    await expect(links.getByText("Contact support")).toHaveAttribute("href", "/contact");
    await expect(links.getByText("Privacy policy")).toHaveAttribute("href", "/privacy");
    await expect(links.getByText("Terms and trading risks")).toHaveAttribute("href", "/terms");
  }
});

test("Verification outage permits explicit retry and successful refresh", async ({ page }) => {
  let checks = 0;
  await page.route("**/auth/verify-email", r => r.fulfill({ status: ++checks === 1 ? 503 : 200, json: {} }));
  await page.goto("/verify-email?token=fixture");
  await expect(page.getByRole("alert")).toContainText("status unavailable");
  await page.getByText("Check link again").click();
  await expect(page.getByTestId("auth-message")).toContainText("Email verified");
  await page.reload();
  await expect(page.getByTestId("login-submit")).toBeVisible();
  expect(checks).toBe(2);
});

test("Reset rejects mismatch and offers another link after rejection", async ({ page }) => {
  let count = 0;
  await page.route("**/auth/reset-password", r => {
    count++;
    return r.fulfill({ status: 400, json: {} });
  });
  await page.goto("/reset-password?token=fixture");
  const inputs = page.locator('input[type="password"]');
  await inputs.first().fill("synthetic-one");
  await inputs.last().fill("synthetic-two");
  await page.getByText("Reset password", { exact: true }).click();
  await expect(page.getByRole("alert")).toContainText("do not match");
  expect(count).toBe(0);
  await inputs.last().fill("synthetic-one");
  await page.getByText("Reset password", { exact: true }).click();
  await expect(page.getByRole("alert")).toContainText("already used");
  expect(count).toBe(1);
  await page.getByText("Request a new reset link").click();
  await expect(page.getByText("Send reset link")).toBeVisible();
});

test("Keyboard registration identifies the rejected name", async ({ page }) => {
  await page.goto("/register");
  const name = page.getByRole("textbox", { name: "Name", exact: true });
  await expect(name).toBeVisible();
  for (let i = 0; i < 3; i++) await page.keyboard.press("Tab");
  await expect(name).toBeFocused();
  await page.keyboard.type("   ");
  await page.keyboard.press("Tab");
  await page.keyboard.type("local@example.invalid");
  await page.keyboard.press("Tab");
  await page.keyboard.type("Example123!");
  await page.keyboard.press("Enter");
  await expect(name).toBeFocused();
  await expect(name).toHaveAccessibleDescription(/Enter a name/);
  await expect(name).toHaveAttribute("aria-invalid", "true");
  await page.keyboard.type("Taylor");
  await expect(name).not.toHaveAttribute("aria-invalid", "true");
});
