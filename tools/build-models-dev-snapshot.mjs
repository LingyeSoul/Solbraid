// Refresh runtime/models-dev.json.gz from models.dev.
//
//   node tools/build-models-dev-snapshot.mjs                 # fetch api.json
//   node tools/build-models-dev-snapshot.mjs /path/api.json  # use a local copy
//
// The shipped snapshot is only a first-run fallback: the gateway refreshes
// it from the network when the cached copy is a day old.
import fs from "node:fs";
import path from "node:path";
import zlib from "node:zlib";
import {fileURLToPath} from "node:url";
import {normalizeModelsDevCatalog} from "../runtime/models-dev-catalog.mjs";

const DEFAULT_URL = "https://models.dev/api.json";
const output = fileURLToPath(new URL("../runtime/models-dev.json.gz", import.meta.url));
const input = process.argv[2] || DEFAULT_URL;
const raw = /^https?:\/\//i.test(input)
  ? await (await fetch(input, {headers: {accept: "application/json"}})).json()
  : JSON.parse(fs.readFileSync(path.resolve(input), "utf8"));
const snapshot = normalizeModelsDevCatalog(raw, {source: /^https?:\/\//i.test(input) ? input : DEFAULT_URL});
const data = zlib.gzipSync(Buffer.from(JSON.stringify(snapshot)), {level: 9});
fs.writeFileSync(output, data);
console.log(JSON.stringify({output, providers: Object.keys(snapshot.providers).length, models: snapshot.modelCount, bytes: data.length}));
