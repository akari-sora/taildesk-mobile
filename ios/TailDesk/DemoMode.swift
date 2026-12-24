import UIKit

/// 示範模式：不連網路、不建立工作階段，只是讓連線中的畫面在沒有主機時也看得到。
/// 頂端列一直會有「示範模式」的標示，測試圖樣的角落也有「示範畫面」的小標籤。
///
/// 也可以用啟動參數直接開到某個狀態（自動化截圖用）：
///     xcrun simctl launch booted com.example.taildesk -demo keys
enum DemoState: String, CaseIterable {
    /// 連線頁（就是平常的連線頁）
    case connect
    /// 連線頁加一則範例錯誤訊息
    case error
    case connecting
    case reconnecting
    case unstable
    case session
    /// 已連線，特殊按鍵列和文字列打開，Ctrl 亮著
    case keys
    /// 連線頁上面打開設定
    case settings

    /// 啟動參數 `-demo <state>`；沒有給或認不得就是 nil
    static var launchState: DemoState? {
        guard let raw = UserDefaults.standard.string(forKey: "demo") else { return nil }
        return DemoState(rawValue: raw.trimmingCharacters(in: .whitespacesAndNewlines).lowercased())
    }

    /// 這個狀態是不是要顯示工作階段頁
    var showsSessionPage: Bool {
        switch self {
        case .connect, .error, .settings:
            return false
        case .connecting, .reconnecting, .unstable, .session, .keys:
            return true
        }
    }

    /// 對應到畫面要呈現的連線狀態
    var sessionState: SessionController.State {
        switch self {
        case .connecting:
            return .connecting
        case .reconnecting:
            return .reconnecting(attempt: 2, waiting: true)
        case .unstable:
            return .unstable
        case .connect, .error, .settings, .session, .keys:
            return .connected
        }
    }

    static var hostLabel: String { L("demo_host") }
    static var sampleError: String { L("demo_sample_error") }
    static var sampleErrorCaption: String { L("demo_sample_caption") }
}

/// 示範模式用的測試圖樣：深色格線、色條和角落的小標籤。整張都是 App 自己畫的，不是主機畫面。
final class DemoPatternView: UIView {
    override init(frame: CGRect) {
        super.init(frame: frame)
        isOpaque = true
        isUserInteractionEnabled = false
        contentMode = .redraw
        backgroundColor = UIColor(hex: 0x0E1218)
    }

    required init?(coder: NSCoder) { fatalError() }

    override func draw(_ rect: CGRect) {
        guard let context = UIGraphicsGetCurrentContext() else { return }
        let size: CGSize = bounds.size
        guard size.width > 0, size.height > 0 else { return }

        context.setFillColor(UIColor(hex: 0x0E1218).cgColor)
        context.fill(bounds)

        // 格線
        let step: CGFloat = 40
        context.setLineWidth(1)
        context.setStrokeColor(UIColor(hex: 0x1C232E).cgColor)
        var x: CGFloat = 0.5
        while x < size.width {
            context.move(to: CGPoint(x: x, y: 0))
            context.addLine(to: CGPoint(x: x, y: size.height))
            x += step
        }
        var y: CGFloat = 0.5
        while y < size.height {
            context.move(to: CGPoint(x: 0, y: y))
            context.addLine(to: CGPoint(x: size.width, y: y))
            y += step
        }
        context.strokePath()

        // 色條
        let bars: [UInt32] = [0xEEF2F7, 0xFBBF24, 0x22D3EE, 0x34D399, 0xC084FC, 0xF87171, 0x4F8CFF, 0x6B7786]
        let barsWidth: CGFloat = min(size.width - 40, 520)
        let barHeight: CGFloat = min(72, size.height * 0.14)
        let barsX: CGFloat = (size.width - barsWidth) / 2
        let barsY: CGFloat = (size.height - barHeight) / 2
        let barWidth: CGFloat = barsWidth / CGFloat(bars.count)
        let barsRect = CGRect(x: barsX, y: barsY, width: barsWidth, height: barHeight)
        context.saveGState()
        UIBezierPath(roundedRect: barsRect, cornerRadius: 10).addClip()
        for (index, hex) in bars.enumerated() {
            context.setFillColor(UIColor(hex: hex).cgColor)
            context.fill(CGRect(
                x: barsX + CGFloat(index) * barWidth,
                y: barsY,
                width: barWidth + 0.5,
                height: barHeight
            ))
        }
        context.restoreGState()

        // 角落的小標籤：這張是 App 自己畫的，不是主機畫面
        let tag = L("demo_pattern_text") as NSString
        let tagAttributes: [NSAttributedString.Key: Any] = [
            .font: UIFont.systemFont(ofSize: 11, weight: .medium),
            .foregroundColor: Theme.Color.textSecondary,
        ]
        let tagSize: CGSize = tag.size(withAttributes: tagAttributes)
        let padX: CGFloat = 8
        let padY: CGFloat = 4
        let tagRect = CGRect(
            x: 12,
            y: size.height - tagSize.height - padY * 2 - 12,
            width: tagSize.width + padX * 2,
            height: tagSize.height + padY * 2
        )
        context.setFillColor(UIColor(hex: 0x1C232E).cgColor)
        UIBezierPath(roundedRect: tagRect, cornerRadius: tagRect.height / 2).fill()
        tag.draw(at: CGPoint(x: tagRect.minX + padX, y: tagRect.minY + padY), withAttributes: tagAttributes)
    }
}
