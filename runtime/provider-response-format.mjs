import {parseSse, safeParseToolJson} from "./provider-translators.mjs";
const LIMIT = 16 * 1024 * 1024;
const isStream = response => /text\/event-stream/i.test(response.headers.get("content-type") || "");

function jsonFrames(protocol, data) {
  const frames = [];
  let sequence = 0;
  const emit = (event, value) => frames.push((event ? `event: ${event}\n` : "") + `data: ${JSON.stringify(value)}\n\n`);
  const event = (type, value = {}) => emit(type, {type, ...value, sequence_number: sequence++});
  if (data.error || data.status === "failed") throw new Error(data.error?.message || "Upstream model request failed");
  if (protocol === "google_gemini") { emit(null, data); return frames; }
  if (protocol === "openai_chat") {
    if (!Array.isArray(data.choices) || !data.choices.length) throw new Error("Upstream returned no completion");
    const {choices, usage, ...meta} = data;
    for (const choice of choices) {
      const {message, ...rest} = choice;
      const delta = {...message};
      if (delta.tool_calls) delta.tool_calls = delta.tool_calls.map((call, index) => ({...call, index}));
      emit(null, {...meta, object: "chat.completion.chunk", choices: [{...rest, delta, finish_reason: null}]});
      emit(null, {...meta, object: "chat.completion.chunk", choices: [{index: choice.index, delta: {}, finish_reason: choice.finish_reason}]});
    }
    if (usage) emit(null, {...meta, object: "chat.completion.chunk", choices: [], usage});
    frames.push("data: [DONE]\n\n");
  } else if (protocol === "anthropic_messages") {
    if (!Array.isArray(data.content)) throw new Error("Upstream returned no message content");
    emit("message_start", {type: "message_start", message: {...data, content: [], stop_reason: null, stop_sequence: null, usage: {...data.usage, output_tokens: 0}}});
    for (const [index, block] of data.content.entries()) {
      const start = {...block};
      const deltas = [];
      if (block.type === "text") { start.text = ""; deltas.push({type: "text_delta", text: block.text || ""}); }
      if (block.type === "thinking") {
        start.thinking = ""; start.signature = "";
        deltas.push({type: "thinking_delta", thinking: block.thinking || ""});
        if (block.signature) deltas.push({type: "signature_delta", signature: block.signature});
      }
      if (block.type === "tool_use" || block.type === "server_tool_use") { start.input = {}; deltas.push({type: "input_json_delta", partial_json: JSON.stringify(block.input ?? {})}); }
      emit("content_block_start", {type: "content_block_start", index, content_block: start});
      for (const delta of deltas) emit("content_block_delta", {type: "content_block_delta", index, delta});
      emit("content_block_stop", {type: "content_block_stop", index});
    }
    emit("message_delta", {type: "message_delta", delta: {stop_reason: data.stop_reason, stop_sequence: data.stop_sequence}, usage: data.usage});
    emit("message_stop", {type: "message_stop"});
  } else {
    if (!Array.isArray(data.output)) throw new Error("Upstream returned no response output");
    event("response.created", {response: {...data, status: "in_progress", output: []}});
    event("response.in_progress", {response: {...data, status: "in_progress", output: []}});
    for (const [output_index, item] of data.output.entries()) {
      const ref = {item_id: item.id, output_index};
      const start = {...item, status: "in_progress"};
      if (item.type === "message") start.content = [];
      if (item.type === "reasoning") start.summary = [];
      if (item.type === "function_call") start.arguments = "";
      if (item.type === "custom_tool_call") start.input = "";
      event("response.output_item.added", {output_index, item: start});
      if (item.type === "message") for (const [content_index, part] of (item.content || []).entries()) {
        const key = part.type === "refusal" ? "refusal" : "text";
        event("response.content_part.added", {...ref, content_index, part: {...part, [key]: ""}});
        const kind = part.type === "refusal" ? "refusal" : "output_text";
        if (part[key]) event(`response.${kind}.delta`, {...ref, content_index, delta: part[key]});
        event(`response.${kind}.done`, {...ref, content_index, [key]: part[key] || ""});
        event("response.content_part.done", {...ref, content_index, part});
      }
      if (item.type === "reasoning") for (const [summary_index, part] of (item.summary || []).entries()) {
        event("response.reasoning_summary_part.added", {...ref, summary_index, part: {...part, text: ""}});
        event("response.reasoning_summary_text.delta", {...ref, summary_index, delta: part.text || ""});
        event("response.reasoning_summary_text.done", {...ref, summary_index, text: part.text || ""});
        event("response.reasoning_summary_part.done", {...ref, summary_index, part});
      }
      if (["function_call", "custom_tool_call"].includes(item.type)) {
        const key = item.type === "function_call" ? "arguments" : "input";
        const kind = item.type === "function_call" ? "function_call_arguments" : "custom_tool_call_input";
        event(`response.${kind}.delta`, {...ref, delta: item[key] || ""});
        event(`response.${kind}.done`, {...ref, [key]: item[key] || ""});
      }
      event("response.output_item.done", {output_index, item});
    }
    event(data.status === "incomplete" ? "response.incomplete" : "response.completed", {response: data});
  }
  return frames;
}

async function collectJson(upstream, protocol) {
  let result = {}, complete = false, size = 0;
  const choices = new Map(), blocks = [], inputs = new Map(), candidates = new Map(), output = [];
  for await (const frame of parseSse(upstream.body)) {
    size += Buffer.byteLength(frame.data);
    if (size > LIMIT) throw new Error("Model response exceeded 16 MB");
    if (frame.data === "[DONE]") continue;
    const data = JSON.parse(frame.data);
    if (data.error || data.type === "error") throw new Error(data.error?.message || "Upstream model request failed");
    if (protocol === "openai_responses") {
      if (data.type === "response.output_item.done") output[data.output_index] = data.item;
      if (["response.completed", "response.incomplete"].includes(data.type)) {
        result = {...data.response, output: data.response?.output ?? output.filter(Boolean)};
        complete = true;
      }
    } else if (protocol === "anthropic_messages") {
      if (data.type === "message_start") result = {...data.message};
      if (data.type === "content_block_start") blocks[data.index] = {...data.content_block};
      if (data.type === "content_block_delta") {
        const block = blocks[data.index];
        if (!block) throw new Error("Content delta arrived before its block");
        const delta = data.delta || {};
        if (delta.type === "text_delta") block.text = (block.text || "") + delta.text;
        else if (delta.type === "thinking_delta") block.thinking = (block.thinking || "") + delta.thinking;
        else if (delta.type === "signature_delta") block.signature = (block.signature || "") + delta.signature;
        else if (delta.type === "input_json_delta") inputs.set(data.index, (inputs.get(data.index) || "") + delta.partial_json);
        else if (delta.type === "citations_delta") block.citations = [...(block.citations || []), delta.citation];
      }
      if (data.type === "message_delta") result = {...result, ...data.delta, usage: {...result.usage, ...data.usage}};
      if (data.type === "message_stop") complete = true;
    } else if (protocol === "openai_chat") {
      const {choices: updates, ...meta} = data;
      result = {...result, ...meta, object: "chat.completion"};
      for (const choice of updates || []) {
        const index = choice.index ?? 0;
        const prev = choices.get(index) || {index, message: {role: "assistant", content: null}, finish_reason: null};
        const delta = choice.delta || choice.message || {};
        for (const [key, value] of Object.entries(delta)) {
          if (key === "tool_calls") {
            const calls = prev.message.tool_calls ||= [];
            for (const change of value) {
              const slot = change.index ?? 0;
              const call = calls[slot] ||= {id: "", type: "function", function: {name: "", arguments: ""}};
              if (change.id) call.id = change.id;
              if (change.type) call.type = change.type;
              for (const [key, value] of Object.entries(change)) if (!["index", "id", "type", "function", "custom"].includes(key)) call[key] = value;
              for (const kind of ["function", "custom"]) if (change[kind]) {
                const target = call[kind] ||= {};
                if (kind === "custom") delete call.function;
                for (const [field, part] of Object.entries(change[kind])) target[field] = typeof part === "string" ? (target[field] || "") + part : part;
              }
            }
          } else if (key === "function_call" || key === "audio") {
            const target = prev.message[key] ||= {};
            for (const [field, part] of Object.entries(value || {})) target[field] = typeof part === "string" && ["name", "arguments", "data", "transcript"].includes(field) ? (target[field] || "") + part : part;
          } else if (Array.isArray(value)) prev.message[key] = [...(prev.message[key] || []), ...value];
          else if (typeof value === "string" && key !== "role") prev.message[key] = (prev.message[key] || "") + value;
          else if (value != null) prev.message[key] = value;
        }
        if (choice.logprobs) {
          prev.logprobs ||= {};
          for (const [key, value] of Object.entries(choice.logprobs)) prev.logprobs[key] = Array.isArray(value) ? [...(prev.logprobs[key] || []), ...value] : value;
        }
        if (choice.finish_reason) prev.finish_reason = choice.finish_reason;
        choices.set(index, prev);
      }
      complete = choices.size > 0 && [...choices.values()].every(c => c.finish_reason);
    } else {
      const {candidates: updates, ...meta} = data;
      result = {...result, ...meta};
      for (const candidate of updates || []) {
        const index = candidate.index ?? 0;
        const prev = candidates.get(index);
        const parts = [...(prev?.content?.parts || []), ...(candidate.content?.parts || [])];
        candidates.set(index, {...prev, ...candidate, content: {...prev?.content, ...candidate.content, parts}});
      }
      complete = Boolean(data.promptFeedback?.blockReason) || candidates.size > 0 && [...candidates.values()].every(c => c.finishReason);
    }
  }
  if (!complete) throw new Error("Model response stream ended before completion");
  if (protocol === "anthropic_messages") {
    for (const [index, input] of inputs) blocks[index].input = safeParseToolJson(input).obj;
    result.content = blocks.filter(Boolean);
  }
  if (protocol === "openai_chat") result.choices = [...choices.values()];
  if (protocol === "google_gemini") result.candidates = [...candidates.values()];
  return result;
}

async function readBoundedText(upstream) {
  const reader = upstream.body.getReader();
  let size = 0;
  const chunks = [];
  try {
    for (;;) {
      const {value, done} = await reader.read();
      if (done) break;
      size += value.byteLength;
      if (size > LIMIT) { await reader.cancel(); throw new Error("Model response exceeded 16 MB"); }
      chunks.push(value);
    }
  } finally { reader.releaseLock(); }
  return Buffer.concat(chunks).toString("utf8");
}

function looksLikeSseText(text) {
  const trimmed = String(text || "").trimStart();
  return /^(?:data:|event:|:|id:|retry:)/i.test(trimmed);
}

/** Keep the CLI's transport contract independent of the provider's transport setting. */
export async function matchResponseTransport(upstream, protocol, requestedStream) {
  if (!upstream.ok || !protocol) return upstream;
  const ctIsStream = isStream(upstream);
  if (ctIsStream && requestedStream) return upstream;
  const headers = new Headers(upstream.headers);
  headers.delete("content-length"); headers.delete("content-encoding");
  if (!ctIsStream) {
    // 非标准中转常将 SSE 错标为 text/plain 或 application/octet-stream，按首字节自动分辨
    const ct = (upstream.headers.get("content-type") || "").toLowerCase();
    if (!requestedStream && ct.includes("json")) return upstream;
    const rawText = await readBoundedText(upstream);
    const bodyIsSse = looksLikeSseText(rawText);
    if (requestedStream && bodyIsSse) {
      headers.set("content-type", "text/event-stream; charset=utf-8");
      const response = new Response(rawText, {status: upstream.status, headers});
      response.providerStreamed = true;
      return response;
    }
    if (!requestedStream && !bodyIsSse) {
      headers.set("content-type", ct || "application/json");
      const response = new Response(rawText, {status: upstream.status, headers});
      response.providerStreamed = false;
      return response;
    }
    if (!requestedStream && bodyIsSse) {
      const synthetic = new Response(rawText, {status: upstream.status, headers: {"content-type": "text/event-stream; charset=utf-8"}});
      const data = await collectJson(synthetic, protocol);
      headers.set("content-type", "application/json");
      const response = new Response(JSON.stringify(data), {status: upstream.status, headers});
      response.providerStreamed = true;
      return response;
    }
    const data = JSON.parse(rawText);
    headers.set("content-type", "text/event-stream; charset=utf-8");
    const body = jsonFrames(protocol, data).join("");
    if (Buffer.byteLength(body) > LIMIT * 4) throw new Error("Model response exceeded the transport limit");
    const response = new Response(body, {status: upstream.status, headers});
    response.providerStreamed = false;
    return response;
  }
  const data = await collectJson(upstream, protocol);
  headers.set("content-type", "application/json");
  const body = JSON.stringify(data);
  if (Buffer.byteLength(body) > LIMIT * 4) throw new Error("Model response exceeded the transport limit");
  const response = new Response(body, {status: upstream.status, headers});
  response.providerStreamed = true;
  return response;
}
