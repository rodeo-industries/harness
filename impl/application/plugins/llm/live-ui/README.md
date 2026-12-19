# Cordis live canvas

Run from the repository root with Cordis’s usual Clojure CLI and JDK. On macOS, the native build also uses the Xcode Command Line Tools.

```sh
./bin/cordis-live
```

The Mac app opens a WebView. Use `./bin/cordis-live --browser` to print a one-use loopback URL instead. This is also the default outside macOS. Keep the URL private. Browser credentials live in memory, so start a fresh session for a new tab or reload.

## Watch a rewrite

Select **Play demo**. The [local provider](local.clj) sends four separate turns through the Cordis run loop. On desktop, the source panel opens alongside the canvas. The **Plugin r1** button also opens it manually. The revision numbers below assume a fresh session.

1. `rewrite_live_ui` installs revision 2 of `cordis/plugins/live-canvas-actions`. It adds an **Itinerary** button and the indoor stops.
2. The next turn discovers `press_itinerary` in the tool catalog. The function brings the indoor stops forward and changes the forecast.
3. `rewrite_live_ui` replaces the function behind that same tool in revision 3. The canvas trades the indoor stops for an evening train.
4. A second call to `press_itinerary` brings the departure forward in night mode.

While a turn runs, a collapsible **Agent reasoning** panel above the composer streams the agent’s planning and tool-receipt reasoning live. You can collapse it to a single header bar or dismiss it for the remainder of the current turn.

Compare **Active r3** and **Previous r2**. The panel displays the Clojure source submitted to the host for each successful revision. Green highlights mark lines absent from the other version. Hover over the abbreviated SHA-256 to see the full digest. The toolbar shows the latest call. Select it to see up to twelve receipts with tool names, plugin revisions, truncated arguments and outcomes.

The final plugin stays active. Select **Restore the weekend** to retire the generated control and return to the starting layout. **Chat** shows the conversation. Select **Live canvas** to return. The forecast and travel details are sample data.

## Try your own control

Enter each line separately.

```text
Create a button called Quiet: Focus on notes
Press Quiet
Rewrite button called Quiet: Focus on packing
Press Quiet
```

Both presses call `press_quiet`. The first selects the notes and the second selects the packing list. Clicking **Quiet** yourself runs the same compiled function and leaves the agent receipt log unchanged. Undo and Redo restore both the layout and the available buttons. The local provider and the guided tour replace the generated controls on each rewrite.

You can edit **Trip notes** or check **Camera**, then try `Reverse the cards`, `Pack sunglasses`, `Add a note: Reserve a table`, `Make it night`, `Focus on the route` or `Stack the cards`. Unsaved edits in **Trip notes** are preserved across scene updates; if a note changes concurrently elsewhere, an inline prompt lets you **Keep mine** or **Use latest** before continuing. Use the top-right **Canvas settings** menu to change the theme, motion preset or reset the example. The renderer honors the system’s reduced-motion setting. **Stop demo** ends the sequence of future requests. The stop control in the composer interrupts an active request. Open **Chat** to resolve a pending request.

## Provider and data lifetime

The default `local/live-canvas` [local provider](local.clj) uses a small, scripted vocabulary and needs no inference service. It reads the latest user prompt, checks the current tool catalog, streams concise reasoning chunks over Cordis’s standard `:chat/reasoning-delta!` channel, and returns structured tool calls. Cordis performs admission, tool dispatch, history and event delivery. No tour step manipulates the DOM directly.

To try a tool-capable OpenAI-compatible provider, explicitly select a Cordis settings file with a configured base URL and model.

```sh
./bin/cordis-live --settings /path/to/settings.edn
```

This uses the configured endpoint and may send it prompts, scene details and tool results. Providers that emit `:chat/reasoning-delta!` stream their reasoning into the **Agent reasoning** panel. Provider charges may apply. The scripted tour is disabled in this mode.

The launcher uses temporary settings, workspace and conversation storage. The canvas is in memory and shared between the owning principal’s threads for that session. Quitting the demo removes the temporary session files on normal exit. Keep anything important elsewhere.

## What can change

The [launcher](../../../../../bin/cordis-live) loads the [canvas](../live-ui.clj), the [local provider](local.clj) and a separate [host runner](host.clj). At startup the runner calls Cordis’s guarded `:define-plugin!` for one memory plugin at revision 1. The WebView assets stay fixed. The renderer moves existing elements between measured positions and preserves edited fields.

The agent supplies structured button definitions. When these change, the host compiles them into Clojure functions and a `:chat/extensions` contribution. It calls `:reload-plugin-source!` with the expected revision. Each new turn resolves the installed tools. A press invokes the compiled function through `:live-ui/program`. Simple assignments compile to `assoc`. Card and item edits call the checked scene reducer to validate current references. A scene-only edit keeps the existing plugin generation.

The compiler accepts a fixed vocabulary and emits string values as escaped literals. The tool cannot choose a plugin ID, submit arbitrary Clojure, edit the renderer or write to the checkout. Only the trusted startup runner and its worker use lifecycle capabilities. The canvas holds its state lock through the guarded edit, publishes the scene and history after success and rejects stale calls. The standalone canvas loaded without the launcher’s host retains its declarative tool provider and has no source panel.

`inspect_live_ui` returns the current scene. Both `mutate_live_ui` and `rewrite_live_ui` take the current `expected_version` and a JSON-encoded operation array. A rewrite can also supply `buttons_json` instead of, or along with, the operation array. For example, the decoded buttons array for a new theme control is

```json
[{
  "id": "dusk",
  "label": "Dusk",
  "tool_name": "press_dusk",
  "icon": "clock",
  "operations": [{"op": "set_theme", "theme": "midnight"}]
}]
```

The scene holds at most 24 cards and eight generated controls. A tool batch accepts up to 16 operations, a button up to eight. Undo and Redo have a history depth of 32. Undo, Redo and Reset create fresh revisions when the button definitions change. Cordis’s default budget allows 256 in-memory authored generations per application, including the initial definition. A rejected rewrite leaves the previous scene, history and plugin in use.

Only the owner can read or change the scene. Subagents cannot use the live UI tools. Live events carry an invalidation version. The authenticated client fetches the scene and the current and previous source from `GET /v1/live-ui`. Source stays out of tool receipts and model context. The [integration test](../test/live_ui_test.clj) checks the source against the application registry, exercises the old and new handlers, and forces a refused reload at the generation limit.
