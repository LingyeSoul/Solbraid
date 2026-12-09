#!/usr/bin/env node
/**
 * 自动化测试：Agent 克隆彻底隔离、零残留清理、策略 1 跨环境会话复制、OCI 镜像解析与多发行版运维。
 */
import assert from "node:assert/strict";
import fs from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import * as profileMgr from "../runtime/profile-manager.mjs";
import * as distroOps from "../runtime/distro-ops.mjs";
import * as ociPull from "../runtime/oci-pull.mjs";
import {syncProfileExtensions} from "../runtime/extension-sync.mjs";
import {getAgentCredentialFiles} from "../runtime/account-pool.mjs";

const tmpRoot = await fs.mkdtemp(path.join(os.tmpdir(), "solbraid-clone-test-"));
const baseHome = path.join(tmpRoot, "home");
const profilesRoot = path.join(tmpRoot, "profiles");
process.env.SOLBRAID_PROFILES_ROOT = profilesRoot;

let passed = 0;
async function test(name, fn) {
  await fn();
  passed++;
  console.log(`  PASS  ${name}`);
}

try {
  // 准备受保护的基础三 Agent 基准文件
  await fs.mkdir(path.join(baseHome, ".codex"), {recursive: true});
  await fs.mkdir(path.join(baseHome, ".claude", "projects", "-home-agent-workspace"), {recursive: true});
  await fs.mkdir(path.join(baseHome, ".gemini", "antigravity"), {recursive: true});
  await fs.mkdir(path.join(baseHome, ".galiais", "agent-sessions", "antigravity"), {recursive: true});

  const baseCodexCfg = 'model = "gpt-5"\n# base-codex-protected\n';
  const baseClaudeCfg = JSON.stringify({theme: "base-protected", permissions: {allow: []}}, null, 2);
  const baseGeminiMd = "# Base Antigravity Protected\n";
  await fs.writeFile(path.join(baseHome, ".codex", "config.toml"), baseCodexCfg);
  await fs.writeFile(path.join(baseHome, ".claude", "settings.json"), baseClaudeCfg);
  await fs.writeFile(path.join(baseHome, ".gemini", "GEMINI.md"), baseGeminiMd);

  // 构造一条基础 Antigravity 会话用于策略 1 复制测试
  const srcAgySid = "11111111-2222-4333-8444-555555555555";
  const srcAgyRecord = {
    id: srcAgySid,
    agentId: "antigravity",
    title: "架构重构讨论",
    cwd: "/home/agent/workspace",
    updatedAt: Date.now(),
    messages: [
      {id: "u1", role: "user", text: "请帮我设计多 Linux 环境管理方案", ts: 1000},
      {id: "a1", role: "assistant", text: "建议采用 Root chroot + PRoot 统一抽象与短 ID 目录。", ts: 2000},
    ],
  };
  await fs.writeFile(
    path.join(baseHome, ".galiais", "agent-sessions", "antigravity", `${srcAgySid}.json`),
    JSON.stringify(srcAgyRecord),
  );

  await test("1. 克隆三 Agent 配置完全隔离，编辑与零残留删除绝不污染基准层", async () => {
    const cxId = "cx_iso01";
    const ccId = "cc_iso02";
    const agId = "ag_iso03";
    await profileMgr.cloneAgentProfile({profileId: cxId, baseEngineId: "codex", baseHome, profilesRoot, options: {copyConfig: true, copyAuth: false}});
    await profileMgr.cloneAgentProfile({profileId: ccId, baseEngineId: "claude", baseHome, profilesRoot, options: {copyConfig: true, copyAuth: false}});
    await profileMgr.cloneAgentProfile({profileId: agId, baseEngineId: "antigravity", baseHome, profilesRoot, options: {copyConfig: true, copyAuth: false}});

    // 修改三个克隆体的独立配置文件
    await profileMgr.writeProfileConfigFile({profileId: cxId, baseEngineId: "codex", relPath: "codex/config.toml", content: 'model = "cloned-codex"\n', profilesRoot});
    await profileMgr.writeProfileConfigFile({profileId: ccId, baseEngineId: "claude", relPath: "claude/settings.json", content: '{"theme":"cloned-claude"}', profilesRoot});
    await profileMgr.writeProfileConfigFile({profileId: agId, baseEngineId: "antigravity", relPath: "gemini/GEMINI.md", content: "# Cloned Agy", profilesRoot});

    // 验证基础三 Agent 字节级零变化
    assert.equal(await fs.readFile(path.join(baseHome, ".codex", "config.toml"), "utf8"), baseCodexCfg);
    assert.equal(await fs.readFile(path.join(baseHome, ".claude", "settings.json"), "utf8"), baseClaudeCfg);
    assert.equal(await fs.readFile(path.join(baseHome, ".gemini", "GEMINI.md"), "utf8"), baseGeminiMd);

    // 验证克隆体读回的是各自修改后的值
    const cxRead = await profileMgr.readProfileConfigFile({profileId: cxId, baseEngineId: "codex", relPath: "codex/config.toml", profilesRoot});
    assert.ok(cxRead.content.includes("cloned-codex"));

    // 删除 cxId 与 ccId，验证目录彻底消失（零残留）且基准层完好
    await profileMgr.deleteAgentProfile({profileId: cxId, profilesRoot});
    await profileMgr.deleteAgentProfile({profileId: ccId, profilesRoot});
    await assert.rejects(() => fs.stat(path.join(profilesRoot, cxId)));
    await assert.rejects(() => fs.stat(path.join(profilesRoot, ccId)));
    assert.equal(await fs.readFile(path.join(baseHome, ".codex", "config.toml"), "utf8"), baseCodexCfg);
    assert.equal(await fs.readFile(path.join(baseHome, ".claude", "settings.json"), "utf8"), baseClaudeCfg);
  });

  await test("2. 拒绝删除或越界写入基础三 Agent", async () => {
    await assert.rejects(() => profileMgr.deleteAgentProfile({profileId: "codex", profilesRoot}));
    await assert.rejects(() => profileMgr.deleteAgentProfile({profileId: "claude", profilesRoot}));
    await assert.rejects(() => profileMgr.deleteAgentProfile({profileId: "antigravity", profilesRoot}));
    await assert.rejects(() => profileMgr.writeProfileConfigFile({
      profileId: "ag_iso03", baseEngineId: "antigravity", relPath: "../../home/.codex/config.toml", content: "hack", profilesRoot,
    }));
  });

  await test("3. extension-sync 与 account-pool 严格定向到克隆目录", async () => {
    const profilePaths = profileMgr.resolveProfilePaths("ag_iso03", {baseHome, profilesRoot});
    const res = await syncProfileExtensions({
      baseEngineId: "antigravity",
      profilePaths,
      registry: {
        mcpServers: [{id: "demo", name: "demo", enabled: true, transport: "stdio", command: "node", args: ["-v"], agents: ["antigravity"]}],
        instructions: [{id: "r1", title: "规则1", content: "只作用于克隆体", enabled: true, agents: ["antigravity"]}],
        skills: [],
        hooks: [],
      },
    });
    assert.equal(res.ok, true);
    assert.equal(await fs.readFile(path.join(baseHome, ".gemini", "GEMINI.md"), "utf8"), baseGeminiMd);
    const credFiles = getAgentCredentialFiles("codex", baseHome, {codexHome: path.join(profilesRoot, "cx_custom", "codex")});
    assert.ok(credFiles.every(f => f.path.includes("cx_custom")));
  });

  await test("4. 策略 1 跨环境会话复制（同引擎原生保真 + 跨引擎通用上下文桥接）", async () => {
    // 4a. 同引擎原生保真复制：antigravity -> ag_iso03
    const nativeCopy = await profileMgr.copySessionAcrossProfiles({
      sourceEngineId: "antigravity",
      sourceBaseEngineId: "antigravity",
      sourceSessionId: srcAgySid,
      targetEngineId: "ag_iso03",
      targetBaseEngineId: "antigravity",
      targetCwd: "/home/agent/alpine-proj",
      mode: "native",
      titlePrefix: "Alpine 副本",
      baseHome,
      profilesRoot,
    });
    assert.equal(nativeCopy.actualMode, "native");
    assert.notEqual(nativeCopy.newSessionId, srcAgySid);
    const copiedFile = path.join(profilesRoot, "ag_iso03", "sessions", `${nativeCopy.newSessionId}.json`);
    const copiedJson = JSON.parse(await fs.readFile(copiedFile, "utf8"));
    assert.equal(copiedJson.agentId, "ag_iso03");
    assert.equal(copiedJson.cwd, "/home/agent/alpine-proj");
    assert.equal(copiedJson.messages.length, 2);

    // 4b. 跨引擎通用上下文桥接：antigravity -> codex
    const bridgeCopy = await profileMgr.copySessionAcrossProfiles({
      sourceEngineId: "antigravity",
      sourceBaseEngineId: "antigravity",
      sourceSessionId: srcAgySid,
      targetEngineId: "codex",
      targetBaseEngineId: "codex",
      targetCwd: "/home/agent/workspace",
      mode: "native", // 跨引擎应自动降级为 context_bridge
      baseHome,
      profilesRoot,
    });
    assert.equal(bridgeCopy.actualMode, "context_bridge");
    assert.ok(bridgeCopy.bridgePrompt.includes("多 Linux 环境管理方案"));
  });

  await test("5. OCI 镜像解析与多架构选择", async () => {
    const r1 = ociPull.parseOciImageRef("alpine:3.21");
    assert.equal(r1.registry, "registry-1.docker.io");
    assert.equal(r1.repo, "library/alpine");
    assert.equal(r1.reference, "3.21");
    const r2 = ociPull.parseOciImageRef("ghcr.io/void-linux/void-glibc:latest");
    assert.equal(r2.registry, "ghcr.io");
    assert.equal(r2.repo, "void-linux/void-glibc");
    const picked = ociPull.selectPlatformManifest({
      manifests: [
        {digest: "sha256:amd", platform: {os: "linux", architecture: "amd64"}},
        {digest: "sha256:arm", platform: {os: "linux", architecture: "arm64"}},
      ],
    }, "arm64");
    assert.equal(picked?.digest, "sha256:arm");
    const parsedVers = ociPull.parseLxcVersionIndexHtml('<a href="../">../</a><a href="3.19/">3.19/</a><a href="3.21/">3.21/</a><a href="3.20/">3.20/</a>');
    assert.deepEqual(parsedVers, ["3.21", "3.20", "3.19"]);
    const buildDirs = ociPull.parseLxcBuildDirsHtml('<a href="20261205_07%3A42/">a</a><a href="20261207_07%3A42/">b</a><a href="20261206_07:42/">c</a>');
    assert.deepEqual(buildDirs, ["20261205_07%3A42", "20261206_07:42", "20261207_07%3A42"]);

    // 校验暂存区 .tar.xz 解包与越界拒绝
    const stageRoot = path.join(tmpRoot, "stage");
    const srcDir = path.join(tmpRoot, "tar-src");
    await fs.mkdir(stageRoot, {recursive: true});
    await fs.mkdir(srcDir, {recursive: true});
    await fs.writeFile(path.join(srcDir, "hello.txt"), "xz-ok");
    const {execFile} = await import("node:child_process");
    const {promisify} = await import("node:util");
    const execFileP = promisify(execFile);
    const tarEnv = {...process.env, PATH: `/opt/galiais-codex/usr/lib/chatgpt/resources:${process.env.PATH}`};
    const xzArchive = path.join(stageRoot, "sample.bin");
    await execFileP("tar", ["-cJf", xzArchive, "-C", srcDir, "hello.txt"], {env: tarEnv});
    assert.equal(await ociPull.detectArchiveCompression(xzArchive), "xz");
    const outDir = path.join(stageRoot, "extracted");
    const extRes = await ociPull.extractRootfsArchiveInStage({archivePath: xzArchive, destDir: outDir, allowedRoot: stageRoot});
    assert.equal(extRes.compression, "xz");
    assert.equal(await fs.readFile(path.join(outDir, "hello.txt"), "utf8"), "xz-ok");
    await assert.rejects(() => ociPull.extractRootfsArchiveInStage({archivePath: xzArchive, destDir: path.join(tmpRoot, "escape"), allowedRoot: stageRoot}));
  });

  await test("6. 多发行版识别、一键换源与核心包防误删护栏", async () => {
    const rawParsed = distroOps.parseOsRelease('ID=alpine\nVERSION_ID=3.21.3\nPRETTY_NAME="Alpine Linux v3.21"\n');
    assert.equal(rawParsed.ID, "alpine");
    const fakeAlpine = path.join(tmpRoot, "fake-alpine");
    await fs.mkdir(path.join(fakeAlpine, "etc"), {recursive: true});
    await fs.writeFile(path.join(fakeAlpine, "etc", "os-release"), 'ID=alpine\nVERSION_ID=3.21.3\nPRETTY_NAME="Alpine Linux v3.21"\n');
    const detected = await distroOps.detectDistro(fakeAlpine);
    assert.equal(detected.id, "alpine");
    assert.equal(detected.pkgManager, "apk");
    assert.equal(detected.isMusl, true);

    const alpineMirrors = distroOps.buildMirrorFiles({id: "alpine", versionId: "3.21"}, "tuna", "");
    assert.ok(alpineMirrors[0].content.includes("mirrors.tuna.tsinghua.edu.cn/alpine/v3.21"));
    const alpineEdgeMirrors = distroOps.buildMirrorFiles({id: "alpine", versionId: "edge"}, "tuna", "");
    assert.ok(alpineEdgeMirrors[0].content.includes("/alpine/edge/main"));
    assert.ok(!alpineEdgeMirrors[0].content.includes("/vedge/"));

    const ubuntuMirrors = distroOps.buildMirrorFiles({id: "ubuntu", versionId: "26.04"}, "ustc", "");
    assert.ok(ubuntuMirrors[0].content.includes("mirrors.ustc.edu.cn/ubuntu-ports resolute"));
    const debianSidMirrors = distroOps.buildMirrorFiles({id: "debian", versionId: "sid"}, "tuna", "");
    assert.ok(debianSidMirrors[0].content.includes(" sid main"));
    assert.ok(!debianSidMirrors[0].content.includes("sid-security"));

    // 防误删核心包护栏
    assert.throws(() => distroOps.buildPackageCommand("apt", "remove", ["libc6"]));
    assert.throws(() => distroOps.buildPackageCommand("apk", "remove", ["musl"]));
    const okInstall = distroOps.buildPackageCommand("apk", "install", ["git", "curl"]);
    assert.ok(Array.isArray(okInstall) && okInstall[0] === "apk" && okInstall.includes("git"));
  });

  await test("7. 多账号池对象形态 Token 解析、Null 清洗、备份恢复、导入导出与智能轮换", async () => {
    const {AccountPoolStore, inspectLiveAgentCredential, cleanAccountText} = await import("../runtime/account-pool.mjs");
    assert.equal(cleanAccountText(null), "");
    assert.equal(cleanAccountText("null"), "");
    assert.equal(cleanAccountText("Undefined"), "");
    assert.equal(cleanAccountText("  pro "), "pro");

    const acctHome = path.join(tmpRoot, "acct-home");
    const agyCliDir = path.join(acctHome, ".gemini", "antigravity-cli");
    const agyCacheDir = path.join(agyCliDir, "cache");
    await fs.mkdir(agyCacheDir, {recursive: true});
    const futureExp = new Date(Date.now() + 3600_000).toISOString();
    await fs.writeFile(path.join(agyCliDir, "antigravity-oauth-token"), JSON.stringify({
      token: {
        access_token: "at_obj_1",
        refresh_token: "rt_stable_alice_001",
        expiry: futureExp,
      },
      auth_method: "consumer",
      id_token_email: "alice.dev@gmail.com",
    }));
    await fs.writeFile(path.join(agyCacheDir, "acp-auth-state.json"), JSON.stringify({methodId: "oauth-personal"}));

    const live1 = inspectLiveAgentCredential("antigravity", acctHome);
    assert.equal(live1.exists, true);
    assert.equal(live1.email, "alice.dev@gmail.com");
    assert.equal(live1.authMode, "consumer");
    assert.ok(live1.tokenExpiresAt > Date.now());
    assert.equal(live1.tokenExpired, false);
    assert.ok(live1.files.acp_auth_state.includes("oauth-personal"));
    const rtHashBeforeRefresh = live1.rtHash;

    // 模拟 access_token 自动刷新后 rtHash 保持稳定（不因 access_token 变化产生重复槽位）
    await fs.writeFile(path.join(agyCliDir, "antigravity-oauth-token"), JSON.stringify({
      token: {
        access_token: "at_obj_2_refreshed",
        refresh_token: "rt_stable_alice_001",
        expiry: futureExp,
      },
      auth_method: "consumer",
      id_token_email: "alice.dev@gmail.com",
    }));
    const live2 = inspectLiveAgentCredential("antigravity", acctHome);
    assert.equal(live2.rtHash, rtHashBeforeRefresh);
    assert.notEqual(live2.credHash, live1.credHash);

    const store = new AccountPoolStore({home: acctHome});
    const saved = store.saveCurrentSnapshot("antigravity", {alias: "主力号", note: "日常开发"});
    assert.equal(saved.ok, true);
    assert.equal(saved.key, "alice.dev@gmail.com");

    // 模拟历史 pool.json 含字面量 "null" 字段，加载时应自动清洗为 null / 空
    const poolRaw = JSON.parse(await fs.readFile(store.poolPath, "utf8"));
    poolRaw.agents.antigravity.accounts["alice.dev@gmail.com"].tier = "null";
    poolRaw.agents.antigravity.accounts["alice.dev@gmail.com"].note = "undefined";
    await fs.writeFile(store.poolPath, JSON.stringify(poolRaw, null, 2));
    const cleaned = store.reconcileAgent("antigravity");
    assert.equal(cleaned.accounts[0].tier, null);
    assert.equal(cleaned.accounts[0].note, "");

    // 直接导入第二个原始凭据 JSON 并校验智能轮换
    const imp = store.importPoolBackup(JSON.stringify({
      token: {access_token: "at_bob", refresh_token: "rt_bob_222", expiry: futureExp},
      auth_method: "enterprise",
      id_token_email: "bob.work@gmail.com",
    }), {agentId: "antigravity", alias: "备用号", note: "企业通道"});
    assert.equal(imp.ok, true);
    assert.equal(imp.imported, 1);

    const rotated = store.switchToNextAvailable("antigravity");
    assert.equal(rotated.ok, true);
    assert.equal(rotated.activeKey, "bob.work@gmail.com");

    // 导出备份并向全新空目录恢复
    const backup = store.exportPoolBackup("antigravity");
    assert.equal(backup.schema, "solbraid.accounts.backup.v1");
    assert.equal(backup.totalSlots, 2);
    const freshHome = path.join(tmpRoot, "acct-fresh");
    const freshStore = new AccountPoolStore({home: freshHome});
    const impAll = freshStore.importPoolBackup(backup);
    assert.equal(impAll.ok, true);
    assert.equal(impAll.imported, 2);
    assert.equal(freshStore.reconcileAgent("antigravity").accounts.length, 2);

    // 模拟主 pool.json 损坏，校验自动从 pool.json.bak 恢复
    store.updateAccount("antigravity", "bob.work@gmail.com", {alias: "企业主力", priority: 10});
    await fs.writeFile(store.poolPath, "{broken-json", "utf8");
    const recovered = store.reconcileAgent("antigravity");
    assert.equal(recovered.accounts.length, 2);

    // Codex 原始 API Key 直接导入入池
    const codexImp = store.importPoolBackup("sk-test-1234567890abcdef", {agentId: "codex", alias: "OpenAI Key"});
    assert.equal(codexImp.ok, true);
    assert.equal(store.reconcileAgent("codex").accounts[0].authMode, "apiKey");
  });

  console.log(`\nALL ${passed} TESTS PASSED!`);
} finally {
  await fs.rm(tmpRoot, {recursive: true, force: true});
}
