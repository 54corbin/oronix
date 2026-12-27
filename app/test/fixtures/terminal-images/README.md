# Minimal terminal image fixtures

These locally generated fixtures contain no external assets:

- `pixel.png`: valid 1x1 RGB red PNG (69 bytes), with PNG chunk CRCs.
- `color-block.sixel`: a real DCS SIXEL stream defining palette entry 1 as red
  and painting a 6x6 block. Includes literal ESC bytes and an ST terminator.
- `pixel.iip`: a real OSC 1337 inline image stream containing `pixel.png` as
  base64, with declared byte size, 16px display dimensions and a BEL terminator.

To manually validate in an Oronix terminal, copy these fixtures into the guest
and run `cat color-block.sixel` or `cat pixel.iip`. A small red block should
appear. `pixel.png` can also be passed to an installed SIXEL/IIP image tool.
Do not paste the stream into a shell command line as source code.

Run the frontend transport tests from the repository root:

```sh
make test-terminal
make test-terminal NODE=/path/to/node
```

The Node test mocks xterm and ImageAddon. It verifies configured limits,
transparent fragmented transport and reply routing, not browser image decoding
or rendered pixels. Use the real terminal for rendering validation.

The optional browser test uses the shipped xterm and image bundles with a local
WebSocket peer and a separate browser profile. It needs Node 22+ and Brave or a
compatible Chromium executable, with no npm packages:

```sh
make test-terminal-browser
TERMINAL_BROWSER=/path/to/chromium make test-terminal-browser
```

It checks actual canvas pixels and query replies, but it does not replace
Android WebView device testing.
