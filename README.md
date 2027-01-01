# hive-vectorcraft

<!-- hive-badges -->

[![Clojars Project](https://img.shields.io/clojars/v/io.github.hive-agi/hive-vectorcraft.svg)](https://clojars.org/io.github.hive-agi/hive-vectorcraft)
[![cljdoc](https://cljdoc.org/badge/io.github.hive-agi/hive-vectorcraft)](https://cljdoc.org/d/io.github.hive-agi/hive-vectorcraft/CURRENT)
[![release](https://github.com/hive-agi/hive-vectorcraft/actions/workflows/release.yml/badge.svg)](https://github.com/hive-agi/hive-vectorcraft/actions/workflows/release.yml)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](https://opensource.org/licenses/MIT)

<!-- /hive-badges -->

An agent can draw, inspect, render and export vector art in VectorCraft through hive's `vectorcraft` tool, without a window (`vectorcraft-cli mcp --headless`, the default) or in the open VectorCraft window (`--control <port>` with its control token, VectorCraft 0.27.0).

![Golden comb drawn through the live VectorCraft control channel](docs/showcase/hive-golden-comb.png)

The golden comb was drawn through the live control channel, not mocked or assembled from screenshots. See the [run walkthrough](docs/showcase/README.md) for the calls and the result.

## What it looks like

| View | Call behind it |
|---|---|
| ![Full golden comb](docs/showcase/hive-golden-comb.png) | `file.new` made the artboard; `shape.polygon` and `paint.setFill` built and colored the honeycomb. |
| ![Comb detail](docs/showcase/comb-detail.png) | `shape.polygon`, `paint.setStroke` and `stroke.set` drew the repeating cells. |
| ![Spiral detail](docs/showcase/spiral-detail.png) | `path.create` drew the spiral as SVG arcs over the cells. |
| ![Eye detail](docs/showcase/eye-detail.png) | `shape.ellipse` and `text.create` added details; `ui.render` rendered the document. |

The three details are crops of the same live render, not separate runs.

## Try it: the way without a window (default)

1. Get `vectorcraft-cli` 0.27.0: it ships inside the VectorCraft 0.27.0 AppImage under `usr/bin/vectorcraft-cli` (or install the release package). Put it on `PATH`, or set `VECTORCRAFT_CLI` / `:cli` in the addon config.
2. Add `"hive.vectorcraft" {}` under `:addons` in hive-mcp's `config.edn`. With no `:control-port`, the addon drives `vectorcraft-cli mcp --headless` over stdio: an in-process VectorCraft session, **no window, no port, no token**.
3. Call the `vectorcraft` tool:

```json
{"command":"call","engine_command":"file.new","params":{"width":600,"height":400}}
```

What the session without a window does:

- **Program**: `:cli`, else `VECTORCRAFT_CLI`, else the first `vectorcraft-cli` on `PATH` that is 0.27.0 or newer. An older one on `PATH` is passed over (doctor names it); an older one that you configured is refused with its version.
- **Time limit**: `:timeout-ms` for one request (default 120000). A program that does not answer in time is ended, and the next call starts a new session. So does a program that crashed. Unsaved documents of the ended session are lost, and doctor says so; no command is sent a second time.
- **Files**: `:read-roots` and `:write-roots` (lists of folders) confine what it may read and write.
- **Control methods**: 8 of the 28 work: `engine.execute`, `engine.commands`, `document.inspect`, `ui.render`, `ui.screenshot`, `app.open`, `app.save` and `app.export`. The other 20 (`ui.inspect`, `ui.click`, `ui.menu.*`, `ui.dialog.*`, `app.quit` ...) act on the open window and are refused with `:vectorcraft/needs-window`.
- **Pictures**: `ui.render` and `ui.screenshot` with a `path` write the PNG and answer its size and path; the picture itself is not in the answer.

### The open window (optional)

To drive the running desktop app instead, configure a port and start VectorCraft 0.27.0 with a control token file (owner-only, mode 600; the app rejects a file other users can read, and creates it if missing):

```sh
vectorcraft --control 7979 --control-token-file "/absolute/path/to/control-7979.token"
```

and set `"hive.vectorcraft" {:control-port 7979 :token-ref {:scheme :file :path "/absolute/path/to/control-7979.token"}}` (or export `VECTORCRAFT_CONTROL_TOKEN` with the token, or `VECTORCRAFT_CONTROL_TOKEN_FILE`). VectorCraft 0.27.0 authenticates every connection first with `{"id":"auth","method":"auth","params":{"token":...}}`; the socket transport sends the handshake whenever a token resolves and redacts the token out of replies. A value in config is refused: only a reference (`:token-ref` or the environment) is accepted, and the token never appears in a log or an error. Without a token configured the request goes out as before, so VectorCraft 0.24.1 (no auth) still works.

```json
{"command":"control","method":"ui.render","params":{"path":"/tmp/vectorcraft-preview.png"}}
```

Use `{"command":"catalog","query":"control"}` to list control methods. `command=call` takes an exact `engine_command` and `params` map for engine drawing commands; `command=control` takes a control `method`. Without a reachable program, drawing calls refuse instead of simulating an edit.

## Measured

This live run used about **600 calls through the control channel** to draw an **809 × 500** golden rectangle: **240 honeycomb cells** lit along a golden spiral drawn with SVG arcs (`path.create`), **48 phi-scaled hexagons**, and a bee at the eye. Its calls included `file.new`, `shape.polygon`, `shape.rectangle`, `shape.ellipse`, `paint.setFill`, `paint.setStroke`, `stroke.set`, `transparency.set`, `text.create`, `ui.render`, `app.save` and `app.export`. These are counts from the golden-comb run, not performance benchmarks.

The reference [VectorCraft](https://github.com/vectorcraft/vectorcraft) is a Rust Illustrator clean-room implementation (revision 65c5953). Its checkout has dual MIT/Apache-2.0 license files. This addon is MIT. [Measured surface and source pointers](docs/reference-surface.md).

## One vocabulary, several transports

| Transport | Status | Behavior |
|---|---|---|
| `SocketTransport` (JVM, `hive-vectorcraft.transport.socket`) | ships | loopback TCP, one JSON line per request, to `vectorcraft --control <port>` |
| `native/cabi` (`libvectorcraft.so`) | ships as source | Rust cdylib exporting `hive_call(op, json)` / `hive_free` over the in-process `Headless` engine; loaded by hive-native (FFM, cljrs, Node) once its loader lands |
| `ControlTransport` stub + recording decorator | test only | injected response, captured requests |
| cljs | portable core only | Node oracle |

The VectorCraft loopback control port must not be exposed to untrusted networks: VectorCraft 0.27.0 authenticates clients with its control token, older builds (0.24.1) did not.

### Driving the running app

```sh
vectorcraft --control 7979 --control-token-file "/absolute/path/to/control-7979.token"
```

The addon builds a `SocketTransport` from `:control-port` (or the init config) or from the `VECTORCRAFT_CONTROL_PORT` environment variable, and carries the control token from `:token-ref` or `VECTORCRAFT_CONTROL_TOKEN` / `VECTORCRAFT_CONTROL_TOKEN_FILE`. An injected `:transport` always wins; with no `:control-port` the addon uses the windowless `HeadlessTransport` (`vectorcraft-cli mcp --headless`, program from `:cli` or `VECTORCRAFT_CLI`, default `vectorcraft-cli` on `PATH`). With no program or app reachable, calls return `:vectorcraft/transport-failed` with the fix.

## MCP surface

One `vectorcraft` tool with `command` = `catalog`, `doctor`, `call` or `control`:

- `catalog`: no query returns counts and revision; query `engine`, `mcp`, `control` lists that section; any exact engine id returns its descriptor. Extracted data at VectorCraft 0.27.0 (tag `v0.27.0`, revision `afcec8a`): **1185** engine commands (every command `vectorcraft-cli commands` lists that runs without a window; its other 555, marked `ui: true`, need the open window: `ui.*`, `window.*`, most of `view.*` ...), **33** MCP tools and **28** control methods.
- `doctor`: catalog revision and version, transport kind (headless or window), control token status (never its value: `token wanted, none configured` when the window transport has none), program version against the catalog version (a clear hint when they differ), whether the program can run and why not, actionable hint naming the way without a window first.
- `call`: `engine_command`, `params`, `id`; checks the exact catalog id and map params before dispatch (`engine.execute`).
- `control`: `method`, `params`, `id`; any catalogued control method such as `document.inspect`, `ui.render`, `app.save`, `app.export`.

```clojure
(require '[hive-vectorcraft.addon :as vc] '[hive-addon.protocol :as addon])
(let [instance (vc/addon-ctor {:control-port 7979})
      _ (addon/initialize! instance {})
      tool (:handler (first (addon/tools instance)))]
  (tool {"command" "call" "engine_command" "file.new" "params" {"width" 600 "height" 400}})
  (tool {"command" "call" "engine_command" "shape.polygon"
         "params" {"cx" 200 "cy" 160 "radius" 50 "sides" 6 "rotation" 30}})
  (tool {"command" "control" "method" "ui.render" "params" {"path" "/tmp/out.png"}}))
```

## Layout

| File | Portable core | JVM | Native | cljs |
|---|---:|---:|---:|---:|
| `src/hive_vectorcraft/core.cljc` request, catalog lookup, frame/response values | yes | yes | source loads | yes |
| `src/hive_vectorcraft/{catalog,port,service,addon,schema,contracts}.clj` IAddon, boundary, malli contracts | no | yes | no | no |
| `src/hive_vectorcraft/transport/socket.clj` live control-channel client | no | yes | no | no |
| `resources/hive_vectorcraft/catalog.edn` pinned reference data | data | yes | data | data |
| `native/cabi/` JSON C ABI cdylib | no | no | yes | no |
| `dev/extract_catalog.clj` reproducible registry extractor | no | dev | no | no |
| `dev/portability.cljc` oracle | yes | yes | yes | yes |
| `dev/art/` work drawn live through the addon | | | | |

## Verify

Cold suite: `clojure -J-Xmx2g -M:test` (golden + property + mutation trifecta for every public function, contract completeness read off the source files, a loopback round trip against a real socket). Portability: `bash dev/verify_portability.sh jvm cljw cljrs cljs`. Native: `cargo test` in `native/cabi` (see `docs/native-cabi.md`). Catalog: `clojure -M dev/extract_catalog.clj /path/to/vectorcraft` (or `bb`); for an exported tree set `VECTORCRAFT_REV` and `VECTORCRAFT_VERSION`.

## Release

`staging` is the integration branch, gated by `.github/workflows/staging-gate.yml`. A merge to `main` runs `release.yml`: tests, patch bump, changelog, tag, deploy to Clojars as `io.github.hive-agi/hive-vectorcraft` (hive-build).

## Measured here / not verified here

Measured: the control channel against a running VectorCraft build (document creation, shapes, fills, strokes, text, render and export, about 600 calls for the art above); the C ABI end to end (create, draw, save, reopen, render in 15 ms warm). Not verified here: command-parameter semantics beyond the commands exercised, the native library loaded through hive-native, a release-profile `.so` size.
