import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import { mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { setTimeout as wait } from "node:timers/promises";

// Run against a disposable English-language Android emulator with a debug APK.
// It clears the test app's data and exercises Android's system file picker.
const [apk, serial = process.env.ANDROID_SERIAL || "emulator-5554"] = process.argv.slice(2);
assert(apk && /^emulator-\d+$/.test(serial), "Usage: node tests/android-smoke.mjs <debug.apk> [emulator-5554]");
const appId = "com.tennisledger.local";
const downloads = "/sdcard/Download";
const malformedFile = "tennisledger-qa-invalid.json";
const webImportFile = "tennisledger-qa-web-source.json";
const pickerDump = "/data/local/tmp/tennisledger-qa-uiautomator.xml";
const scratch = mkdtempSync(join(tmpdir(), "tennisledger-qa-"));
const deviceFiles = new Set();
let forwardPort;
let cdp;
let emulatorVerified = false;

function adb(...args) {
  return execFileSync(process.env.ADB || "adb", ["-s", serial, ...args], {
    encoding: "utf8",
    timeout: 30_000,
    stdio: ["ignore", "pipe", "pipe"]
  }).trim();
}

function shellQuote(value) {
  return `'${value.replaceAll("'", `'"'"'`)}'`;
}

async function eventually(check, label, timeout = 15_000) {
  const end = Date.now() + timeout;
  let lastError;
  do {
    try {
      const result = await check();
      if (result) return result;
    } catch (error) {
      lastError = error;
    }
    await wait(200);
  } while (Date.now() < end);
  throw new Error(`Timed out waiting for ${label}`, { cause: lastError });
}

async function connectWebView() {
  await eventually(() => adb("shell", "pidof", appId), "app process");
  const pid = adb("shell", "pidof", appId).split(/\s+/)[0];
  forwardPort = adb("forward", "tcp:0", `localabstract:webview_devtools_remote_${pid}`);
  const url = await eventually(async () => {
    const response = await fetch(`http://127.0.0.1:${forwardPort}/json/list`);
    const targets = await response.json();
    return targets.find((target) => target.type === "page" && target.url !== "about:blank")?.webSocketDebuggerUrl;
  }, "Capacitor WebView debug endpoint");
  cdp = new WebSocket(url);
  await new Promise((resolve, reject) => {
    cdp.addEventListener("open", resolve, { once: true });
    cdp.addEventListener("error", reject, { once: true });
  });
}

let cdpId = 0;
function cdpCall(method, params) {
  const id = ++cdpId;
  return new Promise((resolve, reject) => {
    const onMessage = ({ data }) => {
      const message = JSON.parse(data);
      if (message.id !== id) return;
      clearTimeout(timer);
      cdp.removeEventListener("message", onMessage);
      if (message.error) reject(new Error(message.error.message));
      else resolve(message.result);
    };
    const timer = setTimeout(() => {
      cdp.removeEventListener("message", onMessage);
      reject(new Error(`WebView did not respond to ${method}`));
    }, 10_000);
    cdp.addEventListener("message", onMessage);
    cdp.send(JSON.stringify({ id, method, params }));
  });
}

async function inPage(callback, ...args) {
  const result = await cdpCall("Runtime.evaluate", {
    expression: `(${callback})(${args.map((arg) => JSON.stringify(arg)).join(",")})`,
    awaitPromise: true,
    returnByValue: true,
    userGesture: true
  });
  if (result.exceptionDetails) throw new Error(result.result.description || result.exceptionDetails.text);
  return result.result.value;
}

async function click(selector) {
  await eventually(() => inPage((selector) => {
    const element = document.querySelector(selector);
    if (!element || !element.getClientRects().length || element.disabled) return false;
    element.click();
    return true;
  }, selector), selector);
}

async function fill(selector, value) {
  await inPage((selector, value) => {
    const target = document.querySelector(selector);
    target.value = value;
    target.dispatchEvent(new Event("input", { bubbles: true }));
    target.dispatchEvent(new Event("change", { bubbles: true }));
  }, selector, value);
}

async function expectText(selector, value) {
  await eventually(() => inPage((selector, value) => {
    const target = document.querySelector(selector);
    return target && target.getClientRects().length && target.textContent.includes(value);
  }, selector, value), `${selector} containing ${value}`);
}

async function expectCount(selector, count) {
  await eventually(() => inPage((selector, count) => document.querySelectorAll(selector).length === count, selector, count),
    `${count} elements matching ${selector}`);
}

async function openLedgerNamed(name) {
  await eventually(() => inPage((name) => {
    const card = [...document.querySelectorAll(".ledger-card")]
      .find((candidate) => candidate.querySelector("h3").textContent === name);
    const button = card?.querySelector("button");
    if (!button || !button.getClientRects().length || button.disabled) return false;
    button.click();
    return true;
  }, name), `open ledger ${name}`);
  await expectText("#ledger-title", name);
}

async function pushBackup(file, payload) {
  const path = join(scratch, file);
  writeFileSync(path, JSON.stringify(payload));
  adb("push", path, `${downloads}/${file}`);
  deviceFiles.add(file);
}

async function addMember(name, balance) {
  await fill("#member-name", name);
  await fill("#member-balance", balance);
  await click("#add-member-form button[type=submit]");
  await expectText("#confirm-member-name", name);
  await click("#add-member-confirm-submit-button");
  await expectText("#member-list", name);
}

async function showData() {
  if (!await inPage(() => Boolean(document.querySelector("#data-menu-button").getClientRects().length))) {
    await click(".actions-menu summary");
  }
  await click("#data-menu-button");
}

function uiNodes() {
  adb("shell", "uiautomator", "dump", "--compressed", pickerDump);
  return [...adb("shell", "cat", pickerDump).matchAll(/<node\b([^>]+)>/g)].map((match) =>
    Object.fromEntries([...match[1].matchAll(/([\w-]+)="([^"]*)"/g)].map((attr) => [attr[1], attr[2]])));
}

function tapNode(node) {
  const [left, top, right, bottom] = node.bounds.match(/\d+/g).map(Number);
  adb("shell", "input", "tap", String(Math.round((left + right) / 2)), String(Math.round((top + bottom) / 2)));
}

function hasDocumentsUi(nodes) {
  return nodes.some((node) => /documentsui/.test(node.package || ""));
}

async function pickerTap(predicate, label) {
  const node = await eventually(() => uiNodes().find(predicate), label, 25_000);
  tapNode(node);
}

async function pickerDownloads() {
  const nodes = await eventually(() => {
    const nodes = uiNodes();
    return hasDocumentsUi(nodes) && nodes;
  }, "Android Documents UI", 25_000);
  if (nodes.some((node) => node.text === "Downloads" && node["resource-id"]?.endsWith("/breadcrumb_text"))) {
    return;
  }
  const roots = nodes.find((node) => /Show roots|Open navigation drawer/.test(node["content-desc"] || ""));
  if (roots) tapNode(roots);
  await pickerTap((node) => node.text === "Downloads", "Downloads location");
}

function matchingDownloads(extension) {
  return new Set(adb("shell", "ls", "-1", downloads).split("\n").filter((name) => name.endsWith(extension)));
}

async function saveDocument(button, extension) {
  const existing = matchingDownloads(extension);
  await click(button);
  await pickerDownloads();
  await pickerTap((node) => node["resource-id"] === "android:id/button1", "save document button");
  await expectText("#data-status", extension === ".csv" ? "CSV 流水已导出" : "JSON 备份已保存");
  const file = await eventually(() => [...matchingDownloads(extension)].find((name) => !existing.has(name)),
    `saved ${extension} file`);
  deviceFiles.add(file);
  return { file, content: adb("exec-out", `cat ${shellQuote(`${downloads}/${file}`)}`) };
}

async function importDocument(file) {
  await click("#backup-import-button");
  await click("#backup-import-confirm-button");
  await pickerDownloads();
  await pickerTap((node) => node.text === file || node["content-desc"] === file, file);
}

async function startApp() {
  adb("shell", "am", "start", "-n", `${appId}/.MainActivity`);
  await connectWebView();
  await eventually(() => inPage(() =>
    document.readyState === "complete"
    && !document.querySelector("#app-view").classList.contains("hidden")
    && document.querySelector("#startup-view").classList.contains("hidden")
    && document.querySelector("#page-title").textContent === "账本管理"),
  "ready local ledger WebView");
}

function closeConnection() {
  cdp?.close();
  if (forwardPort) adb("forward", "--remove", `tcp:${forwardPort}`);
  cdp = undefined;
  forwardPort = undefined;
}

async function openWebImport() {
  await click(".actions-menu summary");
  await click("#web-import-menu-button");
  await expectText("#web-import-dialog", "从网页版导入");
}

async function quitWebImport() {
  await eventually(() => inPage(() => !document.querySelector("#web-import-dialog").open),
    "web import dialog closed");
}

async function sendWebLogin() {
  await fill("#web-import-email", "ledger-qa@example.test");
  await fill("#web-import-password", "synthetic-web-import-password");
  await click("#web-import-read-button");
  assert.equal(await inPage(() => document.querySelector("#web-import-password").value), "");
}

async function testWebImport() {
  const date = "2026-12-12T00:00:00.000Z";
  const fixture = {
    format: "tennisledger-supabase",
    version: 1,
    ledgers: [{ id: "1", name: "网页版迁移验收", created_at: date, deleted_at: null }],
    members: [{ id: "1", ledger_id: "1", name: "网页用户", balance: "48.25", created_at: date }],
    transactions: [{
      id: "1", ledger_id: "1", member_id: "1", member_name: "网页用户", amount: "48.25",
      balance_before: "0.00", balance_after: "48.25", note: "初始余额", created_at: date
    }]
  };
  await pushBackup(webImportFile, fixture);

  // Replace only the web-import bridge methods. Confirmation still exercises
  // Android's picker and the real SQLite restore while networking is disabled.
  await inPage(() => {
    const cap = window.Capacitor;
    const nativePromise = cap.nativePromise;
    const trace = { allowLogin: false, delay: false, prepared: null, read: 0, discard: 0, apply: 0, credentialsMatched: false };
    const counts = { ledgers: 1, activeLedgers: 1, deletedLedgers: 0, members: 1, transactions: 1 };
    window.webImportSmokeTrace = trace;
    cap.nativePromise = async function (plugin, method, options) {
      if (plugin === "TennisLedger") {
        switch (method) {
          case "prepareWebImport":
            trace.read += 1;
            trace.credentialsMatched = options.email === "ledger-qa@example.test"
              && options.password === "synthetic-web-import-password";
            if (!trace.allowLogin) throw new Error("测试登录失败");
            if (trace.delay) {
              return new Promise((resolve) => {
                window.finishDelayedWebImport = () => resolve({
                  ...counts, ledgers: 99, activeLedgers: 99
                });
              });
            }
            trace.prepared = options.requestId;
            return counts;
          case "discardWebImport":
            trace.discard += 1;
            if (trace.prepared === options.requestId) trace.prepared = null;
            return {};
          case "applyWebImport":
            trace.apply += 1;
            if (trace.prepared !== options.requestId) throw new Error("测试预览已失效");
            trace.prepared = null;
            return nativePromise.call(this, plugin, "importBackup", {});
        }
      }
      return nativePromise.call(this, plugin, method, options);
    };
  });

  await click("#back-button");
  await expectCount(".ledger-card", 2);
  await openWebImport();
  await click("#web-import-cancel-button");
  await quitWebImport();
  assert.equal(await inPage(() => window.webImportSmokeTrace.read), 0);

  await openWebImport();
  await sendWebLogin();
  await expectText("#web-import-status", "测试登录失败");
  assert.equal(await inPage(() => window.webImportSmokeTrace.credentialsMatched), true);
  assert.equal(await inPage(() => window.webImportSmokeTrace.apply), 0);
  await expectCount(".ledger-card", 2);

  await inPage(() => {
    window.webImportSmokeTrace.allowLogin = true;
    window.webImportSmokeTrace.delay = true;
  });
  await sendWebLogin();
  await expectText("#web-import-read-button", "正在读取");
  const discardsBeforeReadCancel = await inPage(() => window.webImportSmokeTrace.discard);
  adb("shell", "input", "keyevent", "KEYCODE_BACK");
  await quitWebImport();
  assert.equal(await inPage(() => window.webImportSmokeTrace.discard), discardsBeforeReadCancel + 1);
  assert.equal(await inPage(() => window.webImportSmokeTrace.apply), 0);
  await expectCount(".ledger-card", 2);

  await inPage(() => { window.webImportSmokeTrace.delay = false; });
  await openWebImport();
  await sendWebLogin();
  await expectText("#web-import-preview-counts", "1 个可用账本、0 个已删除账本、1 位用户、1 条流水");
  await inPage(() => window.finishDelayedWebImport());
  await expectText("#web-import-preview-counts", "1 个可用账本");
  assert.equal(await inPage(() => document.querySelector("#web-import-preview-counts").textContent.includes("99")), false);
  await expectText("#web-import-preview", "同名");
  assert.equal(await inPage(() => window.webImportSmokeTrace.apply), 0);

  const discardsBeforePreviewCancel = await inPage(() => window.webImportSmokeTrace.discard);
  await click("#web-import-preview-cancel-button");
  await quitWebImport();
  assert.equal(await inPage(() => window.webImportSmokeTrace.discard), discardsBeforePreviewCancel + 1);
  assert.equal(await inPage(() => window.webImportSmokeTrace.prepared), null);
  await expectCount(".ledger-card", 2);

  await openWebImport();
  await sendWebLogin();
  await expectText("#web-import-preview-counts", "1 个可用账本、0 个已删除账本、1 位用户、1 条流水");
  await click("#web-import-apply-button");
  await pickerDownloads();
  await pickerTap((node) => node.text === webImportFile || node["content-desc"] === webImportFile, webImportFile);
  await quitWebImport();
  assert.equal(await inPage(() => window.webImportSmokeTrace.apply), 1);
  await expectCount(".ledger-card", 3);
  await openLedgerNamed("网页版迁移验收");
  await expectText("#member-list", "网页用户");
  await expectText("#total-balance", "¥48.25");
  await expectCount("#transaction-list tr", 1);
  await click("#back-button");
  await openWebImport();
  await sendWebLogin();
  await click("#web-import-apply-button");
  await pickerDownloads();
  await pickerTap((node) => node.text === webImportFile || node["content-desc"] === webImportFile, webImportFile);
  await expectText("#web-import-status", "网页版迁移验收");
  await expectText("#web-import-status", "同名");
  await expectCount(".ledger-card", 3);
  await click("#web-import-cancel-button");
  await openLedgerNamed("网页版迁移验收");
  await expectText("#total-balance", "¥48.25");
  await expectCount("#transaction-list tr", 1);
  console.log("PASS web import UI with simulated authentication, cancellation, stale-response protection, append and duplicate rejection using SQLite");
}

async function testLedgerDisplayAndRetry() {
  await click("#back-button");
  await fill("#ledger-name", "窄屏验收");
  await click("#create-ledger-form button[type=submit]");
  await openLedgerNamed("窄屏验收");
  await addMember("W".repeat(60), "0.10");
  assert(await inPage(() => {
    const row = document.querySelector("#member-list .member-row");
    const button = row.querySelector("button");
    const bounds = row.getBoundingClientRect();
    return row.scrollWidth <= row.clientWidth + 1
      && bounds.right <= visualViewport.width + 1
      && button.getBoundingClientRect().right <= visualViewport.width + 1;
  }), "long member name fits the card and adjustment button stays on screen");

  const note = `${"备注".repeat(96)}完整结尾`;
  await click("#member-list button");
  await fill("#adjust-direction", "add");
  await fill("#adjust-amount", "0.20");
  await fill("#adjust-note", note);
  await click("#adjust-submit-button");
  await expectText("#total-balance", "¥0.30");
  const latestNoteButton = "#transaction-list tr:first-child .transaction-note-button";
  await click(latestNoteButton);
  await expectText("#transaction-note-text", note);
  adb("shell", "input", "keyevent", "KEYCODE_BACK");
  await eventually(() => inPage(() => !document.querySelector("#transaction-note-dialog").open), "full note closed");

  await inPage(() => {
    const cap = window.Capacitor;
    const invoke = cap.nativePromise;
    cap.nativePromise = function (plugin, method, ...rest) {
      if (plugin === "TennisLedger" && method === "listLedgers") {
        cap.nativePromise = invoke;
        return Promise.reject(new Error("模拟单次列表读取失败"));
      }
      return invoke.call(this, plugin, method, ...rest);
    };
  });
  await click("#back-button");
  await expectText("#ledger-list-retry-button", "重试");
  await wait(3500);
  await expectText("#ledger-list-retry-button", "重试");
  await click("#ledger-list-retry-button");
  await expectText("#ledger-list", "窄屏验收");
  console.log("PASS long names fit mobile layout, full notes can be read, and list read errors have a persistent retry");
}

async function testBackupRegressions() {
  const createdAt = "2026-12-12T00:00:00.000000000Z";
  const ledgerId = Number.MAX_SAFE_INTEGER;
  const memberId = Number.MAX_SAFE_INTEGER;
  const name = "带换行\r\n的备份账本";
  const memberName = "带换行\r\n的成员";
  const payload = {
    format: "tennisledger-local",
    version: 1,
    ledgers: [{ id: ledgerId, name, created_at: createdAt, deleted_at: null }],
    members: [{ id: memberId, ledger_id: ledgerId, name: memberName, balance_cents: 125, created_at: createdAt }],
    transactions: [{
      id: Number.MAX_SAFE_INTEGER, ledger_id: ledgerId, member_id: memberId,
      member_name: memberName, amount_cents: 125, balance_before_cents: 0,
      balance_after_cents: 125, note: "初始余额", created_at: createdAt
    }]
  };

  async function restoreFixture(file, fixture) {
    await pushBackup(file, fixture);
    await showData();
    await importDocument(file);
  }

  const otherNames = await inPage(() => [...document.querySelectorAll(".ledger-card h3")].map((item) => item.textContent));
  await restoreFixture("tennisledger-qa-backup-boundary.json", payload);
  await openLedgerNamed(name);
  await expectText("#total-balance", "¥1.25");
  await expectText(".member-name", memberName);
  await click(".danger-zone summary");
  await click("#delete-member-button");
  const selection = await inPage(() => document.querySelector("#delete-member-select option:nth-child(2)").value);
  await fill("#delete-member-select", selection);
  await fill("#delete-member-confirm-name", memberName.replace(/\r\n/g, "\n"));
  await click("#delete-member-submit-button");
  await expectText("#total-balance", "¥0.00");
  await expectCount("#transaction-list tr", 1);
  await addMember("新成员", "0.01");
  await expectCount("#transaction-list tr", 2);
  await click("#delete-ledger-button");
  await fill("#delete-confirm-name", name.replace(/\r\n/g, "\n"));
  await click("#delete-submit-button");
  await expectCount(".ledger-card", otherNames.length);
  await fill("#ledger-name", "极端编号后仍可新建");
  await click("#create-ledger-form button[type=submit]");
  await expectText("#ledger-list", "极端编号后仍可新建");
  await expectCount(".ledger-card", otherNames.length + 1);

  await restoreFixture("tennisledger-qa-backup-archive.json", {
    ...payload,
    ledgers: [{ ...payload.ledgers[0], deleted_at: createdAt }]
  });
  await expectText("#data-status", "同名");
  await click("#data-close-button");
  await expectCount(".ledger-card", otherNames.length + 1);

  await restoreFixture("tennisledger-qa-backup-archive-unique.json", {
    ...payload,
    ledgers: [{ ...payload.ledgers[0], name: "未曾导入的已删除账本", deleted_at: createdAt }]
  });
  await expectText("#toast", "0 个可用账本、1 个已删除账本");
  await expectCount(".ledger-card", otherNames.length + 1);
  console.log("PASS upper-bound import accepts new writes, multiline member and ledger deletion work, and archive-only counts are explicit");
}

async function run() {
  assert.match(adb("shell", "getprop", "ro.kernel.qemu"), /^1$/, "Use a disposable emulator");
  emulatorVerified = true;
  assert.match(adb("install", "-r", apk), /Success/);
  assert.match(adb("shell", "pm", "clear", appId), /Success/);
  if (adb("shell", "settings", "get", "global", "airplane_mode_on") !== "1") {
    adb("shell", "cmd", "connectivity", "airplane-mode", "enable");
  }
  if (!adb("shell", "cmd", "wifi", "status").includes("Wifi is disabled")) {
    adb("shell", "svc", "wifi", "disable");
  }
  assert.equal(adb("shell", "settings", "get", "global", "airplane_mode_on"), "1");
  await startApp();
  await expectText("#ledger-empty", "还没有账本");
  await expectCount("#login-view, #logout-button, #copy-share-link-button", 0);
  assert.equal(await inPage(() => document.querySelector("#web-import-dialog").open), false);
  assert.deepEqual(await inPage(() => performance.getEntriesByType("resource").filter((entry) =>
    new URL(entry.name).origin !== location.origin).map((entry) => entry.name)), []);

  await fill("#ledger-name", "离线网球验收");
  await click("#create-ledger-form button[type=submit]");
  await expectText(".ledger-card", "离线网球验收");
  await click(".ledger-card button");
  await expectText("#total-balance", "¥0.00");
  await addMember("Alice", "0.10");
  await addMember("Bob", "0.50");
  await expectText("#total-balance", "¥0.60");
  await expectCount("#transaction-list tr", 2);

  await click("#member-list .member-row:nth-child(2) button");
  await fill("#adjust-amount", "0.11");
  assert.equal(await inPage(() => document.querySelector("#adjust-submit-button").disabled), true);
  await fill("#adjust-direction", "add");
  await fill("#adjust-amount", "0.20");
  await fill("#adjust-note", '球场, "找零"');
  await expectText("#adjust-next-balance", "¥0.30");
  await click("#adjust-submit-button");
  await expectText("#total-balance", "¥0.80");
  await expectText("#transaction-list tr:first-child", '球场, "找零"');
  await expectCount("#transaction-list tr", 3);

  await click("#member-list .member-row:nth-child(2) button");
  await fill("#adjust-amount", "0.30");
  await click("#adjust-submit-button");
  await expectText("#total-balance", "¥0.50");
  await expectCount("#transaction-list tr", 4);
  await click("#copy-summary-button");
  await expectText("#toast", "已复制");

  await click(".actions-menu summary");
  await click("#rename-ledger-button");
  await fill("#rename-ledger-name", "离线验收已改名");
  await click("#rename-ledger-submit-button");
  await expectText("#ledger-title", "离线验收已改名");
  await click(".danger-zone summary");
  await click("#delete-member-button");
  const memberValue = await inPage(() => [...document.querySelectorAll("#delete-member-select option")]
    .find((option) => option.textContent.includes("Bob")).value);
  await fill("#delete-member-select", memberValue);
  await fill("#delete-member-confirm-name", "Bob");
  await click("#delete-member-submit-button");
  await expectCount("#member-list .member-row", 1);
  await expectCount("#transaction-list tr", 4);
  await expectText("#total-balance", "¥0.00");
  console.log("PASS offline ledger CRUD, exact cents, rejected overdraft, copy, member audit history");

  closeConnection();
  adb("shell", "am", "force-stop", appId);
  await startApp();
  await expectText(".ledger-card", "离线验收已改名");
  await click(".ledger-card button");
  await expectText("#member-list", "Alice");
  await expectCount("#transaction-list tr", 4);
  adb("shell", "input", "keyevent", "KEYCODE_BACK");
  await expectText("#page-title", "账本管理");
  await click(".ledger-card button");
  await expectText("#member-list", "Alice");
  console.log("PASS reopen while offline persists ledger state and Android Back returns to the list");

  await showData();
  const csv = await saveDocument("#transactions-export-button", ".csv");
  assert.match(csv.content, /Alice/);
  assert.match(csv.content, /Bob/);
  assert.match(csv.content, /"球场, ""找零"""/);
  const backup = await saveDocument("#backup-export-button", ".json");
  const snapshot = JSON.parse(backup.content);
  assert.equal(snapshot.format, "tennisledger-local");
  assert.equal(snapshot.version, 1);
  assert.equal(snapshot.ledgers[0].name, "离线验收已改名");
  assert.equal(snapshot.members.length, 1);
  assert.equal(snapshot.members[0].balance_cents, 0);
  assert.deepEqual(snapshot.transactions.map((row) => row.amount_cents).sort((a, b) => a - b), [-30, 10, 20, 50]);
  assert.match(backup.content, /Alice/);
  assert.match(backup.content, /Bob/);
  await click("#backup-import-button");
  await click("#backup-import-confirm-button");
  await eventually(() => hasDocumentsUi(uiNodes()), "Android import picker");
  adb("shell", "input", "keyevent", "KEYCODE_BACK");
  await click("#backup-import-cancel-button");
  await click("#data-close-button");
  await expectCount("#transaction-list tr", 4);

  const mixedBackup = "tennisledger-qa-mixed-conflict.json";
  await pushBackup(mixedBackup, {
    ...snapshot,
    ledgers: [{ ...snapshot.ledgers[0], id: snapshot.ledgers[0].id + 2, name: "同批次的新账本" }, ...snapshot.ledgers]
  });
  await showData();
  await importDocument(mixedBackup);
  await expectText("#data-status", "离线验收已改名");
  await expectText("#data-status", "同名");
  await click("#data-close-button");
  await expectText("#ledger-title", "离线验收已改名");
  await expectCount("#transaction-list tr", 4);
  assert.deepEqual(await inPage(async () => {
    const { ledgers } = await window.Capacitor.Plugins.TennisLedger.listLedgers();
    return ledgers.map(({ name }) => name);
  }), ["离线验收已改名"]);

  const distinctBackup = "tennisledger-qa-distinct.json";
  await pushBackup(distinctBackup, {
    ...snapshot,
    ledgers: [{ ...snapshot.ledgers[0], name: "离线备份已导入" }]
  });
  await showData();
  await importDocument(distinctBackup);
  await expectCount(".ledger-card", 2);
  await openLedgerNamed("离线验收已改名");
  if (!await inPage(() => document.querySelector(".danger-zone").open)) {
    await click(".danger-zone summary");
  }
  await click("#delete-ledger-button");
  await fill("#delete-confirm-name", "离线验收已改名");
  await click("#delete-submit-button");
  await expectCount(".ledger-card", 1);
  await openLedgerNamed("离线备份已导入");
  await expectText("#member-list", "Alice");
  await expectCount("#transaction-list tr", 4);
  console.log("PASS native CSV and JSON export, ledger deletion, whole-batch duplicate rejection and non-overwriting append");

  const badPath = join(scratch, malformedFile);
  writeFileSync(badPath, JSON.stringify({ ...snapshot, version: -1 }));
  adb("push", badPath, `${downloads}/${malformedFile}`);
  deviceFiles.add(malformedFile);
  await showData();
  await importDocument(malformedFile);
  await eventually(() => inPage(() => {
    const dialog = document.querySelector("#data-dialog");
    return dialog.open && [...dialog.querySelectorAll("[role=alert], [role=status]")]
      .some((element) => element.getClientRects().length && element.textContent.trim());
  }), "visible backup validation message");
  await click("#data-close-button");
  await expectText("#member-list", "Alice");
  await expectCount("#transaction-list tr", 4);
  console.log("PASS invalid backup leaves ledger and history intact");

  const race = await inPage(async () => {
    const db = window.Capacitor.Plugins.TennisLedger;
    const { ledger } = await db.createLedger({ name: "并发验收" });
    const ledgerId = ledger.id;
    const { memberId } = await db.addMember({ ledgerId, name: "Charlie", initialCents: 100 });
    const request = { ledgerId, memberId, amountCents: -80, note: "并发扣减" };
    const attempts = await Promise.allSettled([db.adjustBalance(request), db.adjustBalance(request)]);
    const { members } = await db.listMembers({ ledgerId });
    const { transactions } = await db.listTransactions({ ledgerId });
    for (let index = 0; index < 100; index += 1) {
      await db.adjustBalance({ ledgerId, memberId, amountCents: 1, note: "分页测试" });
    }
    return { attempts: attempts.map((attempt) => attempt.status).sort(), members, transactions };
  });
  assert.deepEqual(race.attempts, ["fulfilled", "rejected"]);
  assert.equal(race.members[0].balance_cents, 20);
  assert.equal(race.transactions.length, 2);
  assert.equal(race.transactions[0].balance_before_cents, 100);
  assert.equal(race.transactions[0].balance_after_cents, 20);
  await click("#back-button");
  await openLedgerNamed("并发验收");
  await expectText("#total-balance", "¥1.20");
  await expectCount("#transaction-list tr", 100);
  await click("#load-more-transactions-button");
  await expectCount("#transaction-list tr", 102);
  console.log("PASS concurrent overdraft rolls back and transaction pagination has no gaps");

  await testWebImport();
  await testLedgerDisplayAndRetry();
  await testBackupRegressions();
}

try {
  await run();
} finally {
  closeConnection();
  if (emulatorVerified) {
    for (const file of deviceFiles) adb("shell", `rm -f ${shellQuote(`${downloads}/${file}`)}`);
    adb("shell", "rm", "-f", pickerDump);
  }
  rmSync(scratch, { recursive: true, force: true });
}
