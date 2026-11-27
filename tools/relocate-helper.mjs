import fs from 'node:fs';
const [file] = process.argv.slice(2);
const from = Buffer.from('codex-code-mode-host');
const to = Buffer.from('libcode-mode-host.so');
if (from.length !== to.length) throw new Error('Relocation must preserve ELF offsets');
const data = fs.readFileSync(file);
let offset = 0, count = 0;
while ((offset = data.indexOf(from, offset)) !== -1) {
    to.copy(data, offset); offset += from.length; count++;
}
if (!count) throw new Error('Expected upstream helper name was not found');
fs.writeFileSync(file, data);
console.log(`Relocated ${count} helper-name references without changing ELF offsets`);
