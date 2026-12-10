// Solbraid 网页工具 MCP 服务器：把宿主侧 web_search / web_fetch 暴露给
// 只能通过 stdio MCP 接入的外部 Agent（Pi 的原生 mcp.json 等）。
// 配置由父进程通过 SOLBRAID_WEB_SEARCH_CONFIG 传入（JSON：api / url / key），
// 密钥只留在本进程与 0600 的 MCP 配置文件里，不进入模型上下文。
import path from "node:path";
import {fileURLToPath} from "node:url";
import {
  createWebSearchMcpHandler,
  normalizeWebSearchConfig,
  webSearchConfigured,
} from "./web-search-proxy.mjs";

const CONFIG_ENV = "SOLBRAID_WEB_SEARCH_CONFIG";

function readSearchConfig() {
  const raw = process.env[CONFIG_ENV];
  if (!raw) return {config: normalizeWebSearchConfig({}), error: "尚未配置网页搜索 API（设置 › 模型 › 网页搜索）"};
  try {
    const config = normalizeWebSearchConfig(JSON.parse(raw));
    if (!webSearchConfigured(config)) return {config, error: "尚未配置网页搜索 API Key（设置 › 模型 › 网页搜索）"};
    return {config, error: ""};
  } catch (error) {
    return {config: normalizeWebSearchConfig({}), error: `网页搜索配置无效：${error?.message || error}`};
  }
}

const {config, error} = readSearchConfig();
const handler = createWebSearchMcpHandler(config, error);

/** Pi 会按 MCP 协议探测服务能力；空的资源/提示列表比 -32601 更兼容。 */
async function handleMessage(message) {
  if (message && typeof message === "object" && message.id !== undefined) {
    const id = message.id;
    if (message.method === "resources/list") return {jsonrpc: "2.0", id, result: {resources: []}};
    if (message.method === "resources/templates/list") return {jsonrpc: "2.0", id, result: {resourceTemplates: []}};
    if (message.method === "prompts/list") return {jsonrpc: "2.0", id, result: {prompts: []}};
    if (message.method === "logging/setLevel") return {jsonrpc: "2.0", id, result: {}};
  }
  return await handler(message);
}

const isDirectMain = process.argv[1] && path.resolve(process.argv[1]) === path.resolve(fileURLToPath(import.meta.url));
if (isDirectMain) {
  process.stdout.on("error", err => {
    if (err?.code === "EPIPE" || err?.code === "ERR_STREAM_DESTROYED") process.exit(0);
  });
  const send = packet => {
    if (packet && !process.stdout.destroyed) process.stdout.write(JSON.stringify(packet) + "\n");
  };
  let input = "";
  let inFlight = 0;
  let stdinEnded = false;
  const maybeExit = () => { if (stdinEnded && inFlight === 0) process.exit(0); };

  process.stdin.setEncoding("utf8");
  process.stdin.on("data", chunk => {
    input += chunk;
    if (input.length > 8 * 1024 * 1024) process.exit(1);
    let end;
    while ((end = input.indexOf("\n")) >= 0) {
      const line = input.slice(0, end).trim();
      input = input.slice(end + 1);
      if (!line) continue;
      let message;
      try { message = JSON.parse(line); } catch { continue; }
      inFlight += 1;
      void handleMessage(message).then(send).finally(() => {
        inFlight -= 1;
        maybeExit();
      });
    }
  });
  process.stdin.once("end", () => {
    stdinEnded = true;
    maybeExit();
  });
  for (const signal of ["SIGTERM", "SIGINT"]) {
    process.once(signal, () => process.exit(0));
  }
}
