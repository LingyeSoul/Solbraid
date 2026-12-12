import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import {execFile} from "node:child_process";
import {fileURLToPath} from "node:url";
import {promisify} from "node:util";
import {PluginKernel, startPluginControlServer} from "../runtime/plugin-kernel.mjs";
import {callHostControl} from "../runtime/solbraid-ctl-client.mjs";

const execFileAsync = promisify(execFile);
const here = path.dirname(fileURLToPath(import.meta.url));
const cliPath = path.join(here, "..", "runtime", "solbraid-cli.mjs");
const tinyPngB64 = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNkYAAAAAYAAjCB0C8AAAAASUVORK5CYII=";
const root = fs.mkdtempSync(path.join(os.tmpdir(), "browser-ctl-"));
const runDir = path.join(root, ".galiais", "run");
fs.mkdirSync(runDir, {recursive: true, mode: 0o700});
const sockPath = path.join(runDir, "plugin-ctl.sock");
const tokenFile = path.join(runDir, "plugin-ctl.token");
const seen = [];
const kernel = new PluginKernel({home: root});
await kernel.boot();
const srv = await startPluginControlServer(kernel, {
  socketPath: sockPath,
  tokenFile,
  onBrowserUse: async (action, params) => {
    seen.push({action, params});
    if (action === "screenshot") {
      return {width: 1, height: 1, _mcpImageBase64: tinyPngB64, _mcpMimeType: "image/png"};
    }
    return {ok: true, action, sessionId: params.sessionId || null};
  },
});
const baseEnv = {
  ...process.env,
  HOME: root,
  SOLBRAID_PLUGIN_CTL_SOCKET: sockPath,
  SOLBRAID_PLUGIN_CTL_TOKEN_FILE: tokenFile,
};
delete baseEnv.SOLBRAID_REMOTE_SESSION;
delete baseEnv.SOLBRAID_SESSION_ID;
delete baseEnv.SOLBRAID_DELEGATE_DISABLED;
try {
  const status = await callHostControl("browserStatus", {}, {env: baseEnv});
  assert.equal(status.ok, true);
  assert.equal(seen.at(-1).action, "status");

  const open = await callHostControl("browserOpen", {url: "https://example.test"}, {env: baseEnv, sessionId: "session-frame"});
  assert.equal(open.ok, true);
  assert.equal(seen.at(-1).action, "open");
  assert.equal(seen.at(-1).params.sessionId, "session-frame", "top-level sessionId must merge into params");

  const viaEnv = await callHostControl("browserSnapshot", {}, {env: {...baseEnv, SOLBRAID_SESSION_ID: "session-env"}});
  assert.equal(viaEnv.ok, true);
  assert.equal(seen.at(-1).params.sessionId, "session-env", "env SOLBRAID_SESSION_ID must be sent in socket frame");

  await callHostControl("browserRead", {sessionId: "nested"}, {env: baseEnv, sessionId: "top-level"});
  assert.equal(seen.at(-1).params.sessionId, "nested", "explicit params sessionId must win");

  const ask = await callHostControl("browserAskUser", {reason: "login"}, {env: baseEnv});
  assert.equal(ask.ok, true);

  const shot = await callHostControl("browserScreenshot", {}, {env: baseEnv, stripInlineImage: true});
  assert.equal(shot.ok, true);
  assert.ok(path.basename(shot.data.imagePath).startsWith("browser-"), "browser screenshot artifact must use browser prefix");
  assert.equal(shot.data._mcpImageBase64, undefined);

  const cliShot = await execFileAsync(process.execPath, [cliPath, "browser", "screenshot"], {env: baseEnv});
  const cliShotData = JSON.parse(cliShot.stdout);
  assert.ok(path.basename(cliShotData.imagePath).startsWith("browser-"), "CLI browser screenshot must use browser prefix");

  const cliOpen = await execFileAsync(process.execPath, [
    cliPath,
    "browser",
    "open",
    "--json",
    JSON.stringify({url: "https://example.test", sessionId: "cli-session"}),
  ], {env: baseEnv});
  assert.equal(JSON.parse(cliOpen.stdout).ok, true);
  assert.equal(seen.at(-1).action, "open");
  assert.equal(seen.at(-1).params.sessionId, "cli-session");

  const cliEnvSession = await execFileAsync(process.execPath, [cliPath, "browser", "logs"], {
    env: {...baseEnv, SOLBRAID_SESSION_ID: "cli-env-session"},
  });
  assert.equal(JSON.parse(cliEnvSession.stdout).ok, true);
  assert.equal(seen.at(-1).action, "logs");
  assert.equal(seen.at(-1).params.sessionId, "cli-env-session");

  await srv.close();
  const bareSock = path.join(runDir, "plugin-ctl-bare.sock");
  const bareToken = path.join(runDir, "plugin-ctl-bare.token");
  const bare = await startPluginControlServer(kernel, {socketPath: bareSock, tokenFile: bareToken});
  try {
    const missing = await callHostControl("browserStatus", {}, {
      env: {...baseEnv, SOLBRAID_PLUGIN_CTL_SOCKET: bareSock, SOLBRAID_PLUGIN_CTL_TOKEN_FILE: bareToken},
    });
    assert.equal(missing.ok, false);
    assert.ok(String(missing.error).includes("Browser Use"), "missing onBrowserUse must throw a clear error");
  } finally {
    await bare.close();
  }
  console.log("BROWSER_RUNTIME_TESTS_PASSED");
} finally {
  try { await srv.close(); } catch {}
  await kernel.dispose();
  fs.rmSync(root, {recursive: true, force: true});
}
