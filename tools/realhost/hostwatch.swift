// 主機事件監看視窗：真主機測試時開在「被遙控的那台 Mac」上，證明遠端送來的事件真的到了。
//
// 用法（在 runner 上當場編譯，只用系統的 AppKit，沒有第三方程式碼）：
//     swiftc -O -swift-version 5 -o hostwatch tools/realhost/hostwatch.swift
//     ./hostwatch --log /tmp/hostwatch.jsonl [--size 0.86]
// 記錄檔旁邊出現「<記錄檔>.hide」這個檔案時，視窗會收起來（游標位置照樣記），把畫面還給原本的桌面。
//
// 它做的事：
//   * 在主螢幕正中央開一個視窗（TailDesk 的游標是從畫面正中央開始算的，點擊才會落在視窗裡）
//   * 每 1/60 秒讀一次 NSEvent.mouseLocation，位置變了就記一筆（不需要任何權限）
//   * 視窗收到的滑鼠按下、放開、拖曳、滾輪，以及視窗是 key window 時收到的按鍵，各記一筆
//   * 畫面上即時顯示計數，方便截圖
// 記錄檔一行一個 JSON 物件，t 是 Unix 時間（秒，小數到毫秒）。
// 只看送到自己視窗的一般事件，不監看別的 App，所以不需要輔助使用或輸入監控的授權。
//
// 這個檔案沒有在 Mac 上編譯過（寫的時候手邊沒有 macOS），第一次是在 CI 的 runner 上編譯。

import AppKit
import Foundation

// MARK: 記錄檔

/// 一行一個 JSON 物件，寫完就落到檔案（不做緩衝，旁邊的腳本隨時會來讀）
final class EventLog {
    private let handle: FileHandle?

    init(path: String) {
        if !FileManager.default.fileExists(atPath: path) {
            FileManager.default.createFile(atPath: path, contents: nil, attributes: nil)
        }
        handle = FileHandle(forWritingAtPath: path)
        handle?.seekToEndOfFile()
    }

    func write(_ event: String, _ fields: [String: Any]) {
        var record: [String: Any] = fields
        record["ev"] = event
        record["t"] = (Date().timeIntervalSince1970 * 1000.0).rounded() / 1000.0
        guard let handle = handle, JSONSerialization.isValidJSONObject(record) else { return }
        guard let data = try? JSONSerialization.data(withJSONObject: record, options: [.sortedKeys]) else { return }
        handle.write(data)
        handle.write(Data([0x0A]))
    }
}

// MARK: 視圖

/// 底色。按鍵和右鍵在這裡吃掉：不要嗶聲，也不要跳出選單
final class BackdropView: NSView {
    override var acceptsFirstResponder: Bool { return true }
    override func acceptsFirstMouse(for event: NSEvent?) -> Bool { return true }

    override func draw(_ dirtyRect: NSRect) {
        NSColor(calibratedRed: 0.06, green: 0.08, blue: 0.12, alpha: 1.0).setFill()
        bounds.fill()
    }

    override func keyDown(with event: NSEvent) {}
    override func rightMouseDown(with event: NSEvent) {}
}

/// 蓋在最上面的一層：畫出點擊的位置和目前的游標。截圖預設不含游標，所以自己畫一個圈
final class MarkOverlayView: NSView {
    struct Mark {
        let point: NSPoint
        let right: Bool
    }

    var marks: [Mark] = []
    var cursorPoint: NSPoint?

    // 不接事件，全部讓給下面的視圖
    override func hitTest(_ point: NSPoint) -> NSView? { return nil }

    override func draw(_ dirtyRect: NSRect) {
        for mark in marks {
            let color: NSColor = mark.right
                ? NSColor(calibratedRed: 1.0, green: 0.62, blue: 0.20, alpha: 1.0)
                : NSColor(calibratedRed: 0.30, green: 0.72, blue: 1.0, alpha: 1.0)
            let dot = NSRect(x: mark.point.x - 7, y: mark.point.y - 7, width: 14, height: 14)
            color.withAlphaComponent(0.85).setFill()
            NSBezierPath(ovalIn: dot).fill()
            let halo = NSBezierPath(ovalIn: dot.insetBy(dx: -7, dy: -7))
            halo.lineWidth = 2
            color.withAlphaComponent(0.55).setStroke()
            halo.stroke()
        }
        if let point = cursorPoint {
            let ring = NSBezierPath(ovalIn: NSRect(x: point.x - 13, y: point.y - 13, width: 26, height: 26))
            ring.lineWidth = 3
            NSColor.white.setStroke()
            ring.stroke()
            NSColor(calibratedRed: 0.20, green: 0.90, blue: 0.55, alpha: 1.0).setFill()
            NSBezierPath(ovalIn: NSRect(x: point.x - 4, y: point.y - 4, width: 8, height: 8)).fill()
        }
    }
}

/// 所有送進這個視窗的事件都先經過這裡
final class WatchWindow: NSWindow {
    weak var watcher: Watcher?

    override var canBecomeKey: Bool { return true }
    override var canBecomeMain: Bool { return true }

    override func sendEvent(_ event: NSEvent) {
        if let watcher = watcher, watcher.handle(event) {
            return
        }
        super.sendEvent(event)
    }

    // 帶 Command 的按鍵會先走這條路；一樣記下來，然後當成處理掉了
    override func performKeyEquivalent(with event: NSEvent) -> Bool {
        if event.type == .keyDown, let watcher = watcher {
            _ = watcher.handle(event)
            return true
        }
        return super.performKeyEquivalent(with: event)
    }
}

// MARK: 主體

final class Watcher: NSObject, NSApplicationDelegate, NSWindowDelegate {
    private let log: EventLog
    private let hideFlagPath: String
    private let sizeFraction: CGFloat

    private var window: WatchWindow?
    private let backdrop = BackdropView(frame: .zero)
    private let overlay = MarkOverlayView(frame: .zero)

    private var cursorValue = NSTextField(labelWithString: "-")
    private var movesValue = NSTextField(labelWithString: "0")
    private var leftValue = NSTextField(labelWithString: "0")
    private var rightValue = NSTextField(labelWithString: "0")
    private var scrollValue = NSTextField(labelWithString: "0")
    private var keysValue = NSTextField(labelWithString: "0")
    private let typedValue = NSTextField(wrappingLabelWithString: "(nothing typed yet)")
    private let lastEventLabel = NSTextField(labelWithString: "Last event: none yet")
    private let stateLabel = NSTextField(labelWithString: "")

    private var lastCursor = NSPoint(x: -1, y: -1)
    private var cursorMoves = 0
    private var leftClicks = 0
    private var rightClicks = 0
    private var otherClicks = 0
    private var scrollEvents = 0
    private var scrollSumX = 0.0
    private var scrollSumY = 0.0
    private var keyCount = 0
    private var typedText = ""
    private var reactivations = 0
    private var pollTimer: Timer?
    private var pollTicks = 0
    private var hiddenOnRequest = false

    init(logPath: String, sizeFraction: CGFloat) {
        self.log = EventLog(path: logPath)
        self.hideFlagPath = logPath + ".hide"
        self.sizeFraction = sizeFraction
        super.init()
    }

    // MARK: 啟動

    func applicationDidFinishLaunching(_ notification: Notification) {
        buildWindow()
        lastCursor = NSEvent.mouseLocation
        let screenFrame = primaryScreenFrame()
        let frame = window?.frame ?? .zero
        log.write("start", [
            "pid": Int(ProcessInfo.processInfo.processIdentifier),
            "screen_w": Double(screenFrame.width),
            "screen_h": Double(screenFrame.height),
            "win_x": Double(frame.minX),
            "win_y": Double(frame.minY),
            "win_w": Double(frame.width),
            "win_h": Double(frame.height),
            "x": Double(lastCursor.x),
            "y": Double(lastCursor.y),
        ])
        NSApp.activate(ignoringOtherApps: true)
        window?.makeKeyAndOrderFront(nil)
        window?.makeFirstResponder(backdrop)
        refreshLabels()
        refreshState(reason: "launch")

        let timer = Timer(timeInterval: 1.0 / 60.0, target: self, selector: #selector(pollCursor), userInfo: nil, repeats: true)
        RunLoop.main.add(timer, forMode: .common)
        pollTimer = timer
    }

    func applicationShouldTerminateAfterLastWindowClosed(_ sender: NSApplication) -> Bool {
        return true
    }

    func applicationWillTerminate(_ notification: Notification) {
        log.write("stop", [:])
    }

    func applicationDidBecomeActive(_ notification: Notification) {
        refreshState(reason: "app active")
    }

    func applicationDidResignActive(_ notification: Notification) {
        refreshState(reason: "app inactive")
        // 測試時按鍵要落在這個視窗，所以被搶走焦點就再要回來（次數有上限，不會沒完沒了）
        if !hiddenOnRequest && reactivations < 20 {
            reactivations += 1
            perform(#selector(reactivate), with: nil, afterDelay: 0.3)
        }
    }

    func windowDidBecomeKey(_ notification: Notification) {
        refreshState(reason: "window key")
    }

    func windowDidResignKey(_ notification: Notification) {
        refreshState(reason: "window not key")
    }

    @objc private func reactivate() {
        if hiddenOnRequest { return }
        NSApp.activate(ignoringOtherApps: true)
        window?.makeKeyAndOrderFront(nil)
    }

    /// 腳本放了 .hide 檔：收起視窗，不再搶焦點；游標位置還是繼續記
    private func hideOnRequest() {
        hiddenOnRequest = true
        log.write("hidden", [:])
        window?.orderOut(nil)
        NSApp.hide(nil)
    }

    private func primaryScreenFrame() -> NSRect {
        // screens 的第一個是原點在 (0,0) 的主螢幕
        if let first = NSScreen.screens.first {
            return first.frame
        }
        return NSRect(x: 0, y: 0, width: 1280, height: 800)
    }

    // MARK: 視窗和版面

    private func buildWindow() {
        let full = primaryScreenFrame()
        let visible: NSRect = NSScreen.screens.first?.visibleFrame ?? full
        let size = NSSize(width: (visible.width * sizeFraction).rounded(), height: (visible.height * sizeFraction).rounded())
        // 以整個螢幕的中心為準，再收進可用範圍（避開選單列和 Dock）
        var origin = NSPoint(x: (full.midX - size.width / 2).rounded(), y: (full.midY - size.height / 2).rounded())
        origin.x = min(max(origin.x, visible.minX), visible.maxX - size.width)
        origin.y = min(max(origin.y, visible.minY), visible.maxY - size.height)
        let frame = NSRect(origin: origin, size: size)

        let made = WatchWindow(contentRect: frame, styleMask: [.titled, .closable], backing: .buffered, defer: false)
        made.watcher = self
        made.delegate = self
        made.title = "TailDesk host event monitor"
        made.isReleasedWhenClosed = false
        made.isMovable = false
        // 浮在一般視窗上面：就算沒搶到焦點，畫面正中央的點擊也會落在這裡
        made.level = .floating
        made.appearance = NSAppearance(named: .darkAqua)
        made.setFrame(frame, display: false)
        window = made

        guard let content = made.contentView else { return }
        backdrop.frame = content.bounds
        backdrop.autoresizingMask = [.width, .height]
        content.addSubview(backdrop)

        let title = NSTextField(labelWithString: "TailDesk host event monitor")
        title.font = NSFont.systemFont(ofSize: 30, weight: .bold)
        title.textColor = .white

        let subtitle = NSTextField(labelWithString: "This window counts the pointer, click, scroll and keyboard events that reach this Mac.")
        subtitle.font = NSFont.systemFont(ofSize: 14, weight: .regular)
        subtitle.textColor = NSColor(calibratedWhite: 1.0, alpha: 0.62)

        let cursorCard = makeCard(title: "Cursor (x, y)", value: cursorValue)
        let movesCard = makeCard(title: "Cursor moves", value: movesValue)
        let leftCard = makeCard(title: "Left clicks", value: leftValue)
        let rightCard = makeCard(title: "Right clicks", value: rightValue)
        let scrollCard = makeCard(title: "Scroll events", value: scrollValue)
        let keysCard = makeCard(title: "Key presses", value: keysValue)

        let firstRow = NSStackView(views: [cursorCard, movesCard, leftCard])
        let secondRow = NSStackView(views: [rightCard, scrollCard, keysCard])
        for row in [firstRow, secondRow] {
            row.orientation = .horizontal
            row.distribution = .fillEqually
            row.spacing = 14
        }

        typedValue.font = NSFont.monospacedSystemFont(ofSize: 24, weight: .medium)
        typedValue.textColor = .white
        typedValue.maximumNumberOfLines = 3
        typedValue.lineBreakMode = .byCharWrapping
        let typedCard = makeCard(title: "Typed text", value: typedValue)

        lastEventLabel.font = NSFont.monospacedSystemFont(ofSize: 13, weight: .regular)
        lastEventLabel.textColor = NSColor(calibratedWhite: 1.0, alpha: 0.75)
        lastEventLabel.lineBreakMode = .byTruncatingTail
        stateLabel.font = NSFont.systemFont(ofSize: 13, weight: .medium)
        stateLabel.textColor = NSColor(calibratedWhite: 1.0, alpha: 0.62)

        let column = NSStackView(views: [title, subtitle, firstRow, secondRow, typedCard, lastEventLabel, stateLabel])
        column.orientation = .vertical
        column.alignment = .leading
        column.spacing = 16
        column.setCustomSpacing(6, after: title)
        column.setCustomSpacing(22, after: subtitle)
        column.translatesAutoresizingMaskIntoConstraints = false
        backdrop.addSubview(column)

        let margin: CGFloat = 32
        NSLayoutConstraint.activate([
            column.leadingAnchor.constraint(equalTo: backdrop.leadingAnchor, constant: margin),
            column.trailingAnchor.constraint(equalTo: backdrop.trailingAnchor, constant: -margin),
            column.topAnchor.constraint(equalTo: backdrop.topAnchor, constant: margin),
            firstRow.widthAnchor.constraint(equalTo: column.widthAnchor),
            secondRow.widthAnchor.constraint(equalTo: column.widthAnchor),
            typedCard.widthAnchor.constraint(equalTo: column.widthAnchor),
            lastEventLabel.widthAnchor.constraint(lessThanOrEqualTo: column.widthAnchor),
        ])

        overlay.frame = backdrop.bounds
        overlay.autoresizingMask = [.width, .height]
        backdrop.addSubview(overlay)
    }

    /// 一張小卡：上面是說明，下面是大字的數值
    private func makeCard(title: String, value: NSTextField) -> NSView {
        let card = NSView(frame: .zero)
        card.wantsLayer = true
        card.layer?.backgroundColor = NSColor(calibratedWhite: 1.0, alpha: 0.07).cgColor
        card.layer?.cornerRadius = 14
        card.translatesAutoresizingMaskIntoConstraints = false

        let caption = NSTextField(labelWithString: title.uppercased())
        caption.font = NSFont.systemFont(ofSize: 12, weight: .semibold)
        caption.textColor = NSColor(calibratedWhite: 1.0, alpha: 0.55)

        if value !== typedValue {
            value.font = NSFont.monospacedDigitSystemFont(ofSize: 36, weight: .bold)
            value.textColor = .white
            value.lineBreakMode = .byTruncatingTail
        }

        let stack = NSStackView(views: [caption, value])
        stack.orientation = .vertical
        stack.alignment = .leading
        stack.spacing = 6
        stack.translatesAutoresizingMaskIntoConstraints = false
        card.addSubview(stack)
        NSLayoutConstraint.activate([
            stack.leadingAnchor.constraint(equalTo: card.leadingAnchor, constant: 16),
            stack.trailingAnchor.constraint(lessThanOrEqualTo: card.trailingAnchor, constant: -16),
            stack.topAnchor.constraint(equalTo: card.topAnchor, constant: 14),
            stack.bottomAnchor.constraint(equalTo: card.bottomAnchor, constant: -14),
        ])
        return card
    }

    private func refreshLabels() {
        cursorValue.stringValue = "\(Int(lastCursor.x.rounded())), \(Int(lastCursor.y.rounded()))"
        movesValue.stringValue = "\(cursorMoves)"
        leftValue.stringValue = "\(leftClicks)"
        rightValue.stringValue = "\(rightClicks)"
        if scrollEvents == 0 {
            scrollValue.stringValue = "0"
        } else {
            scrollValue.stringValue = "\(scrollEvents)  (\(Int(scrollSumX.rounded())), \(Int(scrollSumY.rounded())))"
        }
        keysValue.stringValue = "\(keyCount)"
        if typedText.isEmpty {
            typedValue.stringValue = "(nothing typed yet)"
        } else {
            typedValue.stringValue = String(typedText.suffix(180))
        }
    }

    private func refreshState(reason: String) {
        let active: Bool = NSApp.isActive
        let key: Bool = window?.isKeyWindow ?? false
        stateLabel.stringValue = "App active: \(active ? "yes" : "no")   ·   Key window: \(key ? "yes" : "no")"
        log.write("state", ["active": active, "key": key, "reason": reason])
    }

    private func note(_ text: String) {
        lastEventLabel.stringValue = "Last event: \(text)"
    }

    // MARK: 游標

    /// 把螢幕座標（原點在左下）換成 0…1、原點在左上的比例，跟 App 送出去的座標同一種算法
    private func normalized(_ point: NSPoint) -> (Double, Double) {
        let screen = primaryScreenFrame()
        guard screen.width > 0, screen.height > 0 else { return (0, 0) }
        let nx = Double(point.x / screen.width)
        let ny = Double(1.0 - point.y / screen.height)
        return ((nx * 10000.0).rounded() / 10000.0, (ny * 10000.0).rounded() / 10000.0)
    }

    private func isInsideWindow(_ point: NSPoint) -> Bool {
        guard let window = window else { return false }
        return window.frame.contains(point)
    }

    private func overlayPoint(for screenPoint: NSPoint) -> NSPoint? {
        guard let window = window, window.frame.contains(screenPoint) else { return nil }
        let inWindow = window.convertPoint(fromScreen: screenPoint)
        return overlay.convert(inWindow, from: nil)
    }

    @objc private func pollCursor() {
        // 順便每四分之一秒看一次有沒有 .hide 檔（沿用同一個計時器，不另外開）
        pollTicks += 1
        if !hiddenOnRequest && pollTicks % 15 == 0 && FileManager.default.fileExists(atPath: hideFlagPath) {
            hideOnRequest()
        }
        let now = NSEvent.mouseLocation
        if now.x == lastCursor.x && now.y == lastCursor.y { return }
        lastCursor = now
        cursorMoves += 1
        let norm = normalized(now)
        log.write("cursor", [
            "x": Double(now.x),
            "y": Double(now.y),
            "nx": norm.0,
            "ny": norm.1,
            "inside": isInsideWindow(now),
        ])
        overlay.cursorPoint = overlayPoint(for: now)
        overlay.needsDisplay = true
        refreshLabels()
    }

    // MARK: 事件

    private func buttonName(_ number: Int) -> String {
        switch number {
        case 0: return "left"
        case 1: return "right"
        case 2: return "middle"
        default: return "button\(number)"
        }
    }

    /// 回傳 true 表示這個事件到此為止，不再往下送
    func handle(_ event: NSEvent) -> Bool {
        switch event.type {
        case .leftMouseDown, .rightMouseDown, .otherMouseDown:
            mouseButton(event, down: true)
            return false
        case .leftMouseUp, .rightMouseUp, .otherMouseUp:
            mouseButton(event, down: false)
            return false
        case .leftMouseDragged, .rightMouseDragged, .otherMouseDragged:
            let point = NSEvent.mouseLocation
            let norm = normalized(point)
            log.write("drag", [
                "button": buttonName(event.buttonNumber),
                "x": Double(point.x),
                "y": Double(point.y),
                "nx": norm.0,
                "ny": norm.1,
            ])
            return false
        case .scrollWheel:
            scrollEvents += 1
            scrollSumX += Double(event.scrollingDeltaX)
            scrollSumY += Double(event.scrollingDeltaY)
            log.write("scroll", [
                "dx": Double(event.scrollingDeltaX),
                "dy": Double(event.scrollingDeltaY),
                "precise": event.hasPreciseScrollingDeltas,
            ])
            note("scroll dx \(Int(event.scrollingDeltaX.rounded())) dy \(Int(event.scrollingDeltaY.rounded()))")
            refreshLabels()
            return false
        case .keyDown:
            keyDown(event)
            return true
        case .keyUp:
            // 只記錄、不重畫：放開按鍵不會讓畫面多變一次
            log.write("keyup", ["code": Int(event.keyCode)])
            return true
        case .flagsChanged:
            let flags = event.modifierFlags.intersection(.deviceIndependentFlagsMask)
            log.write("flags", ["mods": Int(flags.rawValue), "code": Int(event.keyCode)])
            return false
        default:
            return false
        }
    }

    private func mouseButton(_ event: NSEvent, down: Bool) {
        let point = NSEvent.mouseLocation
        let norm = normalized(point)
        let name = buttonName(event.buttonNumber)
        if down {
            switch event.buttonNumber {
            case 0: leftClicks += 1
            case 1: rightClicks += 1
            default: otherClicks += 1
            }
            if let spot = overlayPoint(for: point) {
                overlay.marks.append(MarkOverlayView.Mark(point: spot, right: event.buttonNumber == 1))
                if overlay.marks.count > 60 {
                    overlay.marks.removeFirst(overlay.marks.count - 60)
                }
                overlay.needsDisplay = true
            }
            note("\(name) button down at \(Int(point.x.rounded())), \(Int(point.y.rounded()))")
        }
        log.write(down ? "down" : "up", [
            "button": name,
            "clicks": event.clickCount,
            "x": Double(point.x),
            "y": Double(point.y),
            "nx": norm.0,
            "ny": norm.1,
        ])
        refreshLabels()
    }

    private func keyDown(_ event: NSEvent) {
        let flags = event.modifierFlags.intersection(.deviceIndependentFlagsMask)
        let characters: String = event.characters ?? ""
        let plain: String = event.charactersIgnoringModifiers ?? ""

        // Command+V：有些主機是用貼上的方式送文字，這時候讀剪貼簿裡的字
        if flags.contains(.command) && plain.lowercased() == "v" {
            let pasted: String = NSPasteboard.general.string(forType: .string) ?? ""
            keyCount += 1
            typedText += pasted
            log.write("paste", ["chars": pasted, "code": Int(event.keyCode), "mods": Int(flags.rawValue)])
            note("paste (\(pasted.count) characters)")
            refreshLabels()
            return
        }

        keyCount += 1
        var shown = ""
        for scalar in characters.unicodeScalars {
            let value = scalar.value
            if value == 0x0D || value == 0x0A || value == 0x03 {
                shown += "⏎"
            } else if value == 0x09 {
                shown += "⇥"
            } else if value == 0x1B {
                shown += "⎋"
            } else if value == 0x7F || value == 0x08 {
                shown += "⌫"
            } else if value >= 0x20 && !(value >= 0xF700 && value <= 0xF8FF) {
                shown.unicodeScalars.append(scalar)
            }
        }
        if !flags.contains(.command) && !flags.contains(.control) {
            typedText += shown
        }
        log.write("key", [
            "chars": characters,
            "code": Int(event.keyCode),
            "mods": Int(flags.rawValue),
            "repeat": event.isARepeat,
        ])
        note("key code \(event.keyCode) \(shown)")
        refreshLabels()
    }
}

// MARK: 進入點

var logPath = NSTemporaryDirectory() + "hostwatch.jsonl"
var sizeFraction: CGFloat = 0.86
var arguments = Array(CommandLine.arguments.dropFirst())
while !arguments.isEmpty {
    let flag = arguments.removeFirst()
    if flag == "--log", !arguments.isEmpty {
        logPath = arguments.removeFirst()
    } else if flag == "--size", !arguments.isEmpty {
        if let value = Double(arguments.removeFirst()), value >= 0.3, value <= 1.0 {
            sizeFraction = CGFloat(value)
        }
    }
}

let application = NSApplication.shared
let watcher = Watcher(logPath: logPath, sizeFraction: sizeFraction)
application.delegate = watcher
application.setActivationPolicy(.regular)
application.run()
