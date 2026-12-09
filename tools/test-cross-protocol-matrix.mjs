import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import http from "node:http";
import {spawn} from "node:child_process";
import {createInterface} from "node:readline";

const TINY_PNG_B64 = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==";
const TINY_GIF_B64 = "R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7";
const LONG_TOOL_NAME = "mcp__ultra_long_workspace_filesystem_server__read_project_configuration_file";
const COMPLEX_SCHEMA = {
  $schema: "https://json-schema.org/draft/2020-12/schema",
  type: "object",
  additionalProperties: false,
  $defs: {
    mode: {type: "string", enum: ["fast", "deep"]},
    node: {type: "object", properties: {child: {$ref: "#/$defs/node"}}},
  },
  properties: {
    file: {type: "string", format: "uri-reference", "x-ui-hint": "path"},
    kind: {const: "config"},
    mode: {$ref: "#/$defs/mode"},
    tags: {type: "array"},
    merged: {allOf: [{type: "object", properties: {a: {type: "string"}}}, {type: "object", properties: {b: {type: "integer"}}}]},
    nullable: {anyOf: [{type: "string"}, {type: "null"}]},
    flag: true,
    tree: {$ref: "#/$defs/node"},
  },
  required: ["file", "nonexistent_key"],
};

const frame = (data, event) => (event ? `event: ${event}\n` : "") + `data: ${JSON.stringify(data)}\n\n`;

function validateStrictGeminiSchema(schema, ctx = "root") {
  assert.ok(schema && typeof schema === "object", `${ctx}: schema must be object`);
  for (const forbidden of ["$schema", "$defs", "definitions", "$ref", "additionalProperties", "allOf", "oneOf", "const", "x-ui-hint"]) {
    assert.equal(forbidden in schema, false, `${ctx}: forbidden Gemini schema key "${forbidden}" present`);
  }
  if (schema.type === "ARRAY") assert.ok(schema.items, `${ctx}: ARRAY must have items`);
  if (schema.required && schema.properties) {
    for (const r of schema.required) assert.ok(r in schema.properties, `${ctx}: dangling required "${r}"`);
  }
  if (schema.properties) {
    for (const [k, v] of Object.entries(schema.properties)) validateStrictGeminiSchema(v, `${ctx}.${k}`);
  }
  if (schema.items) validateStrictGeminiSchema(schema.items, `${ctx}[]`);
  if (Array.isArray(schema.anyOf)) schema.anyOf.forEach((v, i) => validateStrictGeminiSchema(v, `${ctx}.anyOf[${i}]`));
}

function validateStrictUpstream(protocol, body, req, state) {
  if (protocol === "openai_responses") {
    assert.equal("stop" in body, false, "OpenAI Responses rejects top-level stop");
    const calls = new Set();
    for (const it of body.input || []) {
      if (it.type === "function_call") {
        assert.ok(String(it.name || "").length <= 64, `Responses tool name > 64: ${it.name}`);
        calls.add(it.call_id);
      } else if (it.type === "function_call_output") {
        assert.ok(calls.has(it.call_id), `Responses orphan function_call_output ${it.call_id}`);
      }
    }
    for (const t of body.tools || []) {
      if (t.type === "function") assert.ok(String(t.name || "").length <= 64, `Responses decl > 64: ${t.name}`);
    }
  } else if (protocol === "openai_chat") {
    const validIds = new Set();
    for (const m of body.messages || []) {
      if (m.role === "assistant" && Array.isArray(m.tool_calls)) {
        for (const tc of m.tool_calls) {
          assert.ok(String(tc.function?.name || "").length <= 64, `Chat call > 64: ${tc.function?.name}`);
          validIds.add(tc.id);
        }
      }
      if (m.role === "tool") {
        assert.equal(typeof m.content, "string", "Chat role=tool must be string (media must split to user msg)");
        assert.ok(validIds.has(m.tool_call_id), `Chat orphan tool message ${m.tool_call_id}`);
      }
    }
    for (const t of body.tools || []) {
      assert.ok(String(t.function?.name || "").length <= 64, `Chat tool decl > 64: ${t.function?.name}`);
    }
  } else if (protocol === "anthropic_messages") {
    if (body.thinking?.type === "enabled") {
      assert.equal("temperature" in body, false, "Anthropic rejects temperature when thinking enabled");
    }
    let pendingIds = [];
    for (const m of body.messages || []) {
      assert.ok(Array.isArray(m.content) ? m.content.length > 0 : Boolean(m.content), "Anthropic empty content");
      const blocks = Array.isArray(m.content) ? m.content : [];
      if (m.role === "assistant") {
        assert.equal(pendingIds.length, 0, `Anthropic unanswered tool_use before assistant: ${pendingIds}`);
        for (const b of blocks) {
          if (b.type === "thinking") assert.ok(typeof b.signature === "string" && b.signature.length > 0, "Anthropic rejects unsigned thinking block");
          if (b.type === "tool_use") {
            assert.match(String(b.id || ""), /^[a-zA-Z0-9_-]{1,64}$/, `Invalid Anthropic tool_use.id: ${b.id}`);
            pendingIds.push(b.id);
          }
        }
      } else if (m.role === "user") {
        const resIds = blocks.filter(b => b.type === "tool_result").map(b => b.tool_use_id);
        for (const id of resIds) assert.ok(pendingIds.includes(id), `Anthropic orphan tool_result ${id}`);
        if (pendingIds.length) {
          assert.equal(resIds.length, pendingIds.length, `Anthropic tool_result count mismatch`);
          pendingIds = [];
        }
      }
    }
  } else if (protocol === "google_gemini") {
    for (const tool of body.tools || []) {
      for (const fn of tool.functionDeclarations || []) {
        assert.ok(String(fn.name || "").length <= 64, `Gemini decl > 64: ${fn.name}`);
        if (fn.parameters) validateStrictGeminiSchema(fn.parameters, fn.name);
      }
    }
    let pendingCalls = 0;
    for (const c of body.contents || []) {
      if (c.role === "model") {
        let firstFcChecked = false;
        for (const p of c.parts || []) {
          assert.equal(Boolean(p.functionResponse || p.function_response), false, "Gemini forbids functionResponse in role=model");
          if (p.functionCall) {
            pendingCalls++;
            if (!firstFcChecked) {
              assert.ok(typeof p.thoughtSignature === "string" && p.thoughtSignature.length > 0, "Gemini 3/4 requires thoughtSignature on first functionCall");
              firstFcChecked = true;
            }
          }
        }
      } else {
        const resps = (c.parts || []).filter(p => p.functionResponse);
        if (pendingCalls > 0) {
          assert.equal(resps.length, pendingCalls, `Gemini functionResponse count ${resps.length} !== functionCall count ${pendingCalls}`);
          pendingCalls = 0;
        } else {
          assert.equal(resps.length, 0, "Gemini orphan functionResponse");
        }
      }
    }
  }
}

function getUpstreamToolName(protocol, body) {
  if (protocol === "openai_responses") return body.tools?.find(t => t.type === "function")?.name || "read_file";
  if (protocol === "openai_chat") return body.tools?.[0]?.function?.name || "read_file";
  if (protocol === "anthropic_messages") return body.tools?.[0]?.name || "read_file";
  return body.tools?.[0]?.functionDeclarations?.[0]?.name || "read_file";
}

function hasToolResultInRequest(protocol, body) {
  if (protocol === "openai_responses") return (body.input || []).some(i => i.type === "function_call_output" || i.type === "custom_tool_call_output");
  if (protocol === "openai_chat") return (body.messages || []).some(m => m.role === "tool");
  if (protocol === "anthropic_messages") return (body.messages || []).some(m => Array.isArray(m.content) && m.content.some(b => b.type === "tool_result"));
  return (body.contents || []).some(c => (c.parts || []).some(p => p.functionResponse || p.function_response));
}

function buildStrictUpstreamResponse(protocol, body, stream, turn2, opts = {}) {
  const toolName = getUpstreamToolName(protocol, body);
  const callId = opts.callId || "call_mx_1";
  const args = opts.args || {file: "package.json", kind: "config", mode: "fast"};
  if (protocol === "openai_responses") {
    const output = turn2
      ? [
        {id: "rs_2", type: "reasoning", status: "completed", summary: [{type: "summary_text", text: "Verified tool output"}]},
        {id: "msg_2", type: "message", status: "completed", role: "assistant", content: [{type: "output_text", text: "FINAL_OK", annotations: []}]},
      ]
      : [
        {id: "rs_1", type: "reasoning", status: "completed", summary: [{type: "summary_text", text: "Need config file"}]},
        {id: "fc_1", type: "function_call", status: "completed", call_id: callId, name: toolName, arguments: JSON.stringify(args)},
      ];
    const resp = {id: "resp_up", object: "response", status: "completed", model: body.model, output, usage: {input_tokens: 40, output_tokens: 12, total_tokens: 52, input_tokens_details: {cached_tokens: 10}}};
    if (!stream) return {ct: "application/json", body: JSON.stringify(resp)};
    const evs = [frame({type: "response.created", response: {...resp, status: "in_progress", output: []}}, "response.created")];
    if (turn2) {
      evs.push(frame({type: "response.reasoning_summary_text.delta", delta: "Verified tool output"}, "response.reasoning_summary_text.delta"));
      evs.push(frame({type: "response.output_text.delta", delta: "FINAL_OK"}, "response.output_text.delta"));
    } else {
      evs.push(frame({type: "response.reasoning_summary_text.delta", delta: "Need config file"}, "response.reasoning_summary_text.delta"));
      evs.push(frame({type: "response.output_item.added", output_index: 1, item: {...output[1], arguments: ""}}, "response.output_item.added"));
      evs.push(frame({type: "response.function_call_arguments.delta", output_index: 1, delta: JSON.stringify(args)}, "response.function_call_arguments.delta"));
      evs.push(frame({type: "response.output_item.done", output_index: 1, item: output[1]}, "response.output_item.done"));
    }
    evs.push(frame({type: "response.completed", response: resp}, "response.completed"));
    return {ct: "text/event-stream", body: evs.join("")};
  }
  if (protocol === "openai_chat") {
    const usage = {prompt_tokens: 40, completion_tokens: 12, total_tokens: 52, prompt_tokens_details: {cached_tokens: 10}};
    if (!stream) {
      const msg = turn2
        ? {role: "assistant", content: "FINAL_OK", reasoning_details: [{type: "reasoning.text", text: "Verified tool output"}]}
        : {role: "assistant", content: null, reasoning_content: "Need config file", tool_calls: [{id: callId, type: "function", function: {name: toolName, arguments: JSON.stringify(args)}}]};
      return {ct: "application/json", body: JSON.stringify({id: "chat_up", object: "chat.completion", model: body.model, choices: [{index: 0, message: msg, finish_reason: turn2 ? "stop" : "tool_calls"}], usage})};
    }
    const evs = [": ping keepalive\n\n"];
    if (turn2) {
      evs.push(frame({id: "chat_up", object: "chat.completion.chunk", choices: [{index: 0, delta: {role: "assistant", reasoning_details: [{type: "reasoning.text", text: "Verified tool output"}]}, finish_reason: null}]}));
      evs.push(frame({id: "chat_up", object: "chat.completion.chunk", choices: [{index: 0, delta: {content: "FINAL_OK"}, finish_reason: "stop"}], usage}));
    } else {
      evs.push(frame({id: "chat_up", object: "chat.completion.chunk", choices: [{index: 0, delta: {role: "assistant", reasoning_content: "Need config file"}, finish_reason: null}]}));
      evs.push(frame({id: "chat_up", object: "chat.completion.chunk", choices: [{index: 0, delta: {tool_calls: [{index: 0, id: callId, type: "function", function: {name: toolName, arguments: ""}}]}, finish_reason: null}]}));
      evs.push(frame({id: "chat_up", object: "chat.completion.chunk", choices: [{index: 0, delta: {tool_calls: [{index: 0, function: {arguments: JSON.stringify(args)}}]}, finish_reason: "tool_calls"}], usage}));
    }
    evs.push("data: [DONE]\n\n");
    return {ct: opts.mislabeledCt || "text/event-stream", body: evs.join("")};
  }
  if (protocol === "anthropic_messages") {
    const usage = {input_tokens: 30, cache_read_input_tokens: 10, output_tokens: 12};
    const content = turn2
      ? [{type: "thinking", thinking: "Verified tool output", signature: "sig_anth_2"}, {type: "text", text: "FINAL_OK"}]
      : [{type: "thinking", thinking: "Need config file", signature: "sig_anth_1"}, {type: "tool_use", id: callId, name: toolName, input: args}];
    const msg = {id: "msg_up", type: "message", role: "assistant", model: body.model, content, stop_reason: turn2 ? "end_turn" : "tool_use", stop_sequence: null, usage};
    if (!stream) return {ct: "application/json", body: JSON.stringify(msg)};
    const evs = [frame({type: "message_start", message: {...msg, content: [], stop_reason: null}}, "message_start")];
    content.forEach((b, index) => {
      if (b.type === "thinking") {
        evs.push(frame({type: "content_block_start", index, content_block: {type: "thinking", thinking: "", signature: ""}}, "content_block_start"));
        evs.push(frame({type: "content_block_delta", index, delta: {type: "thinking_delta", thinking: b.thinking}}, "content_block_delta"));
        evs.push(frame({type: "content_block_delta", index, delta: {type: "signature_delta", signature: b.signature}}, "content_block_delta"));
      } else if (b.type === "text") {
        evs.push(frame({type: "content_block_start", index, content_block: {type: "text", text: ""}}, "content_block_start"));
        evs.push(frame({type: "content_block_delta", index, delta: {type: "text_delta", text: b.text}}, "content_block_delta"));
      } else if (b.type === "tool_use") {
        evs.push(frame({type: "content_block_start", index, content_block: {type: "tool_use", id: b.id, name: b.name, input: {}}}, "content_block_start"));
        evs.push(frame({type: "content_block_delta", index, delta: {type: "input_json_delta", partial_json: JSON.stringify(b.input)}}, "content_block_delta"));
      }
      evs.push(frame({type: "content_block_stop", index}, "content_block_stop"));
    });
    evs.push(frame({type: "message_delta", delta: {stop_reason: msg.stop_reason, stop_sequence: null}, usage}, "message_delta"));
    evs.push(frame({type: "message_stop"}, "message_stop"));
    return {ct: "text/event-stream", body: evs.join("")};
  }
  const parts = turn2
    ? [{text: "Verified tool output", thought: true, thoughtSignature: "REAL_SIG_T2"}, {text: "FINAL_OK"}]
    : [{text: "Need config file", thought: true, thoughtSignature: "REAL_SIG_GEMINI_4"}, {functionCall: {id: callId, name: toolName, args}, thoughtSignature: "REAL_SIG_GEMINI_4"}];
  const payload = {candidates: [{index: 0, content: {role: "model", parts}, finishReason: "STOP"}], usageMetadata: {promptTokenCount: 40, candidatesTokenCount: 8, thoughtsTokenCount: 4, cachedContentTokenCount: 10, totalTokenCount: 52}};
  const wrapped = opts.cloudCodeEnvelope ? {response: payload} : payload;
  return stream ? {ct: "text/event-stream", body: frame(wrapped)} : {ct: "application/json", body: JSON.stringify(wrapped)};
}

function parseSseFrames(text) {
  const frames = [];
  let ev = "", data = [];
  for (const rawLine of text.split(/\r?\n/)) {
    if (rawLine === "") {
      if (data.length) {
        const joined = data.join("\n").trim();
        if (joined && joined !== "[DONE]") {
          try { frames.push({event: ev, json: JSON.parse(joined)}); } catch {}
        }
        ev = ""; data = [];
      }
    } else if (rawLine.startsWith("event:")) ev = rawLine.slice(6).trim();
    else if (rawLine.startsWith("data:")) data.push(rawLine.slice(5).trimStart());
  }
  if (data.length) {
    const joined = data.join("\n").trim();
    if (joined && joined !== "[DONE]") {
      try { frames.push({event: ev, json: JSON.parse(joined)}); } catch {}
    }
  }
  return frames;
}

async function parseClientResponse(route, stream, res) {
  const raw = await res.text();
  assert.equal(res.status, 200, `${route} (stream=${stream}) HTTP ${res.status}: ${raw}`);
  let text = "", thought = "", calls = [];
  if (!stream) {
    const json = JSON.parse(raw);
    if (route === "openai-responses") {
      for (const it of json.output || []) {
        if (it.type === "reasoning") thought += (it.summary || []).map(s => s.text || "").join("");
        else if (it.type === "message") text += (it.content || []).map(c => c.text || "").join("");
        else if (it.type === "function_call") calls.push({id: it.call_id, name: it.name, args: JSON.parse(it.arguments || "{}")});
        else if (it.type === "custom_tool_call") calls.push({id: it.call_id, name: it.name, input: it.input, isCustom: true});
      }
    } else if (route === "openai-chat") {
      const m = json.choices?.[0]?.message || {};
      text = m.content || "";
      thought = m.reasoning_content || (Array.isArray(m.reasoning_details) ? m.reasoning_details.map(d => d.text || "").join("") : "");
      calls = (m.tool_calls || []).map(tc => ({id: tc.id, name: tc.function?.name, args: JSON.parse(tc.function?.arguments || "{}")}));
    } else if (route === "anthropic") {
      for (const b of json.content || []) {
        if (b.type === "thinking") thought += b.thinking || "";
        else if (b.type === "text") text += b.text || "";
        else if (b.type === "tool_use") calls.push({id: b.id, name: b.name, args: b.input || {}});
      }
    } else {
      for (const p of json.candidates?.[0]?.content?.parts || []) {
        if (p.thought && p.text) thought += p.text;
        else if (p.text) text += p.text;
        else if (p.functionCall) calls.push({id: p.functionCall.id, name: p.functionCall.name, args: p.functionCall.args || {}, sig: p.thoughtSignature});
      }
    }
    return {text, thought, calls, raw: json};
  }
  const frames = parseSseFrames(raw);
  if (route === "openai-responses") {
    let lastSeq = -1;
    for (const {json} of frames) {
      if (typeof json.sequence_number === "number") {
        assert.ok(json.sequence_number > lastSeq, `Responses sequence_number non-monotonic: ${json.sequence_number} <= ${lastSeq}`);
        lastSeq = json.sequence_number;
      }
      if (json.type === "response.output_text.delta") text += json.delta || "";
      else if (json.type === "response.reasoning_summary_text.delta") thought += json.delta || "";
      else if (json.type === "response.output_item.done" && json.item?.type === "function_call") {
        calls.push({id: json.item.call_id, name: json.item.name, args: JSON.parse(json.item.arguments || "{}")});
      } else if (json.type === "response.output_item.done" && json.item?.type === "custom_tool_call") {
        calls.push({id: json.item.call_id, name: json.item.name, input: json.item.input, isCustom: true});
      }
    }
  } else if (route === "openai-chat") {
    const map = new Map();
    for (const {json} of frames) {
      const d = json.choices?.[0]?.delta;
      if (!d) continue;
      if (d.content) text += d.content;
      if (d.reasoning_content) thought += d.reasoning_content;
      if (Array.isArray(d.reasoning_details)) thought += d.reasoning_details.map(x => x.text || "").join("");
      for (const tc of d.tool_calls || []) {
        const cur = map.get(tc.index ?? 0) || {id: "", name: "", rawArgs: ""};
        if (tc.id) cur.id = tc.id;
        if (tc.function?.name) cur.name = tc.function.name;
        if (tc.function?.arguments) cur.rawArgs += tc.function.arguments;
        map.set(tc.index ?? 0, cur);
      }
    }
    calls = [...map.values()].map(c => ({id: c.id, name: c.name, args: JSON.parse(c.rawArgs || "{}")}));
  } else if (route === "anthropic") {
    const map = new Map();
    for (const {json} of frames) {
      if (json.type === "content_block_start" && json.content_block?.type === "tool_use") {
        map.set(json.index, {id: json.content_block.id, name: json.content_block.name, rawArgs: ""});
      } else if (json.type === "content_block_delta") {
        if (json.delta?.type === "text_delta") text += json.delta.text || "";
        else if (json.delta?.type === "thinking_delta") thought += json.delta.thinking || "";
        else if (json.delta?.type === "input_json_delta") {
          const cur = map.get(json.index);
          if (cur) cur.rawArgs += json.delta.partial_json || "";
        }
      }
    }
    calls = [...map.values()].map(c => ({id: c.id, name: c.name, args: JSON.parse(c.rawArgs || "{}")}));
  } else {
    for (const {json} of frames) {
      for (const p of json.candidates?.[0]?.content?.parts || []) {
        if (p.thought && p.text) thought += p.text;
        else if (p.text) text += p.text;
        else if (p.functionCall) calls.push({id: p.functionCall.id, name: p.functionCall.name, args: p.functionCall.args || {}, sig: p.thoughtSignature});
      }
    }
  }
  return {text, thought, calls, frames};
}

function buildClientPayload(route, model, stream, turn1Call = null) {
  const imgUrl = `data:image/png;base64,${TINY_PNG_B64}`;
  if (route === "openai-responses") {
    const input = [
      {type: "message", role: "user", content: [{type: "input_text", text: "Check config"}, {type: "input_image", image_url: imgUrl}]},
    ];
    if (turn1Call) {
      input.push({type: "function_call", call_id: turn1Call.id, name: turn1Call.name, arguments: JSON.stringify(turn1Call.args)});
      input.push({type: "function_call_output", call_id: turn1Call.id, output: [{type: "input_text", text: '{"ok":true}'}, {type: "input_image", image_url: imgUrl}]});
    }
    return {
      path: "/v1/responses",
      body: {
        model,
        instructions: "You are a strict coding agent.",
        input,
        tools: [{type: "function", name: LONG_TOOL_NAME, description: "Read project config", parameters: COMPLEX_SCHEMA}],
        reasoning: {effort: "high", summary: "auto"},
        max_output_tokens: 4096,
        stream,
      },
    };
  }
  if (route === "openai-chat") {
    const messages = [
      {role: "system", content: "You are a strict coding agent."},
      {role: "user", content: [{type: "text", text: "Check config"}, {type: "image_url", image_url: {url: imgUrl}}]},
    ];
    if (turn1Call) {
      messages.push({role: "assistant", content: null, tool_calls: [{id: turn1Call.id, type: "function", function: {name: turn1Call.name, arguments: JSON.stringify(turn1Call.args)}}]});
      messages.push({role: "tool", tool_call_id: turn1Call.id, content: [{type: "text", text: '{"ok":true}'}, {type: "image_url", image_url: {url: imgUrl}}]});
    }
    return {
      path: "/chat/completions",
      body: {
        model,
        messages,
        tools: [{type: "function", function: {name: LONG_TOOL_NAME, description: "Read project config", parameters: COMPLEX_SCHEMA}}],
        reasoning_effort: "high",
        max_tokens: 4096,
        stop: ["HALT_TOKEN"],
        stream,
      },
    };
  }
  if (route === "anthropic") {
    const messages = [
      {role: "user", content: [{type: "text", text: "Check config"}, {type: "image", source: {type: "base64", media_type: "image/png", data: TINY_PNG_B64}}]},
    ];
    if (turn1Call) {
      messages.push({role: "assistant", content: [{type: "thinking", thinking: "Need config file", signature: ""}, {type: "tool_use", id: turn1Call.id, name: turn1Call.name, input: turn1Call.args}]});
      messages.push({role: "user", content: [{type: "tool_result", tool_use_id: turn1Call.id, content: [{type: "text", text: '{"ok":true}'}, {type: "image", source: {type: "base64", media_type: "image/png", data: TINY_PNG_B64}}]}]});
    }
    return {
      path: "/v1/messages",
      body: {
        model,
        system: [{type: "text", text: "You are a strict coding agent."}],
        messages,
        tools: [{name: LONG_TOOL_NAME, description: "Read project config", input_schema: COMPLEX_SCHEMA}],
        thinking: {type: "adaptive", display: "updates"},
        output_config: {effort: "high"},
        max_tokens: 4096,
        stop_sequences: ["HALT_TOKEN"],
        stream,
      },
    };
  }
  const contents = [
    {role: "user", parts: [{text: "Check config"}, {inlineData: {mimeType: "image/png", data: TINY_PNG_B64}}]},
  ];
  if (turn1Call) {
    // Replicate real agy 1.5.24 quirk: functionResponse placed inside role: "model"
    contents.push({
      role: "model",
      parts: [
        {functionCall: {id: turn1Call.id, name: turn1Call.name, args: turn1Call.args}, ...(turn1Call.sig ? {thoughtSignature: turn1Call.sig} : {})},
        {functionResponse: {id: turn1Call.id, name: turn1Call.name, response: {ok: true}, parts: [{inlineData: {mimeType: "image/png", data: TINY_PNG_B64}}]}},
      ],
    });
  }
  return {
    path: `/v1beta/models/${model}:${stream ? "streamGenerateContent?alt=sse" : "generateContent"}`,
    body: {
      systemInstruction: {parts: [{text: "You are a strict coding agent."}]},
      contents,
      tools: [{functionDeclarations: [{name: LONG_TOOL_NAME, description: "Read project config", parametersJsonSchema: COMPLEX_SCHEMA}]}],
      generationConfig: {maxOutputTokens: 4096, stopSequences: ["HALT_TOKEN"], thinkingConfig: {includeThoughts: true, thinkingBudget: 4096}},
    },
  };
}

let customHandler = null;
const upstreamHits = [];
const server = http.createServer(async (req, res) => {
  const chunks = [];
  for await (const c of req) chunks.push(c);
  const raw = Buffer.concat(chunks).toString("utf8");
  const body = raw ? JSON.parse(raw) : {};
  const url = new URL(req.url, "http://127.0.0.1");
  const seg = url.pathname.split("/").filter(Boolean);
  const protocol = seg[0];
  const hit = {protocol, pathname: url.pathname, search: url.search, headers: req.headers, body};
  upstreamHits.push(hit);
  if (customHandler) {
    const handled = await customHandler(hit, res);
    if (handled) return;
  }
  const stream = protocol === "google_gemini" ? url.pathname.endsWith(":streamGenerateContent") : body.stream === true;
  if (url.pathname.endsWith(":countTokens") || url.pathname.endsWith("/count_tokens")) {
    res.writeHead(404, {"content-type": "application/json"});
    res.end(JSON.stringify({error: {message: "Not supported"}}));
    return;
  }
  try {
    validateStrictUpstream(protocol, body, req, hit);
  } catch (err) {
    res.writeHead(400, {"content-type": "application/json"});
    res.end(JSON.stringify({error: {message: `STRICT_VALIDATION_FAILED (${protocol}): ${err.message}`}}));
    return;
  }
  const turn2 = hasToolResultInRequest(protocol, body);
  const reply = buildStrictUpstreamResponse(protocol, body, stream, turn2, {
    mislabeledCt: protocol === "openai_chat" && body.model === "mislabeled-sse" ? "text/plain; charset=utf-8" : null,
    cloudCodeEnvelope: protocol === "google_gemini" && body.model === "cloud-code-gem",
    callId: hit.headers["x-test-call-id"] || undefined,
  });
  res.writeHead(200, {"content-type": reply.ct});
  res.end(reply.body);
});
await new Promise(resolve => server.listen(0, "127.0.0.1", resolve));
const upPort = server.address().port;

const homeDir = fs.mkdtempSync(path.join(os.tmpdir(), "cross-proto-matrix-"));
const child = spawn(process.execPath, [new URL("../runtime/provider-gateway.mjs", import.meta.url).pathname], {
  env: {...process.env, HOME: homeDir, USERPROFILE: homeDir},
  stdio: ["pipe", "pipe", "pipe"],
});
const rl = createInterface({input: child.stdout});
const pending = new Map();
let nextId = 0;
let stderr = "";
child.stderr.on("data", c => { stderr += c; });
rl.on("line", line => {
  const p = JSON.parse(line);
  const req = pending.get(p.id);
  if (req) {
    clearTimeout(req.timer);
    pending.delete(p.id);
    if (p.error) req.reject(new Error(p.error.message));
    else req.resolve(p.result);
  }
});
const rpc = (method, params) => new Promise((resolve, reject) => {
  const id = ++nextId;
  const timer = setTimeout(() => reject(new Error(`${method} timeout: ${stderr}`)), 15000);
  pending.set(id, {resolve, reject, timer});
  child.stdin.write(JSON.stringify({id, method, params}) + "\n");
});

try {
  const init = await rpc("initialize", {});
  const gwBase = `http://127.0.0.1:${init.port}`;
  const gwToken = init.token;
  const protocols = ["openai_responses", "openai_chat", "anthropic_messages", "google_gemini"];
  const routes = ["openai-responses", "openai-chat", "anthropic", "gemini"];
  await rpc("providers/sync", {
    providers: protocols.map(protocol => ({
      id: `p_${protocol}`,
      name: `Mock ${protocol}`,
      protocol,
      baseUrl: `http://127.0.0.1:${upPort}/${protocol}`,
      apiKey: "sk-test-matrix-key",
      model: "matrix-model",
    })),
  });

  const gwPost = (route, providerId, subPath, body, extraHeaders = {}) => {
    const headers = {"Content-Type": "application/json", ...extraHeaders};
    if (route === "anthropic") headers["x-api-key"] = gwToken;
    else if (route === "gemini") headers["x-goog-api-key"] = gwToken;
    else headers["Authorization"] = `Bearer ${gwToken}`;
    return fetch(`${gwBase}/${route}/${providerId}/sid/sess_matrix_1${subPath}`, {
      method: "POST",
      headers,
      body: JSON.stringify(body),
    });
  };

  // 1. FULL 4x4x2 = 32 MULTI-TURN CROSS-PROTOCOL MATRIX (64 strict upstream exchanges!)
  let matrixCount = 0;
  for (const route of routes) {
    for (const targetProto of protocols) {
      for (const stream of [true, false]) {
        // Native openai_responses / openai_chat / anthropic / gemini with >64-char name:
        // Note native OpenAI passthrough doesn't shorten client's own tool name; use short name only for native OpenAI routes
        const isNativeSame =
          (route === "openai-responses" && targetProto === "openai_responses")
          || (route === "openai-chat" && targetProto === "openai_chat")
          || (route === "anthropic" && targetProto === "anthropic_messages")
          || (route === "gemini" && targetProto === "google_gemini");
        const pid = `p_${targetProto}`;
        const model = "matrix-model";
        const t1Spec = buildClientPayload(route, model, stream, null);
        if (isNativeSame && (route === "openai-responses" || route === "openai-chat")) {
          // Native OpenAI passthrough keeps caller's payload intact; use standard length name + valid chat tool format
          if (route === "openai-responses") t1Spec.body.tools[0].name = "read_project_cfg";
          else t1Spec.body.tools[0].function.name = "read_project_cfg";
        }
        if (isNativeSame && route === "gemini") {
          // Native Gemini passthrough keeps caller's schema/name intact; use clean schema
          t1Spec.body.tools[0].functionDeclarations[0] = {name: "read_project_cfg", description: "Read", parameters: {type: "OBJECT", properties: {file: {type: "STRING"}}}};
        }
        const expectedToolName = isNativeSame && route !== "anthropic" ? "read_project_cfg" : LONG_TOOL_NAME;
        upstreamHits.length = 0;
        const r1 = await gwPost(route, pid, t1Spec.path, t1Spec.body);
        const p1 = await parseClientResponse(route, stream, r1);
        assert.equal(p1.calls.length, 1, `${route}->${targetProto} stream=${stream} T1 expected 1 tool call, got ${JSON.stringify(p1)}`);
        assert.equal(p1.calls[0].name, expectedToolName, `${route}->${targetProto} stream=${stream} T1 decoded tool name mismatch`);
        assert.ok(p1.thought.includes("Need config file"), `${route}->${targetProto} stream=${stream} T1 missing thought`);

        // Turn 2: send tool result (including image!) back to same gateway route
        const t2Spec = buildClientPayload(route, model, stream, p1.calls[0]);
        if (isNativeSame && route === "openai-responses") {
          t2Spec.body.tools[0].name = "read_project_cfg";
        } else if (isNativeSame && route === "openai-chat") {
          t2Spec.body.tools[0].function.name = "read_project_cfg";
          t2Spec.body.messages[t2Spec.body.messages.length - 1].content = '{"ok":true}';
        } else if (isNativeSame && route === "gemini") {
          t2Spec.body.tools[0].functionDeclarations[0] = {name: "read_project_cfg", description: "Read", parameters: {type: "OBJECT", properties: {file: {type: "STRING"}}}};
        }
        upstreamHits.length = 0;
        const r2 = await gwPost(route, pid, t2Spec.path, t2Spec.body);
        const p2 = await parseClientResponse(route, stream, r2);
        assert.ok(p2.text.includes("FINAL_OK"), `${route}->${targetProto} stream=${stream} T2 missing FINAL_OK: ${JSON.stringify(p2)}`);
        assert.ok(p2.thought.includes("Verified tool output"), `${route}->${targetProto} stream=${stream} T2 missing thought`);
        // Cross-protocol -> Gemini MUST round-trip the exact real thoughtSignature recorded in Turn 1!
        if (!isNativeSame && targetProto === "google_gemini") {
          const hit = upstreamHits[upstreamHits.length - 1];
          const fcPart = hit.body.contents.flatMap(c => c.parts || []).find(p => p.functionCall);
          assert.equal(fcPart?.thoughtSignature, "REAL_SIG_GEMINI_4", `${route}->google_gemini stream=${stream} lost real thoughtSignature`);
        }
        matrixCount++;
      }
    }
  }
  assert.equal(matrixCount, 32);
  console.log(`Matrix 4x4x2 multi-turn passed (${matrixCount} flows, 64 strict exchanges).`);

  // 2. Codex 0.174.0: namespace + custom apply_patch through Anthropic/Chat/Gemini AND native custom-tool refusal fallback
  for (const targetProto of ["openai_chat", "anthropic_messages", "google_gemini"]) {
    upstreamHits.length = 0;
    const codexCustomBody = {
      model: "matrix-model",
      instructions: "Codex agent",
      input: [{type: "message", role: "user", content: [{type: "input_text", text: "Patch file"}]}],
      tools: [
        {type: "custom", name: "apply_patch", description: "Apply patch", format: {type: "grammar", syntax: "lark", definition: "start: /.*$/"}},
        {type: "namespace", name: "multi_agent_v1", description: "Multi-agent", tools: [{type: "function", name: "spawn", description: "Spawn", parameters: {type: "object", properties: {p: {type: "string"}}}}]},
        {type: "web_search"},
      ],
      stream: true,
    };
    const r = await gwPost("openai-responses", `p_${targetProto}`, "/v1/responses", codexCustomBody, {"session-id": "codex-s1", "thread-id": "codex-t1"});
    const p = await parseClientResponse("openai-responses", true, r);
    assert.equal(p.calls.length, 1);
    assert.equal(p.calls[0].isCustom, true, `Codex custom tool via ${targetProto} must emit custom_tool_call`);
    assert.equal(p.calls[0].name, "apply_patch");
  }

  // Native Responses relay refusing custom/namespace tools -> auto-downgrade + unwrap!
  let customRefusalAttempts = 0;
  customHandler = async (hit, res) => {
    if (hit.protocol === "openai_responses" && hit.body.model === "no-custom-relay") {
      customRefusalAttempts++;
      if ((hit.body.tools || []).some(t => t.type === "custom" || t.type === "namespace")) {
        res.writeHead(400, {"content-type": "application/json"});
        res.end(JSON.stringify({error: {message: "Invalid value: 'custom'. Supported values are: 'function'."}}));
        return true;
      }
      const reply = buildStrictUpstreamResponse("openai_responses", hit.body, true, false, {args: {input: "*** Begin Patch\n*** End Patch"}});
      res.writeHead(200, {"content-type": reply.ct});
      res.end(reply.body);
      return true;
    }
    return false;
  };
  const rCustomFallback = await gwPost("openai-responses", "p_openai_responses", "/responses", {
    model: "no-custom-relay",
    input: [{type: "message", role: "user", content: [{type: "input_text", text: "Apply patch"}]}],
    tools: [{type: "custom", name: "apply_patch", description: "Patch"}],
    stream: true,
  });
  const pCustomFallback = await parseClientResponse("openai-responses", true, rCustomFallback);
  assert.equal(customRefusalAttempts, 2, "Expected 1 custom refusal + 1 downgraded retry");
  assert.equal(pCustomFallback.calls[0]?.isCustom, true);
  assert.equal(pCustomFallback.calls[0]?.name, "apply_patch");
  assert.ok(pCustomFallback.calls[0]?.input?.includes("*** Begin Patch"));
  customHandler = null;

  // 3. Claude Code 2.1.336: cascading 400 self-healing (anthropic-beta -> context_management -> output_config -> max_tokens cap)
  let cascadeAttempts = 0;
  customHandler = async (hit, res) => {
    if (hit.protocol === "anthropic_messages" && hit.body.model === "strict-claude-relay") {
      cascadeAttempts++;
      if (hit.headers["anthropic-beta"]) {
        res.writeHead(400, {"content-type": "application/json"});
        res.end(JSON.stringify({error: {type: "invalid_request_error", message: "Unexpected value(s) for the `anthropic-beta` header"}}));
        return true;
      }
      if ("context_management" in hit.body) {
        res.writeHead(400, {"content-type": "application/json"});
        res.end(JSON.stringify({error: {type: "invalid_request_error", message: "context_management: Extra inputs are not permitted"}}));
        return true;
      }
      if ("output_config" in hit.body) {
        res.writeHead(400, {"content-type": "application/json"});
        res.end(JSON.stringify({error: {type: "invalid_request_error", message: "output_config: Extra inputs are not permitted"}}));
        return true;
      }
      if (hit.body.max_tokens > 4096) {
        res.writeHead(400, {"content-type": "application/json"});
        res.end(JSON.stringify({error: {type: "invalid_request_error", message: "max_tokens: 32000 > 4096, which is the maximum allowed for this model"}}));
        return true;
      }
      const reply = buildStrictUpstreamResponse("anthropic_messages", hit.body, false, true);
      res.writeHead(200, {"content-type": reply.ct});
      res.end(reply.body);
      return true;
    }
    return false;
  };
  const rCascade = await gwPost("anthropic", "p_anthropic_messages", "/v1/messages", {
    model: "strict-claude-relay",
    messages: [{role: "user", content: [{type: "text", text: "Hello"}]}],
    context_management: {edits: [{type: "clear_thinking_20251015", keep: "all"}]},
    output_config: {effort: "high"},
    max_tokens: 32000,
    stream: false,
  }, {"anthropic-beta": "claude-code-20250219,effort-2025-11-24"});
  const pCascade = await parseClientResponse("anthropic", false, rCascade);
  assert.equal(cascadeAttempts, 5, `Expected 5 cascading self-heal steps, got ${cascadeAttempts}`);
  assert.ok(pCascade.text.includes("FINAL_OK"));
  customHandler = null;

  // 4. Claude Code duplicate tool_use.id deduplication across turns + tool_reference + count_tokens
  const rDup = await gwPost("anthropic", "p_openai_chat", "/v1/messages", {
    model: "matrix-model",
    messages: [
      {role: "user", content: [{type: "text", text: "Search"}]},
      {role: "assistant", content: [{type: "tool_use", id: "call_mx_1", name: "ToolSearch", input: {q: "read"}}]},
      {role: "user", content: [{type: "tool_result", tool_use_id: "call_mx_1", content: [{type: "tool_reference", tool_name: "read_file"}]}]},
    ],
    tools: [{name: "read_file", description: "Read", input_schema: {type: "object", properties: {path: {type: "string"}}}}],
    stream: true,
  });
  const pDup = await parseClientResponse("anthropic", true, rDup);
  assert.equal(pDup.text, "FINAL_OK");
  // Force upstream to emit call_mx_1 again when call_mx_1 is ALREADY in history -> gateway must allocate a distinct ID!
  customHandler = async (hit, res) => {
    if (hit.protocol === "openai_chat" && hit.body.model === "dup-id-model") {
      const reply = buildStrictUpstreamResponse("openai_chat", hit.body, true, false, {callId: "call_mx_1"});
      res.writeHead(200, {"content-type": reply.ct});
      res.end(reply.body);
      return true;
    }
    return false;
  };
  const rDup2 = await gwPost("anthropic", "p_openai_chat", "/v1/messages", {
    model: "dup-id-model",
    messages: [
      {role: "user", content: [{type: "text", text: "Step 1"}]},
      {role: "assistant", content: [{type: "tool_use", id: "call_mx_1", name: "read_file", input: {path: "a"}}]},
      {role: "user", content: [{type: "tool_result", tool_use_id: "call_mx_1", content: "ok"}]},
    ],
    tools: [{name: "read_file", description: "Read", input_schema: {type: "object", properties: {path: {type: "string"}}}}],
    stream: true,
  });
  const pDup2 = await parseClientResponse("anthropic", true, rDup2);
  assert.equal(pDup2.calls.length, 1);
  assert.notEqual(pDup2.calls[0].id, "call_mx_1", "Duplicate tool_use.id MUST be remapped to avoid Claude Code silent drop");
  customHandler = null;

  // 5. Cross-protocol count_tokens & :countTokens & /responses/compact + Cloud Code envelope + mislabeled SSE + GIF degradation
  const rCountAnth = await gwPost("anthropic", "p_openai_chat", "/v1/messages/count_tokens", {model: "matrix-model", messages: [{role: "user", content: "Hello world"}]});
  assert.equal(rCountAnth.status, 200);
  assert.ok((await rCountAnth.json()).input_tokens > 0);

  const rCountGem = await gwPost("gemini", "p_anthropic_messages", "/v1beta/models/matrix-model:countTokens", {contents: [{role: "user", parts: [{text: "Hello world"}]}]});
  assert.equal(rCountGem.status, 200);
  assert.ok((await rCountGem.json()).totalTokens > 0);

  const rCountGemNative = await gwPost("gemini", "p_google_gemini", "/v1beta/models/matrix-model:countTokens", {contents: [{role: "user", parts: [{text: "Hello world"}]}]});
  assert.equal(rCountGemNative.status, 200, "Native Gemini 404 on :countTokens must fall back to local estimate");
  assert.ok((await rCountGemNative.json()).totalTokens > 0);

  const rCompact = await gwPost("openai-responses", "p_google_gemini", "/v1/responses/compact", {
    model: "matrix-model",
    input: [{type: "message", role: "user", content: [{type: "input_text", text: "Summarize"}]}],
  });
  assert.equal(rCompact.status, 200);
  const compactJson = await rCompact.json();
  assert.equal(compactJson.object, "response.compaction");

  // Mislabeled text/plain SSE from Chat -> Responses
  const rMis = await gwPost("openai-responses", "p_openai_chat", "/responses", {
    model: "mislabeled-sse",
    input: [{type: "message", role: "user", content: [{type: "input_text", text: "Test"}]}],
    tools: [{type: "function", name: "ping", description: "Ping", parameters: {type: "object", properties: {}}}],
    stream: true,
  });
  const pMis = await parseClientResponse("openai-responses", true, rMis);
  assert.equal(pMis.calls[0]?.name, "ping");

  // Cloud Code {response: ...} envelope + GIF graceful drop on Gemini
  const rCc = await gwPost("anthropic", "p_google_gemini", "/v1/messages", {
    model: "cloud-code-gem",
    messages: [{role: "user", content: [{type: "text", text: "See gif"}, {type: "image", source: {type: "base64", media_type: "image/gif", data: TINY_GIF_B64}}]}],
    tools: [{name: "ping", description: "Ping", input_schema: {type: "object", properties: {}}}],
    stream: true,
  });
  const pCc = await parseClientResponse("anthropic", true, rCc);
  assert.equal(pCc.calls[0]?.name, "ping");

  // 6. Broken history repair (missing tool_result + orphan tool_result) across ALL 4 upstreams
  for (const targetProto of protocols) {
    const brokenAnth = {
      model: "matrix-model",
      messages: [
        {role: "user", content: [{type: "tool_result", tool_use_id: "orphan_id_99", content: "stale"}]},
        {role: "assistant", content: [{type: "tool_use", id: "unanswered_1", name: "ping", input: {}}]},
        {role: "user", content: [{type: "text", text: "Continue anyway"}]},
      ],
      tools: [{name: "ping", description: "Ping", input_schema: {type: "object", properties: {}}}],
      stream: false,
    };
    const rBroken = await gwPost("anthropic", `p_${targetProto}`, "/v1/messages", brokenAnth);
    const pBroken = await parseClientResponse("anthropic", false, rBroken);
    assert.ok(pBroken.text.includes("FINAL_OK") || pBroken.calls.length === 1, `Broken history repair failed for -> ${targetProto}`);
  }

  // 7. Regression: agy (/gemini/) -> Anthropic-backed Gemini bridge (e.g. AnyRouter gemini-4-neon-cc-format / anthropic-genai-bridge)
  //    (a) Turn 1 real signature_delta MUST be preserved verbatim as {type:"thinking", signature} before tool_use on Turn 2
  const REAL_BRIDGE_SIG = "R0VNSU5JXzRfTkVPTl9TSUdfMQ==";
  let bridgeTurn = 0;
  let sawRealSigOnTurn2 = false;
  customHandler = async (hit, res) => {
    if (hit.protocol === "anthropic_messages" && hit.body.model === "gemini-4-neon-cc-format") {
      bridgeTurn++;
      if (bridgeTurn === 1) {
        res.writeHead(200, {"content-type": "text/event-stream; charset=utf-8"});
        res.write(frame({type: "message_start", message: {id: "msg_b1", type: "message", role: "assistant", model: hit.body.model, content: [], stop_reason: null, usage: {input_tokens: 50, output_tokens: 1}}}, "message_start"));
        res.write(frame({type: "content_block_start", index: 0, content_block: {type: "thinking", thinking: "", signature: ""}}, "content_block_start"));
        res.write(frame({type: "content_block_delta", index: 0, delta: {type: "thinking_delta", thinking: "Check site"}}, "content_block_delta"));
        res.write(frame({type: "content_block_delta", index: 0, delta: {type: "signature_delta", signature: REAL_BRIDGE_SIG}}, "content_block_delta"));
        res.write(frame({type: "content_block_stop", index: 0}, "content_block_stop"));
        res.write(frame({type: "content_block_start", index: 1, content_block: {type: "tool_use", id: "toolu_bridge_1", name: "search_web", input: {}}}, "content_block_start"));
        res.write(frame({type: "content_block_delta", index: 1, delta: {type: "input_json_delta", partial_json: '{"query":"lm.ikale.io"}'}}, "content_block_delta"));
        res.write(frame({type: "content_block_stop", index: 1}, "content_block_stop"));
        res.write(frame({type: "message_delta", delta: {stop_reason: "tool_use", stop_sequence: null}, usage: {output_tokens: 15}}, "message_delta"));
        res.write(frame({type: "message_stop"}, "message_stop"));
        res.end();
        return true;
      }
      const asst = (hit.body.messages || []).find(m => m.role === "assistant" && Array.isArray(m.content) && m.content.some(b => b.type === "tool_use"));
      const thinkBlk = asst?.content?.find(b => b.type === "thinking");
      if (thinkBlk?.signature === REAL_BRIDGE_SIG) sawRealSigOnTurn2 = true;
      const reply = buildStrictUpstreamResponse("anthropic_messages", hit.body, true, true);
      res.writeHead(200, {"content-type": reply.ct});
      res.end(reply.body);
      return true;
    }
    // (b) Resumed session with NO stored sig + HTTP 502 wrapping Google 400 missing thought_signature -> auto-heal!
    if (hit.protocol === "anthropic_messages" && hit.body.model === "anyrouter-502-bridge") {
      const asst = (hit.body.messages || []).find(m => m.role === "assistant" && Array.isArray(m.content) && m.content.some(b => b.type === "tool_use"));
      const hasSig = asst?.content?.some(b => b.type === "thinking" && typeof b.signature === "string" && b.signature.length > 0);
      if (!hasSig) {
        res.writeHead(502, {"content-type": "application/json"});
        res.end(JSON.stringify({error: {message: 'Upstream HTTP 400: {"error":{"message":"Function call is missing a thought_signature in functionCall parts. Additional data, function call `default_api:search_web` , position 2.","type":"upstream_error","param":"","code":400}}'}}));
        return true;
      }
      const reply = buildStrictUpstreamResponse("anthropic_messages", hit.body, true, true);
      res.writeHead(200, {"content-type": reply.ct});
      res.end(reply.body);
      return true;
    }
    return false;
  };
  const rBridge1 = await gwPost("gemini", "p_anthropic_messages", "/v1beta/models/gemini-4-neon-cc-format:streamGenerateContent?alt=sse", {
    contents: [{role: "user", parts: [{text: "https://lm.ikale.io/"}]}],
    tools: [{functionDeclarations: [{name: "search_web", description: "Search", parametersJsonSchema: {type: "object", properties: {query: {type: "string"}}}}]}],
  });
  const pBridge1 = await parseClientResponse("gemini", true, rBridge1);
  assert.equal(pBridge1.calls[0]?.name, "search_web");
  assert.equal(pBridge1.calls[0]?.sig, REAL_BRIDGE_SIG, "Gemini client should also receive base64 thoughtSignature from Anthropic bridge");
  const rBridge2 = await gwPost("gemini", "p_anthropic_messages", "/v1beta/models/gemini-4-neon-cc-format:streamGenerateContent?alt=sse", {
    contents: [
      {role: "user", parts: [{text: "https://lm.ikale.io/"}]},
      {role: "model", parts: [{functionCall: {id: pBridge1.calls[0].id, name: "search_web", args: {query: "lm.ikale.io"}}}, {functionResponse: {id: pBridge1.calls[0].id, name: "search_web", response: {error: "failed"}}}]},
    ],
    tools: [{functionDeclarations: [{name: "search_web", description: "Search", parametersJsonSchema: {type: "object", properties: {query: {type: "string"}}}}]}],
  });
  const pBridge2 = await parseClientResponse("gemini", true, rBridge2);
  assert.equal(sawRealSigOnTurn2, true, "Anthropic-backed Gemini bridge MUST receive Turn 1 signature back on Turn 2");
  assert.ok(pBridge2.text.includes("FINAL_OK"));

  // Verify 502-wrapped Google 400 missing thought_signature auto-heals on non-gemini alias
  const r502Heal = await gwPost("gemini", "p_anthropic_messages", "/v1beta/models/anyrouter-502-bridge:streamGenerateContent?alt=sse", {
    contents: [
      {role: "user", parts: [{text: "https://lm.ikale.io/"}]},
      {role: "model", parts: [{functionCall: {id: "old_call_pre_restart", name: "search_web", args: {query: "lm.ikale.io"}}}, {functionResponse: {id: "old_call_pre_restart", name: "search_web", response: {error: "failed"}}}]},
    ],
    tools: [{functionDeclarations: [{name: "search_web", description: "Search", parametersJsonSchema: {type: "object", properties: {query: {type: "string"}}}}]}],
  });
  const p502Heal = await parseClientResponse("gemini", true, r502Heal);
  assert.ok(p502Heal.text.includes("FINAL_OK"), "502-wrapped missing thought_signature must self-heal");
  customHandler = null;

  console.log("ALL_CROSS_PROTOCOL_MATRIX_TESTS_PASSED");
} finally {
  child.kill();
  await new Promise(resolve => server.close(resolve));
  fs.rmSync(homeDir, {recursive: true, force: true});
}
