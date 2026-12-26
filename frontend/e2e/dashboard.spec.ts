import { test, expect } from "@playwright/test";
import { randomUUID } from "node:crypto";
test("isolated owner and administrator workflows", async ({ page }) => {
  test.skip(
    !process.env.TF_TEST_PASSWORD || !process.env.TF_TEST_ADMIN,
    "Requires disposable administrator credentials",
  );
  const errors: string[] = [];
  page.on("pageerror", () => errors.push("page error"));
  page.on("console", (m) => {
    if (["warning", "error"].includes(m.type())) errors.push(m.type());
  });
  page.on("response", (r) => {
    if (r.status() >= 400)
      errors.push(String(r.status()) + " " + new URL(r.url()).pathname);
  });
  page.on("requestfailed", (r) => {
    if (!r.failure()?.errorText.includes("ABORTED"))
      errors.push("network failure");
  });
  const button = (name: string) =>
    page.getByRole("button", { name, exact: true }).click();
  const link = (name: string) =>
    page.getByRole("link", { name, exact: true }).click();
  const see = (s: string) =>
    expect(page.getByText(s, { exact: true }).first()).toBeVisible();
  const field = (s: string) => page.getByLabel(s);
  const email = "owner-" + randomUUID().slice(0, 8) + "@example.test",
    password = randomUUID();
  async function credentials(user = email, pass: string = password) {
    await field("Email").fill(user);
    await field("Password").fill(pass);
  }
  await page.goto("/admin/users");
  await button("Create account");
  await credentials();
  await button("Register");
  await see("Account created. Sign in to continue.");
  await credentials();
  await button("Sign in");
  await see("Total jobs");
  await expect(page.getByRole("link", { name: "Users" })).toHaveCount(0);
  await link("New job");
  await field("Fail first attempts").fill("1");
  await button("Submit job");
  await see("Result");
  await expect(page.getByText(/TRANSIENT_FAILURE/)).toBeVisible();
  await link("New job");
  await field("Timing").selectOption("DELAYED");
  await field("Delay (seconds)").fill("600");
  await button("Submit job");
  await button("Cancel job");
  await button("Confirm");
  await see("Cancelled");
  await link("New job");
  await field("Maximum attempts").fill("1");
  await field("Fail first attempts").fill("1");
  await button("Submit job");
  await button("Replay job");
  await button("Confirm");
  await see("Replay job successful");
  await link("New job");
  await field("Timing").selectOption("RECURRING");
  await field("IANA time zone").fill("Asia/Kolkata");
  await button("Create schedule");
  await see("Asia/Kolkata");
  await button("Pause");
  await button("Confirm");
  await see("Paused");
  await link("Edit template");
  await field("IANA time zone").fill("UTC");
  await field("Spring cron").fill(
    ((new Date().getUTCSeconds() + 14) % 60) + " * * * * *",
  );
  await button("Save changes");
  await button("Resume");
  await button("Confirm");
  await see("Enabled");
  await expect(page.locator("tbody a").first()).toBeVisible({ timeout: 81000 });
  await button("Pause");
  await button("Confirm");
  await see("Paused");
  await link("Overview");
  await see("Job volume");
  await expect(page.locator(".recharts-bar-rectangle").first()).toBeAttached();
  for (const width of [1440, 820, 390]) {
    await page.setViewportSize({ width, height: 960 });
    await page.waitForTimeout(500);
    expect(
      await page.evaluate(
        () => document.documentElement.scrollWidth <= innerWidth,
      ),
    ).toBeTruthy();
    if (width === 390) {
      await button("Menu");
      await link("My jobs");
      await page
        .getByRole("combobox", { name: "Status" })
        .selectOption("FAILED");
      await expect(page.locator("td .FAILED").first()).toBeVisible();
      await button("Menu");
      await link("Overview");
    }
  }
  await page.setViewportSize({ width: 1440, height: 960 });
  await see("Job volume");
  await page.mouse.move(0, 0);
  await page.waitForTimeout(3600);
  if (process.env.TF_SCREENSHOTS)
    await page.screenshot({ path: "../docs/frontend-overview.png" });
  await button("Sign out");
  await credentials(process.env.TF_TEST_ADMIN, process.env.TF_TEST_PASSWORD);
  await button("Sign in");
  await link("System overview");
  await see("Total jobs");
  await link("Workers");
  await expect(page.locator("td .ACTIVE").first()).toBeVisible();
  if (process.env.TF_SCREENSHOTS)
    await page.screenshot({ path: "../docs/frontend-workers.png" });
  await link("Dead letters");
  await page.locator("tbody a").first().click();
  await see("Replay job");
  await link("All jobs");
  await see("Owner");
  await link("Users");
  const row = page.getByRole("row").filter({ hasText: email });
  for (const name of ["Disable", "Enable"]) {
    await row.getByRole("button", { name, exact: true }).click();
    await button("Confirm");
    await expect(
      row.getByText(name === "Disable" ? "Disabled" : "Active", {
        exact: true,
      }),
    ).toBeVisible();
  }
  await button("Sign out");
  await see("Create account");
  expect(errors).toEqual([]);
});
test("handler results, timestamp and failed sign-in", async ({ page }) => {
  test.skip(!process.env.TF_TEST_PASSWORD, "Requires disposable environment");
  const password = randomUUID(),
    email = "handlers-" + randomUUID().slice(0, 8) + "@example.test";
  const button = (name: string) =>
    page.getByRole("button", { name, exact: true }).click();
  const fill = async (pass: string) => {
    await page.getByLabel("Email").fill(email);
    await page.getByLabel("Password").fill(pass);
  };
  await page.goto("/");
  await fill(password);
  await button("Sign in");
  await expect(page.getByRole("alert")).toContainText("Check your email");
  await button("Create account");
  await fill(password);
  await button("Register");
  await expect(page.getByText(/Account created/)).toBeVisible();
  await fill(password);
  await button("Sign in");
  for (const type of ["REPORT_GENERATION", "CSV_PROCESSING", "NOTIFICATION"]) {
    await page.getByRole("link", { name: "New job" }).click();
    await page.getByLabel("Handler").selectOption(type);
    if (type === "REPORT_GENERATION") {
      await page.getByLabel(/Amounts/).fill("1234567891234567.89\n0.1");
      await page.getByLabel("Timing").selectOption("TIMESTAMP");
      await page
        .getByLabel("Run at (UTC)")
        .fill(new Date(Date.now() + 2000).toISOString().slice(0, 19));
    } else if (type === "CSV_PROCESSING") {
      await page.getByLabel("CSV with header").fill("a,b\n1,2");
    } else {
      await page.getByLabel("Simulated recipient").fill("tester");
      await page.getByLabel("Message").fill("Test");
    }
    await button("Submit job");
    await expect(
      page.getByRole("heading", { name: "Result", exact: true }),
    ).toBeVisible();
    await expect(
      page.locator(".panel").filter({
        has: page.getByRole("heading", { name: "Result", exact: true }),
      }),
    ).toContainText(
      type === "REPORT_GENERATION"
        ? "1234567891234567.99"
        : type === "CSV_PROCESSING"
          ? "nonEmptyByColumn"
          : "SIMULATED",
    );
  }
});
test("same-tab account switch, temporary failure and expiry", async ({
  page,
}) => {
  test.skip(!process.env.TF_TEST_PASSWORD, "Requires disposable environment");
  const password = randomUUID();
  async function register() {
    const email = "switch-" + randomUUID().slice(0, 8) + "@example.test";
    await page.getByRole("button", { name: "Create account" }).click();
    for (const name of ["Register", "Sign in"]) {
      await page.getByLabel("Email").fill(email);
      await page.getByLabel("Password").fill(password);
      await page.getByRole("button", { name, exact: true }).click();
      if (name === "Register")
        await expect(page.getByText(/Account created/)).toBeVisible();
    }
    await expect(page.getByText("Total jobs")).toBeVisible();
  }
  await page.goto("/admin/jobs");
  await register();
  await expect(page).toHaveURL("/");
  await page.getByRole("link", { name: "New job" }).click();
  await page.getByRole("button", { name: "Submit job" }).click();
  await expect(page.getByText("Attempt history")).toBeVisible();
  const job = page.url().split("/").pop();
  await page.getByLabel("Sign out").click();
  await register();
  await expect(page.locator("tbody")).toHaveCount(0);
  await expect(page.getByText("No records to show").first()).toBeVisible();
  expect(
    await page.evaluate(() => [
      localStorage.length,
      sessionStorage.length,
      document.cookie.length,
    ]),
  ).toEqual([0, 0, 0]);
  await page.getByRole("link", { name: "My jobs" }).click();
  await expect(page.getByRole("heading", { name: "My jobs" })).toBeVisible();
  await expect(page.getByText("No records to show")).toBeVisible();
  await expect(page.getByText("#" + job)).toHaveCount(0);
  const jobs = "**/api/v1/jobs?*";
  await page.route(
    jobs,
    (route) =>
      route.fulfill({
        status: 503,
        contentType: "application/problem+json",
        json: { detail: "private input" },
      }),
    { times: 1 },
  );
  await page.getByLabel("Refresh").click();
  await expect(page.getByRole("alert")).toContainText("Service unavailable");
  await expect(page.getByRole("alert")).not.toContainText("private input");
  await page.getByRole("button", { name: "Retry" }).click();
  await expect(page.getByRole("alert")).toHaveCount(0);
  await page.route(jobs, (route) => route.fulfill({ status: 401 }), {
    times: 1,
  });
  await page.getByLabel("Refresh").click();
  await expect(page.getByText(/Session ended/)).toBeVisible();
  await expect(page.getByRole("navigation")).toHaveCount(0);
});
