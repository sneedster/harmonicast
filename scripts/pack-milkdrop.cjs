// Convert the pinned Butterchurn MilkDrop 1 preset pack to ordinary functions.
// Only run this against the verified upstream package. No runtime eval or downloads.
const fs = require('node:fs');
const path = require('node:path');
const crypto = require('node:crypto');
const input = path.resolve(process.argv[2]);
if (crypto.createHash('sha256').update(fs.readFileSync(input)).digest('hex') !== 'e2ca0f34a2791245e870fda9dfb403ddaab41451d1d5e9f48488f3b877c2c162') {
  throw new Error('Expected butterchurn-presets 2.4.7 lib/butterchurnPresetsMD1.min.js');
}
const presets = require(input).getPresets();
function encode(value) {
  if (Array.isArray(value)) return '[' + value.map(encode).join(',') + ']';
  if (value && typeof value === 'object') return '{' + Object.entries(value).map(([key, v]) => {
    const field = name => JSON.stringify(name) + ':';
    if (key.endsWith('_eqs_str')) {
      const name = key.slice(0, -4);
      if (!v && name === 'pixel_eqs') return field(name) + '""';
      return field(name) + 'function(a){' + (v || '') + '\nreturn a}';
    }
    return field(key) + encode(v);
  }).join(',') + '}';
  return JSON.stringify(value);
}
const output = Object.entries(presets).map(([name, preset]) =>
  JSON.stringify(name) + ':' + encode(preset)).join(',\n');
fs.writeFileSync(path.resolve(__dirname, '../android/app/src/main/assets/milkdrop/presets.js'),
  '// Converted MilkDrop 1 collection. See LICENSE-presets.txt.\nwindow.hcPresets={\n' + output + '\n};\n');
