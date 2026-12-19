# Cordis chat

The terminal and macOS app share a chat session plugin, model settings, and SQLite history. From the repository root, set `OPENROUTER_API_KEY` in your environment and choose an interface. The launcher uses the Clojure CLI and a JDK with `java.net.http` (Java 11 or later).

### Desktop

```sh
bin/cordis cordis/plugins/settings cordis/plugins/llm/libraries cordis/plugins/llm/common \
  cordis/plugins/llm/provider cordis/plugins/llm/provider/openai \
  cordis/plugins/llm/sqlite cordis/plugins/llm/gui
```

The first launch builds a native AppKit window with a local WebKit pane. It requires macOS 13 or later and the Xcode Command Line Tools. Use the model picker to discover models or enter an ID, then send with **⌘ Return**. Return inserts a newline. The sidebar opens saved threads. **Fork here** branches after an answer. **Retry reply** resumes a saved prompt after an interruption.

To build the Finder app directly, run `impl/application/plugins/llm/native/script/build_and_run.sh --build`. The command prints the path to `Cordis.app`, which you can open or copy to Applications. The bundle includes the plugins and their libraries and runs on a Mac of the build architecture with a compatible Java installation. Finder supplies its own environment. Launch with the command above to use API keys exported in your shell or to add your own Cordis plugins to the startup list.

### Terminal

```sh
bin/cordis cordis/plugins/settings cordis/plugins/llm/libraries cordis/plugins/llm/common \
  cordis/plugins/llm/provider cordis/plugins/llm/provider/openai \
  cordis/plugins/llm/sqlite cordis/plugins/llm/tui
```

Use `/models` to discover models and `/model ID` to select one. You can enter a model ID directly, including when the endpoint has no model catalog. Cordis remembers your choice for that base URL. Type a line to chat. The first message starts a thread and prints its ID. Each reply appears as it arrives.

| Command | Action |
| --- | --- |
| `/new [title]` | Start an empty thread. |
| `/threads`, `/open ID` | List saved threads or reopen one and display its numbered turns. |
| `/fork TURN [title]` | Start a branch after a completed turn in the current thread. Turn zero gives an empty branch. |
| `/retry` | Continue the pending turn using the tool results already saved. |
| `/models`, `/model [ID]` | List advertised models, show the selected model, or save a new one. |
| `/plugins`, `/reload [ID]` | List loaded file plugins or hot-reload one loaded plugin, or every attached file plugin except the startup plugin. Each reload commits independently. |
| `/help`, `/quit` | Show commands or exit. End-of-file also exits. |

For example, open thread 1, enter `/fork 2 alternative`, and send a message. The request includes the first two turns of thread 1 followed by your new message. Each subsequent turn belongs to the branch. Use `//` to send a message that begins with a slash.

## Settings and endpoints

Edit `$XDG_CONFIG_HOME/cordis/settings.edn`, which defaults to `~/.config/cordis/settings.edn`. It holds a single EDN map. To use a local server, supply its API base URL including any version prefix.

```clojure
{:llm/base-url "http://127.0.0.1:8080/v1"
 :llm/endpoints {"http://127.0.0.1:8080/v1" {:model "local-model"}}}
```

The default base is `https://openrouter.ai/api/v1`. The OpenRouter profile reads `OPENROUTER_API_KEY` and the `https://api.openai.com/v1` profile reads `OPENAI_API_KEY`. For another authenticated endpoint, add `:key-env "MY_API_KEY"` to its profile and set that environment variable. A profile without a configured key sends a keyless request. Use the base URL without its trailing slash as the profile key. [OpenRouter compatibility guide](https://openrouter.ai/docs/guides/features/compatibility)

The provider uses `GET /models` and `POST /chat/completions` relative to the base. It requests server-sent events, accepts a regular JSON reply, and makes a single nonstreaming request when the server explicitly rejects streaming before generation. Set `:stream? false` in a profile to request regular completions directly. [Chat Completions API](https://developers.openai.com/api/reference/resources/chat/subresources/completions/methods/create) · [SSE framing](https://html.spec.whatwg.org/multipage/server-sent-events.html#event-stream-interpretation)

### Web search

Load `llm/web-search` and a search provider plugin (such as `llm/web-search/openrouter`) to let the model call web search alongside local tools. OpenRouter executes searches within the model request and bills them to the configured OpenRouter account. Set `:web-search? false` in the OpenRouter endpoint profile to turn off search while keeping local tools. [OpenRouter web search](https://openrouter.ai/docs/guides/features/server-tools/web-search)

The plugin directs the model to use public search terms, keep private details out of queries, and cite the pages it relies on. Source links stay with the saved answer. A follow-up question can reuse them.

If OpenRouter declines a request before generation and quotes an affordable token limit, the adapter retries once with that limit. Later tool rounds in the same turn reuse it.

## Executable tools

Set `TOOL_EXECUTABLE_DIR` to a directory of tools, or set `:tools/executable-dir` in `settings.edn` for a Finder launch. The environment variable takes precedence. The standard desktop and terminal compositions supply `cordis/plugins/llm/tools` automatically. Each Send or Retry uses one catalog. Without a directory, the harness starts in text-chat mode.

For example, a tool called `word_count` consists of these two files.

```text
word_count/
  bin
  README.md
```

Make `bin` executable with `chmod +x word_count/bin`. This implementation counts the words in its first argument.

```sh
#!/bin/sh
printf '%s\n' "$1" | wc -w
```

> **Cross-platform tools (macOS, Linux, and Windows):** Windows does not execute POSIX `#!/bin/sh` shebang scripts directly (and bare executables without `:runtime` require a native `bin.exe`). For custom tools that run across macOS and Windows, declare an interpreter `:runtime` in `tool.edn` (for example `{:runtime :runtime/python}` or `{:runtime :runtime/node}`) instead of relying on POSIX shebangs.

The complete UTF-8 README becomes the function description sent to the model. For this example, write “Count the words in one string. Pass the string as the only argv element.” The model calls `word_count` with `{"argv":["a few words"]}`. Each element is a literal argument. The process starts in `word_count/` with stdin closed and runs with the operating-system permissions of the Cordis user.

To expose named inputs, add a `tool.edn` beside the executable and describe the purpose of the tool in its README. For `word_count`, this manifest lets the model call `{"text":"a few words"}`.

```clojure
{:arguments [{:name "text" :type :string :description "Text whose words to count."}]}
```

The harness publishes the field descriptions, types and required fields as a JSON Schema. It checks incoming named arguments before launch and tells the model which field to correct. The executable receives literal strings in manifest order. A string can declare an `:enum`, and an integer can declare `:minimum` and `:maximum`. Booleans become `"true"` or `"false"`. An `:object` accepts a map of strings to strings and passes it as one JSON argument. Set `:optional true` for optional fields. Give an optional position a `:default` matching the executable's default to let the model skip it while supplying a later field. Omitted trailing arguments use the executable's defaults. Existing tools and saved calls can continue using `argv`.

Tool names accept 1–64 ASCII letters, digits, underscores, or hyphens. The runner passes `PATH`, `HOME`, `TMPDIR`, `TMP`, `TEMP`, `LANG`, `LANGUAGE` and `LC_*` variables if present. Add `:tools/pass-env {"lookup" ["LOOKUP_TOKEN"]}` to pass a named variable to a particular tool.

Cordis executes complete calls in order. Each executable has 30 seconds. Its result includes `status`, `stdout`, `stderr`, separate `stdout_truncated` and `stderr_truncated` flags, and an `exit_code` when available. Each stream retains its first 32 KiB as UTF-8 text. Results, including failures, go to the model in tool messages correlated by call ID. Both interfaces show the tool name and outcome. A turn can make any number of calls. Choose **Stop** in the desktop or press **Ctrl-C** in the terminal to interrupt the active turn. [Chat Completions function calling](https://developers.openai.com/api/docs/guides/function-calling?api-mode=chat)

An endpoint that rejects tools leaves the turn pending. Select a tool-capable model, or set `:tools? false` in that endpoint's profile to disable new tool requests.
Each Send or Retry keeps one endpoint and model through its tool-call loop. Changes to the selected model take effect on the next Send or Retry.

### Workspace attachments and runtime tools

Cordis stores uploaded files directly in the launch-configured concrete workspace directory (`--workspace PATH` or `CORDIS_WORKSPACE`, defaulting to a `workspace` directory beside the conversation database) at human-readable relative paths with case-insensitive collision suffixing. SQLite records file metadata in `workspace_files` and per-message links in `message_attachments`. Files in the workspace are globally addressable by UUID or workspace-relative path across threads and survive plugin reloads or unloads untouched.

The runtime directory defaults to `$XDG_DATA_HOME/cordis/runtimes` or `~/.local/share/cordis/runtimes`. Set `CORDIS_RUNTIME_HOME` to use another directory and `CORDIS_PYTHON` or `CORDIS_NODE` to choose the executable during setup.

A tool can declare an interpreter in `tool.edn`, for example `{:runtime :runtime/python}`. The runtime entrypoint returns a command prefix for the executable `bin`. The optional `java-env` plugin supplies `:runtime/java` for Java source-file tools using Cordis's JDK. A tool may also declare `:bind` with a host entrypoint that receives the turn context and argument vector and returns process environment bindings. The optional `:output :image` captures up to 4 MiB of PNG or JPEG output.

A tool backed by a trusted plugin can declare `:handler` in its manifest and omit `bin`. The handler entrypoint receives `[context argv stopped?]` and returns the same result shape. The catalog omits tools when a declared handler, runtime plugin, or binding plugin is absent. Set `:platform :macos` for a macOS-only tool.

## History and recovery

The SQLite database lives at `$XDG_DATA_HOME/cordis/conversations.sqlite3`, defaulting to `~/.local/share/cordis/conversations.sqlite3`. Set `:threads/path` in the EDN file to choose another database. A session opens it on its first thread operation. New databases on POSIX filesystems are readable and writable only by their owner.

Each message stores its API payload and a link to its parent. Each thread stores its head message. A recursive query walks that ancestry and returns the full history in chronological order for the next request. Forks share the existing rows. Assistant records keep the returned model and finish reason alongside the payload. If the endpoint reports a context limit, you can fork at an earlier turn. [OpenAI conversation state](https://developers.openai.com/api/docs/guides/conversation-state) · [SQLite recursive queries](https://sqlite.org/lang_with.html#recursivecte)

Cordis commits your prompt before contacting the endpoint, commits each requested batch before launching its first executable, and commits each result before starting the next call. Retry sends saved results back to the model. After a crash, the first outstanding call gets an `unconfirmed` result because it could already have changed external state. Later outstanding calls get `skipped`. Each turn ends at the assistant's final answer, which is where you can fork.

Version 1 and 2 databases upgrade in place when opened. For the duration of Send or Retry, a session holds a per-thread lock under `<database>.turn-locks/`. Other threads can continue. Use **Reopen thread** or `/open ID` to read changes made in another session.

SQLite records the insertion time of each new user message, assistant message, and tool result in `messages.created_at`, as UTC text with millisecond precision (for example, `2026-11-19T20:45:12.304Z`). The insert trigger also covers writes from older v3 clients. Existing messages have NULL timestamps. A fork shares its ancestors' original timestamps. The history entrypoint returns the value as `:created-at`, separately from the message sent to the model.

## Chat sessions

A plugin can contribute instructions by adding `{:instructions (fn [turn-context] ...)}` to its entry in `:chat/extensions`. The function returns trusted instruction text, or nil to omit it for that turn. Each Send or Retry evaluates the installed hooks once and combines their text into the first system message for every model request in that run. SQLite stores the conversation and tool results independently of these instructions. A session with no instruction hooks sends the conversation as entered.

A chat extension can provide a `:server-tools` function of the turn context. It returns the selected provider’s tool definitions, or nil for an unsupported endpoint. The session resolves each extension’s descriptors at most once per turn. Instruction hooks can inspect the delayed descriptors by extension ID in `:chat/server-tools`. The adapter includes these alongside local function definitions and leaves their execution to the provider. A provider can set `:llm/tools?` to false in its prepared turn context to disable server-tool discovery for that turn and let instruction hooks omit tool guidance. Hooks can use `force` to read a deferred value.

An extension can supply `:answer-annotations` to display sources from completed tool calls. The function receives the current turn’s correlated tool results as maps with `:id`, `:name` and `:outcome`. It returns URL citation annotations for the final answer. The transcript reconstructs them from saved results when reopened and combines them with citations returned by the model.

Both interfaces obtain a command function from `:chat/session`. Each window or terminal gets its own selected thread. Its next command picks up a changed session factory. The built-in factory retains the selected thread, database handle and turn controls across replacements. To transform this entrypoint, register `cordis/plugins/llm/session` before your plugin and place the frontend last. When a frontend starts without an installed session factory, it registers the bundled one.

```clojure
(let [session ((entrypoint-value :chat/session) context)]
  (session {:op :open :id 1})
  (session {:op :send :text "What changed?"}
           (fn [{:keys [type text]}]
             (when (= type :delta) (print text) (flush)))))
```

| Command | Result |
| --- | --- |
| `:state`, `:new` with optional `:title`, `:open` with `:id`, `:fork` with `:turn` and optional `:title` | A snapshot with `:thread` (ID and title, or nil), chronological `:messages` with turn numbers, and `:pending`. |
| `:threads` | Saved thread IDs and titles, newest first. |
| `:threads/search` with `:text`, optional `:offset`, `:limit`, and `:client` | An optional search plugin can emit early fuzzy results and return a merged page with excerpts, previews, source anchors, and matching branches. |
| `:model`, `:models`, `:set-model` with `:model` | The selected ID, a vector of advertised IDs, or the newly selected ID. |
| `:send` with `:text`, `:retry` | Stream a reply and return the committed snapshot. |
| `:stop` | Interrupt the session's active turn. Returns true if a turn was active. |

An optional callback receives `:thread` when the session creates a thread, `:prompt` with the saved user message and turn, and `:delta` with each text fragment. The first tool-call fragment in a streamed batch emits a transient `:tool-preparing` event while the model generates the arguments. A `:tool` event carries the call's `:id`, `:name`, and `:status`. Failed calls can also include a short diagnostic under `:detail`. A failed generation leaves the turn pending. The desktop's `--stdio` mode reads one JSON object per line, such as `{"id":1,"command":{"op":"state"}}`. Replies carry the same `id`, with zero or more `event` objects followed by a `result` or an `error`. A Stop request can arrive while another request is streaming. Request IDs are nonzero integers. The desktop protocol also supports `{"op":"plugins"}` and `{"op":"reload-plugin"}` (omit `"id"` for all targets, or pass a loaded plugin ID), and **File → Reload Plugins** (`⇧⌘R`) triggers a live reload in the window. Set `CORDIS_HOT_RELOAD=1` to watch loaded plugin files and presentation stylesheets automatically. Watcher events use `id: 0`. A successful reload emits `plugin-reloaded`. A rejected edit emits `plugin-reload-failed`. If a published presentation cannot be encoded as JSON, `plugin-refresh-failed` reports the display error and the watcher continues monitoring for a repair.

## Plugin entrypoints

Use the runner context's `:entrypoint-value` to obtain these functions. The settings plugin also owns `:settings/defaults`, a map that plugins transform to contribute defaults.

Load `llm/provider` before a provider implementation. The implementation targets `:llm/provider` and supplies a map of functions named `:models`, `:model`, `:set-model!`, and `:complete!`, with optional `:prepare-turn` and `:image-input?` hooks. The public operations below delegate to that map. The OpenAI adapter applies its endpoint defaults when it reads settings.

Load `llm/web-search` after `llm/session`. A search implementation targets `:llm/web-search` and supplies a function from turn context to server tool descriptors. An empty result disables search and its accompanying instructions for that turn.

| Entrypoint | Arguments and result |
| --- | --- |
| `:settings/get` | `[context]` returns the merged defaults and user settings. |
| `:settings/set!` | `[key-path value]` writes one nested override and returns the value. |
| `:llm/models`, `:llm/model`, `:llm/set-model!` | Take `context` to list IDs or read the model. Setting takes `context` and an ID. |
| `:llm/prepare-turn` | Optional adapter hook that takes and returns `context` once for a Send or Retry. |
| `:llm/complete!` | `[context messages emit!]` calls `emit!` with each text fragment and returns `{:message … :model … :finish-reason …}`. |
| `:chat/tools` | `[context]` returns a map of tool names to `{:description text :invoke! f}` with optional `:arguments` as in a manifest. For action-based tools, use `:variants` to map each action name to its argument declarations. The action description lists the required and optional fields for each choice. Invocation receives `[argv stopped?]`, with the chosen action first for a variant. A trusted plugin can return `:attachment-paths` containing files or maps of `:name` and `:bytes`. The session imports them and returns their UUIDs and names in `attachments`. |
| `:desktop/presentation` | A map with a display `:name`, optional stylesheet text in `:css`, and optional copy overrides in `:labels` (`:new-thread`, `:thread-list`, `:prompt`). The desktop pane applies it at startup and after reload. Styles can embed local images and fonts as data URLs. A presentation can supply a local `:bundle-builder` executable. The CLI calls it with `--build` and expects the absolute path of the macOS app bundle on stdout. |
| `:threads/store` | `[context]` opens the configured database and returns a store to pass to the other thread operations. |
| `:threads/list`, `:threads/open`, `:threads/new!` | Take `store` to list snapshots, `store id` to open one, or `store title` to create one. |
| `:threads/history`, `:threads/fork!`, `:threads/append!` | Take `store thread` to read its messages, `store thread turn title-or-nil` to fork, or `store thread {:message … :model … :finish-reason …}` to append. Fork and append return the resulting thread snapshot. A user prompt needs only `:message`. |
| `:threads/append-batch!`, `:threads/with-turn!` | Take `store thread entries` to append entries atomically, or `store thread f` to run a zero-argument function with exclusive ownership of that thread's turn. |

The harness resolves its pinned JSON and SQLite libraries with the Clojure CLI on first use and reuses its dependency cache. Recent JDKs can print a native-access notice when SQLite JDBC first opens a database.

Run the plugin suite from this directory with `clojure -Srepro -M:test`. On macOS, `clojure -Srepro -M:test --native` also drives the real WebKit pane against the packaged backend. The tests use a loopback endpoint, temporary settings, and temporary databases.
