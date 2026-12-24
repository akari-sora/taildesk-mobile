import CoreGraphics
import Foundation

/// 使用者的偏好設定，存在 UserDefaults（鍵都以 taildesk. 開頭）。
/// 這裡只放操作手感的選項，不放主機位址、權杖這類東西。
enum PointerSpeed: Int, CaseIterable {
    case slow = 0
    case standard = 1
    case fast = 2

    var multiplier: CGFloat {
        switch self {
        case .slow:
            return 0.7
        case .standard:
            return 1.0
        case .fast:
            return 1.4
        }
    }

    var title: String {
        switch self {
        case .slow:
            return L("speed_slow")
        case .standard:
            return L("speed_normal")
        case .fast:
            return L("speed_fast")
        }
    }
}

/// 文字輸入的送法。沒選過（nil）時依主機平台決定：Linux 用按鍵、其他用文字。
/// 選過之後以選擇為準，重連也套用同一個選擇。rawValue 是原生那邊的值。
enum TextInputMode: Int {
    case text = 0
    case keys = 1
}

final class AppSettings {
    static let shared = AppSettings()
    static let didChange = Notification.Name("taildesk.settings.didChange")

    private enum Key {
        static let pointerSpeed = "taildesk.pointerSpeed"
        static let reverseScroll = "taildesk.reverseScroll"
        static let hapticsEnabled = "taildesk.hapticsEnabled"
        static let keepScreenOn = "taildesk.keepScreenOn"
        static let textInputMode = "taildesk.textInputMode"
        static let warnedHostVersions = "taildesk.warnedHostVersions"
    }

    private let defaults: UserDefaults

    init(defaults: UserDefaults = UserDefaults.standard) {
        self.defaults = defaults
        defaults.register(defaults: [
            Key.pointerSpeed: PointerSpeed.standard.rawValue,
            Key.reverseScroll: false,
            Key.hapticsEnabled: true,
            Key.keepScreenOn: true,
        ])
    }

    /// 已經提醒過的主機版本，同一版只提醒一次（見 `HostReport`）
    var warnedHostVersions: [String] {
        get { defaults.stringArray(forKey: Key.warnedHostVersions) ?? [] }
        set { defaults.set(newValue, forKey: Key.warnedHostVersions) }
    }

    var pointerSpeed: PointerSpeed {
        get { PointerSpeed(rawValue: defaults.integer(forKey: Key.pointerSpeed)) ?? .standard }
        set {
            defaults.set(newValue.rawValue, forKey: Key.pointerSpeed)
            announce()
        }
    }

    /// false = 自然（內容跟著手指走），true = 反向
    var reverseScroll: Bool {
        get { defaults.bool(forKey: Key.reverseScroll) }
        set {
            defaults.set(newValue, forKey: Key.reverseScroll)
            announce()
        }
    }

    var hapticsEnabled: Bool {
        get { defaults.bool(forKey: Key.hapticsEnabled) }
        set {
            defaults.set(newValue, forKey: Key.hapticsEnabled)
            announce()
        }
    }

    /// 文字輸入模式；nil 是還沒選過，依主機平台決定
    var textInputMode: TextInputMode? {
        get {
            guard let raw = defaults.object(forKey: Key.textInputMode) as? Int else { return nil }
            return TextInputMode(rawValue: raw)
        }
        set {
            if let newValue {
                defaults.set(newValue.rawValue, forKey: Key.textInputMode)
            } else {
                defaults.removeObject(forKey: Key.textInputMode)
            }
            announce()
        }
    }

    var keepScreenOn: Bool {
        get { defaults.bool(forKey: Key.keepScreenOn) }
        set {
            defaults.set(newValue, forKey: Key.keepScreenOn)
            announce()
        }
    }

    private func announce() {
        NotificationCenter.default.post(name: AppSettings.didChange, object: self)
    }
}
