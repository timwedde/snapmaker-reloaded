# Artisan browser comparison

Two independent simulations of the same Artisan A400 dashboard. They share the vase image, mono typeface, printer state at startup and a local upload target. Svelte uses browser-native controls and CSS. Rune uses the same pinned revision as Artisan Panel and draws the interface on a canvas.

Run from this directory with Node 24.2+ and npm. The first build also requires Rust via rustup. It installs the WebAssembly target and a project-local wasm-bindgen CLI if needed.

```sh
./compare.sh
```

Open [the comparison](http://127.0.0.1:4173/), [Svelte](http://127.0.0.1:4173/svelte/) or [Rune in CPU mode](http://127.0.0.1:4173/rune/?cpu=1). Choose Phone, Tablet or Desktop to give both frames an equal CSS viewport. Fit follows the available width. Automatic lets Rune try WebGPU when the browser permits it. The default CPU mode represents an ordinary HTTP connection to a printer on the LAN.

**Try it.** Pause the print, enter a target from 0 to 300 °C, toggle standby, and resize the page. Tab between controls, use Space or Enter to activate them and Escape to dismiss the editor. Try Browse or drop a single nonempty .gcode file up to 64 MiB. The server binds to loopback, counts raw bytes and discards them. Each file list lives in its browser tab. Nothing connects to a printer.

**Rebuild.** Stop the server with Ctrl+C. Run `./compare.sh --build` after source changes. Ordinary launches reuse both dist trees. For a single app, run `npm run build` or `rune/build.sh`, then restart the server. Override the port with `PORT=4180 ./compare.sh`.

**Browser checks.** With both apps built and Google Chrome installed, run `npm test`. For Playwright Chromium, run `npx playwright install chromium` then `CHROME_CHANNEL=chromium npm test`. The test uses a separate ephemeral loopback port and writes screenshots and artisan-comparison.json to the system temporary directory.

- Three fresh Chrome contexts per app. Navigation to the panel-ready mark measures Svelte's first animation callback after mount and Rune's on_ready. Both hooks precede some asynchronous work, including image decode. The timings are approximate startup indicators.
- Encoded and decoded response bodies come from browser navigation and resource timing. The server pre-compresses assets with gzip where it helps.
- Resize sweeps change one iframe from 1280 to 390 pixels and back over 120 animation callbacks. The test records the elapsed time, the 95th percentile callback interval and Chrome's renderer main-thread task time. This stress case does not measure stationary dashboard frame rate or total GPU load.
- The upload check submits a 35 MiB synthetic file through the chooser and a short file through a drop event. The server must acknowledge the full file size. The test does not model Wi-Fi, flash storage or G-code validation.
