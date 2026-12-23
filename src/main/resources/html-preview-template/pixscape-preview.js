/*
 * Copyright 2026 Laurent Robbens
 * SPDX-License-Identifier: Apache-2.0
 * @license magnet:?xt=urn:btih:8e4f440f4c65981c5bf93c76d35135ba5064d8b7&dn=apache-2.0.txt Apache-2.0
 */

function focusGameCanvas(evt) {
  var root = document.getElementById('embed-html');
  var canvas = root ? root.querySelector('canvas') : document.querySelector('canvas');

  if (canvas) {
    canvas.setAttribute('tabindex', '0');
    canvas.focus();
  }

  if (evt) {
    evt.preventDefault();
  }
}

function blockPreviewKeys(evt) {
  var keys = [
    'ArrowLeft', 'ArrowRight', 'ArrowUp', 'ArrowDown',
    '+', '-', '=', 'F9'
  ];

  if (keys.indexOf(evt.key) >= 0) {
    evt.preventDefault();
  }
}

window.addEventListener('load', function () {
  var root = document.getElementById('embed-html');

  if (root) {
    root.addEventListener('mousedown', focusGameCanvas, false);
    root.addEventListener('mouseup', function (evt) {
      evt.preventDefault();
    }, false);
  }

  document.addEventListener('keydown', blockPreviewKeys, false);
  document.addEventListener('keyup', blockPreviewKeys, false);
});

// gdx-teavm 1.7.1 disposes the listener on pagehide. Firefox can then
// deliver a final visibilitychange before the document goes away.
let disposed = false;
window.addEventListener('pagehide', () => { disposed = true; });
document.addEventListener('visibilitychange', event => {
  if (disposed) event.stopImmediatePropagation();
});
window.addEventListener('pageshow', event => {
  if (disposed && event.persisted) location.reload();
});

function loadScript(path) {
  return new Promise((resolve, reject) => {
    const script = document.createElement('script');
    script.src = path;
    script.onload = resolve;
    script.onerror = () => reject(new Error('Cannot load ' + path));
    document.head.appendChild(script);
  });
}

function supportsWasmGC() {
  // A module containing one empty struct type.
  return typeof WebAssembly !== 'undefined' && WebAssembly.validate(
    new Uint8Array([0, 97, 115, 109, 1, 0, 0, 0, 1, 3, 1, 95, 0])
  );
}

function showError(error) {
  const panel = document.getElementById('error');
  panel.textContent = String(error);
  panel.hidden = false;
  console.error(error);
}

async function start() {
  if (!document.createElement('canvas').getContext('webgl2')) {
    throw new Error('HTML preview requires WebGL 2.');
  }
  const backend = new URLSearchParams(location.search).get('backend') || 'auto';
  if (!['auto', 'js', 'wasm'].includes(backend)) {
    throw new Error('Expected backend=auto, js or wasm.');
  }
  if (backend !== 'js' && supportsWasmGC()) {
    let game;
    try {
      await loadScript('app.wasm-runtime.js');
      game = await TeaVM.wasmGC.load('app.wasm');
      if (typeof game.exports.main !== 'function') {
        throw new Error('Missing WasmGC entry point.');
      }
    } catch (error) {
      if (backend === 'wasm') {
        throw error;
      }
      console.warn('WasmGC load failed. Starting JavaScript once.', error);
      game = null;
    }
    // Never switch backends after entering the game (including asset or shader errors).
    if (game) {
      return game.exports.main([]);
    }
  } else if (backend === 'wasm') {
    throw new Error('This browser does not support WasmGC.');
  }
  await loadScript('app.js');
  return main();
}

window.addEventListener('load', () => start().catch(showError), { once: true });
window.addEventListener('error', event => showError(event.error || event.message));
window.addEventListener('unhandledrejection', event => showError(event.reason));

/* @license-end */
