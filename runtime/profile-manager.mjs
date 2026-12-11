import fs from "node:fs/promises";
import path from "node:path";
import {persistSessionImages, readSessionImage, sessionImagePath, profileSessionDirectory} from "./session-images.mjs";
import {randomUUID} from "node:crypto";

const BASE_IDS = new Set(["codex", "claude", "antigravity", "pi"]);
const SAFE_ID_RE = /^[a-z0-9][a-z0-9_-]{1,31}$/;

/**
 * 克隆 Agent 分身隔离管理与策略 1 跨环境会话复制引擎。
 * 物理隔离目录：/opt/solbraid-profiles/<profileId>（映射到 Android filesDir/ap/<profileId>），
 * 严禁反向写入默认基准三 Agent（codex / claude / antigravity）的任何配置文件或会话。
 */
export function resolveProfilePaths(profileId, {baseHome = process.env.HOME || "/home/agent", profilesRoot = "/opt/solbraid-profiles"} = {}) {
  const id = String(profileId || "").trim().toLowerCase();
  if (!id || BASE_IDS.has(id)) {
    return {
      id: id || "claude",
      isBase: true,
      root: baseHome,
      home: baseHome,
      codexHome: path.join(baseHome, ".codex"),
      claudeConfigDir: path.join(baseHome, ".claude"),
      claudeJsonFile: path.join(baseHome, ".claude.json"),
      geminiDir: path.join(baseHome, ".gemini"),
      piAgentDir: path.join(baseHome, ".pi", "agent"),
      xdgConfigHome: path.join(baseHome, ".config"),
      extensionsDir: path.join(baseHome, ".galiais", "extensions"),
      sessionsDir: path.join(baseHome, ".galiais", "agent-sessions"),
    };
  }
  if (!SAFE_ID_RE.test(id)) throw new Error(`无效的分身 ID: ${profileId}`);
  const root = path.join(profilesRoot, id);
  return {
    id,
    isBase: false,
    root,
    home: path.join(root, "home"),
    codexHome: path.join(root, "codex"),
    claudeConfigDir: path.join(root, "claude"),
    claudeJsonFile: path.join(root, "claude", ".claude.json"),
    geminiDir: path.join(root, "gemini"),
    piAgentDir: path.join(root, "pi"),
    xdgConfigHome: path.join(root, "xdg-config"),
    extensionsDir: path.join(root, "extensions"),
    sessionsDir: path.join(root, "sessions"),
  };
}

export function buildProfileEnv(baseEngineId, profileId, extraEnv = {}, opts = {}) {
  const paths = resolveProfilePaths(profileId, opts);
  const env = {...extraEnv};
  if (paths.isBase) return env;
  env.SOLBRAID_PROFILE_ID = paths.id;
  env.SOLBRAID_PROFILE_ROOT = paths.root;
  if (baseEngineId === "codex") {
    env.CODEX_HOME = paths.codexHome;
    env.HOME = paths.home;
  } else if (baseEngineId === "claude") {
    env.CLAUDE_CONFIG_DIR = paths.claudeConfigDir;
  } else if (baseEngineId === "pi") {
    env.PI_CODING_AGENT_DIR = paths.piAgentDir;
    env.HOME = paths.home;
  } else {
    env.XDG_CONFIG_HOME = paths.xdgConfigHome;
    env.HOME = paths.home;
  }
  return env;
}

async function copyEntryDereference(src, dst) {
  let st;
  try { st = await fs.stat(src); } catch { return false; }
  if (st.isDirectory()) {
    await fs.mkdir(dst, {recursive: true});
    const entries = await fs.readdir(src, {withFileTypes: true});
    for (const ent of entries) {
      await copyEntryDereference(path.join(src, ent.name), path.join(dst, ent.name));
    }
    return true;
  }
  await fs.mkdir(path.dirname(dst), {recursive: true});
  await fs.copyFile(src, dst);
  return true;
}

export async function ensureProfileLayout(profileId, opts = {}) {
  const p = resolveProfilePaths(profileId, opts);
  if (p.isBase) return p;
  for (const dir of [
    p.root, p.home, p.codexHome, p.claudeConfigDir, p.geminiDir, p.piAgentDir,
    path.join(p.geminiDir, "antigravity-cli"),
    path.join(p.geminiDir, "config"),
    p.xdgConfigHome, p.extensionsDir, p.sessionsDir,
  ]) {
    await fs.mkdir(dir, {recursive: true, mode: 0o700});
  }
  // Ensure $HOME/.gemini points to p.geminiDir so root `agy` CLI (which lacks --gemini-dir)
  // shares the exact same isolated Antigravity directory as `agy acp --gemini-dir`.
  const homeGeminiLink = path.join(p.home, ".gemini");
  try {
    await fs.lstat(homeGeminiLink);
  } catch (err) {
    if (err?.code === "ENOENT") {
      await fs.symlink(p.geminiDir, homeGeminiLink).catch(() => {});
    }
  }
  return p;
}

/** 克隆基准三 Agent 或已有分身到独立隔离目录，支持按模块精细勾选深拷贝或空白初始化。 */
export async function cloneAgentProfile({
  baseEngineId,
  profileId,
  sourceProfileId = baseEngineId,
  options = {},
  baseHome = process.env.HOME || "/home/agent",
  profilesRoot = "/opt/solbraid-profiles",
}) {
  const base = String(baseEngineId || "").toLowerCase();
  if (!BASE_IDS.has(base)) throw new Error(`不支持的基础引擎: ${baseEngineId}`);
  const dst = await ensureProfileLayout(profileId, {baseHome, profilesRoot});
  if (dst.isBase) throw new Error("禁止覆盖默认基准三 Agent");
  const src = resolveProfilePaths(sourceProfileId || base, {baseHome, profilesRoot});

  const copyConfig = options.copyConfig !== false;
  const copyExtensions = options.copyExtensions !== false;
  const copyAuth = Boolean(options.copyAuth);
  const copied = [];

  if (base === "codex") {
    if (copyConfig) {
      for (const f of ["config.toml", "AGENTS.md"]) {
        if (await copyEntryDereference(path.join(src.codexHome, f), path.join(dst.codexHome, f))) copied.push(f);
      }
      if (await copyEntryDereference(path.join(src.codexHome, "rules"), path.join(dst.codexHome, "rules"))) copied.push("rules/");
    }
    if (copyExtensions) {
      for (const d of ["skills", "agents", "prompts"]) {
        if (await copyEntryDereference(path.join(src.codexHome, d), path.join(dst.codexHome, d))) copied.push(`${d}/`);
      }
      if (await copyEntryDereference(path.join(src.codexHome, "hooks.json"), path.join(dst.codexHome, "hooks.json"))) copied.push("hooks.json");
      if (await copyEntryDereference(path.join(src.home, ".agents", "skills"), path.join(dst.home, ".agents", "skills"))) copied.push(".agents/skills/");
    }
    if (copyAuth) {
      if (await copyEntryDereference(path.join(src.codexHome, "auth.json"), path.join(dst.codexHome, "auth.json"))) copied.push("auth.json");
    }
  } else if (base === "claude") {
    if (copyConfig) {
      for (const f of ["settings.json", "CLAUDE.md"]) {
        if (await copyEntryDereference(path.join(src.claudeConfigDir, f), path.join(dst.claudeConfigDir, f))) copied.push(f);
      }
      if (await copyEntryDereference(path.join(src.claudeConfigDir, "rules"), path.join(dst.claudeConfigDir, "rules"))) copied.push("rules/");
    }
    if (copyExtensions) {
      for (const d of ["skills", "agents", "commands", "hooks"]) {
        if (await copyEntryDereference(path.join(src.claudeConfigDir, d), path.join(dst.claudeConfigDir, d))) copied.push(`${d}/`);
      }
    }
    if (copyAuth) {
      if (await copyEntryDereference(path.join(src.claudeConfigDir, ".credentials.json"), path.join(dst.claudeConfigDir, ".credentials.json"))) copied.push(".credentials.json");
      if (await copyEntryDereference(src.claudeJsonFile, dst.claudeJsonFile)) copied.push(".claude.json");
    }
  } else if (base === "pi") {
    if (copyConfig) {
      for (const f of ["settings.json", "models.json", "mcp.json", "keybindings.json", "AGENTS.md", "AGENTS.override.md", "SYSTEM.md", "APPEND_SYSTEM.md"]) {
        if (await copyEntryDereference(path.join(src.piAgentDir, f), path.join(dst.piAgentDir, f))) copied.push(f);
      }
    }
    if (copyExtensions) {
      for (const d of ["extensions", "skills", "prompts", "themes"]) {
        if (await copyEntryDereference(path.join(src.piAgentDir, d), path.join(dst.piAgentDir, d))) copied.push(`${d}/`);
      }
    }
    if (copyAuth) {
      if (await copyEntryDereference(path.join(src.piAgentDir, "auth.json"), path.join(dst.piAgentDir, "auth.json"))) copied.push("auth.json");
    }
  } else {
    if (copyConfig) {
      for (const rel of ["antigravity-cli/settings.json", "config/mcp_config.json", "config/GEMINI.md", "settings.json", "GEMINI.md"]) {
        if (await copyEntryDereference(path.join(src.geminiDir, rel), path.join(dst.geminiDir, rel))) copied.push(rel);
      }
    }
    if (copyExtensions) {
      for (const rel of ["antigravity/skills", "antigravity-cli/agents", "agents", "commands", "skills"]) {
        if (await copyEntryDereference(path.join(src.geminiDir, rel), path.join(dst.geminiDir, rel))) copied.push(rel);
      }
      for (const rel of ["rules", "workflows", "skills", "agents", "hooks.json"]) {
        if (await copyEntryDereference(path.join(src.home, ".agents", rel), path.join(dst.home, ".agents", rel))) copied.push(`.agents/${rel}`);
      }
    }
    if (copyAuth) {
      for (const rel of ["antigravity-cli/antigravity-oauth-token", "jetski-standalone-oauth-token", "antigravity/oauth_creds.json", "oauth_creds.json"]) {
        if (await copyEntryDereference(path.join(src.geminiDir, rel), path.join(dst.geminiDir, rel))) copied.push(rel);
      }
      if (await copyEntryDereference(path.join(src.xdgConfigHome, "antigravity"), path.join(dst.xdgConfigHome, "antigravity"))) copied.push("xdg/antigravity/");
    }
  }

  await fs.writeFile(path.join(dst.root, "profile.meta.json"), JSON.stringify({
    id: dst.id, baseEngineId: base, sourceProfileId: src.id, createdAt: Date.now(), copied,
  }, null, 2) + "\n", {mode: 0o600});
  return {ok: true, profileId: dst.id, root: dst.root, copied};
}

/** 彻底删除克隆分身全部目录与数据（严禁删除默认三 Agent）。 */
export async function deleteAgentProfile({profileId, profilesRoot = "/opt/solbraid-profiles"}) {
  const id = String(profileId || "").trim().toLowerCase();
  if (!id || BASE_IDS.has(id) || !SAFE_ID_RE.test(id)) throw new Error(`拒绝删除受保护或非法分身: ${profileId}`);
  const target = path.join(profilesRoot, id);
  await fs.rm(target, {recursive: true, force: true});
  return {ok: true, profileId: id, deleted: target};
}

/** 读写克隆分身专属配置文件（路径严格校验在分身隔离根内，无法越界触碰基准三 Agent）。 */
export function resolveProfileEditableFile(baseEngineId, profileId, relFile, opts = {}) {
  const p = resolveProfilePaths(profileId, opts);
  if (p.isBase) throw new Error("请通过常规设置修改基准 Agent，克隆编辑器仅限操作克隆分身");
  let cleanRel = String(relFile || "").replace(/^\/+/, "");
  if (!cleanRel || cleanRel.includes("..")) throw new Error("非法配置文件路径");
  const base = String(baseEngineId || "").toLowerCase();
  const prefix = base === "codex" ? "codex/" : base === "claude" ? "claude/" : base === "pi" ? "pi/" : "gemini/";
  if (cleanRel.startsWith(prefix)) cleanRel = cleanRel.slice(prefix.length);
  const anchor = base === "codex" ? p.codexHome : base === "claude" ? p.claudeConfigDir : base === "pi" ? p.piAgentDir : p.geminiDir;
  const full = path.resolve(anchor, cleanRel);
  if (!full.startsWith(path.resolve(p.root) + path.sep)) throw new Error("越界路径已被拒绝");
  return full;
}

export async function readProfileConfigFile(arg1, profileId, relFile, opts = {}) {
  const isObj = arg1 && typeof arg1 === "object";
  const baseEngineId = isObj ? arg1.baseEngineId : arg1;
  const pid = isObj ? arg1.profileId : profileId;
  const rel = isObj ? (arg1.relFile || arg1.relPath) : relFile;
  const o = isObj ? arg1 : opts;
  const full = resolveProfileEditableFile(baseEngineId, pid, rel, o);
  try { return {exists: true, path: full, content: await fs.readFile(full, "utf8")}; }
  catch { return {exists: false, path: full, content: ""}; }
}

export async function writeProfileConfigFile(arg1, profileId, relFile, content, opts = {}) {
  const isObj = arg1 && typeof arg1 === "object";
  const baseEngineId = isObj ? arg1.baseEngineId : arg1;
  const pid = isObj ? arg1.profileId : profileId;
  const rel = isObj ? (arg1.relFile || arg1.relPath) : relFile;
  const body = isObj ? arg1.content : content;
  const o = isObj ? arg1 : opts;
  const full = resolveProfileEditableFile(baseEngineId, pid, rel, o);
  await fs.mkdir(path.dirname(full), {recursive: true, mode: 0o700});
  await fs.writeFile(full, String(body ?? ""), {mode: 0o600});
  return {ok: true, path: full};
}

function encodeClaudeProjectDir(cwd) {
  return String(cwd || "/home/agent/workspace").replace(/[^a-zA-Z0-9]/g, "-");
}

async function findFileRecursive(dir, predicate, maxDepth = 4) {
  if (maxDepth < 0) return null;
  let entries;
  try { entries = await fs.readdir(dir, {withFileTypes: true}); } catch (err) { if (err.code === "ENOENT") return null; throw err; }
  for (const ent of entries) {
    const full = path.join(dir, ent.name);
    if (ent.isFile() && predicate(ent.name, full)) return full;
    if (ent.isDirectory()) {
      const found = await findFileRecursive(full, predicate, maxDepth - 1);
      if (found) return found;
    }
  }
  return null;
}

async function readMirrorSession(profile, sessionId) {
  if (typeof sessionId !== "string" || !/^[a-zA-Z0-9_-]+$/.test(sessionId)) throw new Error("会话标识无效");
  const file = path.join(profileSessionDirectory(profile), sessionId + ".json");
  const rec = JSON.parse(await fs.readFile(file, "utf8"));
  if (!Array.isArray(rec.messages)) throw new Error("会话记录缺少 messages: " + file);
  return rec;
}

async function writeVerifiedCopy(file, content) {
  const tmp = file + ".part";
  try {
    await fs.writeFile(tmp, content, {mode: 0o600, flag: "wx"});
    if (await fs.readFile(tmp, "utf8") !== content) throw new Error("目标会话校验失败");
    await fs.rename(tmp, file);
  } finally { await fs.rm(tmp, {force: true}); }
}

function imageBlock(value) {
  return ["image", "image_url", "input_image", "localImage"].includes(value?.type) || value?.inlineData?.mimeType?.startsWith("image/");
}

async function copyImageFields(value, context, attachment = false) {
  const {includeImages, src, dst, legacyRoot} = context;
  if (Array.isArray(value)) {
    const items = includeImages ? value : value.filter(item => !imageBlock(item));
    for (let i = 0; i < items.length; i++) items[i] = await copyImageFields(items[i], context, attachment);
    return items;
  }
  if (!value || typeof value !== "object") return value;
  if (!includeImages) {
    delete value.images;
    if (Object.hasOwn(value, "imageCount")) value.imageCount = 0;
    for (const key of ["text", "content", "preview", "firstPromptPreview"]) {
      if (typeof value[key] === "string") value[key] = value[key].replace(/\[\[solbraid-image:[^\]]+\]\]|\[(?:图片|Image #\d+)\]/gi, "");
    }
  } else if (attachment || imageBlock(value)) {
    const ref = value.path ? value : value.source;
    if (typeof ref?.path === "string") {
      const hash = path.basename(ref.path);
      let data;
      if (/^[a-f0-9]{64}$/.test(hash)) {
        const inheritedRoot = context.inheritedRoot;
        const inheritedFile = inheritedRoot && sessionImagePath(inheritedRoot, hash);
        data = await readSessionImage(profileSessionDirectory(src), hash, legacyRoot,
          ref.path === inheritedFile ? inheritedRoot : null);
      } else {
        const file = await fs.realpath(path.resolve(profileSessionDirectory(src), ref.path));
        const owner = await fs.realpath(src.root);
        if (!file.startsWith(owner + path.sep)) throw new Error("图片路径超出源 profile");
        const stat = await fs.stat(file);
        if (!stat.isFile() || stat.size > 7 * 1024 * 1024) throw new Error("图片大小无效");
        data = await fs.readFile(file);
        const signature = data.subarray(0, 12).toString("hex");
        if (!/^(?:89504e470d0a1a0a|ffd8ff|474946383[79]61|424d|52494646.{8}57454250)/.test(signature)) {
          throw new Error("文件引用不是受支持的图片");
        }
      }
      const [copy] = await persistSessionImages(profileSessionDirectory(dst), [{
        mimeType: value.mimeType || ref.media_type || ref.mimeType || "image/jpeg",
        name: value.name, base64: data.toString("base64"),
      }]);
      ref.path = copy.path;
    }
  }
  for (const [key, child] of Object.entries(value)) {
    if (!includeImages && imageBlock(child)) delete value[key];
    else if (child && typeof child === "object") value[key] = await copyImageFields(child, context, key === "images");
  }
  return value;
}

function transcriptRole(role) {
  if (role === "user") return "user";
  if (["agent", "assistant", "model"].includes(role)) return "assistant";
  return null;
}

/** 从任意引擎原生或镜像会话中提取结构化对话历史，供策略 1 的通用上下文桥接复制使用。 */
export async function extractPortableTranscript({baseEngineId, profileId, sessionId, baseHome, profilesRoot, maxChars = 28000}) {
  const src = resolveProfilePaths(profileId || baseEngineId, {baseHome, profilesRoot});
  const turns = [];
  if (baseEngineId === "claude") {
    const file = await findFileRecursive(path.join(src.claudeConfigDir, "projects"), name => name === `${sessionId}.jsonl`, 2);
    if (!file) throw new Error("找不到源会话 " + sessionId);
    const lines = (await fs.readFile(file, "utf8")).split(/\r?\n/).filter(Boolean);
    for (const line of lines) {
      const obj = JSON.parse(line);
      const role = transcriptRole(obj.message?.role || obj.type);
      if (!role) continue;
      const content = obj.message?.content;
      const text = typeof content === "string"
        ? content
        : Array.isArray(content)
          ? content.filter(b => b?.type === "text" && b.text).map(b => b.text).join("\n")
          : "";
      if (text.trim()) turns.push({role, text: text.trim()});
    }
  } else if (baseEngineId === "codex") {
    const file = await findFileRecursive(path.join(src.codexHome, "sessions"), name => name.endsWith(sessionId + ".jsonl"), 5);
    if (!file) throw new Error("找不到源会话 " + sessionId);
    const lines = (await fs.readFile(file, "utf8")).split(/\r?\n/).filter(Boolean);
    for (const line of lines) {
      const obj = JSON.parse(line);
      if (obj.type === "response_item" && obj.payload?.type === "message") {
        const role = transcriptRole(obj.payload.role);
        if (!role) continue;
        const parts = Array.isArray(obj.payload.content) ? obj.payload.content : [];
        const text = parts.map(p => p?.text || "").filter(Boolean).join("\n");
        if (text.trim()) turns.push({role, text: text.trim()});
      }
    }
  } else {
    const rec = await readMirrorSession(src, sessionId);
    for (const message of rec.messages) {
      const role = transcriptRole(message.role);
      if (role && typeof message.text === "string" && message.text.trim()) {
        turns.push({role, text: message.text.trim()});
      }
    }
  }
  let out = "";
  for (let i = turns.length - 1; i >= 0; i--) {
    const t = turns[i];
    const block = `[${t.role === "user" ? "User" : "Assistant"}]\n${t.text}\n\n`;
    out = block.slice(0, maxChars - out.length) + out;
    if (out.length >= maxChars) break;
  }
  return {turns, summaryText: out.trim()};
}

/**
 * 策略 1 跨环境 / 跨克隆会话复制：
 * - mode === "native" 且同引擎：深拷贝原生会话文件、重写新 sessionId 与目标 cwd、剔除跨账号不兼容 thinking 签名；
 * - mode === "bridge" 或跨引擎（及原生文件缺失时自动降级）：提取结构化上下文写入目标分身桥接会话。
 */
export async function copySessionAcrossProfiles({
  sourceBaseEngineId,
  sourceProfileId,
  sourceEngineId,
  sourceSessionId,
  targetBaseEngineId,
  targetProfileId,
  targetEngineId,
  targetCwd = "/home/agent/workspace",
  mode = "native",
  targetTitle = "",
  titlePrefix = "",
  includeImages = true,
  stripThinkingSignatures = true,
  baseHome = process.env.HOME || "/home/agent",
  profilesRoot = "/opt/solbraid-profiles",
}) {
  if (typeof sourceSessionId !== "string" || !/^[a-zA-Z0-9_-]+$/.test(sourceSessionId)) throw new Error("源会话标识无效");
  const srcBase = String(sourceBaseEngineId || "").toLowerCase();
  const dstBase = String(targetBaseEngineId || "").toLowerCase();
  const resolvedTitle = targetTitle || titlePrefix || "";
  const src = resolveProfilePaths(sourceProfileId || sourceEngineId || srcBase, {baseHome, profilesRoot});
  const dst = await ensureProfileLayout(targetProfileId || targetEngineId || dstBase, {baseHome, profilesRoot});
  const newSessionId = randomUUID();
  const imageContext = {includeImages, src, dst, legacyRoot: resolveProfilePaths("antigravity", {baseHome}).sessionsDir};
  const sameEngine = srcBase === dstBase;

  if (mode === "native" && sameEngine) {
    if (srcBase === "claude") {
      const srcFile = await findFileRecursive(path.join(src.claudeConfigDir, "projects"), name => name === `${sourceSessionId}.jsonl`, 2);
      if (srcFile) {
        const lines = (await fs.readFile(srcFile, "utf8")).split(/\r?\n/).filter(Boolean);
        const rewritten = [];
        for (const line of lines) {
          const obj = await copyImageFields(JSON.parse(line), imageContext);
          if (obj.sessionId) obj.sessionId = newSessionId;
          if (obj.cwd) obj.cwd = targetCwd;
          if (stripThinkingSignatures && Array.isArray(obj.message?.content)) {
            obj.message.content = obj.message.content.filter(b => b?.type !== "thinking" && b?.type !== "redacted_thinking");
          }
          rewritten.push(JSON.stringify(obj));
        }
        if (!rewritten.length) throw new Error("源 Claude 会话文件为空");
        const dstDir = path.join(dst.claudeConfigDir, "projects", encodeClaudeProjectDir(targetCwd));
        await fs.mkdir(dstDir, {recursive: true, mode: 0o700});
        const dstFile = path.join(dstDir, `${newSessionId}.jsonl`);
        await writeVerifiedCopy(dstFile, rewritten.join("\n") + "\n");
        return {ok: true, modeUsed: "native", actualMode: "native", targetSessionId: newSessionId, newSessionId, targetFile: dstFile};
      }
    } else if (srcBase === "codex") {
      const srcFile = await findFileRecursive(path.join(src.codexHome, "sessions"), name => name.endsWith(sourceSessionId + ".jsonl"), 5);
      if (srcFile) {
        let copiedSessionMeta = false;
        const stripEncrypted = (node) => {
          if (!node || typeof node !== "object") return;
          if (Array.isArray(node)) { node.forEach(stripEncrypted); return; }
          if (Object.hasOwn(node, "encrypted_content")) delete node.encrypted_content;
          for (const v of Object.values(node)) stripEncrypted(v);
        };
        const lines = (await fs.readFile(srcFile, "utf8")).split(/\r?\n/).filter(Boolean);
        const rewritten = [];
        for (const line of lines) {
          const obj = await copyImageFields(JSON.parse(line), imageContext);
          if (obj.type === "session_meta" && obj.payload && typeof obj.payload === "object") {
            copiedSessionMeta = true;
            obj.payload.id = newSessionId;
            if (targetCwd) obj.payload.cwd = targetCwd;
          }
          if (stripThinkingSignatures) stripEncrypted(obj);
          rewritten.push(JSON.stringify(obj));
        }
        if (!copiedSessionMeta) throw new Error("源 Codex 会话缺少 session_meta");
        const now = new Date();
        const y = String(now.getUTCFullYear());
        const m = String(now.getUTCMonth() + 1).padStart(2, "0");
        const d = String(now.getUTCDate()).padStart(2, "0");
        const stamp = now.toISOString().replace(/[:.]/g, "-").slice(0, 19);
        const dstDir = path.join(dst.codexHome, "sessions", y, m, d);
        await fs.mkdir(dstDir, {recursive: true, mode: 0o700});
        const dstFile = path.join(dstDir, `rollout-${stamp}-${newSessionId}.jsonl`);
        await writeVerifiedCopy(dstFile, rewritten.join("\n") + "\n");
        return {ok: true, modeUsed: "native", actualMode: "native", targetSessionId: newSessionId, newSessionId, targetFile: dstFile};
      }
    } else if (srcBase === "antigravity") {
      const rec = await readMirrorSession(src, sourceSessionId);
      // Older native copies retained their parent's absolute .images path.
      if (includeImages && rec.copiedFrom?.profileId) {
        imageContext.inheritedRoot = profileSessionDirectory(resolveProfilePaths(rec.copiedFrom.profileId, {baseHome, profilesRoot}));
      }
      await copyImageFields(rec, imageContext);
      const dstAgentDir = profileSessionDirectory(dst);
      await fs.mkdir(dstAgentDir, {recursive: true, mode: 0o700});
      let copiedRemoteId = null;
      if (includeImages && rec.remoteSessionId) {
        const srcDb = path.join(src.geminiDir, "antigravity-cli", "conversations", `${rec.remoteSessionId}.db`);
        const newRemoteId = randomUUID();
        const dstDb = path.join(dst.geminiDir, "antigravity-cli", "conversations", `${newRemoteId}.db`);
        if (await copyEntryDereference(srcDb, dstDb)) {
          copiedRemoteId = newRemoteId;
          // Rewrite trajectory_meta IDs in the copied SQLite DB so agy resumes cleanly under newRemoteId
          try {
            const {DatabaseSync} = await import("node:sqlite");
            const db = new DatabaseSync(dstDb);
            try {
              const cols = db.prepare("PRAGMA table_info(trajectory_meta)").all().map(c => String(c.name));
              if (cols.includes("trajectory_id")) {
                db.prepare("UPDATE trajectory_meta SET trajectory_id = ?").run(newRemoteId);
              }
              if (cols.includes("cascade_id")) {
                db.prepare("UPDATE trajectory_meta SET cascade_id = ?").run(newRemoteId);
              }
            } finally {
              db.close();
            }
          } catch {}
          // Also copy brain artifacts directory if present
          const srcBrain = path.join(src.geminiDir, "antigravity-cli", "brain", rec.remoteSessionId);
          const dstBrain = path.join(dst.geminiDir, "antigravity-cli", "brain", newRemoteId);
          await copyEntryDereference(srcBrain, dstBrain).catch(() => {});
        }
      }
      const clonedRec = {
        ...rec,
        id: newSessionId,
        agentId: dst.isBase ? "antigravity" : dst.id,
        cwd: targetCwd || rec.cwd,
        title: resolvedTitle || `${rec.title || "会话"} 副本`,
        remoteSessionId: copiedRemoteId,
        pendingContextBridge: !copiedRemoteId && Array.isArray(rec.messages) && rec.messages.length > 0,
        copiedFrom: {profileId: src.id, sessionId: sourceSessionId},
        updatedAt: Date.now(),
      };
      const dstFile = path.join(dstAgentDir, `${newSessionId}.json`);
      await writeVerifiedCopy(dstFile, JSON.stringify(clonedRec, null, 2) + "\n");
      return {ok: true, modeUsed: "native", actualMode: "native", targetSessionId: newSessionId, newSessionId, targetFile: dstFile};
    }
  }

  // 通用上下文桥接复制（全引擎 + 跨发行版 + 跨账号 100% 通用）
  const portable = await extractPortableTranscript({
    baseEngineId: srcBase,
    profileId: src.id,
    sessionId: sourceSessionId,
    baseHome,
    profilesRoot,
  });
  const bridgePrompt = portable.summaryText
    ? `[跨环境会话迁移上下文 · 来源 ${src.id}/${sourceSessionId}]\n以下是此前对话的关键记录，请在此基础上无缝继续：\n\n${portable.summaryText}`
    : "";
  if (!bridgePrompt && dstBase !== "antigravity") throw new Error("源会话没有可迁移的对话上下文");
  const bridgeDir = path.join(dst.root, "session-bridges");
  await fs.mkdir(bridgeDir, {recursive: true, mode: 0o700});
  const bridgeFile = path.join(bridgeDir, `${newSessionId}.json`);
  await fs.writeFile(bridgeFile, JSON.stringify({
    id: newSessionId,
    sourceProfileId: src.id,
    sourceBaseEngineId: srcBase,
    sourceSessionId,
    targetProfileId: dst.id,
    targetBaseEngineId: dstBase,
    targetCwd,
    title: targetTitle || `来自 ${src.id} 的会话`,
    turns: portable.turns,
    bridgePrompt,
    createdAt: Date.now(),
  }, null, 2) + "\n", {mode: 0o600});

  // 若目标为 Antigravity 或其克隆分身，直接物化为 hub 会话记录以便立即在列表可见
  if (dstBase === "antigravity") {
    const dstAgentDir = profileSessionDirectory(dst);
    await fs.mkdir(dstAgentDir, {recursive: true, mode: 0o700});
    await writeVerifiedCopy(path.join(dstAgentDir, `${newSessionId}.json`), JSON.stringify({
      id: newSessionId,
      agentId: dst.isBase ? "antigravity" : dst.id,
      cwd: targetCwd,
      title: resolvedTitle || `来自 ${src.id} 的会话`,
      messages: portable.turns.map((t, i) => ({id: `m_${i}`, role: t.role === "assistant" ? "agent" : t.role, text: t.text, ts: Date.now()})),
      remoteSessionId: null,
      pendingContextBridge: portable.turns.length > 0,
      copiedFrom: {profileId: src.id, sessionId: sourceSessionId},
      updatedAt: Date.now(),
    }, null, 2) + "\n");
  }

  return {
    ok: dstBase === "antigravity",
    modeUsed: "bridge",
    actualMode: "context_bridge",
    ...(dstBase === "antigravity" ? {targetSessionId: newSessionId, newSessionId} : {requiresCreation: true}),
    bridgeFile,
    bridgePrompt,
    turnCount: portable.turns.length,
  };
}
