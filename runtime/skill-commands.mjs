const SKILL_COMMAND_PREFIX = "skill:";
const PROTOCOL_CONTROL_COMMANDS = new Set(["compact"]);

function cleanCommandName(value) {
  return String(value || "").trim().replace(/^\//, "");
}

function commandArgumentHint(command) {
  const explicit = String(command?.argumentHint || "").trim();
  if (explicit) return explicit;
  const hinted = command?.input && typeof command.input === "object" ? command.input.hint : "";
  return String(hinted || "").trim();
}

/**
 * Normalize agent-native skill commands (`skill:<name>`) into user-facing
 * slash aliases (`<name>`) while preserving the canonical invocation.
 * Friendly names are skipped when a non-skill command already owns them.
 */
export function normalizeSkillCommands(rawCommands) {
  const entries = (Array.isArray(rawCommands) ? rawCommands : [])
    .map(command => ({
      name: cleanCommandName(command?.name),
      description: String(command?.description || command?.source || ""),
      source: String(command?.source || ""),
      argumentHint: commandArgumentHint(command),
    }))
    .filter(command => command.name);
  const reserved = new Set([
    ...PROTOCOL_CONTROL_COMMANDS,
    ...entries
      .filter(command => command.source !== "skill" && !command.name.startsWith(SKILL_COMMAND_PREFIX))
      .map(command => command.name),
  ]);
  const commands = [];
  const aliases = new Map();
  const emitted = new Set();
  for (const entry of entries) {
    const prefixed = entry.name.startsWith(SKILL_COMMAND_PREFIX);
    const isSkill = entry.source === "skill" || prefixed;
    if (!isSkill) {
      if (emitted.has(entry.name)) continue;
      emitted.add(entry.name);
      commands.push({
        name: entry.name,
        description: entry.description,
        ...(entry.argumentHint ? {argumentHint: entry.argumentHint} : {}),
      });
      continue;
    }
    const skillName = prefixed ? entry.name.slice(SKILL_COMMAND_PREFIX.length) : entry.name;
    if (!skillName) continue;
    const canonical = prefixed ? entry.name : `${SKILL_COMMAND_PREFIX}${entry.name}`;
    if (reserved.has(skillName) || aliases.has(skillName)) {
      if (emitted.has(canonical)) continue;
      emitted.add(canonical);
      commands.push({
        name: canonical,
        description: entry.description,
        ...(entry.argumentHint ? {argumentHint: entry.argumentHint} : {}),
      });
      continue;
    }
    emitted.add(skillName);
    aliases.set(skillName, canonical);
    commands.push({
      name: skillName,
      description: entry.description,
      aliases: [canonical],
      ...(entry.argumentHint ? {argumentHint: entry.argumentHint} : {}),
    });
  }
  return {commands, aliases};
}

/**
 * Rewrite a leading friendly skill alias (`/pua ...`) into the agent-native
 * command (`/skill:pua ...`). Text without a matching alias is untouched.
 */
export function rewriteSkillCommandInvocation(text, aliases) {
  if (typeof text !== "string" || !text.startsWith("/")) return text;
  if (!(aliases instanceof Map) || aliases.size === 0) return text;
  const boundary = text.search(/\s/);
  const token = boundary < 0 ? text.slice(1) : text.slice(1, boundary);
  const canonical = aliases.get(token);
  if (!canonical) return text;
  const tail = boundary < 0 ? "" : ` ${text.slice(boundary + 1)}`;
  return `/${canonical}${tail}`;
}
