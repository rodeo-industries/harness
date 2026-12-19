import AppKit
import Darwin

@main
final class Cordis: NSObject, NSApplicationDelegate, NSWindowDelegate {
    private var window: NSWindow?
    private var pane: ChatPane?
    private var confirmedClose = false
    private var pendingCloseCheck = false
    private var closeDecisionHandlers: [(Bool) -> Void] = []

    static func main() {
        signal(SIGPIPE, SIG_IGN)
        let app = NSApplication.shared
        let delegate = Cordis()
        app.setActivationPolicy(.regular)
        app.delegate = delegate
        withExtendedLifetime(delegate) { app.run() }
    }

    func applicationDidFinishLaunching(_ notification: Notification) {
        let resources = Bundle.main.resourceURL!
        let pane = ChatPane(resources: resources) {
            if let serverURL = ServerConnection.parseServerArgument() {
                let env = ProcessInfo.processInfo.environment
                return try ServerConnection.connectRemote(
                    serverURL: serverURL,
                    masterToken: env["CORDIS_SERVER_TOKEN"],
                    desktopToken: env["CORDIS_DESKTOP_TOKEN"]
                )
            }
            return try ServerConnection.spawnLocalServer(resources: resources)
        }
        self.pane = pane
        let window = NSWindow(contentRect: NSRect(x: 0, y: 0, width: 1120, height: 720),
                              styleMask: [.titled, .closable, .resizable, .miniaturizable],
                              backing: .buffered, defer: false)
        self.window = window
        window.isReleasedWhenClosed = false
        window.delegate = self
        window.backgroundColor = ChatPane.systemPaperColor
        let name = Bundle.main.object(forInfoDictionaryKey: "CFBundleDisplayName") as? String
            ?? Bundle.main.object(forInfoDictionaryKey: "CFBundleName") as? String
            ?? ProcessInfo.processInfo.processName
        window.title = name
        window.minSize = NSSize(width: 420, height: 420)
        window.contentView = pane.webView
        if !window.setFrameUsingName("CordisMainWindow") {
            window.center()
        }
        window.setFrameAutosaveName("CordisMainWindow")
        let menu = NSMenu(), appMenu = NSMenu(), edit = NSMenu(title: "Edit"), view = NSMenu(title: "View"), windowMenu = NSMenu(title: "Window")
        menu.addItem(withTitle: name, action: nil, keyEquivalent: "").submenu = appMenu
        appMenu.addItem(withTitle: "About \(name)", action: #selector(NSApplication.orderFrontStandardAboutPanel(_:)), keyEquivalent: "")
        appMenu.addItem(.separator())
        appMenu.addItem(withTitle: "Hide \(name)", action: #selector(NSApplication.hide(_:)), keyEquivalent: "h")
        let hideOthersItem = appMenu.addItem(withTitle: "Hide Others", action: #selector(NSApplication.hideOtherApplications(_:)), keyEquivalent: "h")
        hideOthersItem.keyEquivalentModifierMask = [.command, .option]
        appMenu.addItem(withTitle: "Show All", action: #selector(NSApplication.unhideAllApplications(_:)), keyEquivalent: "")
        appMenu.addItem(.separator())
        appMenu.addItem(withTitle: "Quit \(name)", action: #selector(NSApplication.terminate(_:)), keyEquivalent: "q")
        let file = NSMenu(title: "File")
        menu.addItem(withTitle: "File", action: nil, keyEquivalent: "").submenu = file
        let reloadPluginsItem = file.addItem(withTitle: "Reload Plugins", action: #selector(reloadPlugins), keyEquivalent: "R")
        reloadPluginsItem.keyEquivalentModifierMask = [.command, .shift]
        reloadPluginsItem.target = self
        file.addItem(.separator())
        file.addItem(withTitle: "Close Window", action: #selector(NSWindow.performClose(_:)), keyEquivalent: "w")
        menu.addItem(withTitle: "Edit", action: nil, keyEquivalent: "").submenu = edit
        for (title, selector, key) in [("Undo", "undo:", "z"), ("Redo", "redo:", "Z")] {
            edit.addItem(withTitle: title, action: NSSelectorFromString(selector), keyEquivalent: key)
        }
        edit.addItem(.separator())
        for (title, selector, key) in [("Cut", "cut:", "x"), ("Copy", "copy:", "c"), ("Paste", "paste:", "v")] {
            edit.addItem(withTitle: title, action: NSSelectorFromString(selector), keyEquivalent: key)
        }
        let pasteStyleItem = edit.addItem(withTitle: "Paste and Match Style", action: NSSelectorFromString("pasteAsPlainText:"), keyEquivalent: "v")
        pasteStyleItem.keyEquivalentModifierMask = [.command, .option, .shift]
        edit.addItem(withTitle: "Delete", action: NSSelectorFromString("delete:"), keyEquivalent: "")
        edit.addItem(withTitle: "Select All", action: NSSelectorFromString("selectAll:"), keyEquivalent: "a")
        menu.addItem(withTitle: "View", action: nil, keyEquivalent: "").submenu = view
        view.addItem(withTitle: "Actual Size", action: #selector(actualSize), keyEquivalent: "0").target = self
        view.addItem(withTitle: "Zoom In", action: #selector(zoomIn), keyEquivalent: "=").target = self
        let zoomInPlusItem = view.addItem(withTitle: "Zoom In", action: #selector(zoomIn), keyEquivalent: "+")
        zoomInPlusItem.keyEquivalentModifierMask = [.command, .shift]
        zoomInPlusItem.isAlternate = true
        zoomInPlusItem.target = self
        view.addItem(withTitle: "Zoom Out", action: #selector(zoomOut), keyEquivalent: "-").target = self
        menu.addItem(withTitle: "Window", action: nil, keyEquivalent: "").submenu = windowMenu
        windowMenu.addItem(withTitle: "Minimize", action: #selector(NSWindow.performMiniaturize(_:)), keyEquivalent: "m")
        windowMenu.addItem(withTitle: "Zoom", action: #selector(NSWindow.performZoom(_:)), keyEquivalent: "")
        windowMenu.addItem(.separator())
        let fullScreenItem = windowMenu.addItem(withTitle: "Enter Full Screen", action: #selector(NSWindow.toggleFullScreen(_:)), keyEquivalent: "f")
        fullScreenItem.keyEquivalentModifierMask = [.command, .control]
        NSApp.mainMenu = menu
        NSApp.windowsMenu = windowMenu
        window.makeKeyAndOrderFront(nil)
        NSApp.activate(ignoringOtherApps: true)
    }

    @objc private func reloadPlugins() {
        pane?.reloadPlugins()
    }

    @objc private func actualSize() {
        pane?.resetZoom()
    }

    @objc private func zoomIn() {
        pane?.adjustZoom(by: 0.1)
    }

    @objc private func zoomOut() {
        pane?.adjustZoom(by: -0.1)
    }

    private func confirmQuitIfGenerating(in window: NSWindow, handler: @escaping (Bool) -> Void) {
        if confirmedClose {
            handler(true)
            return
        }
        closeDecisionHandlers.append(handler)
        guard !pendingCloseCheck else { return }
        pendingCloseCheck = true
        DispatchQueue.main.async { [weak self, weak window] in
            guard let self else { return }
            let finish: (Bool) -> Void = { shouldQuit in
                self.pendingCloseCheck = false
                if shouldQuit {
                    self.confirmedClose = true
                }
                let handlers = self.closeDecisionHandlers
                self.closeDecisionHandlers.removeAll()
                for fn in handlers { fn(shouldQuit) }
            }
            guard let pane = self.pane, !pane.isClosed, let window, window.isVisible else {
                finish(true)
                return
            }
            pane.checkGenerating { [weak self, weak window] generating in
                guard self != nil else { return }
                guard generating, let window, window.isVisible, window.attachedSheet == nil else {
                    finish(true)
                    return
                }
                let alert = NSAlert()
                alert.alertStyle = .warning
                alert.messageText = "A reply is still being generated. Quit anyway?"
                alert.addButton(withTitle: "Quit")
                alert.addButton(withTitle: "Cancel")
                alert.beginSheetModal(for: window) { response in
                    finish(response == .alertFirstButtonReturn)
                }
            }
        }
    }

    func windowShouldClose(_ sender: NSWindow) -> Bool {
        if confirmedClose || pane == nil || pane?.isClosed == true {
            return true
        }
        confirmQuitIfGenerating(in: sender) { shouldQuit in
            if shouldQuit {
                sender.close()
            }
        }
        return false
    }

    func applicationShouldTerminate(_ sender: NSApplication) -> NSApplication.TerminateReply {
        if confirmedClose || pane == nil || pane?.isClosed == true {
            return .terminateNow
        }
        guard let window, window.isVisible else {
            return .terminateNow
        }
        confirmQuitIfGenerating(in: window) { shouldQuit in
            sender.reply(toApplicationShouldTerminate: shouldQuit)
        }
        return .terminateLater
    }

    func applicationShouldTerminateAfterLastWindowClosed(_ sender: NSApplication) -> Bool { true }
    func applicationWillTerminate(_ notification: Notification) {
        pane?.close()
    }
}
