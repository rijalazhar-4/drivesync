import fs from "node:fs";
import assert from "node:assert/strict";

const en = JSON.parse(fs.readFileSync(new URL("../src/i18n/en.json", import.meta.url), "utf8"));
const id = JSON.parse(fs.readFileSync(new URL("../src/i18n/id.json", import.meta.url), "utf8"));

const enKeys = Object.keys(en).sort();
const idKeys = Object.keys(id).sort();
assert.deepEqual(enKeys, idKeys, "EN and ID i18n keys must match identically");

const placeholderRe = /\{[a-zA-Z0-9_]+\}/g;
for (const k of enKeys) {
  assert.ok(en[k].trim().length > 0, `Empty EN value for ${k}`);
  assert.ok(id[k].trim().length > 0, `Empty ID value for ${k}`);
  const enVars = (en[k].match(placeholderRe) ?? []).sort();
  const idVars = (id[k].match(placeholderRe) ?? []).sort();
  assert.deepEqual(enVars, idVars, `Placeholder mismatch for key ${k}`);
}

console.log(`i18n parity OK: ${enKeys.length} keys verified.`);
