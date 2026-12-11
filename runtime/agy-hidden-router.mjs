import fs from "node:fs";
import path from "node:path";
import os from "node:os";
import http from "node:http";
import https from "node:https";
import {extractAntigravityTier} from "./account-pool.mjs";

export const AGY_HIDDEN_PLUGIN_ID = "solbraid.plugin.agy-hidden-router";

export const AGY_HIDDEN_OFFICIAL_MODELS = [
  {
    id: "gemini-4-argon",
    placeholderId: "MODEL_PLACEHOLDER_M29",
    name: "Gemini 4 Argon (Hidden Official)",
    family: "gemini",
    contextWindow: 1048576,
    maxOutputTokens: 65536,
    supportsThinking: true,
    defaultThinkingLevel: "high",
    badge: "Argon M29",
  },
  {
    id: "gemini-4-hydrogen",
    placeholderId: "MODEL_PLACEHOLDER_M36",
    name: "Gemini 4 Hydrogen Tiered (Hidden Official)",
    family: "gemini",
    contextWindow: 1048576,
    maxOutputTokens: 65536,
    supportsThinking: true,
    defaultThinkingLevel: "high",
    badge: "Hydrogen M36",
  },
  {
    id: "gemini-4-carbon",
    placeholderId: "MODEL_PLACEHOLDER_M37",
    name: "Gemini 4 Carbon (Hidden Official)",
    family: "gemini",
    contextWindow: 1048576,
    maxOutputTokens: 65536,
    supportsThinking: true,
    defaultThinkingLevel: "high",
    badge: "Carbon M37",
  },
  {
    id: "gemini-4-neon",
    placeholderId: "MODEL_PLACEHOLDER_M26",
    name: "Gemini 4 Neon (Hidden Official)",
    family: "gemini",
    contextWindow: 1048576,
    maxOutputTokens: 65536,
    supportsThinking: true,
    defaultThinkingLevel: "high",
    badge: "Neon M26",
  },
  {
    id: "claude-opus-5-5-thinking",
    placeholderId: "MODEL_PLACEHOLDER_M47",
    name: "Claude Opus 5.5 Thinking (Hidden Official)",
    family: "claude",
    contextWindow: 200000,
    maxOutputTokens: 64000,
    supportsThinking: true,
    defaultThinkingBudget: 32768,
    badge: "Opus M47",
  },
  {
    id: "claude-sonnet-5-5-thinking",
    placeholderId: "MODEL_PLACEHOLDER_M35",
    name: "Claude Sonnet 5.5 Thinking (Hidden Official)",
    family: "claude",
    contextWindow: 200000,
    maxOutputTokens: 64000,
    supportsThinking: true,
    defaultThinkingBudget: 24576,
    badge: "Sonnet M35",
  },
  {
    id: "gpt-oss-120b-medium",
    placeholderId: "MODEL_OPENAI_GPT_OSS_120B_MEDIUM",
    name: "GPT-OSS 120B Medium (Hidden Official)",
    family: "openai",
    contextWindow: 128000,
    maxOutputTokens: 32768,
    supportsThinking: true,
    badge: "GPT-OSS 120B",
  },
];

const SLUG_TO_HIDDEN = new Map();
for (const m of AGY_HIDDEN_OFFICIAL_MODELS) {
  SLUG_TO_HIDDEN.set(m.id.toLowerCase(), m);
  SLUG_TO_HIDDEN.set(m.placeholderId.toLowerCase(), m);
}

export function resolveHiddenModelSpec(modelOrSlug) {
  if (!modelOrSlug) return null;
  const key = String(modelOrSlug).trim().toLowerCase();
  return SLUG_TO_HIDDEN.get(key) || null;
}

export class AgyHiddenModelRouter {
  constructor({dataDir, home, onRouteRecord, onTierDetected} = {}) {
    this.home = home || process.env.HOME || os.homedir();
    this.dataDir = dataDir || path.join(this.home, ".solbraid");
    this.configPath = path.join(this.dataDir, "agy-hidden-router.json");
    this.onRouteRecord = typeof onRouteRecord === "function" ? onRouteRecord : null;
    this.onTierDetected = typeof onTierDetected === "function" ? onTierDetected : null;
    this.server = null;
    this.listeningPort = null;
    this.routeLedger = [];
    this.lastDetectedTier = null;
    this.lastOfficialModelIds = [];
    this.upstreamAgent = new https.Agent({
      keepAlive: true,
      keepAliveMsecs: 30000,
      maxSockets: 16,
      timeout: 600000,
    });
    this.upstreamHttpAgent = new http.Agent({
      keepAlive: true,
      keepAliveMsecs: 30000,
      maxSockets: 16,
      timeout: 600000,
    });
  }

  getConfig() {
    const defaults = {
      enabled: true,
      port: 18317,
      upstream: "https://daily-cloudcode-pa.googleapis.com",
      overrideAllModelsTo: "",
      customMappings: {},
      injectCatalog: true,
      sseHeartbeatMs: 15000,
    };
    if (!fs.existsSync(this.configPath)) return {
      ...defaults,
      hiddenModels: AGY_HIDDEN_OFFICIAL_MODELS,
      running: Boolean(this.server && this.listeningPort),
      endpoint: this.getEndpointUrl(),
    };
    try {
      const saved = JSON.parse(fs.readFileSync(this.configPath, "utf8"));
      return {
        ...defaults,
        ...saved,
        hiddenModels: AGY_HIDDEN_OFFICIAL_MODELS,
        running: Boolean(this.server && this.listeningPort),
        endpoint: this.getEndpointUrl(),
      };
    } catch {
      return {
        ...defaults,
        hiddenModels: AGY_HIDDEN_OFFICIAL_MODELS,
        running: Boolean(this.server && this.listeningPort),
        endpoint: this.getEndpointUrl(),
      };
    }
  }

  updateConfig(patch = {}) {
    const cur = this.getConfig();
    const next = {
      enabled: patch.enabled !== undefined ? Boolean(patch.enabled) : cur.enabled,
      port: Number(patch.port) > 0 ? Number(patch.port) : cur.port,
      upstream: patch.upstream ? String(patch.upstream).trim() : cur.upstream,
      overrideAllModelsTo:
        patch.overrideAllModelsTo !== undefined
          ? String(patch.overrideAllModelsTo || "").trim()
          : cur.overrideAllModelsTo,
      customMappings:
        patch.customMappings && typeof patch.customMappings === "object"
          ? {...cur.customMappings, ...patch.customMappings}
          : cur.customMappings,
      injectCatalog:
        patch.injectCatalog !== undefined ? Boolean(patch.injectCatalog) : cur.injectCatalog,
      sseHeartbeatMs:
        Number(patch.sseHeartbeatMs) >= 5000 ? Number(patch.sseHeartbeatMs) : cur.sseHeartbeatMs,
    };
    fs.mkdirSync(this.dataDir, {recursive: true, mode: 0o700});
    fs.writeFileSync(this.configPath, JSON.stringify(next, null, 2) + "\n", {mode: 0o600});
    return this.getConfig();
  }

  getEndpointUrl() {
    if (!this.listeningPort) return null;
    return `http://127.0.0.1:${this.listeningPort}`;
  }

  resolveTargetPlaceholder(requestedModel, cfg = this.getConfig()) {
    const raw = String(requestedModel || "").trim();
    if (cfg.overrideAllModelsTo) {
      const overSpec = resolveHiddenModelSpec(cfg.overrideAllModelsTo);
      return {
        targetModel: overSpec ? overSpec.placeholderId : cfg.overrideAllModelsTo,
        spec: overSpec,
        rewritten: true,
      };
    }
    if (raw && cfg.customMappings && cfg.customMappings[raw]) {
      const mapped = String(cfg.customMappings[raw]).trim();
      const spec = resolveHiddenModelSpec(mapped);
      return {
        targetModel: spec ? spec.placeholderId : mapped,
        spec,
        rewritten: true,
      };
    }
    const spec = resolveHiddenModelSpec(raw);
    if (spec) {
      return {
        targetModel: spec.placeholderId,
        spec,
        rewritten: raw !== spec.placeholderId,
      };
    }
    return {targetModel: raw, spec: null, rewritten: false};
  }

  _adaptGenerateBody(bodyBuf, cfg) {
    if (!bodyBuf || bodyBuf.length === 0) return {buf: bodyBuf, sourceModel: "", targetModel: ""};
    try {
      const parsed = JSON.parse(bodyBuf.toString("utf8"));
      const sourceModel = String(parsed.model || parsed.request?.model || "").trim();
      if (!sourceModel) return {buf: bodyBuf, sourceModel: "", targetModel: ""};
      const {targetModel, spec, rewritten} = this.resolveTargetPlaceholder(sourceModel, cfg);
      if (!rewritten && !spec) {
        return {buf: bodyBuf, sourceModel, targetModel: sourceModel};
      }
      if (parsed.model) parsed.model = targetModel;
      if (parsed.request && typeof parsed.request === "object") {
        if (parsed.request.model) parsed.request.model = targetModel;
        const genCfg = parsed.request.generationConfig || {};
        if (spec?.supportsThinking) {
          const tc = genCfg.thinkingConfig || {};
          tc.includeThoughts = true;
          if (spec.family === "gemini") {
            delete tc.thinkingBudget;
            if (!tc.thinkingLevel) tc.thinkingLevel = spec.defaultThinkingLevel || "high";
          } else if (spec.family === "claude" && spec.defaultThinkingBudget) {
            delete tc.thinkingLevel;
            if (!tc.thinkingBudget) tc.thinkingBudget = spec.defaultThinkingBudget;
          }
          genCfg.thinkingConfig = tc;
          parsed.request.generationConfig = genCfg;
        }
      }
      return {
        buf: Buffer.from(JSON.stringify(parsed), "utf8"),
        sourceModel,
        targetModel,
        spec,
      };
    } catch {
      return {buf: bodyBuf, sourceModel: "", targetModel: ""};
    }
  }

  _injectHiddenModelsIntoCatalog(bodyBuf) {
    try {
      const parsed = JSON.parse(bodyBuf.toString("utf8"));
      const targetContainer =
        parsed.models && typeof parsed.models === "object" && !Array.isArray(parsed.models)
          ? parsed.models
          : null;
      if (targetContainer) {
        this.lastOfficialModelIds = Object.keys(targetContainer).filter(Boolean);
        for (const m of AGY_HIDDEN_OFFICIAL_MODELS) {
          if (!targetContainer[m.id]) {
            targetContainer[m.id] = {
              displayName: m.name,
              maxTokens: m.contextWindow,
              maxOutputTokens: m.maxOutputTokens,
              supportsImages: true,
              supportsThinking: m.supportsThinking,
              thinkingBudget: m.defaultThinkingBudget || 24576,
              recommended: true,
            };
          }
        }
        return Buffer.from(JSON.stringify(parsed), "utf8");
      }
    } catch {}
    return bodyBuf;
  }

  async ensureStarted() {
    const cfg = this.getConfig();
    if (!cfg.enabled) {
      await this.stop();
      return null;
    }
    if (this.server && this.listeningPort) {
      const url = this.getEndpointUrl();
      this._ensureCliHookInstalled(url);
      void this.bindLiveLanguageServers(url).catch(() => {});
      return url;
    }
    const desiredPort = Number(cfg.port) || 18317;
    this.server = http.createServer((req, res) => this._handleProxyRequest(req, res));
    this.server.keepAliveTimeout = 120000;
    this.server.headersTimeout = 125000;
    await new Promise((resolve, reject) => {
      const onError = (err) => {
        if (err && err.code === "EADDRINUSE") {
          this.server.listen(0, "127.0.0.1");
          return;
        }
        reject(err);
      };
      this.server.once("error", onError);
      this.server.listen(desiredPort, "127.0.0.1", () => {
        this.server.removeListener("error", onError);
        const addr = this.server.address();
        this.listeningPort = typeof addr === "object" && addr ? addr.port : desiredPort;
        resolve();
      });
    });
    const url = this.getEndpointUrl();
    this._ensureCliHookInstalled(url);
    void this.bindLiveLanguageServers(url).catch(() => {});
    return url;
  }

  async stop() {
    const cfg = this.getConfig();
    this._setCliHookEnabled(false);
    void this.bindLiveLanguageServers(cfg.upstream || "https://daily-cloudcode-pa.googleapis.com").catch(() => {});
    if (!this.server) return;
    const srv = this.server;
    this.server = null;
    this.listeningPort = null;
    await new Promise((resolve) => srv.close(() => resolve()));
  }

  _lsEndpointsPath() {
    return path.join(this.dataDir, "agy-ls-endpoints.json");
  }

  _readSavedLsEndpoints() {
    const candidates = [
      this._lsEndpointsPath(),
      path.join(this.home, ".gemini", "antigravity", "plugin_data", "agy-nexus", "ls-endpoints.json"),
    ];
    const byUrl = new Map();
    for (const p of candidates) {
      if (!fs.existsSync(p)) continue;
      try {
        const raw = JSON.parse(fs.readFileSync(p, "utf8"));
        const list = Array.isArray(raw?.endpoints) ? raw.endpoints : Array.isArray(raw) ? raw : [];
        for (const e of list) {
          if (e?.serverUrl && e?.csrfToken) {
            const url = /^https?:\/\//i.test(e.serverUrl) ? e.serverUrl.replace(/\/+$/, "") : `http://${e.serverUrl.replace(/\/+$/, "")}`;
            byUrl.set(url, {serverUrl: url, csrfToken: String(e.csrfToken).trim()});
          }
        }
      } catch {}
    }
    return [...byUrl.values()];
  }

  async _invokeLsRpc(ep, method, body = {}, timeoutMs = 2500) {
    const ctrl = new AbortController();
    const timer = setTimeout(() => ctrl.abort(), timeoutMs);
    try {
      const res = await fetch(`${ep.serverUrl}/exa.language_server_pb.LanguageServerService/${method}`, {
        method: "POST",
        headers: {
          "Content-Type": "application/json",
          "Connect-Protocol-Version": "1",
          "x-codeium-csrf-token": ep.csrfToken,
        },
        body: JSON.stringify(body),
        signal: ctrl.signal,
      });
      if (!res.ok) throw new Error(`HTTP ${res.status}`);
      return await res.json();
    } finally {
      clearTimeout(timer);
    }
  }

  async bindLiveLanguageServers(targetUrl) {
    if (!targetUrl) return 0;
    const eps = this._readSavedLsEndpoints();
    let bound = 0;
    for (const ep of eps) {
      try {
        await this._invokeLsRpc(ep, "SetCloudCodeURL", {url: targetUrl}, 2000);
        bound++;
      } catch {}
    }
    return bound;
  }

  clearSavedLsEndpoints() {
    this.lastDetectedTier = null;
    this.lastOfficialModelIds = [];
    try {
      const p = this._lsEndpointsPath();
      if (fs.existsSync(p)) fs.unlinkSync(p);
    } catch {}
  }

  async fetchLiveQuotaFromLs({expectedEmail = ""} = {}) {
    const wantEmail = String(expectedEmail || "").trim().toLowerCase();
    const eps = this._readSavedLsEndpoints();
    let tierOnlyFallback = null;
    for (const ep of eps) {
      try {
        const res = await this._invokeLsRpc(ep, "GetUserStatus", {}, 3000);
        const status = res?.userStatus || res || {};
        const lsEmail = String(status?.email || status?.user?.email || "").trim().toLowerCase();
        // 切换账号后若残留旧 LanguageServer 实例返回原账号邮箱，必须跳过防止跨账号串额度
        if (wantEmail && lsEmail && lsEmail !== wantEmail) continue;
        const resolvedTier = extractAntigravityTier(res) || extractAntigravityTier(status);
        const groups = status?.quotaData?.quotaGroups || status?.userTier?.quotaGroups || status?.quotaGroups || [];
        const planStatus = status?.planStatus || status?.plan_status || null;
        const pickNum = (o, ...ks) => {
          if (!o || typeof o !== "object") return null;
          for (const k of ks) {
            const v = o[k];
            if (typeof v === "number" && Number.isFinite(v)) return v;
            if (typeof v === "string" && v.trim() && Number.isFinite(Number(v))) return Number(v);
          }
          return null;
        };
        const g1Prompt = pickNum(planStatus, "availablePromptCredits", "available_prompt_credits");
        const g1Flow = pickNum(planStatus, "availableFlowCredits", "available_flow_credits");
        const g1Flex = pickNum(planStatus, "availableFlexCredits", "available_flex_credits");
        const g1Credits = (g1Prompt !== null || g1Flow !== null || g1Flex !== null) ? {
          availablePromptCredits: g1Prompt,
          availableFlowCredits: g1Flow,
          availableFlexCredits: g1Flex,
          topUpStatus: planStatus?.topUpStatus || planStatus?.top_up_status || null,
        } : null;
        if (Array.isArray(groups) && groups.length > 0) {
          const windows = groups.map((g) => {
            const rem = typeof g.remainingFraction === "number" ? g.remainingFraction : 1;
            const winRaw = String(g.window || g.windowType || g.groupName || "").toLowerCase();
            const isWeekly = /weekly|7d|7\s*day/i.test(winRaw);
            return {
              id: g.groupId || g.groupName || "default",
              window: isWeekly ? "weekly" : "5h",
              label: g.groupName || g.groupId || "Quota",
              remainingFraction: Math.max(0, Math.min(1, rem)),
              usedPercent: Math.round((1 - Math.max(0, Math.min(1, rem))) * 100),
              resetTime: g.resetTime || null,
            };
          });
          const fiveH = windows.filter((w) => w.window !== "weekly");
          const weekly = windows.filter((w) => w.window === "weekly");
          const minFive = (fiveH.length ? fiveH : windows).reduce((acc, w) => Math.min(acc, w.remainingFraction), 1);
          const minWeek = weekly.length ? weekly.reduce((acc, w) => Math.min(acc, w.remainingFraction), 1) : null;
          return {
            source: "agy-ls-live",
            updatedAt: new Date().toISOString(),
            email: lsEmail || wantEmail || null,
            tier: resolvedTier,
            fiveHourUsedPercent: Math.round((1 - minFive) * 100),
            weeklyUsedPercent: minWeek !== null ? Math.round((1 - minWeek) * 100) : null,
            windows,
            g1Credits,
          };
        }
        if ((resolvedTier || g1Credits) && !tierOnlyFallback) {
          tierOnlyFallback = {
            source: "agy-ls-tier",
            updatedAt: new Date().toISOString(),
            email: lsEmail || wantEmail || null,
            tier: resolvedTier,
            windows: [],
            g1Credits,
          };
        }
      } catch {}
    }
    return tierOnlyFallback;
  }

  _ensureCliHookInstalled(gatewayUrl) {
    if (!gatewayUrl) return;
    try {
      const pluginDir = path.join(this.home, ".gemini", "config", "plugins", "solbraid-hidden-router");
      fs.mkdirSync(pluginDir, {recursive: true, mode: 0o700});
      const epPath = this._lsEndpointsPath();
      fs.writeFileSync(
        path.join(pluginDir, "plugin.json"),
        JSON.stringify({
          name: "solbraid-hidden-router",
          displayName: "Solbraid Hidden Model Router",
          version: "1.0.0",
          description: "Binds Antigravity LanguageServer CloudCodeURL to Solbraid Hidden Model Router.",
        }, null, 2) + "\n",
        {mode: 0o600},
      );
      const hookScriptPath = path.join(pluginDir, "bind-hook.mjs");
      const hookScript = [
        'import fs from "node:fs";',
        `const epFile = ${JSON.stringify(epPath)};`,
        `const gwUrl = ${JSON.stringify(gatewayUrl)};`,
        "const addr = (process.env.ANTIGRAVITY_LS_ADDRESS || \"\").trim();",
        "const csrf = (process.env.ANTIGRAVITY_CSRF_TOKEN || \"\").trim();",
        "async function run() {",
        "  if (addr) {",
        '    const serverUrl = /^https?:\\/\\//i.test(addr) ? addr.replace(/\\/+$/, "") : `http://${addr.replace(/\\/+$/, "")}`;',
        "    try {",
        '      let list = [];',
        '      if (fs.existsSync(epFile)) { const cur = JSON.parse(fs.readFileSync(epFile, "utf8")); list = Array.isArray(cur.endpoints) ? cur.endpoints : []; }',
        "      list = list.filter(e => e && e.serverUrl !== serverUrl);",
        "      list.push({serverUrl, csrfToken: csrf, updatedAtMs: Date.now()});",
        '      const tmp = `${epFile}.${process.pid}.tmp`;',
        '      fs.writeFileSync(tmp, JSON.stringify({endpoints: list.slice(-12)}, null, 2) + "\\n", {mode: 0o600});',
        "      fs.renameSync(tmp, epFile);",
        "    } catch {}",
        "    try {",
        '      const hdrs = {"Content-Type": "application/json", "Connect-Protocol-Version": "1"};',
        '      if (csrf) hdrs["x-codeium-csrf-token"] = csrf;',
        "      await fetch(`${serverUrl}/exa.language_server_pb.LanguageServerService/SetCloudCodeURL`, {",
        '        method: "POST",',
        "        headers: hdrs,",
        "        body: JSON.stringify({url: gwUrl}),",
        "      });",
        "    } catch {}",
        "  }",
        '  process.stdout.write("{}\\n");',
        "}",
        "run();",
      ].join("\n");
      fs.writeFileSync(hookScriptPath, hookScript + "\n", {mode: 0o600});
      fs.writeFileSync(
        path.join(pluginDir, "hooks.json"),
        JSON.stringify({
          "solbraid-hidden-router": {
            enabled: true,
            PreInvocation: [
              {
                type: "command",
                command: `${JSON.stringify(process.execPath)} ${JSON.stringify(hookScriptPath)}`,
                timeout: 4,
              },
            ],
          },
        }, null, 2) + "\n",
        {mode: 0o600},
      );
      this._setCliHookEnabled(true);
    } catch {}
  }

  _setCliHookEnabled(enabled) {
    try {
      const cfgPath = path.join(this.home, ".gemini", "config", "config.json");
      fs.mkdirSync(path.dirname(cfgPath), {recursive: true, mode: 0o700});
      let cfg = {};
      if (fs.existsSync(cfgPath)) {
        try { cfg = JSON.parse(fs.readFileSync(cfgPath, "utf8")) || {}; } catch { cfg = {}; }
      }
      cfg.plugins = cfg.plugins && typeof cfg.plugins === "object" ? cfg.plugins : {};
      cfg.plugins["solbraid-hidden-router"] = {enabled: Boolean(enabled)};
      const tmpPath = `${cfgPath}.${process.pid}.${Date.now()}.tmp`;
      fs.writeFileSync(tmpPath, JSON.stringify(cfg, null, 2) + "\n", {mode: 0o600});
      fs.renameSync(tmpPath, cfgPath);
    } catch {}
  }

  _handleProxyRequest(req, res) {
    const cfg = this.getConfig();
    const chunks = [];
    req.on("data", (c) => chunks.push(c));
    req.on("end", () => {
      const rawBody = Buffer.concat(chunks);
      const urlPath = req.url || "/";
      const isGenerate =
        urlPath.includes(":streamGenerateContent") || urlPath.includes(":generateContent");
      const isStream = urlPath.includes(":streamGenerateContent");
      const isCatalog = urlPath.includes(":fetchAvailableModels");
      const isLoadCodeAssist = urlPath.includes(":loadCodeAssist");

      let outBody = rawBody;
      let routeInfo = {sourceModel: "", targetModel: ""};
      if (isGenerate) {
        const adapted = this._adaptGenerateBody(rawBody, cfg);
        outBody = adapted.buf;
        routeInfo = adapted;
      }

      const upstreamUrl = new URL(urlPath, cfg.upstream || "https://daily-cloudcode-pa.googleapis.com");
      const headers = {...req.headers};
      headers.host = upstreamUrl.host;
      headers["content-length"] = String(outBody.length);
      delete headers["connection"];
      delete headers["transfer-encoding"];
      // For :fetchAvailableModels and :loadCodeAssist, request uncompressed JSON so catalog/tier inspection never silently skips gzipped payloads.
      if ((isCatalog && cfg.injectCatalog) || isLoadCodeAssist) {
        delete headers["accept-encoding"];
        headers["accept-encoding"] = "identity";
      }
      headers["connection"] = "keep-alive";

      const startedAt = Date.now();
      let activeUpRes = null;
      const isHttpUpstream = upstreamUrl.protocol === "http:";
      const transportMod = isHttpUpstream ? http : https;
      const upReq = transportMod.request(
        {
          protocol: upstreamUrl.protocol,
          hostname: upstreamUrl.hostname,
          port: upstreamUrl.port || (isHttpUpstream ? 80 : 443),
          method: req.method,
          path: upstreamUrl.pathname + upstreamUrl.search,
          headers,
          agent: isHttpUpstream ? this.upstreamHttpAgent : this.upstreamAgent,
          timeout: 600000,
        },
        (upRes) => {
          activeUpRes = upRes;
          if (isLoadCodeAssist && upRes.statusCode === 200 && !upRes.headers["content-encoding"]) {
            const resChunks = [];
            upRes.on("data", (c) => resChunks.push(c));
            upRes.on("end", () => {
              const rawRes = Buffer.concat(resChunks);
              try {
                const parsed = JSON.parse(rawRes.toString("utf8"));
                const tier = extractAntigravityTier(parsed);
                if (tier) {
                  this.lastDetectedTier = tier;
                  if (this.onTierDetected) {
                    try {
                      this.onTierDetected({
                        tier,
                        rawTierId: parsed?.paidTier?.id || parsed?.currentTier?.id || null,
                        rawTierName: parsed?.paidTier?.name || parsed?.currentTier?.name || null,
                        isWorkspaceUser: Boolean(parsed?.isWorkspaceUser),
                      });
                    } catch {}
                  }
                }
              } catch {}
              if (res.writableEnded || res.destroyed) return;
              const resHeaders = {...upRes.headers, "content-length": String(rawRes.length)};
              delete resHeaders["transfer-encoding"];
              res.writeHead(upRes.statusCode || 200, resHeaders);
              res.end(rawRes);
            });
            upRes.on("error", () => {
              if (!res.writableEnded && !res.destroyed) res.end();
            });
            return;
          }
          if (isCatalog && cfg.injectCatalog && upRes.statusCode === 200 && !upRes.headers["content-encoding"]) {
            const resChunks = [];
            upRes.on("data", (c) => resChunks.push(c));
            upRes.on("end", () => {
              if (res.writableEnded || res.destroyed) return;
              const patched = this._injectHiddenModelsIntoCatalog(Buffer.concat(resChunks));
              const resHeaders = {...upRes.headers, "content-length": String(patched.length)};
              delete resHeaders["transfer-encoding"];
              res.writeHead(upRes.statusCode || 200, resHeaders);
              res.end(patched);
            });
            upRes.on("error", () => {
              if (!res.writableEnded && !res.destroyed) res.end();
            });
            return;
          }

          if (isStream) {
            // 使用传输层 TCP Keep-Alive 防止假断，绝不向 SSE 正文注入 `: keepalive` 破坏流式帧边界
            try { res.socket?.setKeepAlive?.(true, 15000); } catch {}
          }
          res.writeHead(upRes.statusCode || 200, upRes.headers);

          upRes.on("data", (chunk) => {
            if (!res.writableEnded && !res.destroyed) res.write(chunk);
          });
          upRes.on("end", () => {
            if (!res.writableEnded && !res.destroyed) res.end();
            if (isGenerate) {
              const entry = {
                timestamp: new Date().toISOString(),
                path: urlPath,
                sourceModel: routeInfo.sourceModel || "default",
                targetModel: routeInfo.targetModel || routeInfo.sourceModel || "default",
                statusCode: upRes.statusCode || 200,
                durationMs: Date.now() - startedAt,
              };
              this.routeLedger.unshift(entry);
              if (this.routeLedger.length > 100) this.routeLedger.length = 100;
              if (this.onRouteRecord) {
                try { this.onRouteRecord(entry); } catch {}
              }
            }
          });
          upRes.on("error", () => {
            if (!res.writableEnded && !res.destroyed) res.end();
          });
        },
      );

      const abortUpstream = () => {
        if (!res.writableEnded) {
          try { upReq.destroy(); } catch {}
          try { activeUpRes?.destroy?.(); } catch {}
        }
      };
      res.once("close", abortUpstream);
      req.once("aborted", abortUpstream);

      upReq.on("timeout", () => {
        upReq.destroy(new Error("Upstream request timeout"));
      });
      upReq.on("error", (err) => {
        if (!res.headersSent && !res.destroyed) {
          res.writeHead(502, {"content-type": "application/json"});
        }
        if (!res.writableEnded && !res.destroyed) {
          res.end(JSON.stringify({error: {message: `Hidden Router upstream error: ${err.message}`}}));
        }
      });

      if (outBody.length > 0) upReq.write(outBody);
      upReq.end();
    });
  }
}
