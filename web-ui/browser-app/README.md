# Flash Browser (vendored)

Source: https://github.com/Haris16-code/Flash-Browser (Har-is16-code / Haris)
License: MIT — see LICENSE.txt in this folder. Copyright (c) 2025 Haris16-code.

Integrated into VisionXR at the user's request ("GitHub theke choto
project browser khuje lagiye dao"): a complete tabbed web browser page
(tabs, history, bookmarks, settings, loading animation) vendored
unmodified except for the attribution comment in index.html.

Notes:
- It loads Puter.js from https://js.puter.com/v2/ and uses
  `puter.net.fetch` to load pages, so requested URLs go through the
  Puter cloud fetch service when that path is used.
- Served at `/browser-app/index.html` by the Rust host (copied into
  dist/ by scripts/copy-static.mjs) and opened from the VisionXR
  floating Browser panel via the ⚡ Flash button.
