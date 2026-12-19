# Cordis LLM Harness

General-purpose LLM agent harness plugins, localhost HTTP/SSE server, TUI, and desktop shells built on top of [Cordis](https://github.com/rodeo-industries/cordis-impl).

The Cordis Lean 4 formalization, verified Clojure kernel (`cordis.core`), application host (`cordis`, `cordis.registry`), base host plugins, and implementation-correspondence proofs live in [`cordis-impl`](https://github.com/rodeo-industries/cordis-impl) and are consumed here as a pinned Clojure Git dependency in [deps.edn](deps.edn) (use `-A:local-cordis` to override against a sibling `../cordis-impl` checkout).

## Components

1. **LLM harness plugins & abstract/HTTP server** (`impl/application/plugins/llm/`, `bin/cordis`, `bin/cordis-server`) — Stateless domain primitives (`threads`, `runs`, `events`, `attachments`), Ring-shaped abstract server (`:server/routes` + `:server/handler`), strict localhost-only HTTP/1.1 + SSE server with browser pairing (`#ticket` → `POST /auth/pair`), first-class subagents (`:subagent/supervisor`, `:subagent/roles`), live UI authoring (`llm/live-ui`), OpenAI-compatible provider, SQLite persistence, sandboxed tool execution, computer-use, HTTP-backed TUI, and macOS/Windows desktop shells.
2. **Integrations** (`impl/application/plugins/integrations/`) — OAuth-backed Google Workspace and Microsoft 365 connectors.

## Documentation

- [Cordis formalization, kernel, and host](https://github.com/rodeo-industries/cordis-impl)
- [LLM harness plugins and desktop shell](impl/application/plugins/llm/README.md)
- [Live WebView demo with hot-reloaded Clojure plugin source](impl/application/plugins/llm/live-ui/README.md)

## Verification and tests

With the Clojure CLI and a JDK installed, run the plugin test suite from the repository root:

```sh
bin/check
```

Pass `--native` or `--all` to `bin/check` to include the macOS WebKit desktop shell tests.

```sh
clojure -Srepro -M:plugin-test                  # LLM harness plugin test suite
clojure -Srepro -A:local-cordis -M:plugin-test  # Test against a sibling ../cordis-impl checkout
```

## License

Licensed under the [GNU Affero General Public License v3.0 or later](LICENSE) (`AGPL-3.0-or-later`).
