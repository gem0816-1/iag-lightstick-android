import { build } from 'esbuild';
import { readFile, writeFile } from 'node:fs/promises';
import { basename } from 'node:path';
import { gzipSync } from 'node:zlib';

const result = await build({
  entryPoints: { admin: 'src/admin.jsx' },
  bundle: true,
  minify: true,
  jsx: 'automatic',
  target: 'es2022',
  format: 'esm',
  outdir: 'dist/assets',
  entryNames: '[name]-[hash]',
  define: { 'process.env.NODE_ENV': '"production"' },
  legalComments: 'inline',
  banner: { js: '/*! Third-party licenses: /iag-admin/licenses.txt */' },
  metafile: true,
});

const outputs = Object.keys(result.metafile.outputs);
const script = outputs.find((file) => file.endsWith('.js'));
const style = outputs.find((file) => file.endsWith('.css'));
if (outputs.length !== 2 || !script || !style) throw new Error('Expected one script and one stylesheet');
const template = await readFile('index.html', 'utf8');
const html = template.replace('@@SCRIPT@@', `assets/${basename(script)}`).replace('@@STYLE@@', `assets/${basename(style)}`);
await writeFile('dist/index.html', html);
const packageRoots = new Set();
for (const output of Object.values(result.metafile.outputs)) {
  for (const input of Object.keys(output.inputs)) {
    const match = input.match(/^(.*node_modules\/((?:@[^/]+\/)?[^/]+))\//);
    if (match) packageRoots.add(match[1]);
  }
}
const notices = [];
for (const root of [...packageRoots].sort()) {
  const metadata = JSON.parse(await readFile(`${root}/package.json`, 'utf8'));
  let license;
  for (const name of ['LICENSE', 'LICENSE.md', 'LICENSE.txt', 'COPYING']) {
    try {
      license = await readFile(`${root}/${name}`, 'utf8');
      break;
    } catch (error) {
      if (error.code !== 'ENOENT') throw error;
    }
  }
  notices.push(`${metadata.name} ${metadata.version} (${metadata.license || 'see package metadata'})\n${license || ''}`);
}
await writeFile('dist/licenses.txt', notices.join('\n\n'));
for (const file of outputs) {
  const bytes = await readFile(file);
  console.log(`${file}  ${bytes.length} B (${gzipSync(bytes).length} B gzip)`);
}
