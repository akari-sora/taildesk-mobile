import UIKit

final class RemoteTouchCanvasView: UIView {
    var sessionHandle: OpaquePointer?
    let pipeline = VideoDecoderPipeline()

    private let cursorDot = CALayer()
    private var cursorNorm = CGPoint(x: 0.5, y: 0.5)
    private var lastTouchPt = CGPoint.zero
    private var touchDownTime: TimeInterval = 0
    private var isDragging = false
    private var movedBeyondTap = false
    private let hapticTap = UIImpactFeedbackGenerator(style: .light)

    override init(frame: CGRect) {
        super.init(frame: frame)
        isMultipleTouchEnabled = true
        backgroundColor = .black
        layer.addSublayer(pipeline.displayLayer)

        cursorDot.bounds = CGRect(x: 0, y: 0, width: 12, height: 12)
        cursorDot.cornerRadius = 6
        cursorDot.backgroundColor = UIColor.white.cgColor
        cursorDot.borderWidth = 1.5
        cursorDot.borderColor = UIColor.black.cgColor
        layer.addSublayer(cursorDot)
        hapticTap.prepare()
    }

    required init?(coder: NSCoder) { fatalError() }

    override func layoutSubviews() {
        super.layoutSubviews()
        pipeline.displayLayer.frame = bounds
        updateCursorLayer()
    }

    private func updateCursorLayer() {
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        cursorDot.position = CGPoint(x: cursorNorm.x * bounds.width, y: cursorNorm.y * bounds.height)
        CATransaction.commit()
    }

    private func applyDelta(dx: CGFloat, dy: CGFloat) {
        guard bounds.width > 0, bounds.height > 0, let h = sessionHandle else { return }
        let dist = hypot(dx, dy)
        let gain = min(2.6, 1.0 + dist / 16.0)
        cursorNorm.x = min(1.0, max(0.0, cursorNorm.x + (dx * gain) / bounds.width))
        cursorNorm.y = min(1.0, max(0.0, cursorNorm.y + (dy * gain) / bounds.height))
        tr_session_pointer_move(h, Float(cursorNorm.x), Float(cursorNorm.y))
        updateCursorLayer()
    }

    override func touchesBegan(_ touches: Set<UITouch>, with event: UIEvent?) {
        guard let h = sessionHandle else { return }
        let allTouches = event?.allTouches ?? touches
        if allTouches.count == 2 && !movedBeyondTap {
            hapticTap.impactOccurred()
            tr_session_mouse_button(h, true, 2, Float(cursorNorm.x), Float(cursorNorm.y))
            tr_session_mouse_button(h, false, 2, Float(cursorNorm.x), Float(cursorNorm.y))
            movedBeyondTap = true
            return
        }
        if let first = touches.first, allTouches.count == 1 {
            lastTouchPt = first.location(in: self)
            touchDownTime = first.timestamp
            isDragging = false
            movedBeyondTap = false
        }
    }

    override func touchesMoved(_ touches: Set<UITouch>, with event: UIEvent?) {
        guard let h = sessionHandle, let primary = touches.first else { return }
        let allTouches = event?.allTouches ?? touches

        if allTouches.count == 1 {
            // 拿滿 ProMotion 120Hz / 240Hz coalescedTouches 觸控採樣
            let samples = event?.coalescedTouches(for: primary) ?? [primary]
            for sample in samples {
                let pt = sample.location(in: self)
                let dx = pt.x - lastTouchPt.x
                let dy = pt.y - lastTouchPt.y
                if !movedBeyondTap && (sample.timestamp - touchDownTime) > 0.42 {
                    isDragging = true
                    movedBeyondTap = true
                    hapticTap.impactOccurred()
                    tr_session_mouse_button(h, true, 0, Float(cursorNorm.x), Float(cursorNorm.y))
                }
                if hypot(dx, dy) > 2.0 { movedBeyondTap = true }
                applyDelta(dx: dx, dy: dy)
                lastTouchPt = pt
            }
        } else if allTouches.count == 2 {
            let pt = primary.location(in: self)
            let dx = -(pt.x - lastTouchPt.x)
            let dy = -(pt.y - lastTouchPt.y)
            tr_session_wheel(h, Float(dx), Float(dy), true)
            lastTouchPt = pt
            movedBeyondTap = true
        }
    }

    override func touchesEnded(_ touches: Set<UITouch>, with event: UIEvent?) {
        finishGesture(cancelled: false)
    }

    override func touchesCancelled(_ touches: Set<UITouch>, with event: UIEvent?) {
        finishGesture(cancelled: true)
    }

    private func finishGesture(cancelled: Bool) {
        guard let h = sessionHandle else { return }
        if isDragging {
            tr_session_mouse_button(h, false, 0, Float(cursorNorm.x), Float(cursorNorm.y))
            isDragging = false
        } else if !cancelled && !movedBeyondTap {
            hapticTap.impactOccurred()
            tr_session_mouse_button(h, true, 0, Float(cursorNorm.x), Float(cursorNorm.y))
            tr_session_mouse_button(h, false, 0, Float(cursorNorm.x), Float(cursorNorm.y))
        }
    }
}
