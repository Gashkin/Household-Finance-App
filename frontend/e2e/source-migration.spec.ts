import {test, expect} from "@playwright/test";
import {readFile} from "node:fs/promises";
import {PASSWORD} from "./workspace-helper";
import {openWorkspace} from "./workspace-navigation";

// Exercise the staged app on the synthetic single-origin server. The shared
// development fixture needs its full 30-account allowance for other journeys.
test.use({baseURL:"http://127.0.0.1:8082", extraHTTPHeaders: {"X-Workspace-Request": "1"}});
test.beforeEach(async ({page}) => {
  const response = await page.request.post("/api/workspace/unlock", {data:{password:PASSWORD}});
  expect(response.status()).toBe(204);
});
test.afterEach(async ({page}) => {
  await page.request.post("/api/workspace/lock");
});

test("review a mixed AIB file, recover the original, then identify a partial replay", async ({page},info) => {
  test.setTimeout(75000);
  const day = (await (await page.request.get("/api/forecast")).json()).today;
  const previous = new Date(Date.parse(day) - 86400000).toISOString().slice(0,10);
  const name = "Synthetic card " + info.project.name;
  const created = await page.request.post("/api/ledger/accounts",{data:{
    name, kind:"DEBT", openingDate:previous, openingEuro:"-25", source:"Synthetic opening",
  }});
  expect(created.ok(),await created.text()).toBeTruthy();
  const account = await created.json();
  await page.goto("/");
  await openWorkspace(page,"Money position");
  await page.getByLabel("Review account",{exact:true}).selectOption(account.id);
  await page.getByText("Preview and review CSV activity",{exact:true}).click();
  const posted = "synthetic-" + info.project.name;
  const csv = "\ufeffPosted Account,Posted Transactions Date,Description,Debit Amount,Credit Amount,Balance,Transaction Type\r\n" +
    posted + "," + day + ",Synthetic fare,3.50,,-28.50,Debit\r\n" +
    posted + "," + day + ",Invalid,2.555,,,Debit\r\n" +
    posted + "," + day + ",Synthetic refund,,1.50,,Credit\r\n";
  const file = {name:"synthetic-private.csv",mimeType:"text/csv",buffer:Buffer.from(csv)};
  const picker = page.getByLabel("CSV file or XLSX workbook");
  await picker.setInputFiles(file);
  await page.getByLabel("CSV source reference").fill("Synthetic period");
  const button = page.getByRole("button",{name:"Preview CSV",exact:true});
  await button.click();
  const review = page.getByRole("region",{name:"Review imported activity"});
  await expect(review).toContainText("Row 3 · Check date");
  await expect(review).not.toContainText("Latest balance in file");
  await page.getByLabel("Import row 1 date").fill(previous);
  await page.getByRole("button",{name:"Check edited activity"}).click();
  await expect(page.getByLabel("Include import row 1")).toBeChecked();
  await page.getByLabel("Include import row 2").uncheck();
  await page.getByLabel(/I confirm posted account/).check();
  await page.getByLabel(/Keep an encrypted copy/).check();
  const passphrase = "separate synthetic test passphrase";
  await page.getByLabel(/Separate passphrase/).fill(passphrase);
  await page.getByLabel("Repeat passphrase",{exact:true}).fill(passphrase);
  await page.getByLabel(/I reviewed these facts/).check();
  const approve = page.getByRole("button",{name:"Approve selected activity"});
  await approve.click();
  await expect(page.getByRole("region",{name:"Account balance evidence"})).toContainText("-€28.50");
  await page.getByText(/Import history and originals \(1\)/).click();
  await page.locator(".import-batch > summary").click();
  await expect(page.locator(".import-batch")).toContainText(file.name);
  await page.getByLabel("Original passphrase").fill(passphrase);
  const download = page.waitForEvent("download");
  await page.getByRole("button",{name:"Download decrypted original"}).click();
  expect(await readFile(await (await download).path())).toEqual(file.buffer);
  await picker.setInputFiles(file);
  await page.getByLabel("CSV source reference").fill("Check repeat");
  await button.click();
  await expect(review).toContainText("Exact source seen before");
  await expect(page.getByLabel("Include import row 1")).toBeDisabled();
  await expect(page.getByLabel("Include import row 2")).toBeChecked();
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBeTruthy();
  // The earlier correction must not make a differently encoded re-export look new.
  const input = page.getByLabel("Activity CSV",{exact:true});
  await input.fill(csv + "\n");
  await button.click();
  const first = page.getByLabel("Include import row 1");
  await expect(first).toBeEnabled();
  await expect(first).not.toBeChecked();
  await expect(review).toContainText(previous + " · Synthetic fare");

  // A different payment becomes a match only after editing its amount.
  await input.fill(csv.split("\r\n")[0] + "\n" + posted + "," + previous + ",Other,5.50,,,Debit\n");
  await button.click();
  await expect(first).toBeChecked();
  await page.getByLabel(/I confirm posted account/).check();
  await page.getByLabel(/I reviewed these facts/).check();
  await expect(approve).toBeEnabled();
  await page.getByLabel("Import row 1 amountEuro").fill("-3.50");
  await expect(approve).toBeDisabled();
  await page.getByRole("button",{name:"Check edited activity"}).click();
  await expect(review).toContainText("Related activity");
  await expect(review).toContainText(previous + " · Synthetic fare");
  await expect(first).not.toBeChecked();
  await expect(review).toContainText("Include as a separate payment");
  await first.check();
  await page.getByLabel(/I reviewed these facts/).check();
  await expect(approve).toBeEnabled();
  await page.getByText("Rename this account",{exact:true}).click();
  await page.getByLabel("New account name").fill(name + " renamed");
  await page.getByLabel("Reason for rename").fill("Synthetic correction");
  await page.getByRole("button",{name:"Save account name"}).click();
  await expect(page.getByRole("region",{name:"Account balance evidence"})).toContainText(name + " renamed");
  await expect(review).toBeHidden();
});
