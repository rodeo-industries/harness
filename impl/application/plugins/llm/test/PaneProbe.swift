import AppKit
import WebKit

// Exercise AppKit's destination methods with the file-URL pasteboard format Finder uses.
private final class FileDrag: NSObject, NSDraggingInfo {
    let draggingPasteboard = NSPasteboard.withUniqueName()
    let draggingDestinationWindow: NSWindow?
    let draggingSourceOperationMask: NSDragOperation = .copy
    let draggingLocation: NSPoint = .zero
    let draggedImageLocation: NSPoint = .zero
    let draggedImage: NSImage? = nil
    let draggingSource: Any? = nil
    let draggingSequenceNumber = 1
    var draggingFormation: NSDraggingFormation = .none
    var animatesToDestination = false
    var numberOfValidItemsForDrop = 0
    let springLoadingHighlight: NSSpringLoadingHighlight = .none

    init(_ window: NSWindow, files: [URL]) {
        draggingDestinationWindow = window
        super.init()
        draggingPasteboard.writeObjects(files.map { $0 as NSURL })
    }

    func slideDraggedImage(to screenPoint: NSPoint) {}
    func resetSpringLoading() {}
    func enumerateDraggingItems(options enumOpts: NSDraggingItemEnumerationOptions, for view: NSView?,
                                classes classArray: [AnyClass], searchOptions: [NSPasteboard.ReadingOptionKey: Any],
                                using block: (NSDraggingItem, Int, UnsafeMutablePointer<ObjCBool>) -> Void) {}
}

// Uses the shipping pane and pipe transport. Only this executable drives the DOM.
@main
struct PaneProbe {
    @MainActor
    static func main() {
        let app = NSApplication.shared
        app.setActivationPolicy(.accessory)
        let resources = URL(fileURLWithPath: CommandLine.arguments[1], isDirectory: true)
        let fixture = URL(fileURLWithPath: CommandLine.arguments[2], isDirectory: true)
        let output = URL(fileURLWithPath: CommandLine.arguments[3], isDirectory: true)
        let launcher = CommandLine.arguments.dropFirst(4).first
        var openedSources: [URL] = []
        let pane = ChatPane(resources: resources, chooseFiles: { _, completed in
            completed([fixture.appendingPathComponent("Field notes.txt")])
        }, openWebSource: { openedSources.append($0) }) {
            if let launcher {
                let backend = Process()
                backend.executableURL = URL(fileURLWithPath: launcher)
                backend.currentDirectoryURL = fixture
                backend.arguments = ["cordis/plugins/settings", "cordis/plugins/llm/libraries", "cordis/plugins/llm/common",
                                     "cordis/plugins/llm/provider", "cordis/plugins/llm/provider/openai",
                                     "cordis/plugins/llm/sqlite", "cordis/plugins/llm/sandbox", "cordis/plugins/llm/gui",
                                     "cordis/plugins/llm/tools", "cordis/plugins/llm/core-utilities", "cordis/plugins/runtimes/command", "cordis/plugins/node-env",
                                     "cordis/plugins/cordis/documents", "cordis/plugins/llm/events",
                                     "cordis/plugins/llm/threads", "cordis/plugins/llm/runs",
                                     "cordis/plugins/llm/attachments", "cordis/plugins/llm/server",
                                     "cordis/plugins/cordis/case-sql", "cordis/plugins/cordis/cases",
                                     "cordis/plugins/cordis/legal-process", "cordis/plugins/cordis/thread-search",
                                     "cordis/plugins/cordis/next-steps", "cordis/plugins/cordis/evidence",
                                     "cordis/plugins/pdf-fixture", "cordis/plugins/cordis-web-ext",
                                     "cordis/plugins/cordis/presentation", "cordis/plugins/pane-theme",
                                     "cordis/plugins/llm/http-server", "cordis/plugins/llm/server-owner",
                                     "--", "--owner-eof"]
                return try ServerConnection.spawnLocalServer(process: backend)
            }
            return try ServerConnection.spawnLocalServer(resources: resources)
        }
        let window = NSWindow(contentRect: NSRect(x: 0, y: 0, width: 1120, height: 720),
                              styleMask: [.titled, .resizable], backing: .buffered, defer: false)
        if launcher != nil { window.appearance = NSAppearance(named: .aqua) }
        window.contentView = pane.webView
        window.center()
        window.orderFrontRegardless()
        Task { @MainActor in
            do {
                try await exercise(pane, window, fixture, output, cordis: launcher != nil, openedSources: { openedSources })
                try await checkTeardown(pane: pane, window: window, terminateContent: launcher != nil)
                pane.close()
                print("WebKit chat checks passed")
                exit(0)
            } catch {
                let body = try? await pane.webView.evaluateJavaScript(
                    "document.body.innerText + '\\n' + JSON.stringify({busy,offline,stopDisabled:byId('stop')?.disabled,stopHidden:byId('stop')?.hidden,notice:byId('notice')?.textContent,url:document.URL,dark:matchMedia('(prefers-color-scheme: dark)').matches,model:getComputedStyle(byId('choose-model')).backgroundColor,send:getComputedStyle(byId('send')).backgroundColor,composer:getComputedStyle(byId('composer')).boxShadow,errors:window.paneErrors})"
                ) as? String
                FileHandle.standardError.write(Data(("Pane check failed: \(error)\n\(body ?? "")\n").utf8))
                pane.close()
                exit(1)
            }
        }
        app.run()
    }

    @MainActor
    static func checkTeardown(pane: ChatPane, window: NSWindow, terminateContent: Bool) async throws {
        _ = try await pane.webView.evaluateJavaScript("""
            applyPresentation({name: 'Updated Title'});
            void 0
            """)
        let deadline = Date().addingTimeInterval(5)
        while Date() < deadline {
            let titled = (try? await pane.webView.evaluateJavaScript("document.title === 'Updated Title'") as? Bool) == true
            if window.title == "Updated Title" && titled { break }
            try await Task.sleep(nanoseconds: 20_000_000)
        }
        guard window.title == "Updated Title" else {
            throw ChatError("Presentation update did not update native window title")
        }
        if terminateContent {
            pane.webViewWebContentProcessDidTerminate(pane.webView)
        } else {
            pane.close()
        }
    }

    @MainActor
    static func exercise(_ pane: ChatPane, _ window: NSWindow, _ fixture: URL, _ output: URL,
                         cordis: Bool, openedSources: () -> [URL]) async throws {
        let web = pane.webView
        let name = cordis ? "Cordis" : "Cordis"
        let imagePrefix = name.lowercased()
        func js(_ code: String) async throws {
            _ = try await web.evaluateJavaScript(code + "; void 0")
        }
        func wait(_ condition: String) async throws {
            let until = Date().addingTimeInterval(15)
            let check = "(() => { try { return Boolean(\(condition)); } catch { return false; } })()"
            repeat {
                if (try? await web.evaluateJavaScript(check) as? Bool) == true { return }
                try await Task.sleep(nanoseconds: 50_000_000)
            } while Date() < until
            throw ChatError("Timed out waiting for \(condition)")
        }
        func snapshot(_ name: String) async throws {
            let image = try await web.takeSnapshot(configuration: nil)
            guard let tiff = image.tiffRepresentation,
                  let png = NSBitmapImageRep(data: tiff)?.representation(using: .png, properties: [:]) else {
                throw ChatError("Could not capture WebKit")
            }
            try png.write(to: output.appendingPathComponent(name + ".png"))
        }
        func newThread(_ title: String) async throws {
            try await js("byId('new-thread').click(); byId('thread-name').value='\(title)'; byId('create').click()")
            try await wait("byId('title').textContent === '\(title)' && !byId('new-thread').disabled")
        }
        func send(_ prompt: String) async throws {
            try await js("byId('draft').value='\(prompt)'; byId('draft').dispatchEvent(new Event('input')); byId('send').click()")
        }
        try await wait("document.getElementById('threads')?.textContent.includes('No saved threads') && !byId('new-thread').disabled")
        try await wait("document.title === '\(name)' && byId('wordmark').textContent === '\(name)'")
        try await js("window.paneErrors = []; window.addEventListener('error', event => paneErrors.push(event.message)); window.addEventListener('unhandledrejection', event => paneErrors.push(String(event.reason)))")
        if cordis {
            try await js(#"""
                const railArt = new Image();
                railArt.src = getComputedStyle(byId('sidebar'), '::before').backgroundImage.match(/url\("([^"]+)"\)/)[1];
                """#)
            try await wait("railArt.naturalWidth > 0 && [...document.fonts].some(font => font.family.includes('Cordis Fraunces') && font.status === 'loaded')")
            try await wait("!byId('workspace-nav').hidden && Array.from(byId('sidebar').querySelectorAll('button:not([hidden])')).map(button => button.id).join(',') === 'workspace-search,new-thread,cases-link,next-steps-link,all-threads-link'")
            try await wait("""
                !byId('home-greeting').hidden && byId('home-greeting').textContent.trim() &&
                byId('composer').contains(byId('case-context')) && !byId('case-context').hidden &&
                byId('composer').getBoundingClientRect().top >= byId('home-greeting').getBoundingClientRect().bottom
                """)
            try await snapshot("cordis-home")
            try await wait("byId('new-thread-label').textContent === 'New chat' && byId('thread-list-label').textContent === 'Recent chats'")
            try await wait("""
                getComputedStyle(byId('sidebar')).width === '276px' &&
                getComputedStyle(byId('new-thread')).height === '38px' &&
                getComputedStyle(byId('new-thread')).backgroundColor === 'rgba(0, 0, 0, 0)' &&
                getComputedStyle(byId('composer')).borderRadius === '20px' &&
                getComputedStyle(byId('send')).width === '40px' &&
                getComputedStyle(byId('send')).height === '40px' &&
                getComputedStyle(byId('send')).borderRadius === '9px' &&
                getComputedStyle(byId('send')).opacity === '0.35' &&
                getComputedStyle(byId('send'), '::before').webkitMaskImage.startsWith('url(')
                """)
        } else {
            try await wait("!byId('workspace-nav') && getComputedStyle(byId('sidebar'), '::before').backgroundImage === 'none'")
        }
        try await js("byId('choose-model').click(); byId('discover').click()")
        try await wait("byId('catalog').querySelector('button')?.textContent === 'local-model'")
        if cordis {
            try await wait("getComputedStyle(byId('model-dialog')).borderRadius === '16px' && getComputedStyle(byId('model-id')).height === '38px'")
            try await snapshot("cordis-model-picker")
        }
        try await js("byId('catalog').querySelector('button').click(); byId('model-form').querySelector('[type=submit]').click()")
        try await wait("byId('model-name').textContent === 'local-model' && !byId('new-thread').disabled")
        for title in ["A second route", "Reading list", "Field notes"] { try await newThread(title) }
        if cordis {
            try await wait("!byId('attach').hidden && !byId('attach').disabled")
            try await js("document.dispatchEvent(new KeyboardEvent('keydown', {key: 'o', metaKey: true}))")
            try await wait("byId('draft-files').textContent.includes('Field notes.txt') && byId('draft-files').querySelector('small') && !byId('send').disabled")
            try await js("byId('draft-files').querySelector('button').click()")
            try await wait("byId('draft-files').hidden && byId('send').disabled && document.activeElement === byId('attach')")
            let drag = FileDrag(window, files: [fixture, fixture.appendingPathComponent("Field notes.txt"),
                                               fixture.appendingPathComponent("sample.png"),
                                               fixture.appendingPathComponent("sample.docx"),
                                               fixture.appendingPathComponent("second attachment with a deliberately long name.pdf")])
            guard web.draggingEntered(drag) == .copy else { throw ChatError("The pane rejected a file drag") }
            try await wait("!byId('drop-hint').hidden")
            guard web.prepareForDragOperation(drag), web.performDragOperation(drag) else {
                throw ChatError("The pane rejected the file drop")
            }
            try await wait("byId('drop-hint').hidden && byId('draft-files').querySelectorAll('.attachment').length === 4 && byId('notice').textContent.includes('Choose regular files')")
            try await snapshot("cordis-upload-draft")
            window.setContentSize(NSSize(width: 520, height: 640))
            try await wait("innerWidth === 520 && document.documentElement.scrollWidth === innerWidth && byId('composer').getBoundingClientRect().bottom <= innerHeight")
            try await snapshot("cordis-upload-compact")
            window.setContentSize(NSSize(width: 1120, height: 720))
            try await wait("innerWidth === 1120")
            try await js("""
                window.savingFiles = [];
                const origDeliver = window.__cordisNativeDeliver;
                window.__cordisNativeDeliver = frame => {
                  origDeliver(frame);
                  if (frame.event?.type === 'upload' && !byId('upload').hidden && byId('stop').textContent === 'Cancel upload') {
                    window.savingFiles.push(byId('upload-label').textContent);
                  }
                };
                """)
        } else {
            try await wait("byId('attach').hidden")
        }
        try await send("What makes a good field note?\\n\\n```text\\nWater levels were lower than last week.\\n```\\n[Notes](https://example.org/user)")
        try await wait("byId('transcript').textContent.includes('specific observation') && byId('new-thread').disabled")
        try await wait("byId('notice').innerText === 'Streaming reply…' && getComputedStyle(document.querySelector('.prose.streaming > p:last-child'), '::after').display === 'inline-block'")
        try await wait("document.querySelector('.prose.streaming h2')?.textContent === 'Field note'")
        try await wait("document.querySelector('.message[data-role=user] pre code')?.textContent.trim() === 'Water levels were lower than last week.'")
        try await wait("Array.from(document.querySelectorAll('.speaker')).some(speaker => speaker.textContent === '\(name)')")
        if cordis {
            try await wait("""
                [...document.querySelectorAll('.published-attachments .attachment')].length === 4 &&
                [...document.querySelectorAll('.published-attachments button')].every(b => b.getClientRects().length && b.disabled)
                """)
            try await snapshot("cordis-streaming")
        }
        try Data().write(to: fixture.appendingPathComponent("delta-seen"))
        try await wait("document.querySelector('[data-fork]') && !byId('new-thread').disabled")
        if cordis {
            try await wait("byId('draft-files').hidden && byId('upload').hidden && document.querySelectorAll('[data-role=user] .attachment-name').length === 4 && savingFiles.length >= 4")
        }
        try await wait("!document.querySelector('.streaming') && byId('notice').hidden")
        try await wait("document.querySelectorAll('.prose a[href]').length === 1 && document.querySelector('.prose a[href]').textContent === 'Agency handbook' && !document.querySelector('[data-role=user] a[href]')")
        try await wait("document.querySelectorAll('.web-sources a').length === 1 && document.querySelector('.web-sources').textContent === 'Field guide · example.org'")
        guard openedSources().isEmpty else { throw ChatError("A web source opened without a click") }
        for (selector, url) in [(".web-sources a", "https://example.org/guide"), (".prose a[href]", "https://example.org/handbook")] {
            let expectedCount = openedSources().count + 1
            try await js("document.querySelector('\(selector)').click()")
            let deadline = Date().addingTimeInterval(3)
            while openedSources().count < expectedCount && Date() < deadline { try await Task.sleep(nanoseconds: 30_000_000) }
            guard openedSources().count == expectedCount, openedSources().last?.absoluteString == url else {
                throw ChatError("Clicking a web source did not open \(url)")
            }
        }
        try await wait("document.querySelectorAll('.prose ul li').length === 2 && document.querySelector('.prose strong')?.textContent === 'what, where, and when' && byId('transcript').textContent.includes('A field sketch') && !document.querySelector('.prose img')")
        try await js("document.activeElement.blur()")
        try await snapshot(imagePrefix + "-desktop")
        if cordis {
            try await wait("""
                getComputedStyle(document.querySelector('[data-role=user]')).borderTopLeftRadius === '14px' &&
                getComputedStyle(document.querySelector('[data-role=user]')).borderBottomRightRadius === '4px'
                """)
            // Check the settled palette independently of compositor animation timing.
            try await js("['choose-model','send','composer'].forEach(id => byId(id).style.transition = 'none')")
            window.appearance = NSAppearance(named: .darkAqua)
            try await wait("""
                getComputedStyle(byId('choose-model')).backgroundColor === 'rgb(19, 19, 18)' &&
                getComputedStyle(byId('send')).backgroundColor === 'rgb(241, 241, 238)' &&
                getComputedStyle(byId('composer')).boxShadow.includes(
                    byId('composer').matches(':hover, :focus-within') ? 'rgba(255, 255, 255, 0.1)' : 'rgba(255, 255, 255, 0.07)')
                """)
            try await snapshot("cordis-dark")
            window.appearance = NSAppearance(named: .aqua)
            try await wait("getComputedStyle(document.documentElement).backgroundColor === 'rgb(255, 255, 255)'")
            try await js("['choose-model','send','composer'].forEach(id => byId(id).style.removeProperty('transition'))")
            try await js("byId('all-threads-link').click()")
            try await wait("byId('case-workspace').querySelector('input[type=search]') && !busy")
            try await js("const threadQuery=byId('case-workspace').querySelector('input[type=search]'); threadQuery.value='specfic observation'; threadQuery.dispatchEvent(new Event('input'))")
            try await wait("byId('case-workspace').querySelector('.case-row small')?.textContent.includes('specific observation')")
            try await js("byId('case-workspace').querySelector('[data-thread]').click()")
            try await wait("byId('case-workspace').hidden && document.querySelector('[data-role=assistant] .search-landing') && !busy")
            try await js("byId('workspace-search').click(); const fieldQuery=document.querySelector('dialog[open] input'); fieldQuery.value='Desktop attachment fixture'; fieldQuery.dispatchEvent(new Event('input'))")
            try await wait("document.querySelector('.workspace-search-results button[data-kind=thread] small')?.textContent.includes('Field notes.txt')")
            try await js("document.querySelector('.workspace-search-results button[data-kind=thread]').click()")
            try await wait("document.querySelector('dialog.browser-source[open] pre')?.textContent.includes('Desktop attachment fixture')")
            try await js("document.querySelector('dialog.browser-source[open]')?.close()")
            try await wait("!document.querySelector('dialog.browser-source[open]')")
        }
        try await js("document.querySelector('[data-fork]').click(); byId('thread-name').value='Another angle'; byId('create').click()")
        try await wait("byId('title').textContent === 'Another angle' && !byId('new-thread').disabled")
        try await send("interrupt me")
        try await wait("!byId('recovery').hidden && byId('notice').textContent.includes('ended before')")
        try await wait("!document.querySelector('.streaming')")
        try await js("byId('retry').click()")
        try await wait("byId('transcript').textContent.includes('<em>Recovered</em>') && byId('recovery').hidden && !busy")
        try await wait("!byId('transcript').querySelector('em')")
        try await js("byId('draft').value='Draft for this fork'; byId('draft').dispatchEvent(new Event('input'))")
        window.setContentSize(NSSize(width: 520, height: 640))
        try await wait("innerWidth === 520")
        try await js("byId('toggle-threads').click()")
        try await wait("byId('toggle-threads').getAttribute('aria-expanded') === 'true' && getComputedStyle(byId('sidebar')).display === 'flex'")
        if cordis { try await snapshot("cordis-compact-drawer") }
        try await js("document.querySelector('[data-thread=\"3\"]').click()")
        try await wait("byId('title').textContent === 'Field notes' && !document.body.classList.contains('with-sidebar')")
        try await wait("byId('draft').value === ''")
        try await wait("document.documentElement.scrollWidth === innerWidth && byId('composer').getBoundingClientRect().bottom <= innerHeight")
        try await snapshot(imagePrefix + "-compact")
        try await js("byId('toggle-threads').click(); document.querySelector('[data-thread=\"4\"]').click()")
        try await wait("byId('title').textContent === 'Another angle' && byId('draft').value === 'Draft for this fork'")
        try await send("Please prepare a Microsoft preservation letter for the example case. Use the supplied details to create a draft for review. Include the requested date range, leave any missing contact details blank, and attach the completed Word draft to this conversation.")
        try await wait("byId('notice').textContent === 'Preparing tool call…' && !byId('stop').hidden && !byId('stop').disabled && !document.querySelector('.tool-activity')")
        try Data().write(to: fixture.appendingPathComponent("tool-preparing-seen"))
        try await wait("byId('transcript').textContent.includes('lookup · succeeded') && byId('transcript').textContent.includes('pause · running') && !byId('stop').hidden")
        try await wait("document.querySelectorAll('.tool-details').length === 1 && document.querySelector('.tool-details summary').textContent === 'Working…' && !document.querySelector('.tool-details').open")
        try await js("document.querySelector('.tool-details summary').click()")
        try await wait("document.querySelector('.tool-details').open && document.querySelectorAll('.tool-log .tool-activity').length === 2")
        let startedDir = ProcessInfo.processInfo.environment["CORDIS_WORKSPACE"]
            .flatMap { $0.isEmpty ? nil : URL(fileURLWithPath: $0, isDirectory: true) }
            ?? fixture.appendingPathComponent("workspace", isDirectory: true)
        let started = startedDir.appendingPathComponent("started")
        let deadline = Date().addingTimeInterval(5)
        while !FileManager.default.fileExists(atPath: started.path) {
            if Date() >= deadline { throw ChatError("Tool did not start") }
            try await Task.sleep(nanoseconds: 20_000_000)
        }
        if cordis {
            // Reproduce an auto-titled chat with a qualified model ID and a live Stop button.
            try await js("""
                byId('title').textContent = 'Please prepare a quarterly architecture review document…';
                byId('model-name').textContent = 'google/gemini-3.1-pro-preview';
                window.chatBounds = () => Object.fromEntries(
                  ['main', 'header', '#choose-model', '#reading', '#transcript', '.message[data-role=user]:last-of-type', '#composer', '#stop']
                    .map(selector => {
                      const box = document.querySelector(selector)?.getBoundingClientRect();
                      return [selector, box && [box.left, box.right]];
                    }));
                """)
            for width in [1120, 800, 520] {
                window.setContentSize(NSSize(width: width, height: 720))
                try await wait("innerWidth === \(width)")
                try await snapshot("cordis-tool-layout-\(width)")
                let bounds = try await web.evaluateJavaScript("JSON.stringify(chatBounds())") as? String ?? ""
                try Data(bounds.utf8).write(to: output.appendingPathComponent("cordis-tool-layout-\(width).json"))
                try await wait("""
                    Object.values(chatBounds()).every(box => box && box[0] >= 0 && box[1] <= innerWidth + 0.5) &&
                    byId('reading').scrollWidth <= byId('reading').clientWidth + 1 &&
                    [...document.querySelectorAll('.message[data-role=user] .prose')].every(p => p.scrollWidth <= p.clientWidth + 1)
                    """)
            }
            try await js("byId('title').textContent = state.thread.title; setModel(model)")
        }
        try await snapshot(imagePrefix + "-tool-running")
        try await js("byId('stop').click()")
        try await wait("!byId('recovery').hidden && byId('notice').textContent.includes('Turn stopped') && byId('transcript').textContent.includes('pause · cancelled')")
        try await js("byId('retry').click()")
        try await wait("!byId('new-thread').disabled && byId('transcript').textContent.includes('Resumed after Stop.')")
        try await wait("document.querySelector('.tool-details').open")
        try await wait("!byId('transcript').textContent.includes('tool-output-for-model') && byId('transcript').querySelectorAll('[data-fork]').length === 3")
        if cordis {
            window.setContentSize(NSSize(width: 1120, height: 720))
            try await wait("innerWidth === 1120")
            func closeSourceDialog() async throws {
                try await js("document.querySelector('dialog.browser-source[open]')?.close()")
                try await wait("!document.querySelector('dialog.browser-source[open]')")
            }
            try await js("byId('all-threads-link').click()")
            try await wait("byId('case-workspace').querySelector('input[type=search]') && !busy")
            try await js("const toolQuery=byId('case-workspace').querySelector('input[type=search]'); toolQuery.value='tool-output-for-model'; toolQuery.dispatchEvent(new Event('input'))")
            try await wait("[...byId('case-workspace').querySelectorAll('.case-row')].some(r => r.textContent.includes('Tool result · lookup') && r.textContent.includes('tool-output-for-model'))")
            try await js("[...byId('case-workspace').querySelectorAll('.case-row')].find(r => r.textContent.includes('Tool result · lookup')).querySelector('button').click()")
            try await wait("document.querySelector('.tool-details[open] .search-landing')?.textContent.includes('tool-output-for-model') && !busy")
            try await js("byId('workspace-search').click(); const forkQuery=document.querySelector('dialog[open] input'); forkQuery.value='specfic observation'; forkQuery.dispatchEvent(new Event('input'))")
            try await wait("document.querySelector('.workspace-search-results button[data-kind=thread] small')?.textContent.includes('2 threads')")
            try await js("document.querySelector('.workspace-search-results button[data-kind=thread]').click()")
            try await wait("document.querySelector('dialog[open] h2')?.textContent === 'Open matching thread' && !busy")
            try await js("[...document.querySelectorAll('dialog[open] li')].find(r => r.textContent.includes('Another angle')).querySelector('button').click()")
            try await wait("byId('title').textContent === 'Another angle' && document.querySelector('[data-role=assistant] .search-landing') && !busy")
            try await js("document.querySelector('button.attachment[aria-label$=\".pdf\"]').click()")
            try await wait("(() => { const f = document.querySelector('dialog.browser-source[open][data-kind=pdf] iframe'); return !!(f?.src.includes('#page=1') && f.contentDocument?.querySelector('embed[type=\"application/pdf\"]')); })()")
            try await closeSourceDialog()
            try await js("document.querySelector('button.attachment[aria-label$=\".png\"]').click()")
            try await wait("document.querySelector('dialog.browser-source[open][data-kind=image] img')?.complete")
            try await closeSourceDialog()
            try await js("document.querySelector('button.attachment[aria-label$=\".docx\"]').click()")
            try await wait("""
                document.querySelector('dialog.browser-source[open][data-kind=docx]') &&
                document.querySelector('dialog.browser-source[open] a[download]') &&
                [...document.querySelectorAll('dialog.browser-source[open] button')].some(b => b.textContent === 'Open externally')
                """)
            try await closeSourceDialog()
            try await js("document.querySelector('button.attachment[aria-label=\"Open Field notes.txt\"]').click()")
            try await wait("document.querySelector('dialog.browser-source[open] pre')?.textContent.trim() === 'Desktop attachment fixture'")
            try await js("[...document.querySelectorAll('dialog.browser-source[open] button')].find(b => b.textContent === 'Next chunk')?.click()")
            try await wait("document.querySelector('dialog.browser-source[open] pre')?.textContent === 'End of the notes'")
            try await closeSourceDialog()
            try await send("Cite the PDF")
            try await wait("""
                busy && [...document.querySelectorAll('.tool-details summary')].some(
                  summary => summary.textContent === '4 tool calls · 1 incomplete'
                ) && !document.querySelector('.tool-batch .published-attachments')
                """)
            try Data().write(to: fixture.appendingPathComponent("tool-file-deferred"))
            try await wait("document.querySelector('.citation-page')?.textContent === 'p. 2' && !busy")
            try await wait("""
                (() => {
                  const card = document.querySelector('.tool-batch button[aria-label="Open Comcast Preservation Letter.docx"]');
                  return card && !card.disabled && card.getClientRects().length > 0 &&
                    !card.closest('.tool-batch').querySelector('.tool-details').open;
                })()
                """)
            try await js("document.querySelector('[data-status=unknown_tool]').closest('details').querySelector('summary').click()")
            try await wait("[...document.querySelectorAll('.tool-diagnostic')].some(d => d.innerText.includes('Unknown tool unavailable_reader') && d.getClientRects().length)")
            try await js("document.querySelector('.tool-batch button[aria-label=\"Open Comcast Preservation Letter.docx\"]').click()")
            try await wait("document.querySelector('dialog.browser-source[open][data-kind=docx]')")
            let exportedDocx = fixture.appendingPathComponent("exported.docx")
            pane.chooseSaveDestination = { panel, _, done in
                done(panel.nameFieldStringValue == "Comcast Preservation Letter.docx" ? exportedDocx : nil)
            }
            var opened: URL?
            pane.openSavedFile = { opened = $0; return true }
            try await js("[...document.querySelectorAll('dialog.browser-source[open] button')].find(b => b.textContent === 'Open externally')?.click()")
            let openDeadline = Date().addingTimeInterval(5)
            while opened == nil && Date() < openDeadline { try await Task.sleep(nanoseconds: 50_000_000) }
            guard opened == exportedDocx else {
                throw ChatError("The DOCX copy was not passed to the system opener")
            }
            try await closeSourceDialog()
            try await js("document.querySelector('.citation').click()")
            try await wait("""
                (() => {
                  const f = document.querySelector('dialog.browser-source[open][data-kind=pdf] iframe');
                  return !!(f?.src.includes('#page=2') &&
                    f.contentDocument?.querySelector('embed[type="application/pdf"]') &&
                    document.querySelector('dialog.browser-source[open] .source-quote')?.textContent.includes('Contents'));
                })()
                """)
            try await wait("innerWidth === 1120 && document.querySelector('.citation-page')?.textContent === 'p. 2'")
            try await snapshot("cordis-cited-chat")
            try await closeSourceDialog()
            window.setContentSize(NSSize(width: 520, height: 640))
            try await wait("innerWidth === 520")
            try await js("document.querySelector('.citation[aria-label=\"Field notes.txt\"]').click()")
            try await wait("document.querySelector('dialog.browser-source[open] pre')?.textContent === 'End of the notes'")
            try await closeSourceDialog()

            window.setContentSize(NSSize(width: 1320, height: 720))
            try await wait("innerWidth === 1320")
            func press(_ label: String, in selector: String = "#case-workspace") async throws {
                let query = "[...document.querySelectorAll('\(selector) button')].find(b => b.textContent === '\(label)' && !b.disabled && b.getClientRects().length)"
                try await wait("(() => { const button = \(query); if (!button) return false; button.click(); return true; })()")
            }
            try await wait("!byId('cases-link').disabled")
            try await js("byId('cases-link').click()")
            try await wait("!byId('case-workspace').hidden && byId('case-workspace').textContent.includes('No cases yet.')")
            try await press("New case")
            try await js("document.querySelector('dialog[open] [name=title]').value='Harbor delivery'; document.querySelector('dialog[open] textarea').value='Review the shipment note.'")
            try await press("Save", in: "dialog[open]")
            try await wait("document.querySelector('.case-title')?.textContent === 'Harbor delivery' && !document.querySelector('dialog[open]')")
            try await js("byId('cases-link').click()")
            try await wait("document.querySelector('.case-table tbody button')?.textContent === 'Harbor delivery' && !busy")
            try await snapshot("cordis-case-list")
            try await js("const search = document.querySelector('#case-workspace input[type=search]'); search.value='xyz'; search.dispatchEvent(new Event('input'))")
            try await wait("byId('case-workspace').innerText.includes('No cases match.')")
            try await js("search.value='CASE-001'; search.dispatchEvent(new Event('input'))")
            try await press("Harbor delivery")
            try await wait("byId('case-tab-overview')?.getAttribute('aria-selected') === 'true' && !busy")
            try await js("""
                window.caseHeading = byId('title').textContent;
                window.chat.reloadPlugins('cordis/plugins/pane-theme').then(() => window.caseReloadDone = true)
                """)
            try await wait("""
                window.caseReloadDone && !byId('case-workspace').hidden && byId('title').textContent === caseHeading &&
                byId('title').title === caseHeading && !byId('threads').querySelector('[aria-current=true]')
                """)
            try await js("byId('case-tab-overview').dispatchEvent(new KeyboardEvent('keydown', {key:'ArrowRight',bubbles:true}))")
            try await wait("document.activeElement === byId('case-tab-next-steps') && byId('case-tab-next-steps').getAttribute('aria-selected') === 'true'")
            for (title, due) in [("Review intake", "2027-01-29"), ("Review shipment note", "2027-01-30"),
                                 ("Check received documents", "2027-02-02")] {
                try await press("Add step")
                try await js("document.querySelector('dialog[open] [name=title]').value='\(title)'; document.querySelector('dialog[open] [name=due]').value='\(due)'")
                try await press("Save", in: "dialog[open]")
                try await wait("!document.querySelector('dialog[open]')")
            }
            try await wait("document.querySelector('.task-table tbody tr')?.textContent.includes('Review intake') && !document.querySelector('dialog[open]')")
            try await wait("document.querySelector('.task-table time')?.dateTime === '2027-01-29' && getComputedStyle(document.querySelector('.case-header')).position === 'sticky'")
            try await snapshot("cordis-case-next-steps")
            try await js("byId('next-steps-link').click()")
            try await wait("byId('next-steps-link').getAttribute('aria-current') === 'page' && !busy")
            try await wait("document.querySelector('.task-table tbody').textContent.includes('Harbor delivery')")
            try await snapshot("cordis-all-next-steps")
            try await js("document.querySelector('.task-table input[type=checkbox]').click()")
            try await wait("document.querySelector('.completed-task') && !busy")
            try await press("Harbor delivery")
            try await press("Evidence")
            try await wait("byId('case-drop') && !busy")
            let evidenceDrop = FileDrag(window, files: [fixture.appendingPathComponent("case-evidence.png")])
            guard web.draggingEntered(evidenceDrop) == .copy, web.performDragOperation(evidenceDrop) else {
                throw ChatError("Case evidence rejected its file drop")
            }
            try await wait("document.querySelector('.case-row')?.textContent.includes('case-evidence.png') && !busy")
            try await press("Open source")
            try await wait("document.querySelector('dialog.browser-source[open] img')?.complete")
            try await closeSourceDialog()
            try await js("byId('all-threads-link').click()")
            try await wait("byId('all-threads-link').getAttribute('aria-current') === 'page' && !busy")
            try await js("byId('case-workspace').querySelector('[data-thread=\"4\"]').click()")
            try await wait("byId('case-workspace').hidden && !busy")
            try await js("document.querySelector('button[aria-label=\"Save Field notes.txt to a case\"]').click()")
            try await wait("document.querySelector('dialog[open] select[name=case-id]')")
            try await js("document.querySelector('dialog[open] select[name=case-id]').value='1'")
            try await press("Save file", in: "dialog[open]")
            try await wait("byId('notice').textContent === 'Saved to case'")
            try await js("byId('cases-link').click()")
            try await press("Harbor delivery")
            try await press("Evidence")
            try await wait("byId('case-workspace').textContent.includes('From Another angle')")
            try await press("Mark reviewed")
            try await wait("byId('case-workspace').textContent.includes('Reviewed') && !busy")
            try await press("Overview")
            try await wait("document.querySelector('.case-overview')?.textContent.includes('Questions asked') && !busy")
            try await snapshot("cordis-case-overview")
            try await press("case-evidence.png")
            try await wait("document.querySelector('dialog.browser-source[open] img')?.complete")
            try await closeSourceDialog()
            try await press("View all")
            try await wait("byId('case-tab-evidence').getAttribute('aria-selected') === 'true' && !busy")
            try await js("byId('workspace-search').click(); const workspaceQuery = document.querySelector('dialog[open] input'); workspaceQuery.value='case-evidence.png'; workspaceQuery.dispatchEvent(new Event('input'))")
            try await wait("document.querySelector('.workspace-search-results').textContent.includes('Documents')")
            try await snapshot("cordis-workspace-search")
            try await wait("document.querySelector('.workspace-search-results button[data-kind=document] small')?.textContent === 'Harbor delivery'")
            try await js("document.querySelector('.workspace-search-results button[data-kind=document]').click()")
            try await wait("document.querySelector('dialog.browser-source[open] img')?.complete")
            try await closeSourceDialog()
            window.setContentSize(NSSize(width: 520, height: 640))
            try await wait("innerWidth === 520 && !busy && !byId('case-workspace').hidden && byId('case-tab-evidence').getAttribute('aria-selected') === 'true' && byId('case-workspace').scrollWidth <= byId('case-workspace').clientWidth")
            try await snapshot("cordis-case-evidence-compact")
            try await press("Ask about this case")
            try await wait("byId('case-workspace').hidden && byId('title').textContent === 'Chat on Harbor delivery' && !busy")
            try await wait("!byId('case-scope').hidden && byId('case-scope').textContent === 'CASE-001 · Harbor delivery'")
            try await snapshot("cordis-case-chat-context")
            try await js("byId('case-context').click()")
            try await wait("document.querySelector('dialog[open] [name=home]')?.value === '1' && document.querySelector('dialog[open] input[name=case-ids]')?.checked")
            try await js("document.querySelector('dialog[open] input[name=case-ids]').click()")
            try await press("Save", in: "dialog[open]")
            try await wait("byId('case-scope').hidden && !document.querySelector('dialog[open]')")
            try await js("byId('case-context').click()")
            try await wait("document.querySelector('dialog[open] [name=home]')?.value === '1' && document.querySelector('dialog[open] input[name=case-ids]')?.checked === false")
            try await js("document.querySelector('dialog[open]').close(); window.cordisBrowser.apiJson('GET', '/v1/threads').then(() => window.fixtureReturned = true)")
            try await wait("window.fixtureReturned && !busy")
            let theme = fixture.appendingPathComponent("pane-theme.clj")
            let updatedTheme = #"""
            {:target :desktop/presentation
             :transform (constantly {:name "Updated" :css "body { --check: live; }"
                                     :labels {:new-thread "" :thread-list "" :prompt ""}})}
            """#
            try updatedTheme.write(to: theme, atomically: true, encoding: .utf8)
            try await js("perform(() => new Promise(resolve => window.finishAction = resolve))")
            pane.reloadPlugins()
            try await js("window.finishAction()")
            try await wait("""
                !busy && document.title === 'Updated' && byId('new-thread-label').textContent === 'New thread' &&
                byId('thread-list-label').textContent === 'Threads' && byId('draft').placeholder === 'Write a message…' &&
                getComputedStyle(document.body).getPropertyValue('--check').trim() === 'live'
                """)
            try await js("""
                for (const name of ['First','Second']) window.chat.handleServerEvent('plugin.reloaded', {
                  id: name, presentation: {name, css: 'body { --check: ' + name + '; }'}})
                """)
            try await wait("""
                !busy && document.title === 'Second' && document.querySelectorAll('link[data-presentation]').length === 1 &&
                getComputedStyle(document.body).getPropertyValue('--check').trim() === 'Second'
                """)
            try await js("""
                perform(() => new Promise(resolve => window.finishTurn = resolve));
                const savedNotice = notice, feedback = [];
                notice = (text, kind) => { feedback.push({text, busy}); savedNotice(text, kind); };
                window.chat.handleServerEvent('plugin.reloaded', {id: 'watch', presentation: {name: 'Watcher'}});
                window.chat.reloadPlugins('cordis/plugins/pane-theme');
                window.chat.handleServerEvent('plugin.reload-failed', {id: 'bad', message: 'invalid edit'});
                window.chat.handleServerEvent('plugin.refresh-failed', {id: 'bad-ui', message: 'invalid presentation'});
                window.finishTurn()
                """)
            try await wait("""
                !busy && feedback.filter(n => n.text === '').length === 2 &&
                feedback.some(n => n.text === 'Reloaded watch') &&
                feedback.some(n => n.text === 'Reloaded cordis/plugins/pane-theme') &&
                feedback.some(n => !n.busy && n.text.includes('invalid edit')) &&
                feedback.some(n => !n.busy && n.text.includes('invalid presentation'))
                """)
            try await js("""
                notice = savedNotice;
                const savedApiJson = window.cordisBrowser.apiJson, feedbackBeforeFocus = byId('notice').textContent;
                window.cordisBrowser.apiJson = (method, path, ...args) => {
                  if (method === 'GET' && path === '/v1/threads') return new Promise(resolve => window.finishFocus = resolve);
                  if (method === 'GET' && path === '/v1/models') return Promise.resolve({model: 'outdated focus model', models: []});
                  return savedApiJson(method, path, ...args);
                };
                window.dispatchEvent(new Event('focus'));
                window.cordisBrowser.apiJson = savedApiJson;
                """)
            try await wait("window.finishFocus && !busy && byId('notice').textContent === feedbackBeforeFocus")
            try await js("""
                window.chat.reloadPlugins('cordis/plugins/pane-theme').then(() => {
                  window.finishFocus({threads: [{id: -1, title: 'outdated focus thread'}]});
                  setTimeout(() => window.focusCheckDone = true, 0);
                })
                """)
            try await wait("""
                window.focusCheckDone && !busy && model !== 'outdated focus model' &&
                !threads.some(t => t.id === -1) && byId('notice').textContent === 'Reloaded cordis/plugins/pane-theme'
                """)
            try await js("applyPresentation({name:''})")
            try await wait("document.title === 'Cordis' && byId('wordmark').textContent === 'Cordis'")

            try #"{:target :desktop/presentation :transform (fn [_] (throw (ex-info "rejected theme edit" {})))}"#
                .write(to: theme, atomically: true, encoding: .utf8)
            try #"""
                {:target :chat/tools :transform identity
                 :extends {:llm/model {:transform (constantly (fn [_] (throw (ex-info "model refresh unavailable" {}))))}}}
                """#.write(to: fixture.appendingPathComponent("pdf-fixture.clj"), atomically: true, encoding: .utf8)
            try await js("window.chat.reloadPlugins()")
            try await wait(#"""
                !busy && /cordis\/plugins\/pane-theme.*rejected theme edit.*model refresh unavailable/.test(byId('notice').textContent)
                """#)
            try updatedTheme.write(to: theme, atomically: true, encoding: .utf8)
            try await js("window.chat.reloadPlugins('cordis/plugins/pane-theme')")
            try await wait("!busy && byId('notice').dataset.kind === 'error' && byId('notice').textContent === 'model refresh unavailable'")

            try await js("""
                const origReload = window.cordisBrowser.reloadPlugins;
                window.cordisBrowser.reloadPlugins = () => Promise.resolve(null);
                window.chat.reloadPlugins('cordis/plugins/pane-theme').finally(() => { window.cordisBrowser.reloadPlugins = origReload; });
                """)
            try await wait("!busy && byId('notice').textContent === 'The service returned an empty reload result.'")
        }
        try await wait("paneErrors.length === 0")
    }
}
