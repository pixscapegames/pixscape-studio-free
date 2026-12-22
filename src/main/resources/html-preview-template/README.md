# HTML Preview Template

Studio ships this directory in its application JAR. HTML Preview starts a
loopback HTTP server and opens the system browser. The player needs WebGL 2.
Opening or changing a project requires no compiler, build tool or Node.js.
Studio generates `assets/assets.txt` from the current export, shared files
and Runtime shaders at preview time. Both programs use the same resources.
The player preloads all listed files. Large projects can take longer to open.

The default `backend=auto` tries WasmGC when supported. JavaScript is the
fallback only before entering the game. Use `?backend=js` or `?backend=wasm`
for diagnosis. Append `&lighting=legacy` or `&lighting=forward` to override
the normal lighting selection. Click the canvas to focus it, pan with the
arrow keys, zoom with + or - and press F9 for statistics.

Keep the generated files and `html-player/template.sha256` together.
See [maintainer instructions](../../../../CONTRIBUTING.md#html-preview-template)
for Maven Local, `buildHtmlPreviewTemplate` and integrity and LibreJS checks.
