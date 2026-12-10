// Shared input-modality vocabulary for provider /models rows and models.dev.
// A vendor may name a kind bare ("image") or by MIME ("image/png",
// "application/pdf"); both mean the same five kinds Solbraid edits.

const INPUT_KINDS = new Set(["text", "image", "audio", "video", "pdf"]);

export function inputKind(value) {
  const token = String(value || "").trim().toLowerCase();
  if (!token) return "";
  if (token === "application/pdf") return "pdf";
  const kind = token.includes("/") ? token.slice(0, token.indexOf("/")) : token;
  return INPUT_KINDS.has(kind) ? kind : "";
}

/** Normalized input kinds, text first; [] when the source named none. */
export function normalizeInputTypes(value) {
  const values = Array.isArray(value) ? value : [];
  const kinds = [...new Set(values.map(inputKind).filter(Boolean))];
  return kinds.includes("text") ? kinds : kinds.length ? ["text", ...kinds] : [];
}
