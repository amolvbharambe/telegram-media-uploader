import AppKit
import Foundation
import WebKit

// MARK: - Standalone Backend Discovery & Lifecycle Manager

final class BackendManager {
    private var serverProcess: Process?
    private(set) var baseURL: URL = URL(string: "http://127.0.0.1:8080")!
    private(set) var attachedToExternal = false
    private(set) var activePort: UInt16 = 8080

    private let appSupportDir: URL = {
        let fm = FileManager.default
        let support = fm.urls(for: .applicationSupportDirectory, in: .userDomainMask).first!
        let dir = support.appendingPathComponent("TelegramUploader", isDirectory: true)
        try? fm.createDirectory(at: dir, withIntermediateDirectories: true)
        return dir
    }()

    /// Dedicated standalone data folder (`~/Library/Application Support/TelegramUploader/data`).
    /// Never relies on external workspace/repo folders so uploads, queues, and sessions persist across restarts.
    var dataDirectory: URL {
        return appSupportDir.appendingPathComponent("data", isDirectory: true)
    }

    private func augmentedEnvironment(dataDir: URL) -> [String: String] {
        var env = ProcessInfo.processInfo.environment
        let extraPaths = [
            "/opt/homebrew/bin",
            "/opt/homebrew/sbin",
            "/usr/local/bin",
            "/Library/Frameworks/Python.framework/Versions/Current/bin"
        ]
        let existingPath = env["PATH"] ?? "/usr/bin:/bin:/usr/sbin:/sbin"
        env["PATH"] = (extraPaths + [existingPath]).joined(separator: ":")
        env["TELEGRAM_UPLOADER_DATA_DIR"] = dataDir.path
        return env
    }

    private func isUsablePython(_ path: String, env: [String: String]) -> Bool {
        guard FileManager.default.isExecutableFile(atPath: path) else { return false }
        if path == "/usr/bin/python3" {
            // Avoid triggering macOS Command Line Tools GUI installer prompt if CLT is absent
            let checkClt = Process()
            checkClt.executableURL = URL(fileURLWithPath: "/usr/bin/xcode-select")
            checkClt.arguments = ["-p"]
            checkClt.standardOutput = FileHandle.nullDevice
            checkClt.standardError = FileHandle.nullDevice
            try? checkClt.run()
            checkClt.waitUntilExit()
            if checkClt.terminationStatus != 0 { return false }
        }
        let checkVer = Process()
        checkVer.executableURL = URL(fileURLWithPath: path)
        checkVer.arguments = ["-c", "import sys, venv; sys.exit(0 if sys.version_info >= (3, 10) else 1)"]
        checkVer.environment = env
        checkVer.standardOutput = FileHandle.nullDevice
        checkVer.standardError = FileHandle.nullDevice
        try? checkVer.run()
        checkVer.waitUntilExit()
        return checkVer.terminationStatus == 0
    }

    private func findPython3(env: [String: String]) -> String? {
        var candidates = [
            "/opt/homebrew/bin/python3",
            "/usr/local/bin/python3",
            "/Library/Frameworks/Python.framework/Versions/Current/bin/python3"
        ]
        for ver in ["3.15", "3.14", "3.13", "3.12", "3.11", "3.10"] {
            candidates.append("/Library/Frameworks/Python.framework/Versions/\(ver)/bin/python3")
            candidates.append("/opt/homebrew/bin/python\(ver)")
            candidates.append("/usr/local/bin/python\(ver)")
        }
        candidates.append("/usr/bin/python3")
        for path in candidates where isUsablePython(path, env: env) {
            return path
        }
        return nil
    }

    private func pythonHasCorePackages(_ pythonURL: URL, env: [String: String]) -> Bool {
        let probe = Process()
        probe.executableURL = pythonURL
        probe.arguments = ["-c", "import fastapi, uvicorn, telethon, aiosqlite, cryptg, hachoir"]
        probe.environment = env
        probe.standardOutput = FileHandle.nullDevice
        probe.standardError = FileHandle.nullDevice
        try? probe.run()
        probe.waitUntilExit()
        return probe.terminationStatus == 0
    }

    private func checkServerHealthy(url: URL) -> Bool {
        let statusURL = url.appendingPathComponent("api/status")
        var req = URLRequest(url: statusURL)
        req.timeoutInterval = 1.5
        let sem = DispatchSemaphore(value: 0)
        var ok = false
        URLSession.shared.dataTask(with: req) { data, resp, _ in
            if let http = resp as? HTTPURLResponse, http.statusCode == 200,
               let data = data,
               let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
               json["auth"] != nil && json["config"] != nil {
                ok = true
            }
            sem.signal()
        }.resume()
        _ = sem.wait(timeout: .now() + 1.8)
        return ok
    }

    private func isPortAvailable(_ port: UInt16) -> Bool {
        let sock = socket(AF_INET, SOCK_STREAM, 0)
        guard sock >= 0 else { return false }
        defer { close(sock) }
        var reuse: Int32 = 1
        setsockopt(sock, SOL_SOCKET, SO_REUSEADDR, &reuse, socklen_t(MemoryLayout<Int32>.size))
        var addr = sockaddr_in()
        addr.sin_family = sa_family_t(AF_INET)
        addr.sin_port = port.bigEndian
        addr.sin_addr = in_addr(s_addr: INADDR_ANY.bigEndian)
        let bindResult = withUnsafePointer(to: &addr) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                Darwin.bind(sock, $0, socklen_t(MemoryLayout<sockaddr_in>.size))
            }
        }
        return bindResult == 0
    }

    func ensureStarted(onStatus: @escaping (String) -> Void, onReady: @escaping (URL) -> Void, onError: @escaping (String) -> Void) {
        DispatchQueue.global(qos: .userInitiated).async {
            // 1. Reuse existing Telegram Uploader instance if already running cleanly on port 8080
            let defaultURL = URL(string: "http://127.0.0.1:8080")!
            if self.checkServerHealthy(url: defaultURL) {
                self.baseURL = defaultURL
                self.activePort = 8080
                self.attachedToExternal = true
                DispatchQueue.main.async { onReady(defaultURL) }
                return
            }

            // 2. Always locate bundled backend inside Telegram Uploader.app/Contents/Resources/backend
            guard let resPath = Bundle.main.resourcePath else {
                DispatchQueue.main.async { onError("Could not locate application resources.") }
                return
            }
            let backendDir = URL(fileURLWithPath: resPath).appendingPathComponent("backend", isDirectory: true)
            guard FileManager.default.fileExists(atPath: backendDir.appendingPathComponent("app/main.py").path) else {
                DispatchQueue.main.async { onError("Backend resources missing inside app bundle.") }
                return
            }

            let dataDir = self.dataDirectory
            try? FileManager.default.createDirectory(at: dataDir, withIntermediateDirectories: true)
            let env = self.augmentedEnvironment(dataDir: dataDir)

            // 3. Ensure standalone Python virtualenv & dependencies in ~/Library/Application Support/TelegramUploader/venv
            let venvDir = self.appSupportDir.appendingPathComponent("venv", isDirectory: true)
            let venvPython = venvDir.appendingPathComponent("bin/python3")
            let reqFile = backendDir.appendingPathComponent("requirements.txt")
            let reqStampFile = venvDir.appendingPathComponent(".requirements.installed")
            let currentReqText = (try? String(contentsOf: reqFile, encoding: .utf8)) ?? ""
            let installedReqText = (try? String(contentsOf: reqStampFile, encoding: .utf8)) ?? ""

            if !FileManager.default.isExecutableFile(atPath: venvPython.path) {
                guard let sysPython = self.findPython3(env: env) else {
                    DispatchQueue.main.async {
                        onError(
                            "Python 3.10+ is required for standalone first-time setup.\n\n" +
                            "Install via Homebrew:\n  brew install python ffmpeg\n\n" +
                            "Or download Python 3 from python.org, then click Retry Startup."
                        )
                    }
                    return
                }
                DispatchQueue.main.async { onStatus("First launch setup: creating standalone Python environment...") }
                let mkVenv = Process()
                mkVenv.executableURL = URL(fileURLWithPath: sysPython)
                mkVenv.arguments = ["-m", "venv", venvDir.path]
                mkVenv.environment = env
                try? mkVenv.run()
                mkVenv.waitUntilExit()

                if mkVenv.terminationStatus != 0 || !FileManager.default.isExecutableFile(atPath: venvPython.path) {
                    DispatchQueue.main.async {
                        onError("Failed to create Python environment at \(venvDir.path).")
                    }
                    return
                }

                DispatchQueue.main.async { onStatus("First launch setup: installing Telethon & upload engine...") }
                let pipInstall = Process()
                pipInstall.executableURL = venvPython
                pipInstall.arguments = ["-m", "pip", "install", "--quiet", "-r", reqFile.path]
                pipInstall.environment = env
                try? pipInstall.run()
                pipInstall.waitUntilExit()

                if pipInstall.terminationStatus != 0 {
                    try? FileManager.default.removeItem(at: venvDir)
                    DispatchQueue.main.async {
                        onError("Failed to install Python dependencies. Connect to the internet and click Retry Startup.")
                    }
                    return
                }
                try? currentReqText.write(to: reqStampFile, atomically: true, encoding: .utf8)
            } else if !currentReqText.isEmpty && currentReqText != installedReqText {
                // Keep upgraded .app bundles synced seamlessly without touching user data
                let hasCore = self.pythonHasCorePackages(venvPython, env: env)
                DispatchQueue.main.async { onStatus("Updating standalone upload engine libraries...") }
                let pipSync = Process()
                pipSync.executableURL = venvPython
                pipSync.arguments = ["-m", "pip", "install", "--quiet", "-r", reqFile.path]
                pipSync.environment = env
                try? pipSync.run()
                pipSync.waitUntilExit()
                if pipSync.terminationStatus == 0 {
                    try? currentReqText.write(to: reqStampFile, atomically: true, encoding: .utf8)
                } else if !hasCore {
                    DispatchQueue.main.async {
                        onError("Failed to update Python dependencies in \(venvDir.path). Check internet connectivity.")
                    }
                    return
                }
            }

            // 4. Select port (prefer 8080 if free, else pick free high port) & bind 0.0.0.0 for LAN/Android sync
            var chosenPort: UInt16 = 8080
            if !self.isPortAvailable(8080) {
                chosenPort = (18080...18120).first(where: { self.isPortAvailable($0) }) ?? 18080
            }
            self.activePort = chosenPort

            DispatchQueue.main.async { onStatus("Starting standalone resumable engine on port \(chosenPort)...") }

            let proc = Process()
            proc.executableURL = venvPython
            proc.currentDirectoryURL = backendDir
            proc.arguments = [
                "-m", "uvicorn", "app.main:app",
                "--host", "0.0.0.0",
                "--port", String(chosenPort),
                "--timeout-graceful-shutdown", "5"
            ]
            proc.environment = env
            let logURL = self.appSupportDir.appendingPathComponent("backend.log")
            FileManager.default.createFile(atPath: logURL.path, contents: nil)
            if let logHandle = try? FileHandle(forWritingTo: logURL) {
                proc.standardOutput = logHandle
                proc.standardError = logHandle
            }

            do {
                try proc.run()
                self.serverProcess = proc
            } catch {
                DispatchQueue.main.async {
                    onError("Failed to launch backend process: \(error.localizedDescription)")
                }
                return
            }

            // 5. Wait up to 30s for server readiness
            let targetURL = URL(string: "http://127.0.0.1:\(chosenPort)")!
            for _ in 0..<100 {
                if !proc.isRunning {
                    DispatchQueue.main.async {
                        onError("Backend exited unexpectedly. Check log at \(logURL.path)")
                    }
                    return
                }
                if self.checkServerHealthy(url: targetURL) {
                    self.baseURL = targetURL
                    DispatchQueue.main.async { onReady(targetURL) }
                    return
                }
                Thread.sleep(forTimeInterval: 0.3)
            }

            DispatchQueue.main.async {
                onError("Timed out waiting for standalone upload server on port \(chosenPort).")
            }
        }
    }

    func shutdown() {
        guard let proc = serverProcess, proc.isRunning else { return }
        proc.terminate()
        let deadline = Date().addingTimeInterval(6.0)
        while proc.isRunning && Date() < deadline {
            Thread.sleep(forTimeInterval: 0.1)
        }
        if proc.isRunning {
            kill(proc.processIdentifier, SIGKILL)
        }
        serverProcess = nil
    }
}

// MARK: - Main Desktop Window & App Delegate

final class AppDelegate: NSObject, NSApplicationDelegate, NSWindowDelegate, WKUIDelegate, WKNavigationDelegate {
    private var window: NSWindow!
    private var webView: WKWebView!
    private var statusItem: NSStatusItem!
    private var statusOverlay: NSView!
    private var statusLabel: NSTextField!
    private var spinner: NSProgressIndicator!
    private var retryButton: NSButton!

    private let backend = BackendManager()
    private var pollTimer: Timer?
    private var pendingConfirmAction: (() -> Void)?
    private var liveDataDirectory: URL?
    private var liveReclaimableBytes: Int64 = 0
    private var uploadActivity: NSObjectProtocol?
    private var statusDataFolderItem: NSMenuItem?
    private var statusClearCacheItem: NSMenuItem?
    private var appMenuDataFolderItem: NSMenuItem?
    private var appMenuClearCacheItem: NSMenuItem?

    func applicationDidFinishLaunching(_ notification: Notification) {
        setupMainMenu()
        setupStatusBarItem()
        setupWindow()
        startBackendAndLoadUI()
    }

    func applicationWillTerminate(_ notification: Notification) {
        pollTimer?.invalidate()
        if let activity = uploadActivity {
            ProcessInfo.processInfo.endActivity(activity)
            uploadActivity = nil
        }
        backend.shutdown()
    }

    func applicationShouldHandleReopen(_ sender: NSApplication, hasVisibleWindows flag: Bool) -> Bool {
        if !flag {
            window.makeKeyAndOrderFront(nil)
            NSApp.activate(ignoringOtherApps: true)
        }
        return true
    }

    func windowShouldClose(_ sender: NSWindow) -> Bool {
        // Keep uploads running silently in the Menu Bar; clicking Dock or "Show Window" restores it cleanly
        sender.orderOut(nil)
        return false
    }

    private func setupWindow() {
        let frame = NSRect(x: 0, y: 0, width: 1200, height: 820)
        window = NSWindow(
            contentRect: frame,
            styleMask: [.titled, .closable, .miniaturizable, .resizable],
            backing: .buffered,
            defer: false
        )
        window.isReleasedWhenClosed = false
        window.delegate = self
        window.title = "Telegram Media Uploader"
        window.appearance = NSAppearance(named: .darkAqua)
        window.backgroundColor = NSColor(red: 0.043, green: 0.067, blue: 0.125, alpha: 1.0)
        window.minSize = NSSize(width: 840, height: 600)
        window.setFrameAutosaveName("TelegramUploaderMainWindow")
        if !window.setFrameUsingName("TelegramUploaderMainWindow") {
            window.center()
        }

        let container = NSView(frame: window.contentView!.bounds)
        container.autoresizingMask = [.width, .height]
        window.contentView = container

        // Configure WKWebView with file drop & JS storage enabled
        let config = WKWebViewConfiguration()
        config.preferences.setValue(true, forKey: "developerExtrasEnabled")

        webView = WKWebView(frame: container.bounds, configuration: config)
        webView.autoresizingMask = [.width, .height]
        webView.uiDelegate = self
        webView.navigationDelegate = self
        webView.setValue(false, forKey: "drawsBackground")
        container.addSubview(webView)

        // Native startup / setup overlay
        statusOverlay = NSView(frame: container.bounds)
        statusOverlay.autoresizingMask = [.width, .height]
        statusOverlay.wantsLayer = true
        statusOverlay.layer?.backgroundColor = NSColor(red: 0.043, green: 0.067, blue: 0.125, alpha: 1.0).cgColor

        let stack = NSStackView()
        stack.orientation = .vertical
        stack.alignment = .centerX
        stack.spacing = 14
        stack.translatesAutoresizingMaskIntoConstraints = false

        let titleField = NSTextField(labelWithString: "Telegram Resumable Media Uploader")
        titleField.font = NSFont.systemFont(ofSize: 20, weight: .bold)
        titleField.textColor = .white

        spinner = NSProgressIndicator()
        spinner.style = .spinning
        spinner.controlSize = .regular
        spinner.startAnimation(nil)

        statusLabel = NSTextField(labelWithString: "Connecting to upload engine...")
        statusLabel.font = NSFont.systemFont(ofSize: 13)
        statusLabel.textColor = NSColor(white: 0.78, alpha: 1.0)
        statusLabel.alignment = .center
        statusLabel.lineBreakMode = .byWordWrapping
        statusLabel.preferredMaxLayoutWidth = 520

        retryButton = NSButton(title: "Retry Startup", target: self, action: #selector(retryStartup))
        retryButton.bezelStyle = .rounded
        retryButton.isHidden = true

        stack.addArrangedSubview(titleField)
        stack.addArrangedSubview(spinner)
        stack.addArrangedSubview(statusLabel)
        stack.addArrangedSubview(retryButton)

        statusOverlay.addSubview(stack)
        NSLayoutConstraint.activate([
            stack.centerXAnchor.constraint(equalTo: statusOverlay.centerXAnchor),
            stack.centerYAnchor.constraint(equalTo: statusOverlay.centerYAnchor)
        ])

        container.addSubview(statusOverlay)
        window.makeKeyAndOrderFront(nil)
        NSApp.activate(ignoringOtherApps: true)
    }

    private func setupStatusBarItem() {
        statusItem = NSStatusBar.system.statusItem(withLength: NSStatusItem.variableLength)
        statusItem.button?.title = "TG Uploader"
        let menu = NSMenu()
        menu.addItem(withTitle: "Show Window", action: #selector(showMainWindow), keyEquivalent: "")
        menu.addItem(withTitle: "Settings…", action: #selector(openSettingsFromMenu), keyEquivalent: ",")
        menu.addItem(withTitle: "About & Version…", action: #selector(showAbout), keyEquivalent: "")
        menu.addItem(NSMenuItem.separator())
        menu.addItem(withTitle: "⏸ Pause All Uploads", action: #selector(pauseAllFromMenu), keyEquivalent: "")
        menu.addItem(withTitle: "▶ Resume All Uploads", action: #selector(resumeAllFromMenu), keyEquivalent: "")
        menu.addItem(NSMenuItem.separator())
        let dataInfo = NSMenuItem(title: "Data Folder: Checking…", action: nil, keyEquivalent: "")
        dataInfo.isEnabled = false
        menu.addItem(dataInfo)
        statusDataFolderItem = dataInfo
        let clearItem = NSMenuItem(title: "🧹 Clear Upload Cache…", action: #selector(clearCacheFromMenu), keyEquivalent: "")
        menu.addItem(clearItem)
        statusClearCacheItem = clearItem
        menu.addItem(withTitle: "Open Active Data Folder", action: #selector(openDataFolder), keyEquivalent: "")
        menu.addItem(NSMenuItem.separator())
        menu.addItem(withTitle: "Quit Telegram Uploader", action: #selector(NSApplication.terminate(_:)), keyEquivalent: "q")
        statusItem.menu = menu
    }

    private func setupMainMenu() {
        let mainMenu = NSMenu()

        // App Menu
        let appMenuItem = NSMenuItem()
        mainMenu.addItem(appMenuItem)
        let appMenu = NSMenu()
        appMenu.addItem(withTitle: "About Telegram Uploader", action: #selector(showAbout), keyEquivalent: "")
        appMenu.addItem(withTitle: "Settings…", action: #selector(openSettingsFromMenu), keyEquivalent: ",")
        appMenu.addItem(NSMenuItem.separator())
        let appDataInfo = NSMenuItem(title: "Data Folder: Checking…", action: nil, keyEquivalent: "")
        appDataInfo.isEnabled = false
        appMenu.addItem(appDataInfo)
        appMenuDataFolderItem = appDataInfo
        let appClearItem = NSMenuItem(title: "🧹 Clear Upload Cache…", action: #selector(clearCacheFromMenu), keyEquivalent: "")
        appMenu.addItem(appClearItem)
        appMenuClearCacheItem = appClearItem
        appMenu.addItem(withTitle: "Open Active Data Folder in Finder", action: #selector(openDataFolder), keyEquivalent: "")
        appMenu.addItem(NSMenuItem.separator())
        appMenu.addItem(withTitle: "Quit Telegram Uploader", action: #selector(NSApplication.terminate(_:)), keyEquivalent: "q")
        appMenuItem.submenu = appMenu

        // File Menu
        let fileMenuItem = NSMenuItem()
        mainMenu.addItem(fileMenuItem)
        let fileMenu = NSMenu(title: "File")
        fileMenu.addItem(withTitle: "Reload Interface", action: #selector(reloadWebView), keyEquivalent: "r")
        fileMenu.addItem(NSMenuItem.separator())
        fileMenu.addItem(withTitle: "Close Window", action: #selector(NSWindow.performClose(_:)), keyEquivalent: "w")
        fileMenuItem.submenu = fileMenu

        // Edit Menu (enables Cmd+C, Cmd+V, Cmd+A inside WebView inputs)
        let editMenuItem = NSMenuItem()
        mainMenu.addItem(editMenuItem)
        let editMenu = NSMenu(title: "Edit")
        editMenu.addItem(withTitle: "Undo", action: Selector(("undo:")), keyEquivalent: "z")
        editMenu.addItem(withTitle: "Redo", action: Selector(("redo:")), keyEquivalent: "Z")
        editMenu.addItem(NSMenuItem.separator())
        editMenu.addItem(withTitle: "Cut", action: #selector(NSText.cut(_:)), keyEquivalent: "x")
        editMenu.addItem(withTitle: "Copy", action: #selector(NSText.copy(_:)), keyEquivalent: "c")
        editMenu.addItem(withTitle: "Paste", action: #selector(NSText.paste(_:)), keyEquivalent: "v")
        editMenu.addItem(withTitle: "Select All", action: #selector(NSText.selectAll(_:)), keyEquivalent: "a")
        editMenuItem.submenu = editMenu

        // Help Menu (End-User Guide, Recent Changes, Version History, Tips & Tricks)
        let helpMenuItem = NSMenuItem()
        mainMenu.addItem(helpMenuItem)
        let helpMenu = NSMenu(title: "Help")
        helpMenu.addItem(withTitle: "End-User Guide…", action: #selector(openUserGuideFromMenu), keyEquivalent: "?")
        helpMenu.addItem(withTitle: "Notifications & Alerts…", action: #selector(openNotificationsFromMenu), keyEquivalent: "")
        helpMenu.addItem(NSMenuItem.separator())
        helpMenu.addItem(withTitle: "Recent Changes", action: #selector(openRecentChangesFromMenu), keyEquivalent: "")
        helpMenu.addItem(withTitle: "Version History", action: #selector(openVersionHistoryFromMenu), keyEquivalent: "")
        helpMenu.addItem(withTitle: "Tips & Tricks", action: #selector(openTipsFromMenu), keyEquivalent: "")
        helpMenu.addItem(NSMenuItem.separator())
        helpMenu.addItem(withTitle: "About Telegram Uploader", action: #selector(showAbout), keyEquivalent: "")
        helpMenuItem.submenu = helpMenu

        NSApp.mainMenu = mainMenu
    }

    @objc private func retryStartup() {
        retryButton.isHidden = true
        spinner.isHidden = false
        spinner.startAnimation(nil)
        startBackendAndLoadUI()
    }

    private func startBackendAndLoadUI() {
        backend.ensureStarted(
            onStatus: { [weak self] msg in
                self?.statusLabel.stringValue = msg
            },
            onReady: { [weak self] url in
                guard let self = self else { return }
                let store = WKWebsiteDataStore.default()
                let types: Set<String> = [WKWebsiteDataTypeDiskCache, WKWebsiteDataTypeMemoryCache]
                store.removeData(ofTypes: types, modifiedSince: .distantPast) {
                    var req = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 15)
                    req.setValue("no-cache", forHTTPHeaderField: "Cache-Control")
                    self.webView.load(req)
                    self.startStatusPolling()
                }
            },
            onError: { [weak self] errMsg in
                self?.spinner.stopAnimation(nil)
                self?.spinner.isHidden = true
                self?.statusLabel.stringValue = errMsg
                self?.retryButton.isHidden = false
            }
        )
    }

    func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
        statusOverlay.isHidden = true
    }

    private func startStatusPolling() {
        pollTimer?.invalidate()
        pollTimer = Timer.scheduledTimer(withTimeInterval: 4.0, repeats: true) { [weak self] _ in
            self?.refreshAppStatus()
        }
        refreshAppStatus()
    }

    private func refreshAppStatus() {
        let statusURL = backend.baseURL.appendingPathComponent("api/status")
        URLSession.shared.dataTask(with: statusURL) { [weak self] data, _, _ in
            guard let data = data,
                  let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
                  let stats = json["stats"] as? [String: Any] else { return }
            let active = stats["active_tasks"] as? Int ?? 0
            let completed = stats["completed_tasks"] as? Int ?? 0
            DispatchQueue.main.async {
                guard let self = self else { return }
                NSApp.dockTile.badgeLabel = active > 0 ? "\(active)" : nil
                self.statusItem.button?.title = active > 0 ? "⚡ TG (\(active))" : "TG (\(completed)✓)"
                if active > 0 && self.uploadActivity == nil {
                    self.uploadActivity = ProcessInfo.processInfo.beginActivity(
                        options: [.idleSystemSleepDisabled, .suddenTerminationDisabled, .automaticTerminationDisabled],
                        reason: "Active Telegram media upload queue"
                    )
                } else if active == 0, let activity = self.uploadActivity {
                    ProcessInfo.processInfo.endActivity(activity)
                    self.uploadActivity = nil
                }
            }
        }.resume()

        let cacheURL = backend.baseURL.appendingPathComponent("api/cache/stats")
        URLSession.shared.dataTask(with: cacheURL) { [weak self] data, _, _ in
            guard let data = data,
                  let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
                  let uploadsPath = json["uploads_dir"] as? String else { return }
            let dataFolder = URL(fileURLWithPath: uploadsPath).deletingLastPathComponent()
            let reclaimBytes = (json["reclaimable_bytes"] as? NSNumber)?.int64Value ?? 0
            DispatchQueue.main.async {
                guard let self = self else { return }
                self.liveDataDirectory = dataFolder
                self.liveReclaimableBytes = reclaimBytes
                self.updateCacheMenuLabels()
            }
        }.resume()
    }

    private func updateCacheMenuLabels() {
        let modeTag = backend.attachedToExternal ? "External :\(backend.activePort)" : "Standalone"
        let folderPath = (liveDataDirectory ?? backend.dataDirectory).path
        let shortPath = (folderPath as NSString).abbreviatingWithTildeInPath
        let dataTitle = "Data (\(modeTag)): \(shortPath)"
        statusDataFolderItem?.title = dataTitle
        statusDataFolderItem?.toolTip = folderPath
        appMenuDataFolderItem?.title = dataTitle
        appMenuDataFolderItem?.toolTip = folderPath

        let fmtBytes = ByteCountFormatter.string(fromByteCount: max(0, liveReclaimableBytes), countStyle: .file)
        let clearTitle = liveReclaimableBytes > 0
            ? "🧹 Clear Upload Cache (\(fmtBytes))…"
            : "🧹 Upload Cache Clean (0 B)"
        statusClearCacheItem?.title = clearTitle
        appMenuClearCacheItem?.title = clearTitle
    }

    // MARK: - Actions

    @objc private func showMainWindow() {
        window.makeKeyAndOrderFront(nil)
        NSApp.activate(ignoringOtherApps: true)
    }

    @objc private func reloadWebView() {
        let store = WKWebsiteDataStore.default()
        store.removeData(ofTypes: [WKWebsiteDataTypeDiskCache, WKWebsiteDataTypeMemoryCache], modifiedSince: .distantPast) {
            self.webView.reloadFromOrigin()
        }
    }

    @objc private func pauseAllFromMenu() {
        showMainWindow()
        webView.evaluateJavaScript("pauseAllQueue();", completionHandler: nil)
    }

    @objc private func resumeAllFromMenu() {
        showMainWindow()
        webView.evaluateJavaScript("resumeAllQueue();", completionHandler: nil)
    }

    @objc private func openDataFolder() {
        NSWorkspace.shared.open(liveDataDirectory ?? backend.dataDirectory)
    }

    @objc private func openSettingsFromMenu() {
        showMainWindow()
        webView.evaluateJavaScript("if (typeof switchTab === 'function') switchTab('settings');", completionHandler: nil)
    }

    @objc private func openUserGuideFromMenu() {
        showMainWindow()
        webView.evaluateJavaScript("if (typeof openUserGuideModal === 'function') openUserGuideModal();", completionHandler: nil)
    }

    @objc private func openNotificationsFromMenu() {
        showMainWindow()
        webView.evaluateJavaScript("if (typeof openNotificationsModal === 'function') openNotificationsModal();", completionHandler: nil)
    }

    @objc private func openRecentChangesFromMenu() {
        showMainWindow()
        webView.evaluateJavaScript("if (typeof openAboutModal === 'function') openAboutModal('recent');", completionHandler: nil)
    }

    @objc private func openVersionHistoryFromMenu() {
        showMainWindow()
        webView.evaluateJavaScript("if (typeof openAboutModal === 'function') openAboutModal('history');", completionHandler: nil)
    }

    @objc private func openTipsFromMenu() {
        showMainWindow()
        webView.evaluateJavaScript("if (typeof openAboutModal === 'function') openAboutModal('tips');", completionHandler: nil)
    }

    @objc private func showAbout() {
        let info = Bundle.main.infoDictionary
        let version = info?["CFBundleShortVersionString"] as? String ?? "1.10.0"
        let build = info?["CFBundleVersion"] as? String ?? "17"
        let modeTag = backend.attachedToExternal ? "External Backend (:\(backend.activePort))" : "Standalone App Data"
        let activePath = ((liveDataDirectory ?? backend.dataDirectory).path as NSString).abbreviatingWithTildeInPath
        let fmtCache = ByteCountFormatter.string(fromByteCount: max(0, liveReclaimableBytes), countStyle: .file)
        let alert = NSAlert()
        alert.messageText = "Telegram Media Uploader"
        alert.informativeText =
            "Version \(version) (Build \(build))\n" +
            "Developed by Amol Vasant Bharambe (@amolvbharambe)\n" +
            "Native macOS Desktop App (Apple Silicon default; Intel optional)\n" +
            "Active Data: \(activePath) [\(modeTag)]\n" +
            "Reclaimable Cache: \(fmtCache)\n\n" +
            "Recent Changes (v1.10.0 Build 17):\n" +
            "• Removed hardcoded shared api_id/api_hash fallback (uses your own Keychain creds)\n" +
            "• Confirmation-guarded ↻ Forget… on completed uploads (parity with Android)\n" +
            "• Desktop parent_sha256 split-set recording & api_hash alert redaction"
        alert.alertStyle = .informational
        alert.addButton(withTitle: "OK")
        alert.addButton(withTitle: "Open Version & Tips")
        if alert.runModal() == .alertSecondButtonReturn {
            openVersionHistoryFromMenu()
        }
    }

    @objc private func clearCacheFromMenu() {
        showMainWindow()
        guard liveDataDirectory != nil else {
            let alert = NSAlert()
            alert.messageText = "Upload Engine Still Starting"
            alert.informativeText = "Wait a few seconds for the interface to finish connecting, then click Clear Upload Cache again."
            alert.alertStyle = .informational
            alert.addButton(withTitle: "OK")
            alert.beginSheetModal(for: window)
            return
        }
        webView.evaluateJavaScript("if (typeof clearUploadCache === 'function') { clearUploadCache(); } else { alert('Cache cleanup is still loading — please open Settings → Storage & Upload Cache.'); }", completionHandler: nil)
    }

    // MARK: - WKUIDelegate (Native File/Folder Panels & Alert/Confirm Modals)

    func webView(
        _ webView: WKWebView,
        runOpenPanelWith parameters: WKOpenPanelParameters,
        initiatedByFrame frame: WKFrameInfo,
        completionHandler: @escaping ([URL]?) -> Void
    ) {
        let panel = NSOpenPanel()
        panel.canChooseFiles = !parameters.allowsDirectories
        panel.canChooseDirectories = parameters.allowsDirectories
        panel.allowsMultipleSelection = parameters.allowsMultipleSelection
        panel.resolvesAliases = true
        panel.beginSheetModal(for: window) { response in
            completionHandler(response == .OK ? panel.urls : nil)
        }
    }

    func webView(
        _ webView: WKWebView,
        runJavaScriptAlertPanelWithMessage message: String,
        initiatedByFrame frame: WKFrameInfo,
        completionHandler: @escaping () -> Void
    ) {
        let alert = NSAlert()
        alert.messageText = "Telegram Media Uploader"
        alert.informativeText = message
        alert.alertStyle = .informational
        alert.beginSheetModal(for: window) { _ in completionHandler() }
    }

    func webView(
        _ webView: WKWebView,
        runJavaScriptConfirmPanelWithMessage message: String,
        initiatedByFrame frame: WKFrameInfo,
        completionHandler: @escaping (Bool) -> Void
    ) {
        let alert = NSAlert()
        alert.messageText = "Confirm Action"
        alert.informativeText = message
        alert.alertStyle = .warning
        alert.addButton(withTitle: "Confirm")
        alert.addButton(withTitle: "Cancel")
        alert.beginSheetModal(for: window) { resp in
            completionHandler(resp == .alertFirstButtonReturn)
        }
    }
}

// MARK: - App Entrypoint

let app = NSApplication.shared
app.setActivationPolicy(.regular)
let delegate = AppDelegate()
app.delegate = delegate
app.run()
