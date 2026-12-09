export const REASONING_EFFORTS = ["none", "minimal", "low", "medium", "high", "xhigh", "max", "ultra"];
export const SERVICE_TIERS = ["auto", "default", "flex", "priority", "ultrafast"];
const SAFE_OPTION_TOKEN_RE = /^[a-zA-Z0-9][a-zA-Z0-9._-]{0,47}$/;

export function isValidOptionToken(value) {
  return typeof value === "string" && SAFE_OPTION_TOKEN_RE.test(value.trim());
}

// Custom models use the gateway's upstream capabilities, not agy's built-in model catalog.
// Carry the selection in the local route so concurrent sessions and later turns cannot race.
export function agyModelOptions(env, effort, customProvider) {
  const nextEnv = {...env};
  if (!effort) return {env: nextEnv, args: []};
  const clean = typeof effort === "string" ? effort.trim() : "";
  if (!customProvider) {
    if (!REASONING_EFFORTS.includes(clean)) throw new Error(`未知推理强度：${effort}`);
    return {env: nextEnv, args: ["--effort", clean]};
  }
  if (!isValidOptionToken(clean)) throw new Error(`未知推理强度：${effort}`);
  for (const key of ["GOOGLE_GEMINI_BASE_URL", "GEMINI_API_BASE_URL", "AGY_LLM_GATEWAY_URL"]) {
    if (!nextEnv[key]) continue;
    const url = new URL(nextEnv[key]);
    if (url.hostname !== "127.0.0.1") throw new Error("自定义模型推理强度需要本地服务商网关");
    url.pathname = url.pathname.replace(/\/$/, "").replace(/\/effort\/[a-zA-Z0-9._-]+$/, "") + `/effort/${encodeURIComponent(clean)}`;
    nextEnv[key] = url.toString().replace(/\/$/, "");
  }
  return {env: nextEnv, args: []};
}

export function applyGatewayEffort(body, protocol, effort, model = "") {
  if (!effort) return body;
  if (!isValidOptionToken(effort)) throw new Error(`未知推理强度：${effort}`);
  if (protocol === "openai_responses") return {...body, reasoning: {...body.reasoning, effort}};
  if (protocol === "openai_chat") return {...body, reasoning_effort: effort};
  if (protocol === "anthropic_messages") {
    if (effort === "none") {
      const next = {...body, thinking: {type: "disabled"}};
      if (next.output_config) {
        const oc = {...next.output_config};
        delete oc.effort;
        next.output_config = oc;
      }
      return next;
    }
    const anthropicEffort = effort === "minimal" ? "low" : effort === "ultra" ? "max" : effort;
    return {...body, thinking: {type: "adaptive"}, output_config: {...body.output_config, effort: anthropicEffort}};
  }
  if (protocol === "google_gemini") {
    const budgetMap = {none: 0, minimal: 512, low: 1024, medium: 8192, high: 24576, xhigh: 32768, max: -1, ultra: -1};
    const thinkingConfig = /gemini-2[.]5/i.test(model) && Object.prototype.hasOwnProperty.call(budgetMap, effort)
      ? {thinkingBudget: budgetMap[effort], includeThoughts: effort !== "none"}
      : effort === "none"
        ? {thinkingBudget: 0, includeThoughts: false}
        : {thinkingLevel: effort === "ultra" ? "max" : effort, includeThoughts: true};
    return {...body, generationConfig: {...body.generationConfig, thinkingConfig}};
  }
  throw new Error(`协议 ${protocol} 尚未声明推理强度参数`);
}
