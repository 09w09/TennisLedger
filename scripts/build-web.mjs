import { cp, mkdir, rm } from 'node:fs/promises';
import { fileURLToPath } from 'node:url';

const root = new URL('../', import.meta.url);
const output = new URL('www/', root);
await rm(output, { recursive: true, force: true });
await mkdir(output, { recursive: true });

const entries = ['app.js', 'index.html', 'styles.css', 'ui.js', 'webview-error.html', 'assets'];
await Promise.all(entries.map((entry) => cp(
  fileURLToPath(new URL(entry, root)),
  fileURLToPath(new URL(entry, output)),
  { recursive: true }
)));
