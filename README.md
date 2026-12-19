# Cordis Harness

LLM agent harness on [Cordis](https://github.com/rodeo-industries/cordis-impl).

## Prerequisites

- JDK 11+ and Clojure CLI (`clojure`)
- `OPENROUTER_API_KEY` (or configure an endpoint in `~/.config/cordis/settings.edn`)

## Run

Desktop (macOS/Windows):
```sh
bin/cordis cordis/plugins/settings cordis/plugins/llm/libraries cordis/plugins/llm/common \
  cordis/plugins/llm/provider cordis/plugins/llm/provider/openai \
  cordis/plugins/llm/sqlite cordis/plugins/llm/gui
```

Terminal:
```sh
bin/cordis cordis/plugins/settings cordis/plugins/llm/libraries cordis/plugins/llm/common \
  cordis/plugins/llm/provider cordis/plugins/llm/provider/openai \
  cordis/plugins/llm/sqlite cordis/plugins/llm/tui
```

HTTP/SSE server:
```sh
bin/cordis-server
```

## Test

```sh
bin/check
```

## License

[AGPL-3.0-or-later](LICENSE)
