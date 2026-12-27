# Offline terminal vendor assets

The terminal loads these local assets through `TermServer`'s explicit loopback
HTTP allowlist. It does not fetch JavaScript, images, workers, or WASM from a CDN
at runtime. Inline images are decoded only from terminal protocol output.

## Image addon

- Package: `@xterm/addon-image` **0.8.0**, used with bundled xterm.js **5.5.0**.
- Upstream: https://github.com/xtermjs/xterm.js/tree/5.5.0/addons/addon-image
- Published tarball: https://registry.npmjs.org/@xterm/addon-image/-/addon-image-0.8.0.tgz
- `addon-image.min.js` is the unmodified `package/lib/addon-image.js` from that
  tarball (already minified). Its SHA-256 is
  `f57bca04a4df490bd0d4d1f953df7885b28e7044fd5ec14f67e54a0b1ce9c112`.
- The tarball was checked against the npm registry's published SHA-512 integrity
  value before extraction. The JavaScript bundle embeds its WASM decoder bytes.
- Embedded code: `sixel` **0.16.0**, `xterm-wasm-parts` **0.1.0**, and `inwasm`
  **0.0.13**'s runtime helper. Their bundled source-map contents were compared
  byte-for-byte with the corresponding published package source files.
- MIT notices for xterm.js and embedded dependencies are retained together in
  `addon-image.js.LICENSE.txt`, also served via an explicit local route.

This pinned version supports SIXEL and iTerm2 inline images, not Kitty graphics.
Only PNG/JPEG/GIF are recognized by its iTerm2 handler. See `index.html` for
per-terminal decoding and storage limits, and the bilingual getting-started
instructions for protocol usage and limitations.

When upgrading, check the xterm.js peer version, embedded dependency licenses,
Android WebView rendering, and memory options. Re-run `make test-terminal`,
`make test-terminal-browser`, and WebView device image tests. Updating only this
addon to a newer version without checking compatibility with xterm.js internals
is not sufficient.
