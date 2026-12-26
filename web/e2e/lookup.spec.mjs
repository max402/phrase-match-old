import { expect, test } from "@playwright/test";

const VIEWPORTS = [
  { width: 360, height: 800 },
  { width: 1280, height: 800 },
];

// The fixture's dedicated preview-to-error phrase (#368) and the completed
// lookup phrase from the shared generated fixture.
const PREVIEW_TO_ERROR_PHRASE = "нет такой фразы после превью";
const COMPLETED_PHRASE = "делать из мухи слона";
const UNSUPPORTED_PHRASE = "нет такой фразы";

// The fixture backend's release endpoint: POST releases the pending gate for
// the exact phrase and answers 204 with an empty body. Sent directly, not
// through the proxy the page uses.
const releaseUrl = `http://127.0.0.1:${process.env.PM_E2E_BACKEND_PORT || 18099}/__e2e/release`;

/** Release the gated terminal frame for the exact submitted phrase. */
async function releaseGate(request, phrase) {
  const response = await request.post(`${releaseUrl}?phrase=${encodeURIComponent(phrase)}`);
  expect(response.status()).toBe(204);
}

for (const viewport of VIEWPORTS) {
  test(`lookup shows a preview then the completed card at ${viewport.width}px`, async ({ page, request }) => {
    await page.setViewportSize(viewport);
    await page.goto("/");

    await expect(page.getByRole("heading", { name: "Phrase Match" })).toBeVisible();
    const phrase = page.getByLabel("Russian phrase");
    await expect(phrase).toBeVisible();
    await phrase.fill(COMPLETED_PHRASE);
    await page.getByRole("button", { name: "Look up" }).click();

    // Observe the provisional display first: the terminal frame is held
    // behind the gate until this test releases it.
    await expect(page.locator("#result").getByRole("heading", { name: "Provisional" })).toBeVisible();
    await expect(
      page.locator("#result").getByText("aus einer Mücke einen Elefanten machen", { exact: true }),
    ).toBeVisible();

    await releaseGate(request, COMPLETED_PHRASE);

    await expect(page.locator("#status")).toContainText("Lookup complete");
    await expect(
      page.locator("#result").getByText("to make a mountain out of a molehill", { exact: true }),
    ).toBeVisible();
    await expect(page.locator("#result").getByRole("heading", { name: "Provisional" })).toHaveCount(0);
  });
}

test("an unsupported phrase shows the stream error and clears the card", async ({ page, request }) => {
  await page.setViewportSize({ width: 1280, height: 800 });
  await page.goto("/");
  await page.getByLabel("Russian phrase").fill(PREVIEW_TO_ERROR_PHRASE);
  await page.getByRole("button", { name: "Look up" }).click();

  // The same submission first shows a visible preview, held before its
  // released lookup_error.
  await expect(page.locator("#result").getByRole("heading", { name: "Provisional" })).toBeVisible();
  await expect(
    page.locator("#result").getByText("aus einer Mücke einen Elefanten machen", { exact: true }),
  ).toBeVisible();

  await releaseGate(request, PREVIEW_TO_ERROR_PHRASE);

  await expect(page.locator("#status")).toContainText("Lookup failed");
  await expect(page.locator("#status")).toContainText("Phrase is not in the seed data");
  await expect(page.locator("#result")).toBeEmpty();
});

test("a second lookup replaces the completed result", async ({ page, request }) => {
  await page.setViewportSize({ width: 360, height: 800 });
  await page.goto("/");
  const field = page.getByLabel("Russian phrase");
  await field.fill(COMPLETED_PHRASE);
  await page.getByRole("button", { name: "Look up" }).click();

  // Complete the first lookup through the gate and establish its card is
  // visible before the second submission replaces it.
  await expect(page.locator("#result").getByRole("heading", { name: "Provisional" })).toBeVisible();
  await releaseGate(request, COMPLETED_PHRASE);
  await expect(page.locator("#status")).toContainText("Lookup complete");
  await expect(
    page.locator("#result").getByText("to make a mountain out of a molehill", { exact: true }),
  ).toBeVisible();

  // The second lookup stays on the ordinary unsupported fixture.
  await field.fill(UNSUPPORTED_PHRASE);
  await page.getByRole("button", { name: "Look up" }).click();
  await expect(page.locator("#status")).toContainText("Phrase is not in the seed data");
  await expect(page.locator("#result")).toBeEmpty();
});