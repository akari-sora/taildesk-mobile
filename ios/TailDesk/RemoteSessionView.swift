import UIKit

/// 觸控換成的滑鼠事件要送去的地方（實作在 SessionController）。都在主執行緒呼叫。
/// 座標是相對於影像畫面的比例，0 到 1。
protocol RemoteInputSink: AnyObject {
    /// 現在有沒有可以收輸入的工作階段
    var isInputActive: Bool { get }
    func pointerMove(xNorm: Float, yNorm: Float)
    /// button：0 左鍵、1 中鍵、2 右鍵
    func mouseButton(down: Bool, button: UInt8, xNorm: Float, yNorm: Float)
    func wheel(dx: Float, dy: Float, pixelUnits: Bool)
}

/// 示範模式用的接收端：什麼都不送，只讓游標和手勢回饋在本機動起來
private final class LocalDemoSink: RemoteInputSink {
    var isInputActive: Bool { true }
    func pointerMove(xNorm: Float, yNorm: Float) {}
    func mouseButton(down: Bool, button: UInt8, xNorm: Float, yNorm: Float) {}
    func wheel(dx: Float, dy: Float, pixelUnits: Bool) {}
}

/// 遠端畫面加上觸控板式的操作。手指的移動先換成滑鼠事件送出去，之後才更新畫面上的回饋
/// （游標、點擊的波紋、拖曳的圓環、捲動的小標示）。回饋全部是 CALayer，移動時不觸發排版。
///
/// 手勢跟 Android（RemoteSessionView.kt）一致，門檻在 SessionDecisions 的
/// `GestureTiming`／`TwoFingerMode`／`ZoomPan`：
/// - 單指移動移游標（放大時同樣的手指距離游標走得更細）；輕點左鍵。
/// - 單指按住 350 ms：計時到就按住左鍵（震動加拖曳圓環，不用等移動），移動就是拖曳。
/// - 輕點後 300 ms 內再按下並移動：按住左鍵拖曳；第二下不移動就放開則是雙擊。
/// - 雙指捏合縮放 1 到 4 倍，以雙指中心為錨點，中心移動同時平移；縮回接近 1 倍自動歸位。
/// - 放大時移游標（拖曳中也一樣）：游標接近可視區邊緣，畫面自動平移跟著走，
///   只補到游標回到邊距內、不置中；邊距內不搶畫面。
/// - 雙指同方向移動捲動；捏合和捲動哪個先超過門檻就鎖定哪個，這次觸控不再切換。
/// - 雙指輕點右鍵；放大時連續兩次雙指輕點重置縮放（第二次不送右鍵）。三指輕點中鍵。
///   雙指／三指輕點都要在 400 ms 內放開，按住不算。
final class RemoteTouchCanvasView: UIView {
    weak var inputSink: RemoteInputSink?
    let pipeline = VideoDecoderPipeline()

    /// 影像畫面的大小（像素）。nil 代表還不知道，這時游標以整個 View 為範圍
    var videoPictureSize: CGSize? {
        didSet {
            if oldValue != videoPictureSize {
                // 畫面矩形變了（主機換解析度）：倍率保留，平移重新夾一次
                zoomPan = zoomPan.clamped(baseRect: basePictureRect)
                applyZoomLayout()
                updateCursorLayer()
            }
        }
    }

    /// 示範模式：不顯示影像，改畫測試圖樣；手勢只在本機有反應，不送出任何東西
    var isDemo: Bool = false {
        didSet {
            if oldValue != isDemo {
                applyDemoMode()
            }
        }
    }

    private let demoSink = LocalDemoSink()
    private var demoPattern: DemoPatternView?

    /// 所有回饋圖層的容器，永遠疊在影像上面
    private let feedbackLayer = CALayer()
    private let cursorLayer = CAShapeLayer()
    private let dragRing = CAShapeLayer()
    private let scrollBadge = CALayer()
    private let scrollGlyph = CAShapeLayer()

    /// 游標位置：相對於影像畫面的比例（0 到 1）
    private var cursorNorm = CGPoint(x: 0.5, y: 0.5)
    private var cursorShape = "default"
    private var cursorEmbedded = false

    /// 畫面縮放和平移（數學在 SessionDecisions 的 ZoomPan）
    private var zoomPan = ZoomPan()

    private var lastTouchPt = CGPoint.zero
    /// 這一次單指按下的位置和時間：是不是輕點看距這裡的總位移，微抖不算移動
    private var touchDownPt = CGPoint.zero
    private var touchDownTime: TimeInterval = 0
    private var isDragging = false
    private var movedBeyondTap = false

    /// 上一次輕點放開的時間和位置，用來判雙擊按住拖曳
    private var lastTapUpTime: TimeInterval = 0
    private var lastTapPt = CGPoint.zero
    /// 這一次按下是不是緊接在輕點之後（300 ms 內、位置接近），移動就進拖曳
    private var doubleTapDragCandidate = false
    /// 長按計時器：350 ms 到就按下左鍵，不等移動事件
    private var longPressWork: DispatchWorkItem?
    /// 計時器排的是哪一次手勢；手勢換了或清掉之後，舊的計時器不能再觸發
    private var gestureGeneration = 0

    private var twoFingerActive = false
    private var twoFingerTapPossible = false
    /// 雙指這次觸控鎖定的模式（未定／捲動／捏合），鎖定後不再切換
    private var twoFingerMode = TwoFingerMode.undecided
    /// 雙指開始時的中心、指距和時間（判模式和輕點用）；上一個取樣的中心和指距（算增量用）
    private var twoFingerStartCenter = CGPoint.zero
    private var twoFingerStartSpan: CGFloat = 0
    private var twoFingerDownTime: TimeInterval = 0
    private var twoFingerLastCenter = CGPoint.zero
    private var twoFingerLastSpan: CGFloat = 0
    /// 上一次雙指輕點的時間，用來判雙指雙擊重置縮放
    private var lastTwoFingerTapTime: TimeInterval = 0

    /// 三指輕點（中鍵）還成不成立：第三指按下時前兩指沒移動、沒進捲動或縮放才算
    private var threeFingerTapPossible = false
    private var threeFingerStartCenter = CGPoint.zero
    private var threeFingerDownTime: TimeInterval = 0

    private let hapticTap = UIImpactFeedbackGenerator(style: .light)

    /// Apple Pencil 這一筆的 touch；非 nil 代表筆已落下，手指事件全部忽略（防手掌誤觸）
    private var pencilTouch: UITouch?
    /// Pencil 按住的左鍵還沒放。所有清狀態路徑都要先看這個旗標送 up，不能只清 pencilTouch
    private var pencilButtonDown = false
    /// 落在黑邊而被忽略的那支筆：吞到抬起為止，不進手指手勢
    private var ignoredPencilTouch: UITouch?
    /// 手指還按在螢幕上（懸停判要不要搶游標用）
    private var fingerTouchActive = false
    /// 筆接手時還有手指按著：手指事件吞到全部抬起，不接續被作廢的舊手勢
    private var swallowFingersUntilAllLifted = false

    // 設定的快取：手指移動時不去讀 UserDefaults
    private var pointerSpeed: CGFloat = 1.0
    private var reverseScroll = false
    private var hapticsOn = true
    private var settingsObserver: NSObjectProtocol?

    private var scrollBadgeVisible = false
    private var scrollBadgeDirection: Int = -1
    private var lastScrollTime: CFTimeInterval = 0
    private var scrollHidePending = false

    private static let ringColor: UIColor = Theme.Color.accent
    private static let scrollBadgeOffset = CGPoint(x: 0, y: -34)

    override init(frame: CGRect) {
        super.init(frame: frame)
        isMultipleTouchEnabled = true
        // UI 測試靠這個名字找到遠端畫面（多指手勢要對著一個具體的元件做）；不影響 VoiceOver
        accessibilityIdentifier = "remote_session"
        backgroundColor = .black
        // 放大後的畫面可以超出邊界，靠裁切處理
        clipsToBounds = true
        layer.addSublayer(pipeline.displayLayer)

        feedbackLayer.zPosition = 10
        layer.addSublayer(feedbackLayer)

        // 拖曳中的圓環
        let dragRadius: CGFloat = 15
        dragRing.path = CGPath(
            ellipseIn: CGRect(x: -dragRadius, y: -dragRadius, width: dragRadius * 2, height: dragRadius * 2),
            transform: nil
        )
        dragRing.fillColor = RemoteTouchCanvasView.ringColor.withAlphaComponent(0.16).cgColor
        dragRing.strokeColor = RemoteTouchCanvasView.ringColor.cgColor
        dragRing.lineWidth = 2
        dragRing.opacity = 0
        feedbackLayer.addSublayer(dragRing)

        // 捲動時的小標示：圓底加兩個箭頭
        scrollBadge.bounds = CGRect(x: 0, y: 0, width: 30, height: 30)
        scrollBadge.cornerRadius = 15
        scrollBadge.backgroundColor = Theme.Color.surfaceHigh.withAlphaComponent(0.92).cgColor
        scrollBadge.borderWidth = 1
        scrollBadge.borderColor = Theme.Color.stroke.cgColor
        scrollBadge.opacity = 0
        let chevrons = CGMutablePath()
        chevrons.move(to: CGPoint(x: -5, y: -0.5))
        chevrons.addLine(to: CGPoint(x: 0, y: -5.5))
        chevrons.addLine(to: CGPoint(x: 5, y: -0.5))
        chevrons.move(to: CGPoint(x: -5, y: 5.5))
        chevrons.addLine(to: CGPoint(x: 0, y: 0.5))
        chevrons.addLine(to: CGPoint(x: 5, y: 5.5))
        scrollGlyph.path = chevrons
        scrollGlyph.fillColor = UIColor.clear.cgColor
        scrollGlyph.strokeColor = Theme.Color.textPrimary.cgColor
        scrollGlyph.lineWidth = 2
        scrollGlyph.lineCap = .round
        scrollGlyph.lineJoin = .round
        scrollGlyph.position = CGPoint(x: 15, y: 15)
        scrollBadge.addSublayer(scrollGlyph)
        feedbackLayer.addSublayer(scrollBadge)

        // 游標
        cursorLayer.fillColor = UIColor.white.cgColor
        cursorLayer.strokeColor = Theme.Color.bg.cgColor
        cursorLayer.lineWidth = 1.2
        cursorLayer.lineJoin = .round
        cursorLayer.shadowColor = UIColor.black.cgColor
        cursorLayer.shadowOpacity = 0.45
        cursorLayer.shadowRadius = 2.5
        cursorLayer.shadowOffset = CGSize(width: 0, height: 1)
        feedbackLayer.addSublayer(cursorLayer)

        applyCursorAppearance()
        loadSettings()
        settingsObserver = NotificationCenter.default.addObserver(
            forName: AppSettings.didChange,
            object: nil,
            queue: .main
        ) { [weak self] _ in
            self?.loadSettings()
        }
        hapticTap.prepare()
        // Pencil 懸停（iPad Pro + Pencil Pro/2）：筆尖還沒碰到螢幕游標就跟著走
        let hover = UIHoverGestureRecognizer(target: self, action: #selector(handleHover(_:)))
        hover.allowedTouchTypes = [NSNumber(value: UITouch.TouchType.pencil.rawValue)]
        addGestureRecognizer(hover)
    }

    @objc private func handleHover(_ recognizer: UIHoverGestureRecognizer) {
        let recognizerActive = recognizer.state == .began || recognizer.state == .changed
        guard activeSink != nil,
              StylusDecisions.hoverShouldMove(
                  pencilDown: pencilTouch != nil,
                  fingerGestureActive: fingerTouchActive || isDragging,
                  recognizerActive: recognizerActive
              ) else { return }
        moveCursorTo(point: recognizer.location(in: self), clampOutside: false)
    }

    /// 絕對定位：View 座標直接換成畫面比例，游標跳到筆尖底下並送出。回傳有沒有真的移。
    /// 不做邊緣跟隨：跟隨平移後筆尖底下內容換了，下一個取樣重算會跳、筆跡在 zoom 邊緣抖。
    /// clampOutside 為 false 時黑邊上的點忽略（落筆／懸停不誤點邊緣）；拖曳中為 true 夾邊緣。
    /// updateLayer 為 false 給 coalesced 中間取樣用：只送移動，不更新圖層。
    @discardableResult
    private func moveCursorTo(
        point: CGPoint, clampOutside: Bool = true, updateLayer: Bool = true
    ) -> Bool {
        guard let sink = activeSink else { return false }
        if !clampOutside && !StylusDecisions.isInside(point: point, in: pictureRect) {
            return false
        }
        guard let norm = StylusDecisions.norm(point: point, in: pictureRect) else { return false }
        cursorNorm = norm
        sink.pointerMove(xNorm: Float(cursorNorm.x), yNorm: Float(cursorNorm.y))
        if updateLayer { updateCursorLayer() }
        return true
    }

    /// 放開 Pencil 按住的左鍵並清旗標。沒按住就什麼都不做
    private func releasePencilButton() {
        guard pencilButtonDown else { return }
        pencilButtonDown = false
        activeSink?.mouseButton(down: false, button: 0,
                                xNorm: Float(cursorNorm.x), yNorm: Float(cursorNorm.y))
        setDragRing(visible: false)
    }

    required init?(coder: NSCoder) { fatalError() }

    deinit {
        if let observer = settingsObserver {
            NotificationCenter.default.removeObserver(observer)
        }
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        // View 尺寸變（旋轉）：倍率保留，平移在這裡重新夾一次
        zoomPan = zoomPan.clamped(baseRect: basePictureRect)
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        feedbackLayer.frame = bounds
        CATransaction.commit()
        applyZoomLayout()
        updateCursorLayer()
    }

    /// 把目前的縮放和平移套到影像（和示範圖樣）上。放大後的矩形跟原本畫面同長寬比，
    /// displayLayer 的 resizeAspect 剛好填滿，不會再留一層黑邊。
    private func applyZoomLayout() {
        let rect = zoomPan.zoomedRect(baseRect: basePictureRect)
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        pipeline.displayLayer.frame = rect
        CATransaction.commit()
        if let pattern = demoPattern, pattern.frame != rect {
            pattern.frame = rect
            pattern.setNeedsDisplay()
        }
    }

    /// pinch 手勢結束時才做 snap 歸位：進行中每個取樣都 snap 會把小步增量吃掉，
    /// 從 1 倍慢慢放大永遠長不大
    private func snapZoomAfterGesture() {
        let snapped = zoomPan.clamped(baseRect: basePictureRect)
        if snapped != zoomPan {
            zoomPan = snapped
            applyZoomLayout()
            updateCursorLayer()
        }
    }

    private func resetZoom() {
        guard zoomPan != ZoomPan() else { return }
        zoomPan = ZoomPan()
        applyZoomLayout()
        updateCursorLayer()
    }

    private func loadSettings() {
        let settings = AppSettings.shared
        pointerSpeed = settings.pointerSpeed.multiplier
        reverseScroll = settings.reverseScroll
        hapticsOn = settings.hapticsEnabled
    }

    private func applyDemoMode() {
        if isDemo {
            if demoPattern == nil {
                let pattern = DemoPatternView(frame: zoomPan.zoomedRect(baseRect: basePictureRect))
                insertSubview(pattern, at: 0)
                demoPattern = pattern
            }
            pipeline.displayLayer.isHidden = true
        } else {
            demoPattern?.removeFromSuperview()
            demoPattern = nil
            pipeline.displayLayer.isHidden = false
        }
        applyCursorAppearance()
    }

    // MARK: 主機回報的游標狀態

    /// 主機的游標形狀（CSS 游標名稱）
    func setRemoteCursorShape(_ name: String) {
        cursorShape = name
        applyCursorAppearance()
    }

    /// 主機有沒有把游標畫進畫面。有的話就不用自己再畫一個
    func setRemoteCursorEmbedded(_ embedded: Bool) {
        cursorEmbedded = embedded
        applyCursorAppearance()
    }

    /// 工作階段結束（離開、停下來、示範模式結束）：游標回到中間，縮放和手勢狀態全部清掉，
    /// 不把舊手勢帶進下一個工作階段
    func resetRemoteCursor() {
        cursorNorm = CGPoint(x: 0.5, y: 0.5)
        cursorShape = "default"
        cursorEmbedded = false
        zoomPan = ZoomPan()
        applyZoomLayout()
        clearGestureState()
        setDragRing(visible: false)
        hideScrollBadge()
        applyCursorAppearance()
    }

    /// 手勢做到一半但不能繼續（App 進背景、工作階段要關了、斷線重連換新工作階段）：
    /// 放開拖曳中的左鍵，清掉計時器和雙指／三指／雙擊狀態，這次手勢不再算點擊。
    /// 縮放和游標位置留著，重連時畫面不會跳一下（跟 Android 換工作階段一樣）。
    func cancelActiveGesture() {
        releasePencilButton()
        if isDragging {
            isDragging = false
            activeSink?.mouseButton(down: false, button: 0, xNorm: Float(cursorNorm.x), yNorm: Float(cursorNorm.y))
            setDragRing(visible: false)
        }
        clearGestureState()
        snapZoomAfterGesture()
        movedBeyondTap = true
        hideScrollBadge()
    }

    /// 清掉一次手勢的全部暫存狀態（不碰游標位置和縮放）。
    /// Pencil 的鍵在這裡先放掉，任何清狀態路徑都不會把按住的左鍵留在 host 上。
    private func clearGestureState() {
        releasePencilButton()
        // 手指拖曳的左鍵也先放：筆接手走這裡作廢手指手勢，不能只清旗標把鍵留在 host
        releaseDragIfNeeded()
        gestureGeneration &+= 1
        longPressWork?.cancel()
        longPressWork = nil
        isDragging = false
        doubleTapDragCandidate = false
        lastTapUpTime = 0
        lastTwoFingerTapTime = 0
        twoFingerActive = false
        twoFingerTapPossible = false
        twoFingerMode = .undecided
        threeFingerTapPossible = false
        pencilTouch = nil
        ignoredPencilTouch = nil
        fingerTouchActive = false
        swallowFingersUntilAllLifted = false
    }

    /// 在游標的位置放一次點擊的波紋（效能量測的腳本用）
    func pulseForProbe() {
        playTapRipple(double: false)
    }

    // MARK: 座標

    private var activeSink: RemoteInputSink? {
        if isDemo {
            return demoSink
        }
        guard let sink = inputSink, sink.isInputActive else { return nil }
        return sink
    }

    /// 沒縮放時影像畫面在 View 裡佔的矩形（等比例置中，跟 displayLayer 的 resizeAspect 一樣）。
    /// 還不知道畫面大小時是整個 View。縮放和平移都以這個矩形為基準。
    private var basePictureRect: CGRect {
        guard let size = videoPictureSize,
              let videoW = UInt32(exactly: size.width.rounded()),
              let videoH = UInt32(exactly: size.height.rounded()),
              videoW > 0, videoH > 0,
              bounds.width > 0, bounds.height > 0 else {
            return bounds
        }
        var x: Float = 0
        var y: Float = 0
        var w: Float = 0
        var h: Float = 0
        let ok = tr_video_rect_in_view(videoW, videoH, Float(bounds.width), Float(bounds.height), &x, &y, &w, &h)
        guard ok, w > 0, h > 0 else { return bounds }
        return CGRect(
            x: bounds.minX + CGFloat(x),
            y: bounds.minY + CGFloat(y),
            width: CGFloat(w),
            height: CGFloat(h)
        )
    }

    /// 套上縮放和平移後，影像畫面實際佔的矩形（可以超出 View 邊界）
    private var pictureRect: CGRect {
        zoomPan.zoomedRect(baseRect: basePictureRect)
    }

    private var cursorPoint: CGPoint {
        TrackpadCursor.position(of: cursorNorm, in: pictureRect)
    }

    private func updateCursorLayer() {
        let point: CGPoint = cursorPoint
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        cursorLayer.position = point
        dragRing.position = point
        if scrollBadgeVisible {
            scrollBadge.position = CGPoint(
                x: point.x + RemoteTouchCanvasView.scrollBadgeOffset.x,
                y: point.y + RemoteTouchCanvasView.scrollBadgeOffset.y
            )
        }
        CATransaction.commit()
    }

    private static let arrowPath: CGPath = {
        // 箭頭的尖端在 (0, 0)，也就是游標真正指的位置
        let path = CGMutablePath()
        path.move(to: CGPoint(x: 0, y: 0))
        path.addLine(to: CGPoint(x: 0, y: 17))
        path.addLine(to: CGPoint(x: 4.2, y: 13.2))
        path.addLine(to: CGPoint(x: 7.2, y: 20))
        path.addLine(to: CGPoint(x: 10, y: 18.8))
        path.addLine(to: CGPoint(x: 7.1, y: 12.2))
        path.addLine(to: CGPoint(x: 12.6, y: 12.2))
        path.closeSubpath()
        return path
    }()

    private static let textBarPath: CGPath = CGPath(
        roundedRect: CGRect(x: -1.5, y: -9, width: 3, height: 18),
        cornerWidth: 1.5,
        cornerHeight: 1.5,
        transform: nil
    )

    private func applyCursorAppearance() {
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        // 文字游標畫成一條直線，其他都畫箭頭
        let path: CGPath = (cursorShape == "text")
            ? RemoteTouchCanvasView.textBarPath
            : RemoteTouchCanvasView.arrowPath
        cursorLayer.path = path
        cursorLayer.shadowPath = path
        // 主機自己畫了游標就不重複畫；主機把游標藏起來時留一個淡的，免得找不到位置
        cursorLayer.isHidden = cursorEmbedded && !isDemo
        cursorLayer.opacity = (cursorShape == "none") ? 0.35 : 1.0
        CATransaction.commit()
        updateCursorLayer()
    }

    /// 手指移動 (dx, dy) 點：游標在影像畫面的範圍內跟著移動，比例以放大後的畫面矩形為準
    /// （放大時同樣的手指距離游標走得更細）。放大時游標越過邊距，畫面同幀平移跟著走，
    /// 拖曳中也一樣；邊距內不動。
    private func applyDelta(dx: CGFloat, dy: CGFloat) {
        guard bounds.width > 0, bounds.height > 0, let sink = activeSink else { return }
        cursorNorm = TrackpadCursor.advance(
            cursorNorm,
            dx: dx,
            dy: dy,
            pictureSize: pictureRect.size,
            speed: pointerSpeed
        )
        let followed = zoomPan.following(cursor: cursorNorm, baseRect: basePictureRect)
        if followed != zoomPan {
            zoomPan = followed
            applyZoomLayout()
        }
        sink.pointerMove(xNorm: Float(cursorNorm.x), yNorm: Float(cursorNorm.y))
        updateCursorLayer()
    }

    // MARK: 回饋

    private func tapHaptic() {
        if hapticsOn {
            hapticTap.impactOccurred()
        }
    }

    /// 點擊的波紋：一圈從小放大、同時淡掉。右鍵是兩圈
    private func playTapRipple(double: Bool) {
        let point: CGPoint = cursorPoint
        addRipple(at: point, radius: 20, delay: 0)
        if double {
            addRipple(at: point, radius: 30, delay: 0.06)
        }
    }

    private func addRipple(at point: CGPoint, radius: CGFloat, delay: CFTimeInterval) {
        let ring = CAShapeLayer()
        ring.path = CGPath(
            ellipseIn: CGRect(x: -radius, y: -radius, width: radius * 2, height: radius * 2),
            transform: nil
        )
        ring.fillColor = UIColor.clear.cgColor
        ring.strokeColor = RemoteTouchCanvasView.ringColor.cgColor
        ring.lineWidth = 2
        ring.opacity = 0

        CATransaction.begin()
        CATransaction.setDisableActions(true)
        ring.position = point
        feedbackLayer.insertSublayer(ring, below: cursorLayer)
        CATransaction.commit()

        let scale = CABasicAnimation(keyPath: "transform.scale")
        scale.fromValue = 0.35
        scale.toValue = 1.0
        let fade = CAKeyframeAnimation(keyPath: "opacity")
        fade.values = [0.0, 0.95, 0.0]
        fade.keyTimes = [0.0, 0.25, 1.0]
        let group = CAAnimationGroup()
        group.animations = [scale, fade]
        group.duration = 0.18
        group.beginTime = ring.convertTime(CACurrentMediaTime(), from: nil) + delay
        group.fillMode = .backwards
        group.timingFunction = CAMediaTimingFunction(name: .easeOut)
        group.isRemovedOnCompletion = true

        CATransaction.begin()
        CATransaction.setCompletionBlock {
            ring.removeFromSuperlayer()
        }
        ring.add(group, forKey: "ripple")
        CATransaction.commit()
    }

    private func setDragRing(visible: Bool) {
        CATransaction.begin()
        CATransaction.setAnimationDuration(0.12)
        dragRing.opacity = visible ? 1.0 : 0.0
        CATransaction.commit()
    }

    /// 兩指捲動時在游標上方顯示方向；停下來一下子就淡掉
    private func showScrollBadge(fingerDx: CGFloat, fingerDy: CGFloat) {
        let direction: Int
        if abs(fingerDy) >= abs(fingerDx) {
            direction = fingerDy < 0 ? 0 : 2
        } else {
            direction = fingerDx > 0 ? 1 : 3
        }
        lastScrollTime = CACurrentMediaTime()

        if direction != scrollBadgeDirection || !scrollBadgeVisible {
            let point: CGPoint = cursorPoint
            CATransaction.begin()
            CATransaction.setDisableActions(true)
            if direction != scrollBadgeDirection {
                scrollBadgeDirection = direction
                scrollGlyph.transform = CATransform3DMakeRotation(CGFloat(direction) * CGFloat.pi / 2, 0, 0, 1)
            }
            scrollBadge.position = CGPoint(
                x: point.x + RemoteTouchCanvasView.scrollBadgeOffset.x,
                y: point.y + RemoteTouchCanvasView.scrollBadgeOffset.y
            )
            CATransaction.commit()
        }
        if !scrollBadgeVisible {
            scrollBadgeVisible = true
            CATransaction.begin()
            CATransaction.setAnimationDuration(0.1)
            scrollBadge.opacity = 1.0
            CATransaction.commit()
        }
        scheduleScrollBadgeHide()
    }

    private func scheduleScrollBadgeHide() {
        guard !scrollHidePending else { return }
        scrollHidePending = true
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.25) { [weak self] in
            guard let self = self else { return }
            self.scrollHidePending = false
            guard self.scrollBadgeVisible else { return }
            if CACurrentMediaTime() - self.lastScrollTime >= 0.22 {
                self.hideScrollBadge()
            } else {
                self.scheduleScrollBadgeHide()
            }
        }
    }

    private func hideScrollBadge() {
        guard scrollBadgeVisible else { return }
        scrollBadgeVisible = false
        CATransaction.begin()
        CATransaction.setAnimationDuration(0.16)
        scrollBadge.opacity = 0.0
        CATransaction.commit()
    }

    // MARK: 觸控

    override func touchesBegan(_ touches: Set<UITouch>, with event: UIEvent?) {
        // Pencil 落筆：絕對定位＋按住左鍵，不進手指手勢判讀。Pencil 永遠左鍵，
        // squeeze／barrel roll 沒接（host 也沒欄位），沒有右鍵
        if let pencil = touches.first(where: { $0.type == .pencil }) {
            guard let sink = activeSink else { return }
            // 筆接手完整作廢手指手勢：放拖曳鍵、取消長按、清雙指／三指／雙擊狀態；
            // 還有手指按著的話吞到全部抬起，筆抬起後手指不接續舊手勢
            let fingersWereDown = fingerTouchActive
                || touchesDown(event, fallback: touches).contains { $0.type != .pencil }
            clearGestureState()
            swallowFingersUntilAllLifted = fingersWereDown
            if !moveCursorTo(point: pencil.location(in: self), clampOutside: false) {
                // 黑邊或畫面還沒量好：不送 down、不進筆狀態，這支筆吞到抬起
                ignoredPencilTouch = pencil
                return
            }
            pencilTouch = pencil
            pencilButtonDown = true
            sink.mouseButton(down: true, button: 0,
                             xNorm: Float(cursorNorm.x), yNorm: Float(cursorNorm.y))
            setDragRing(visible: true)
            return
        }
        if pencilTouch != nil || ignoredPencilTouch != nil {
            // 筆落下期間壓上來的手指（手掌）：筆抬起後也吞到全部抬起，不接續任何手勢
            swallowFingersUntilAllLifted = true
            return
        }
        if swallowFingersUntilAllLifted { return }
        fingerTouchActive = true
        guard activeSink != nil else {
            // 沒有工作階段時開始的手勢，放開時不能算成點擊
            clearGestureState()
            movedBeyondTap = true
            return
        }
        let down = touchesDown(event, fallback: touches)
        if down.count == touches.count, let first = touches.first {
            // 螢幕上的手指全部是這一刻才放下的：新的一次手勢，上一次留下的狀態不能帶過來
            // （兩指同時落下時也走這裡，不然前一次點擊留下的 movedBeyondTap 會把雙指輕點吃掉）
            gestureGeneration &+= 1
            longPressWork?.cancel()
            longPressWork = nil
            isDragging = false
            movedBeyondTap = false
            twoFingerActive = false
            twoFingerTapPossible = false
            twoFingerMode = .undecided
            threeFingerTapPossible = false
            lastTouchPt = first.location(in: self)
            touchDownPt = lastTouchPt
            touchDownTime = first.timestamp
            doubleTapDragCandidate = GestureTiming.isDoubleTapCandidate(
                elapsed: first.timestamp - lastTapUpTime,
                distance: hypot(lastTouchPt.x - lastTapPt.x, lastTouchPt.y - lastTapPt.y)
            )
            if down.count == 1 {
                scheduleLongPress()
            }
        }
        if down.count == 2 {
            beginTwoFinger(down, timestamp: touches.first?.timestamp ?? touchDownTime)
        } else if down.count >= 3 {
            beginThreeFinger(down, timestamp: touches.first?.timestamp ?? touchDownTime)
        }
    }

    /// 第二指落下：取消長按和雙擊拖曳候選，拖曳中就先放開左鍵，
    /// 記下中心和指距當判模式的起點。第一指已經在移游標的話，這次雙指就不算輕點。
    private func beginTwoFinger(_ down: [UITouch], timestamp: TimeInterval) {
        longPressWork?.cancel()
        longPressWork = nil
        doubleTapDragCandidate = false
        releaseDragIfNeeded()
        twoFingerActive = true
        twoFingerTapPossible = !movedBeyondTap
        twoFingerMode = .undecided
        twoFingerStartCenter = centroid(of: down)
        twoFingerStartSpan = span(of: down)
        twoFingerLastCenter = twoFingerStartCenter
        twoFingerLastSpan = twoFingerStartSpan
        twoFingerDownTime = timestamp
        movedBeyondTap = true
    }

    /// 第三指（或更多）落下：前兩指還沒移動或進模式的話，輕點算中鍵；四指以上什麼都不算
    private func beginThreeFinger(_ down: [UITouch], timestamp: TimeInterval) {
        longPressWork?.cancel()
        longPressWork = nil
        doubleTapDragCandidate = false
        releaseDragIfNeeded()
        // 三指同時落下時還沒經過雙指階段（movedBeyondTap 還是 false），一樣算輕點候選
        threeFingerTapPossible = down.count == 3 && twoFingerMode == .undecided
            && (twoFingerTapPossible || !movedBeyondTap)
        threeFingerStartCenter = centroid(of: down)
        threeFingerDownTime = timestamp
        twoFingerTapPossible = false
        twoFingerMode = .undecided
        movedBeyondTap = true
    }

    private func scheduleLongPress() {
        longPressWork?.cancel()
        let generation = gestureGeneration
        let work = DispatchWorkItem { [weak self] in
            guard let self = self, self.gestureGeneration == generation else { return }
            self.longPressWork = nil
            // 計時到就按住左鍵，不等移動事件；已經在移動、拖曳或雙指就不算長按
            if !self.movedBeyondTap && !self.isDragging && !self.twoFingerActive {
                self.startDrag()
            }
        }
        longPressWork = work
        DispatchQueue.main.asyncAfter(deadline: .now() + GestureTiming.longPress, execute: work)
    }

    /// 按住左鍵開始拖曳。長按計時到、或雙擊第二下移動時呼叫
    private func startDrag() {
        guard !isDragging, let sink = activeSink else { return }
        longPressWork?.cancel()
        longPressWork = nil
        isDragging = true
        movedBeyondTap = true
        sink.mouseButton(down: true, button: 0, xNorm: Float(cursorNorm.x), yNorm: Float(cursorNorm.y))
        tapHaptic()
        setDragRing(visible: true)
    }

    private func releaseDragIfNeeded() {
        guard isDragging else { return }
        isDragging = false
        activeSink?.mouseButton(down: false, button: 0, xNorm: Float(cursorNorm.x), yNorm: Float(cursorNorm.y))
        setDragRing(visible: false)
    }

    override func touchesMoved(_ touches: Set<UITouch>, with event: UIEvent?) {
        if let pencil = pencilTouch {
            // coalesced 取樣逐點送，筆跡不走折線（predicted 沒呼叫，不預測）；
            // coalesced 回的是歷史快照物件，不能用 touches.contains 過濾，會把中間點全殺掉。
            // force/altitude 主機還沒欄位收，不讀
            let samples = event?.coalescedTouches(for: pencil) ?? [pencil]
            for (offset, sample) in samples.enumerated() {
                moveCursorTo(
                    point: sample.location(in: self),
                    updateLayer: offset == samples.count - 1
                )
            }
            return
        }
        if ignoredPencilTouch != nil || swallowFingersUntilAllLifted { return }
        guard let sink = activeSink, let primary = touches.first else { return }
        let down = touchesDown(event, fallback: touches)
        if down.count == 1 {
            // 拿滿 ProMotion 120Hz / 240Hz coalescedTouches 觸控採樣
            let samples = event?.coalescedTouches(for: primary) ?? [primary]
            for sample in samples {
                let pt = sample.location(in: self)
                if !movedBeyondTap
                    && hypot(pt.x - touchDownPt.x, pt.y - touchDownPt.y) > GestureTiming.touchSlop {
                    // 距按下點的總位移超過門檻才算移動，微抖不會擋住長按
                    movedBeyondTap = true
                    if doubleTapDragCandidate && !isDragging {
                        startDrag()
                    } else {
                        longPressWork?.cancel()
                        longPressWork = nil
                    }
                }
                applyDelta(dx: pt.x - lastTouchPt.x, dy: pt.y - lastTouchPt.y)
                lastTouchPt = pt
            }
        } else if down.count == 2 && twoFingerActive {
            moveTwoFinger(down, sink: sink)
        } else if down.count >= 3 {
            let center = centroid(of: down)
            if hypot(center.x - threeFingerStartCenter.x, center.y - threeFingerStartCenter.y)
                > GestureTiming.touchSlop {
                threeFingerTapPossible = false
            }
            movedBeyondTap = true
        }
    }

    private func moveTwoFinger(_ down: [UITouch], sink: RemoteInputSink) {
        // 用兩指的中點和指距算：touches.first 每次可能是不同的手指，拿它算會亂跳
        let center = centroid(of: down)
        let currentSpan = span(of: down)
        movedBeyondTap = true
        // 「自然」是原本的方向；設定成反向就整個反過來
        let sign: CGFloat = reverseScroll ? 1.0 : -1.0

        var justLockedScroll = false
        if twoFingerMode == .undecided {
            twoFingerMode = TwoFingerMode.decide(
                spanDelta: abs(currentSpan - twoFingerStartSpan),
                centerDelta: hypot(
                    center.x - twoFingerStartCenter.x,
                    center.y - twoFingerStartCenter.y
                )
            )
            if twoFingerMode != .undecided {
                twoFingerTapPossible = false
            }
            if twoFingerMode == .scroll {
                justLockedScroll = true
                // 門檻內累積的位移一次送出，捲動不跳一截
                let dx = sign * (center.x - twoFingerStartCenter.x)
                let dy = sign * (center.y - twoFingerStartCenter.y)
                sink.wheel(dx: Float(dx), dy: Float(dy), pixelUnits: true)
                showScrollBadge(fingerDx: center.x - twoFingerStartCenter.x,
                                fingerDy: center.y - twoFingerStartCenter.y)
            }
        }

        if twoFingerMode == .pinch, twoFingerLastSpan > 0, currentSpan > 0 {
            zoomPan = zoomPan.pinched(
                spanRatio: currentSpan / twoFingerLastSpan,
                fromCenter: twoFingerLastCenter,
                toCenter: center,
                baseRect: basePictureRect
            )
            applyZoomLayout()
            updateCursorLayer()
        } else if twoFingerMode == .scroll {
            let fingerDx = center.x - twoFingerLastCenter.x
            let fingerDy = center.y - twoFingerLastCenter.y
            // 鎖定捲動的那個取樣，累積量已經在上面送過了，不要再送一次增量
            if !justLockedScroll && (fingerDx != 0 || fingerDy != 0) {
                sink.wheel(dx: Float(sign * fingerDx), dy: Float(sign * fingerDy), pixelUnits: true)
                showScrollBadge(fingerDx: fingerDx, fingerDy: fingerDy)
            }
        }
        twoFingerLastCenter = center
        twoFingerLastSpan = currentSpan
    }

    override func touchesEnded(_ touches: Set<UITouch>, with event: UIEvent?) {
        endTouches(touches, with: event, cancelled: false)
    }

    override func touchesCancelled(_ touches: Set<UITouch>, with event: UIEvent?) {
        endTouches(touches, with: event, cancelled: true)
    }

    private func endTouches(_ touches: Set<UITouch>, with event: UIEvent?, cancelled: Bool) {
        if let ignored = ignoredPencilTouch, touches.contains(ignored) {
            ignoredPencilTouch = nil
        }
        let liftedPencil = liftPencilIfNeeded(touches)
        if pencilTouch != nil || ignoredPencilTouch != nil { return }
        if swallowFingersUntilAllLifted {
            // 被作廢的手指還按著就繼續吞；全部抬起才解除，之後的新觸控照常
            let remaining = touchesDown(event, fallback: []).filter { !touches.contains($0) }
            if remaining.isEmpty {
                swallowFingersUntilAllLifted = false
                fingerTouchActive = false
            }
            return
        }
        if liftedPencil { return }
        liftTouches(touches, with: event, cancelled: cancelled)
        if touchesDown(event, fallback: []).filter({ !touches.contains($0) }).isEmpty {
            fingerTouchActive = false
        }
    }

    /// Pencil 抬筆／取消：最後位置送到，放開左鍵。回傳 true 代表這批事件是筆的
    private func liftPencilIfNeeded(_ touches: Set<UITouch>) -> Bool {
        guard let pencil = pencilTouch, touches.contains(pencil) else { return false }
        moveCursorTo(point: pencil.location(in: self))
        releasePencilButton()
        pencilTouch = nil
        return true
    }

    /// 還按在螢幕上的手指（放開或取消的不算）
    private func touchesDown(_ event: UIEvent?, fallback: Set<UITouch>) -> [UITouch] {
        let all = event?.allTouches ?? fallback
        return Array(all).filter { $0.phase != .ended && $0.phase != .cancelled }
    }

    private func centroid(of list: [UITouch]) -> CGPoint {
        if list.isEmpty { return lastTouchPt }
        var x: CGFloat = 0.0
        var y: CGFloat = 0.0
        for touch in list {
            let pt = touch.location(in: self)
            x += pt.x
            y += pt.y
        }
        return CGPoint(x: x / CGFloat(list.count), y: y / CGFloat(list.count))
    }

    private func span(of list: [UITouch]) -> CGFloat {
        guard list.count >= 2 else { return 0 }
        let a = list[0].location(in: self)
        let b = list[1].location(in: self)
        return hypot(a.x - b.x, a.y - b.y)
    }

    private func click(button: UInt8, sink: RemoteInputSink) {
        sink.mouseButton(down: true, button: button, xNorm: Float(cursorNorm.x), yNorm: Float(cursorNorm.y))
        sink.mouseButton(down: false, button: button, xNorm: Float(cursorNorm.x), yNorm: Float(cursorNorm.y))
    }

    private func liftTouches(_ touches: Set<UITouch>, with event: UIEvent?, cancelled: Bool) {
        let remaining = touchesDown(event, fallback: []).filter { !touches.contains($0) }
        let liftedCount = remaining.count + touches.count
        let liftTime = touches.first?.timestamp ?? touchDownTime

        if liftedCount >= 3 {
            if threeFingerTapPossible && !cancelled,
               GestureTiming.isMultiTap(duration: liftTime - threeFingerDownTime),
               let sink = activeSink {
                // 三指輕點 = 中鍵點一下。放開時才送，移動過或按太久就不算
                click(button: 1, sink: sink)
                tapHaptic()
                playTapRipple(double: true)
            }
            threeFingerTapPossible = false
            twoFingerTapPossible = false
            twoFingerMode = .undecided
            movedBeyondTap = true
        } else if liftedCount == 2 && twoFingerActive {
            if twoFingerTapPossible && !cancelled,
               GestureTiming.isMultiTap(duration: liftTime - twoFingerDownTime),
               let sink = activeSink {
                if zoomPan.isZoomed
                    && GestureTiming.isSecondMultiTap(elapsedSinceLast: liftTime - lastTwoFingerTapTime) {
                    // 放大時雙指雙擊：重置縮放，這一下不送右鍵
                    resetZoom()
                    tapHaptic()
                    lastTwoFingerTapTime = 0
                } else {
                    // 雙指輕點 = 右鍵點一下。放開時才送，雙指捲動才不會先多按一次右鍵
                    click(button: 2, sink: sink)
                    tapHaptic()
                    playTapRipple(double: true)
                    lastTwoFingerTapTime = liftTime
                }
            }
            twoFingerActive = false
            twoFingerTapPossible = false
            twoFingerMode = .undecided
            snapZoomAfterGesture()
            hideScrollBadge()
            movedBeyondTap = true
        }

        if remaining.count == 2 {
            // 三指抬起一指、還剩兩指：雙指起點從現在的位置重新算，
            // 之後捏合／捲動才不會拿舊起點跳一截；這兩指放開不算輕點
            twoFingerActive = true
            twoFingerTapPossible = false
            twoFingerMode = .undecided
            twoFingerStartCenter = centroid(of: remaining)
            twoFingerStartSpan = span(of: remaining)
            twoFingerLastCenter = twoFingerStartCenter
            twoFingerLastSpan = twoFingerStartSpan
            twoFingerDownTime = liftTime
            movedBeyondTap = true
            return
        }
        if let rest = remaining.first {
            // 還有手指留在螢幕上：從它現在的位置接著算，放開時不算點擊
            lastTouchPt = rest.location(in: self)
            touchDownPt = lastTouchPt
            movedBeyondTap = true
            longPressWork?.cancel()
            longPressWork = nil
            doubleTapDragCandidate = false
            return
        }
        finishGesture(cancelled: cancelled, liftTime: liftTime)
    }

    private func finishGesture(cancelled: Bool, liftTime: TimeInterval) {
        longPressWork?.cancel()
        longPressWork = nil
        let sink = activeSink
        if isDragging {
            // 就算工作階段剛好沒了也要把狀態清掉，不然下一次手勢會以為還在拖
            releaseDragIfNeeded()
            lastTapUpTime = 0
        } else if !cancelled && !movedBeyondTap, let sink = sink {
            // 輕點，或雙擊的第二下（沒移動就放開，雙擊成立）
            click(button: 0, sink: sink)
            tapHaptic()
            playTapRipple(double: false)
            if doubleTapDragCandidate {
                lastTapUpTime = 0
            } else {
                lastTapUpTime = liftTime
                lastTapPt = lastTouchPt
            }
            // 第二根手指放開時不要再點一次
            movedBeyondTap = true
        } else {
            lastTapUpTime = 0
        }
        doubleTapDragCandidate = false
        twoFingerActive = false
        twoFingerTapPossible = false
        twoFingerMode = .undecided
        threeFingerTapPossible = false
        hideScrollBadge()
    }
}
