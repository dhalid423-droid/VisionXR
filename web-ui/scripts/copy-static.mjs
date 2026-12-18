// Copy the static HTML shells into dist/ so the Rust host can serve a
// single self-contained web root.
import { copyFileSync, mkdirSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = join(dirname(fileURLToPath(import.meta.url)), '..');
mkdirSync(join(root, 'dist'), { recursive: true });
for (const f of ['index.html', 'cast.html']) {
  copyFileSync(join(root, f), join(root, 'dist', f));
  console.log(`copied ${f} -> dist/`);
}
// Vendored Flash Browser (MIT, see browser-app/README.md).
mkdirSync(join(root, 'dist', 'browser-app'), { recursive: true });
for (const f of ['index.html', 'script.js', 'style.css', 'LICENSE.txt', 'README.md']) {
  copyFileSync(join(root, 'browser-app', f), join(root, 'dist', 'browser-app', f));
  console.log(`copied browser-app/${f} -> dist/browser-app/`);
}
