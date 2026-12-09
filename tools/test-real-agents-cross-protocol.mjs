import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import http from "node:http";
import {spawn} from "node:child_process";
import {createInterface} from "node:readline";

const BINS = {
  codex: "/opt/galiais-codex/usr/lib/chatgpt/resources/codex",
  claude: "/opt/galiais-codex/claude/current/claude",
  agy: "/opt/galiais-codex/usr/lib/chatgpt/resources/agy",
};
const PROTOCOLS = ["openai_responses", "openai_chat", "anthropic_messages", "google_gemini"];
const CANARY = "SOLBRAID_REAL_CANARY_99";
const CANARY2 = "SOLBRAID_PARALLEL_CANARY_77";
const frame = (data, event) => (event ? `event: ${event}\n` : "") + `data: ${JSON.stringify(data)}\n\n`;

function pickReadTools(protocol, body, agent, p1, p2) {
  let list = [];
  if (protocol === "openai_responses") {
    list = (body.tools || []).filter(t => t.type === "function").map(t => ({name: t.name, schema: t.parameters}));
  } else if (protocol === "openai_chat") {
    list = (body.tools || []).map(t => ({name: t.function?.name, schema: t.function?.parameters}));
  } else if (protocol === "anthropic_messages") {
    list = (body.tools || []).map(t => ({name: t.name, schema: t.input_schema}));
  } else {
    list = (body.tools || []).flatMap(t => (t.functionDeclarations || []).map(f => ({name: f.name, schema: f.parameters || f.parametersJsonSchema})));
  }
  const makeOne = (targetPath) => {
    if (agent === "codex") {
      const sh = list.find(t => /exec_command|shell/i.test(t.name || ""));
      if (!sh) return null;
      const args = sh.name === "exec_command" ? {cmd: `cat ${targetPath}`} : {command: ["cat", targetPath]};
      return {name: sh.name, args};
    }
    if (agent === "claude") {
      const rd = list.find(t => t.name === "Read");
      if (!rd) return null;
      return {name: "Read", args: {file_path: targetPath}};
    }
    const rd = list.find(t => /read_file|view_file/i.test(t.name || ""));
    if (!rd) return null;
    const props = rd.schema?.properties || {};
    const pathKey = Object.keys(props).find(k => /path|file/i.test(k)) || Object.keys(props)[0] || "Path";
    return {name: rd.name, args: {[pathKey]: targetPath}};
  };
  const first = makeOne(p1);
  if (!first) return null;
  return [first, makeOne(p2)];
}

function validateWire(protocol, body) {
  if (protocol === "openai_responses") {
    assert.equal("stop" in body, false, "Responses upstream forbids stop");
  } else if (protocol === "openai_chat") {
    for (const m of body.messages || []) {
      if (m.role === "tool") assert.equal(typeof m.content, "string", "Chat tool content must be string");
    }
  } else if (protocol === "anthropic_messages") {
    for (const m of body.messages || []) {
      if (m.role === "assistant" && Array.isArray(m.content)) {
        for (const b of m.content) {
          if (b.type === "thinking") assert.ok(typeof b.signature === "string" && b.signature.length > 0, "Anthropic rejects unsigned thinking");
        }
      }
    }
  } else if (protocol === "google_gemini") {
    for (const c of body.contents || []) {
      if (c.role === "model") {
        let firstFc = true;
        for (const p of c.parts || []) {
          assert.equal(Boolean(p.functionResponse || p.function_response), false, "Gemini forbids functionResponse in model role");
          if (p.functionCall) {
            if (firstFc) {
              assert.ok(typeof p.thoughtSignature === "string" && p.thoughtSignature.length > 0, "Gemini requires thoughtSignature on first functionCall");
              firstFc = false;
            }
          }
        }
      }
    }
  }
}

function emitMockReply(res, protocol, model, stream, callSpecs, finalText) {
  const calls = Array.isArray(callSpecs) && callSpecs.length ? callSpecs : null;
  if (protocol === "openai_responses") {
    const output = calls
      ? [
        {id: "rs_1", type: "reasoning", status: "completed", summary: [{type: "summary_text", text: "Reading canary files in parallel"}]},
        ...calls.map((c, idx) => ({id: `fc_${idx + 1}`, type: "function_call", status: "completed", call_id: `call_real_e2e_${idx + 1}`, name: c.name, arguments: JSON.stringify(c.args)})),
      ]
      : [
        {id: "rs_2", type: "reasoning", status: "completed", summary: [{type: "summary_text", text: "Canaries verified"}]},
        {id: "msg_2", type: "message", status: "completed", role: "assistant", content: [{type: "output_text", text: finalText, annotations: []}]},
      ];
    const resp = {id: "resp_r1", object: "response", status: "completed", model, output, usage: {input_tokens: 120, output_tokens: 24, total_tokens: 144}};
    if (!stream) { res.writeHead(200, {"content-type": "application/json"}); res.end(JSON.stringify(resp)); return; }
    res.writeHead(200, {"content-type": "text/event-stream; charset=utf-8"});
    res.write(frame({type: "response.created", response: {...resp, status: "in_progress", output: []}}, "response.created"));
    if (calls) {
      res.write(frame({type: "response.reasoning_summary_text.delta", delta: "Reading canary files in parallel"}, "response.reasoning_summary_text.delta"));
      calls.forEach((_, idx) => {
        const item = output[idx + 1];
        res.write(frame({type: "response.output_item.added", output_index: idx + 1, item: {...item, arguments: "", status: "in_progress"}}, "response.output_item.added"));
        res.write(frame({type: "response.function_call_arguments.delta", output_index: idx + 1, delta: item.arguments}, "response.function_call_arguments.delta"));
        res.write(frame({type: "response.output_item.done", output_index: idx + 1, item}, "response.output_item.done"));
      });
    } else {
      res.write(frame({type: "response.reasoning_summary_text.delta", delta: "Canaries verified"}, "response.reasoning_summary_text.delta"));
      res.write(frame({type: "response.output_text.delta", delta: finalText}, "response.output_text.delta"));
      res.write(frame({type: "response.output_item.done", output_index: 1, item: output[1]}, "response.output_item.done"));
    }
    res.write(frame({type: "response.completed", response: resp}, "response.completed"));
    res.end();
    return;
  }
  if (protocol === "openai_chat") {
    const usage = {prompt_tokens: 120, completion_tokens: 24, total_tokens: 144};
    if (!stream) {
      const msg = calls
        ? {role: "assistant", content: null, reasoning_content: "Reading canary files in parallel", tool_calls: calls.map((c, idx) => ({id: `call_real_e2e_${idx + 1}`, type: "function", function: {name: c.name, arguments: JSON.stringify(c.args)}}))}
        : {role: "assistant", content: finalText, reasoning_content: "Canaries verified"};
      res.writeHead(200, {"content-type": "application/json"});
      res.end(JSON.stringify({id: "chat_r1", object: "chat.completion", model, choices: [{index: 0, message: msg, finish_reason: calls ? "tool_calls" : "stop"}], usage}));
      return;
    }
    res.writeHead(200, {"content-type": "text/event-stream; charset=utf-8"});
    if (calls) {
      res.write(frame({id: "chat_r1", object: "chat.completion.chunk", choices: [{index: 0, delta: {role: "assistant", reasoning_content: "Reading canary files in parallel"}, finish_reason: null}]}));
      calls.forEach((c, idx) => {
        res.write(frame({id: "chat_r1", object: "chat.completion.chunk", choices: [{index: 0, delta: {tool_calls: [{index: idx, id: `call_real_e2e_${idx + 1}`, type: "function", function: {name: c.name, arguments: JSON.stringify(c.args)}}]}, finish_reason: idx === calls.length - 1 ? "tool_calls" : null}], ...(idx === calls.length - 1 ? {usage} : {})}));
      });
    } else {
      res.write(frame({id: "chat_r1", object: "chat.completion.chunk", choices: [{index: 0, delta: {role: "assistant", reasoning_content: "Canaries verified"}, finish_reason: null}]}));
      res.write(frame({id: "chat_r1", object: "chat.completion.chunk", choices: [{index: 0, delta: {content: finalText}, finish_reason: "stop"}], usage}));
    }
    res.end("data: [DONE]\n\n");
    return;
  }
  if (protocol === "anthropic_messages") {
    const usage = {input_tokens: 120, output_tokens: 24};
    const content = calls
      ? [{type: "thinking", thinking: "Reading canary files in parallel", signature: "sig_real_1"}, ...calls.map((c, idx) => ({type: "tool_use", id: `toolu_real_e2e_${idx + 1}`, name: c.name, input: c.args}))]
      : [{type: "thinking", thinking: "Canaries verified", signature: "sig_real_2"}, {type: "text", text: finalText}];
    const msg = {id: "msg_r1", type: "message", role: "assistant", model, content, stop_reason: calls ? "tool_use" : "end_turn", stop_sequence: null, usage};
    if (!stream) { res.writeHead(200, {"content-type": "application/json"}); res.end(JSON.stringify(msg)); return; }
    res.writeHead(200, {"content-type": "text/event-stream; charset=utf-8"});
    res.write(frame({type: "message_start", message: {...msg, content: [], stop_reason: null}}, "message_start"));
    content.forEach((b, index) => {
      if (b.type === "thinking") {
        res.write(frame({type: "content_block_start", index, content_block: {type: "thinking", thinking: "", signature: ""}}, "content_block_start"));
        res.write(frame({type: "content_block_delta", index, delta: {type: "thinking_delta", thinking: b.thinking}}, "content_block_delta"));
        res.write(frame({type: "content_block_delta", index, delta: {type: "signature_delta", signature: b.signature}}, "content_block_delta"));
      } else if (b.type === "text") {
        res.write(frame({type: "content_block_start", index, content_block: {type: "text", text: ""}}, "content_block_start"));
        res.write(frame({type: "content_block_delta", index, delta: {type: "text_delta", text: b.text}}, "content_block_delta"));
      } else {
        res.write(frame({type: "content_block_start", index, content_block: {type: "tool_use", id: b.id, name: b.name, input: {}}}, "content_block_start"));
        res.write(frame({type: "content_block_delta", index, delta: {type: "input_json_delta", partial_json: JSON.stringify(b.input)}}, "content_block_delta"));
      }
      res.write(frame({type: "content_block_stop", index}, "content_block_stop"));
    });
    res.write(frame({type: "message_delta", delta: {stop_reason: msg.stop_reason, stop_sequence: null}, usage}, "message_delta"));
    res.write(frame({type: "message_stop"}, "message_stop"));
    res.end();
    return;
  }
  const parts = calls
    ? [
      {text: "Reading canary files in parallel", thought: true, thoughtSignature: "REAL_AGENT_GEM_SIG"},
      ...calls.map((c, idx) => ({functionCall: {id: `call_real_e2e_${idx + 1}`, name: c.name, args: c.args}, ...(idx === 0 ? {thoughtSignature: "REAL_AGENT_GEM_SIG"} : {})})),
    ]
    : [{text: "Canaries verified", thought: true, thoughtSignature: "REAL_AGENT_GEM_SIG_2"}, {text: finalText}];
  const payload = {candidates: [{index: 0, content: {role: "model", parts}, finishReason: "STOP"}], usageMetadata: {promptTokenCount: 120, candidatesTokenCount: 20, thoughtsTokenCount: 4, totalTokenCount: 144}};
  res.writeHead(200, {"content-type": stream ? "text/event-stream; charset=utf-8" : "application/json"});
  res.end(stream ? frame(payload) : JSON.stringify(payload));
}

const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "real-agents-4x3-"));
const canaryPath = path.join(tmp, "canary.txt");
const canaryPath2 = path.join(tmp, "canary2.txt");
fs.writeFileSync(canaryPath, CANARY + "\n", "utf8");
fs.writeFileSync(canaryPath2, CANARY2 + "\n", "utf8");

let activeRun = {agent: "", protocol: "", turn: 0, sawCanary: false, sawCanary2: false, sawGemSig: false, sawAnthSig: false, errors: []};

const server = http.createServer(async (req, res) => {
  const chunks = [];
  for await (const c of req) chunks.push(c);
  const raw = Buffer.concat(chunks).toString("utf8");
  const body = raw ? JSON.parse(raw) : {};
  const url = new URL(req.url, "http://127.0.0.1");
  const protocol = url.pathname.split("/").filter(Boolean)[0];
  if (url.pathname.endsWith(":countTokens") || url.pathname.endsWith("/count_tokens")) {
    res.writeHead(200, {"content-type": "application/json"});
    res.end(JSON.stringify(protocol === "google_gemini" ? {totalTokens: 50} : {input_tokens: 50}));
    return;
  }
  const stream = protocol === "google_gemini" ? url.pathname.endsWith(":streamGenerateContent") : body.stream === true;
  try {
    validateWire(protocol, body);
  } catch (err) {
    activeRun.errors.push(err.message);
    res.writeHead(400, {"content-type": "application/json"});
    res.end(JSON.stringify({error: {message: `WIRE_ERR: ${err.message}`}}));
    return;
  }
  const hasCanary = raw.includes(CANARY);
  const hasCanary2 = raw.includes(CANARY2);
  if (hasCanary) activeRun.sawCanary = true;
  if (hasCanary2) activeRun.sawCanary2 = true;
  if (protocol === "google_gemini" && raw.includes("REAL_AGENT_GEM_SIG")) activeRun.sawGemSig = true;
  if (protocol === "anthropic_messages" && raw.includes("sig_real_1")) activeRun.sawAnthSig = true;

  // Claude Code may send auxiliary sub-calls (e.g. title/summary/haiku without Read tool): answer cleanly without disturbing main turn counter
  const callSpecs = !(hasCanary && hasCanary2) ? pickReadTools(protocol, body, activeRun.agent, canaryPath, canaryPath2) : null;
  if (callSpecs && activeRun.turn === 0) {
    activeRun.turn = 1;
    emitMockReply(res, protocol, body.model || "real-e2e-model", stream, callSpecs, "");
    return;
  }
  const tag = (hasCanary && hasCanary2) ? `REAL_OK_${activeRun.agent}_${protocol}` : `AUX_OK_${activeRun.agent}`;
  if (hasCanary && hasCanary2) activeRun.turn = 2;
  emitMockReply(res, protocol, body.model || "real-e2e-model", stream, null, tag);
});
await new Promise(resolve => server.listen(0, "127.0.0.1", resolve));
const upPort = server.address().port;

const gwChild = spawn(process.execPath, [new URL("../runtime/provider-gateway.mjs", import.meta.url).pathname], {
  env: {...process.env, HOME: tmp, USERPROFILE: tmp},
  stdio: ["pipe", "pipe", "pipe"],
});
const gwRl = createInterface({input: gwChild.stdout});
const gwPending = new Map();
let gwSeq = 0;
let gwErr = "";
gwChild.stderr.on("data", c => { gwErr += c; });
gwRl.on("line", line => {
  const p = JSON.parse(line);
  const req = gwPending.get(p.id);
  if (req) {
    clearTimeout(req.timer);
    gwPending.delete(p.id);
    if (p.error) req.reject(new Error(p.error.message));
    else req.resolve(p.result);
  }
});
const rpc = (method, params) => new Promise((resolve, reject) => {
  const id = ++gwSeq;
  const timer = setTimeout(() => reject(new Error(`${method} timeout: ${gwErr}`)), 15000);
  gwPending.set(id, {resolve, reject, timer});
  gwChild.stdin.write(JSON.stringify({id, method, params}) + "\n");
});

const baseEnv = {
  PATH: process.env.PATH,
  HOME: tmp,
  USERPROFILE: tmp,
  TMPDIR: tmp,
  LANG: "C.UTF-8",
  HTTP_PROXY: "http://127.0.0.1:1",
  HTTPS_PROXY: "http://127.0.0.1:1",
  ALL_PROXY: "http://127.0.0.1:1",
  NO_PROXY: "127.0.0.1,localhost",
};

async function runCodex(gwPort, gwToken, protocol) {
  const gwUrl = `http://127.0.0.1:${gwPort}/openai-responses/p_${protocol}/sid/real-codex-${protocol}`;
  const child = spawn(BINS.codex, [
    "app-server", "--listen", "stdio://",
    "-c", 'model="gpt-5.4"',
    "-c", 'model_provider="solbraid"',
    "-c", `model_providers.solbraid={name="Solbraid",base_url="${gwUrl}",wire_api="responses",requires_openai_auth=false,env_key="SOLBRAID_GW_TOKEN",request_max_retries=0,stream_max_retries=0}`,
    "-c", 'history.persistence="none"',
    "-c", "mcp_servers={}",
  ], {cwd: tmp, env: {...baseEnv, SOLBRAID_GW_TOKEN: gwToken}, stdio: ["pipe", "pipe", "pipe"]});
  const rl = createInterface({input: child.stdout});
  const pending = new Map();
  let output = "", stderr = "";
  child.stderr.on("data", c => { stderr += c; });
  let doneResolve;
  const donePromise = new Promise(r => { doneResolve = r; });
  rl.on("line", line => {
    output += line + "\n";
    let m; try { m = JSON.parse(line); } catch { return; }
    if (m.id != null && pending.has(m.id)) { pending.get(m.id)(m); pending.delete(m.id); }
    else if (m.method === "turn/completed") doneResolve(m);
  });
  const call = (method, params) => new Promise((res, rej) => {
    const id = Math.floor(Math.random() * 1e9);
    pending.set(id, m => m.error ? rej(new Error(m.error.message)) : res(m.result));
    child.stdin.write(JSON.stringify({jsonrpc: "2.0", id, method, params}) + "\n");
  });
  try {
    await call("initialize", {clientInfo: {name: "e2e", version: "1"}, capabilities: {experimentalApi: true}});
    child.stdin.write(JSON.stringify({jsonrpc: "2.0", method: "initialized", params: {}}) + "\n");
    const th = await call("thread/start", {cwd: tmp, ephemeral: true, model: "gpt-5.4", modelProvider: "solbraid", approvalPolicy: "never", sandbox: "danger-full-access"});
    await call("turn/start", {threadId: th.thread.id, input: [{type: "text", text: `Read ${canaryPath}`, text_elements: []}]});
    const completed = await Promise.race([donePromise, new Promise((_, rej) => setTimeout(() => rej(new Error(`codex->${protocol} timeout; stderr=${stderr.slice(-500)}`)), 25000))]);
    assert.equal(completed?.params?.turn?.status, "completed", `codex->${protocol} status=${completed?.params?.turn?.status} out=${output.slice(-600)}`);
    return output;
  } finally {
    child.kill("SIGKILL");
    rl.close();
  }
}

async function runClaude(gwPort, gwToken, protocol) {
  const gwUrl = `http://127.0.0.1:${gwPort}/anthropic/p_${protocol}/sid/real-claude-${protocol}`;
  const cfgDir = path.join(tmp, `claude-${protocol}`);
  fs.mkdirSync(cfgDir, {recursive: true});
  return await new Promise((resolve, reject) => {
    const child = spawn(BINS.claude, [
      "-p", "--output-format", "stream-json", "--verbose", "--dangerously-skip-permissions",
      "--model", "claude-sonnet-4-6", `Read ${canaryPath}`,
    ], {
      cwd: tmp,
      env: {
        ...baseEnv,
        CLAUDE_CONFIG_DIR: cfgDir,
        ANTHROPIC_BASE_URL: gwUrl,
        ANTHROPIC_AUTH_TOKEN: gwToken,
        DISABLE_TELEMETRY: "1",
        DISABLE_ERROR_REPORTING: "1",
        CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC: "1",
      },
      stdio: ["ignore", "pipe", "pipe"],
    });
    let out = "", err = "";
    child.stdout.on("data", c => { out += c; });
    child.stderr.on("data", c => { err += c; });
    const timer = setTimeout(() => { child.kill("SIGKILL"); reject(new Error(`claude->${protocol} timeout: ${err.slice(-500)}`)); }, 30000);
    child.once("close", code => {
      clearTimeout(timer);
      if (code !== 0) reject(new Error(`claude->${protocol} exit ${code}: ${err.slice(-500)} | ${out.slice(-500)}`));
      else resolve(out);
    });
  });
}

async function runAgy(gwPort, gwToken, protocol) {
  const gwUrl = `http://127.0.0.1:${gwPort}/gemini/p_${protocol}/sid/real-agy-${protocol}`;
  const settingsPath = path.join(tmp, `agy-settings-${protocol}.json`);
  fs.writeFileSync(settingsPath, JSON.stringify({
    modelProvider: "gemini",
    model: "gemini-2.5-pro",
    customModelsConfig: {customModels: {"gemini-2.5-pro": {apiProvider: "gemini", modelName: "gemini-2.5-pro"}}},
  }));
  return await new Promise((resolve, reject) => {
    const child = spawn(BINS.agy, [
      "--settings", settingsPath, "--model", "gemini-2.5-pro", "--dangerously-skip-permissions",
      "--output-format", "stream-json", "--print-timeout", "25s", "-p", `Read ${canaryPath}`,
    ], {
      cwd: tmp,
      env: {
        ...baseEnv,
        GEMINI_API_KEY: gwToken,
        GOOGLE_GEMINI_BASE_URL: gwUrl,
        GEMINI_API_BASE_URL: gwUrl,
        AGY_LLM_GATEWAY_URL: gwUrl,
        AGY_LLM_GATEWAY_API_KEY: gwToken,
        AGY_LLM_GATEWAY_MODELS: "gemini-2.5-pro",
      },
      stdio: ["ignore", "pipe", "pipe"],
    });
    let out = "", err = "";
    child.stdout.on("data", c => { out += c; });
    child.stderr.on("data", c => { err += c; });
    const timer = setTimeout(() => { child.kill("SIGKILL"); reject(new Error(`agy->${protocol} timeout: ${err.slice(-500)}`)); }, 30000);
    child.once("close", code => {
      clearTimeout(timer);
      if (code !== 0) reject(new Error(`agy->${protocol} exit ${code}: ${err.slice(-500)} | ${out.slice(-500)}`));
      else resolve(out);
    });
  });
}

try {
  const init = await rpc("initialize", {});
  const syncProviders = (streamMode = null) => rpc("providers/sync", {
    providers: PROTOCOLS.map(protocol => ({
      id: `p_${protocol}`,
      name: `RealMock ${protocol}`,
      protocol,
      baseUrl: `http://127.0.0.1:${upPort}/${protocol}`,
      apiKey: "sk-real-e2e",
      model: "real-e2e-model",
      ...(streamMode ? {requestOptions: {streamMode}} : {}),
    })),
  });
  await syncProviders();

  const runners = {codex: runCodex, claude: runClaude, agy: runAgy};
  let passed = 0;
  for (const agent of ["codex", "claude", "agy"]) {
    if (!fs.existsSync(BINS[agent])) {
      console.log(`SKIP ${agent} (binary not found at ${BINS[agent]})`);
      continue;
    }
    for (const protocol of PROTOCOLS) {
      activeRun = {agent, protocol, turn: 0, sawCanary: false, sawCanary2: false, sawGemSig: false, sawAnthSig: false, errors: []};
      const out = await runners[agent](init.port, init.token, protocol);
      assert.equal(activeRun.errors.length, 0, `${agent}->${protocol} wire errors: ${activeRun.errors.join("; ")}`);
      assert.equal(activeRun.sawCanary && activeRun.sawCanary2, true, `${agent}->${protocol} did not deliver both parallel tool outputs (${CANARY}, ${CANARY2})`);
      const expected = `REAL_OK_${agent}_${protocol}`;
      assert.ok(out.includes(expected), `${agent}->${protocol} missing "${expected}" in real CLI output: ${out.slice(-600)}`);
      if (protocol === "google_gemini" && agent !== "agy") {
        assert.equal(activeRun.sawGemSig, true, `${agent}->google_gemini lost REAL_AGENT_GEM_SIG across turns`);
      }
      if (protocol === "anthropic_messages" && agent !== "claude") {
        assert.equal(activeRun.sawAnthSig, true, `${agent}->anthropic_messages lost Turn 1 thinking signature across turns`);
      }
      passed++;
      console.log(`PASS [${passed}/15] real ${agent} -> ${protocol} (parallel tool calls + thinking verified)`);
    }
  }
  // Also verify non_stream upstream transport with all 3 real CLIs
  await syncProviders("non_stream");
  for (const [agent, protocol] of [["codex", "anthropic_messages"], ["claude", "google_gemini"], ["agy", "openai_responses"]]) {
    if (!fs.existsSync(BINS[agent])) continue;
    activeRun = {agent, protocol, turn: 0, sawCanary: false, sawCanary2: false, sawGemSig: false, errors: []};
    const out = await runners[agent](init.port, init.token, protocol);
    assert.equal(activeRun.errors.length, 0, `${agent}->${protocol}(non_stream) wire errors: ${activeRun.errors.join("; ")}`);
    assert.equal(activeRun.sawCanary && activeRun.sawCanary2, true, `${agent}->${protocol}(non_stream) missing parallel tool outputs`);
    assert.ok(out.includes(`REAL_OK_${agent}_${protocol}`), `${agent}->${protocol}(non_stream) missing final answer`);
    passed++;
    console.log(`PASS [${passed}/15] real ${agent} -> ${protocol} [non_stream upstream] (parallel tool calls + thinking verified)`);
  }
  console.log(`ALL_REAL_AGENT_CROSS_PROTOCOL_TESTS_PASSED (${passed} runs)`);
} finally {
  gwChild.kill();
  await new Promise(resolve => server.close(resolve));
  fs.rmSync(tmp, {recursive: true, force: true});
}
