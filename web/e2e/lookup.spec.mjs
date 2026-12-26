import { expect, test } from "@playwright/test";

const VIEWPORTS = [
  { width: 360, height: 800 },
  { width: 1280, height: 800 },
];

for (const viewport of VIEWPORTS) {
  test(`lookup shows a preview then the completed card at ${viewport.width}px`, async ({ page }) => {
    await page.setViewportSize(viewport);
    await page.goto("/");

    await expect(page.getByRole("heading", { name: "Phrase Match" })).toBeVisible();
    const phrase = page.getByLabel("Russian phrase");
    await expect(phrase).toBeVisible();
    await phrase.fill("делать из мухи слона");
    await page.getByRole("button", { name: "Look up" }).click();

    await expect(page.locator("#result")).toContainText("Provisional");
    await expect(page.locator("#result")).toContainText("aus einer Mücke einen Elefanten machen");

    await expect(page.locator("#status")).toContainText("Lookup complete");
    await expect(page.locator("#result")).toContainText("to make a mountain out of a molehill");
    await expect(page.locator("#result")).not.toContainText("Provisional");
  });
}

test("an unsupported phrase shows the stream error and clears the card", async ({ page }) => {
  await page.setViewportSize({ width: 1280, height: 800 });
  await page.goto("/");
  await page.getByLabel("Russian phrase").fill("нет такой фразы");
  await page.getByRole("button", { name: "Look up" }).click();

  await expect(page.locator("#status")).toContainText("Lookup failed");
  await expect(page.locator("#status")).toContainText("Phrase is not in the seed data");
  await expect(page.locator("#result")).toBeEmpty();
});

test("submitting again cancels the in-flight lookup", async ({ page }) => {
  await page.setViewportSize({ width: 360, height: 800 });
  await page.goto("/");
  const phrase = page.getByLabel("Russian phrase");
  await phrase.fill("делать из мухи слона");
  await page.getByRole("button", { name: "Look up" }).click();
  await expect(page.locator("#status")).toContainText("Lookup complete");

  await phrase.fill("нет такой фразы");
  await page.getByRole("button", { name: "Look up" }).click();
  await expect(page.locator("#status")).toContainText("Phrase is not in the seed data");
  await expect(page.locator("#result")).not.toContainText("molehill");
});
