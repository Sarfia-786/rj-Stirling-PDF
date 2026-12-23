import { chromium } from "playwright";
import { createHash } from "node:crypto";
import { readFile } from "node:fs/promises";
import assert from "node:assert/strict";
import { join } from "node:path";
// The disposable tenant needs an editor token and two distinct unsigned one-page Letter PDFs.
const {
  E2E_DIR: dir,
  E2E_ORIGIN: base,
  E2E_TENANT: tenant,
  E2E_BEARER: bearer,
} = process.env;
const features = process.argv.slice(2).map(Number);
if (!dir || !tenant || !bearer || !base || !features.length)
  throw new Error(
    "Supply the test files, origin, tenant, editor token and installed feature numbers.",
  );
const origin = new URL(base);
if (!["localhost", "127.0.0.1", "[::1]"].includes(origin.hostname))
  throw new Error("Use a local preview.");
const browser = await chromium.launch({
  executablePath: process.env.CHROMIUM_PATH,
});
let failures = 0;
try {
  for (const number of features) {
    const page = await browser.newPage({ acceptDownloads: true });
    page.setDefaultTimeout(15000);
    const batch = Math.ceil(number / 5);
    try {
      assert.ok([42, 51, 53, 54, 55, 57, 58, 63, 66, 77].includes(number));
      await page.goto(
        new URL("/platform/batch" + batch + "/r" + number, origin).href,
        { waitUntil: "domcontentloaded" },
      );
      await page.getByLabel("X-Tenant-Id", { exact: true }).fill(tenant);
      const loaded = page.waitForResponse(
        (r) =>
          r.url().includes("/api/v2/rj_stirling_pdf/") &&
          r.request().method() === "GET" &&
          r.status() === 200,
      );
      await page.getByLabel("Authorization Bearer Token").fill(bearer);
      await loaded;
      const section = page.locator("section[aria-busy]");
      const paths = [join(dir, "1.pdf")];
      if (number === 51 || number === 63) paths.push(join(dir, "2.pdf"));
      await section.locator('input[type="file"]').setInputFiles(paths);
      if (number === 57 && process.env.E2E_LINEARIZE === "true")
        await page.getByLabel("Linearize Output").check();
      const created = page.waitForResponse(
        (r) =>
          r.request().method() === "POST" &&
          r.url().includes("/api/v2/rj_stirling_pdf/"),
      );
      await section.getByRole("button", { name: "Create record" }).click();
      const response = await created;
      assert.equal(
        response.status(),
        201,
        "Create failed " + response.status(),
      );
      const download = page.waitForEvent("download").catch(() => undefined);
      const finished = page.waitForResponse((r) =>
        r.url().endsWith("/execute"),
      );
      await section
        .getByRole("button", { name: "Process and download" })
        .click();
      const artifact = await finished;
      assert.equal(
        artifact.status(),
        200,
        "Processing failed " + artifact.status(),
      );
      const file = await download;
      assert.ok(file);
      const path = join(
        dir,
        "result-" + number + "-" + file.suggestedFilename(),
      );
      await file.saveAs(path);
      const bytes = await readFile(path);
      assert.ok(
        bytes.subarray(0, 5).toString() === "%PDF-" ||
          bytes.subarray(0, 2).toString() === "PK",
      );
      const hash = createHash("sha256").update(bytes).digest("hex");
      assert.equal(hash, artifact.headers()["x-content-sha256"]);
      await section.getByText(hash, { exact: false }).waitFor();
      console.log("PASS", number, file.suggestedFilename(), bytes.length);
    } catch (error) {
      failures++;
      console.error(
        "FAIL",
        number,
        error.message.split("\n")[0],
        (
          await page
            .locator('[role="alert"]')
            .first()
            .textContent({ timeout: 500 })
            .catch(() => "")
        ).slice(0, 200),
      );
    } finally {
      await page.close();
    }
  }
} finally {
  await browser.close();
}
if (failures) process.exitCode = 1;
