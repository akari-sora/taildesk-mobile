import UIKit

/// App 的主畫面，裡面有兩頁，互相淡入淡出：
/// - 連線頁：主機位址、權杖、連線、設定、示範模式
/// - 工作階段頁：頂端列（狀態、按鍵列開關、Ctrl+Alt+Del、中斷）、遠端畫面、底部的特殊按鍵列和文字列
///
/// 連線的流程都在 `SessionController`；這裡只負責把它的狀態畫出來、把按鈕轉成呼叫。
final class MainViewController: UIViewController, SessionControllerDelegate, UITextFieldDelegate, PerfProbeHost {
    // 連線頁
    private let connectContainer = UIView()
    private let connectScroll = UIScrollView()
    private var connectTopConstraint: NSLayoutConstraint?
    private weak var connectContent: UIView?
    private let addressField = ThemedTextField(frame: .zero)
    private let tokenField = ThemedTextField(frame: .zero)
    private let connectButton: PressableButton = Theme.makePrimaryButton(title: L("connect"))
    private let errorLabel: UILabel = Theme.makeLabel("", font: Theme.Font.caption, color: Theme.Color.danger, lines: 0)
    private let sampleCaptionLabel: UILabel = Theme.makeLabel(
        DemoState.sampleErrorCaption,
        font: Theme.Font.caption,
        color: Theme.Color.accent,
        lines: 0
    )
    private let connectNoticeLabel: UILabel = Theme.makeLabel("", font: Theme.Font.caption, color: Theme.Color.warning, lines: 0)
    private let settingsButton: PressableButton = Theme.makeQuietButton(title: L("settings"))
    private let demoButton: PressableButton = Theme.makeQuietButton(title: L("demo_mode"))

    // 工作階段頁
    private let sessionContainer = UIView()
    private let topBar = UIView()
    private let statusChip = UIView()
    private let statusDot = UIView()
    private let statusLabel: UILabel = Theme.makeLabel(
        "",
        font: UIFont.systemFont(ofSize: 13, weight: .medium),
        color: Theme.Color.textPrimary
    )
    private let demoChip = PaddedLabel()
    private let keyboardButton: PressableButton = Theme.makeIconButton(systemName: "keyboard")
    private let sasButton: PressableButton = Theme.makePillButton(
        title: "Ctrl+Alt+Del",
        textColor: Theme.Color.textPrimary,
        background: Theme.Color.surfaceHigh
    )
    private let disconnectButton: PressableButton = Theme.makePillButton(
        title: L("disconnect"),
        textColor: Theme.Color.danger,
        background: Theme.Color.surfaceHigh
    )
    private let canvas = RemoteTouchCanvasView()
    private let overlay = UIView()
    private let overlayCard = UIView()
    private let overlaySpinner = UIActivityIndicatorView(style: .medium)
    private let overlayTitle: UILabel = Theme.makeLabel("", font: Theme.Font.bodyStrong, color: Theme.Color.textPrimary)
    private let overlayDetail: UILabel = Theme.makeLabel("", font: Theme.Font.caption, color: Theme.Color.textSecondary, lines: 2)
    private let overlayStopButton: PressableButton = Theme.makePillButton(
        title: L("disconnect"),
        textColor: Theme.Color.danger,
        background: Theme.Color.surfaceHigh
    )
    private let toastLabel = PaddedLabel()
    private let bottomPanel = UIView()
    private let panelUnderlay = UIView()
    private let panelStack = UIStackView()
    private let keyRow = KeyRowView(frame: .zero)
    private let textField = ThemedTextField(frame: .zero)
    private let sendButton: PressableButton = Theme.makePillButton(
        title: L("send"),
        textColor: Theme.Color.onAccent,
        background: Theme.Color.accent
    )
    private let textModeButton: PressableButton = Theme.makePillButton(
        title: L("text_mode_auto"),
        textColor: Theme.Color.textPrimary,
        background: Theme.Color.surfaceHigh
    )
    private var panelCollapsed: NSLayoutConstraint?

    private var controller: SessionController?
    private var noticeClearWork: DispatchWorkItem?
    private var sticky = StickyModifiers()
    private let keyHaptic = UISelectionFeedbackGenerator()

    /// 畫面上現在呈現的狀態（示範模式時不是 controller 的狀態）
    private var displayState: SessionController.State = .idle
    /// 不是 nil 就是在示範模式的工作階段頁
    private var demo: DemoState?
    private var hostText = ""
    private var showingSession = false
    private var pageToken: Int = 0
    private var panelOpen = false
    private var overlayVisible = false
    private var toastVisible = false
    private var dotPulsing = false
    private var appearedOnce = false
    private var openSettingsOnAppear = false

    /// 一則訊息在畫面上留幾秒
    private static let noticeSeconds: TimeInterval = 8

    override var preferredStatusBarStyle: UIStatusBarStyle { .lightContent }

    deinit {
        NotificationCenter.default.removeObserver(self)
    }

    override func viewDidLayoutSubviews() {
        super.viewDidLayoutSubviews()
        // 連線頁內容比畫面短時往下放一點，視覺重心落在畫面中上，不貼著頂端
        guard let top = connectTopConstraint, let content = connectContent else { return }
        // 這個時間點子層還沒排過，先排一次才量得到捲動區和內容的高度
        connectContainer.layoutIfNeeded()
        let free: CGFloat = connectScroll.bounds.height - content.bounds.height
            - connectScroll.adjustedContentInset.top - connectScroll.adjustedContentInset.bottom
        let wanted: CGFloat = max(40, (free * 0.36).rounded())
        if abs(top.constant - wanted) > 0.5 {
            top.constant = wanted
        }
    }

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = Theme.Color.bg

        buildConnectPage()
        buildSessionPage()

        sessionContainer.isHidden = true
        sessionContainer.alpha = 0

        let session = SessionController(canvas: canvas)
        session.delegate = self
        controller = session

        let center = NotificationCenter.default
        center.addObserver(self, selector: #selector(appDidEnterBackground), name: UIApplication.didEnterBackgroundNotification, object: nil)
        center.addObserver(self, selector: #selector(appDidBecomeActive), name: UIApplication.didBecomeActiveNotification, object: nil)
        center.addObserver(self, selector: #selector(settingsChanged), name: AppSettings.didChange, object: nil)

        render(session.state, animated: false)
        applyLaunchDemo()
        #if DEBUG
        applyLaunchConnect()
        #endif
    }

    override func viewDidAppear(_ animated: Bool) {
        super.viewDidAppear(animated)
        guard !appearedOnce else { return }
        appearedOnce = true
        if openSettingsOnAppear {
            openSettingsOnAppear = false
            presentSettings(animated: false, expanded: true)
        }
        // 等一輪 runloop，第一個畫面送出去之後才算
        DispatchQueue.main.async { [weak self] in
            let host: PerfProbeHost? = self
            PerfProbe.firstFrameReached(host: host)
        }
    }

    // MARK: 連線頁

    private func buildConnectPage() {
        connectContainer.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(connectContainer)

        connectScroll.translatesAutoresizingMaskIntoConstraints = false
        connectScroll.alwaysBounceVertical = true
        connectScroll.keyboardDismissMode = .interactive
        connectScroll.contentInsetAdjustmentBehavior = .always
        connectScroll.showsVerticalScrollIndicator = false
        connectContainer.addSubview(connectScroll)

        let wordmark: UILabel = Theme.makeLabel("TailDesk", font: Theme.Font.title, color: Theme.Color.textPrimary)
        let subtitle: UILabel = Theme.makeLabel(L("connect_subtitle"), font: Theme.Font.body, color: Theme.Color.textSecondary)

        addressField.setPlaceholder(L("host_hint"))
        addressField.keyboardType = .URL
        addressField.textContentType = .URL
        addressField.autocapitalizationType = .none
        addressField.autocorrectionType = .no
        addressField.spellCheckingType = .no
        addressField.clearButtonMode = .whileEditing
        addressField.returnKeyType = .next
        addressField.delegate = self
        addressField.accessibilityLabel = L("host_label")
        addressField.heightAnchor.constraint(equalToConstant: 48).isActive = true

        tokenField.setPlaceholder(L("token_hint"))
        tokenField.isSecureTextEntry = true
        tokenField.autocapitalizationType = .none
        tokenField.autocorrectionType = .no
        tokenField.spellCheckingType = .no
        tokenField.returnKeyType = .go
        tokenField.delegate = self
        tokenField.accessibilityLabel = L("token_label")
        tokenField.heightAnchor.constraint(equalToConstant: 48).isActive = true

        let addressLabel: UILabel = Theme.makeLabel(L("host_label"), font: Theme.Font.section, color: Theme.Color.textSecondary)
        let tokenLabel: UILabel = Theme.makeLabel(L("token_label"), font: Theme.Font.section, color: Theme.Color.textSecondary)
        let tokenHelper: UILabel = Theme.makeLabel(
            L("token_helper"),
            font: Theme.Font.caption,
            color: Theme.Color.textTertiary,
            lines: 0
        )

        errorLabel.isHidden = true
        sampleCaptionLabel.isHidden = true
        connectNoticeLabel.isHidden = true
        connectButton.addTarget(self, action: #selector(connectTapped), for: .touchUpInside)

        let cardStack = UIStackView(arrangedSubviews: [
            addressLabel, addressField, tokenLabel, tokenField, tokenHelper,
            errorLabel, sampleCaptionLabel, connectNoticeLabel, connectButton,
        ])
        cardStack.axis = .vertical
        cardStack.spacing = 8
        cardStack.setCustomSpacing(16, after: addressField)
        cardStack.setCustomSpacing(16, after: tokenHelper)
        cardStack.setCustomSpacing(4, after: errorLabel)
        cardStack.setCustomSpacing(16, after: sampleCaptionLabel)
        cardStack.setCustomSpacing(16, after: connectNoticeLabel)
        cardStack.translatesAutoresizingMaskIntoConstraints = false

        let card = UIView()
        Theme.styleCard(card)
        card.addSubview(cardStack)

        settingsButton.addTarget(self, action: #selector(settingsTapped), for: .touchUpInside)
        demoButton.addTarget(self, action: #selector(demoTapped), for: .touchUpInside)
        let quietRow = UIStackView(arrangedSubviews: [settingsButton, demoButton])
        quietRow.axis = .horizontal
        quietRow.distribution = .fillEqually
        quietRow.spacing = 8

        let footer: UILabel = Theme.makeLabel(
            L("footer", AppInfo.versionText, AppInfo.license),
            font: Theme.Font.caption,
            color: Theme.Color.textTertiary
        )
        footer.textAlignment = .center

        let content = UIStackView(arrangedSubviews: [wordmark, subtitle, card, quietRow, footer])
        content.axis = .vertical
        content.spacing = 8
        content.setCustomSpacing(4, after: wordmark)
        content.setCustomSpacing(24, after: subtitle)
        content.setCustomSpacing(8, after: card)
        content.setCustomSpacing(16, after: quietRow)
        content.translatesAutoresizingMaskIntoConstraints = false
        connectScroll.addSubview(content)

        let page: CGFloat = Theme.Space.page
        let preferredWidth: NSLayoutConstraint = content.widthAnchor.constraint(
            equalTo: connectScroll.frameLayoutGuide.widthAnchor,
            constant: -2 * page
        )
        preferredWidth.priority = .defaultHigh

        let connectTop: NSLayoutConstraint = content.topAnchor.constraint(
            equalTo: connectScroll.contentLayoutGuide.topAnchor,
            constant: 40
        )
        connectTopConstraint = connectTop
        connectContent = content

        NSLayoutConstraint.activate([
            connectContainer.topAnchor.constraint(equalTo: view.topAnchor),
            connectContainer.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            connectContainer.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            // 鍵盤出來時整頁往上縮，欄位可以捲到鍵盤上方
            connectContainer.bottomAnchor.constraint(equalTo: view.keyboardLayoutGuide.topAnchor),

            connectScroll.topAnchor.constraint(equalTo: connectContainer.topAnchor),
            connectScroll.bottomAnchor.constraint(equalTo: connectContainer.bottomAnchor),
            connectScroll.leadingAnchor.constraint(equalTo: connectContainer.leadingAnchor),
            connectScroll.trailingAnchor.constraint(equalTo: connectContainer.trailingAnchor),

            connectScroll.contentLayoutGuide.widthAnchor.constraint(equalTo: connectScroll.frameLayoutGuide.widthAnchor),
            connectTop,
            content.bottomAnchor.constraint(equalTo: connectScroll.contentLayoutGuide.bottomAnchor, constant: -24),
            content.centerXAnchor.constraint(equalTo: connectScroll.contentLayoutGuide.centerXAnchor),
            content.widthAnchor.constraint(lessThanOrEqualToConstant: 480),
            content.widthAnchor.constraint(lessThanOrEqualTo: connectScroll.frameLayoutGuide.widthAnchor, constant: -2 * page),
            preferredWidth,

            cardStack.topAnchor.constraint(equalTo: card.topAnchor, constant: page),
            cardStack.bottomAnchor.constraint(equalTo: card.bottomAnchor, constant: -page),
            cardStack.leadingAnchor.constraint(equalTo: card.leadingAnchor, constant: page),
            cardStack.trailingAnchor.constraint(equalTo: card.trailingAnchor, constant: -page),
        ])
    }

    // MARK: 工作階段頁

    private func buildSessionPage() {
        sessionContainer.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(sessionContainer)

        // 頂端列
        topBar.backgroundColor = Theme.Color.surface.withAlphaComponent(0.94)
        topBar.translatesAutoresizingMaskIntoConstraints = false
        let topLine = UIView()
        topLine.backgroundColor = Theme.Color.stroke
        topLine.translatesAutoresizingMaskIntoConstraints = false
        topBar.addSubview(topLine)

        statusChip.backgroundColor = Theme.Color.surfaceHigh
        statusChip.layer.cornerRadius = 15
        statusChip.translatesAutoresizingMaskIntoConstraints = false
        statusDot.layer.cornerRadius = 4
        statusDot.translatesAutoresizingMaskIntoConstraints = false
        statusLabel.translatesAutoresizingMaskIntoConstraints = false
        statusLabel.lineBreakMode = .byTruncatingTail
        statusLabel.setContentCompressionResistancePriority(.defaultLow, for: .horizontal)
        statusChip.addSubview(statusDot)
        statusChip.addSubview(statusLabel)
        statusChip.isAccessibilityElement = true
        statusChip.setContentHuggingPriority(.required, for: .horizontal)

        demoChip.text = L("demo_mode")
        demoChip.font = UIFont.systemFont(ofSize: 13, weight: .medium)
        demoChip.textColor = Theme.Color.accent
        demoChip.padding = UIEdgeInsets(top: 6, left: 10, bottom: 6, right: 10)
        demoChip.backgroundColor = Theme.Color.accent.withAlphaComponent(0.16)
        demoChip.layer.borderWidth = 1
        demoChip.layer.borderColor = Theme.Color.accent.withAlphaComponent(0.55).cgColor
        demoChip.layer.cornerRadius = 15
        demoChip.layer.masksToBounds = true
        demoChip.isHidden = true
        demoChip.setContentHuggingPriority(.required, for: .horizontal)
        demoChip.setContentCompressionResistancePriority(.required, for: .horizontal)

        keyboardButton.accessibilityLabel = L("keyboard_panel")
        keyboardButton.addTarget(self, action: #selector(keyboardTapped), for: .touchUpInside)
        sasButton.addTarget(self, action: #selector(sasTapped), for: .touchUpInside)
        // 只有 Windows 主機有這個功能，知道平台之前先藏著
        sasButton.isHidden = true
        disconnectButton.addTarget(self, action: #selector(disconnectTapped), for: .touchUpInside)

        let spacer = UIView()
        spacer.setContentHuggingPriority(UILayoutPriority(1), for: .horizontal)
        spacer.setContentCompressionResistancePriority(UILayoutPriority(1), for: .horizontal)

        let barStack = UIStackView(arrangedSubviews: [statusChip, demoChip, spacer, keyboardButton, sasButton, disconnectButton])
        barStack.axis = .horizontal
        barStack.spacing = 8
        barStack.alignment = .center
        barStack.translatesAutoresizingMaskIntoConstraints = false
        topBar.addSubview(barStack)

        // 遠端畫面
        canvas.translatesAutoresizingMaskIntoConstraints = false

        // 連線中／重新連線中的卡片，蓋在遠端畫面上
        overlay.backgroundColor = Theme.Color.bg.withAlphaComponent(0.86)
        overlay.translatesAutoresizingMaskIntoConstraints = false
        overlay.isHidden = true
        overlay.alpha = 0
        Theme.styleCard(overlayCard)
        overlayCard.translatesAutoresizingMaskIntoConstraints = false
        overlaySpinner.color = Theme.Color.textPrimary
        overlaySpinner.hidesWhenStopped = false
        overlayTitle.textAlignment = .center
        overlayDetail.textAlignment = .center
        overlayDetail.lineBreakMode = .byTruncatingMiddle
        overlayStopButton.addTarget(self, action: #selector(disconnectTapped), for: .touchUpInside)
        let overlayStack = UIStackView(arrangedSubviews: [overlaySpinner, overlayTitle, overlayDetail, overlayStopButton])
        overlayStack.axis = .vertical
        overlayStack.alignment = .center
        overlayStack.spacing = 8
        overlayStack.setCustomSpacing(12, after: overlaySpinner)
        overlayStack.setCustomSpacing(16, after: overlayDetail)
        overlayStack.translatesAutoresizingMaskIntoConstraints = false
        overlayCard.addSubview(overlayStack)
        overlay.addSubview(overlayCard)

        // 工作階段中的提示（頂端列下面）
        toastLabel.font = Theme.Font.caption
        toastLabel.textColor = Theme.Color.warning
        toastLabel.numberOfLines = 0
        toastLabel.textAlignment = .center
        toastLabel.backgroundColor = Theme.Color.surfaceHigh.withAlphaComponent(0.96)
        toastLabel.layer.cornerRadius = 12
        toastLabel.layer.borderWidth = 1
        toastLabel.layer.borderColor = Theme.Color.stroke.cgColor
        toastLabel.layer.masksToBounds = true
        toastLabel.translatesAutoresizingMaskIntoConstraints = false
        toastLabel.isHidden = true
        toastLabel.alpha = 0

        // 底部：特殊按鍵列 + 文字列
        panelUnderlay.backgroundColor = Theme.Color.surface
        panelUnderlay.translatesAutoresizingMaskIntoConstraints = false
        panelUnderlay.alpha = 0
        bottomPanel.backgroundColor = Theme.Color.surface
        bottomPanel.clipsToBounds = true
        bottomPanel.translatesAutoresizingMaskIntoConstraints = false
        let panelLine = UIView()
        panelLine.backgroundColor = Theme.Color.stroke
        panelLine.translatesAutoresizingMaskIntoConstraints = false

        keyRow.onKey = { [weak self] code in
            self?.keyTapped(code: code)
        }

        textField.setPlaceholder(L("text_hint"))
        textField.autocapitalizationType = .none
        textField.autocorrectionType = .no
        textField.returnKeyType = .send
        textField.delegate = self
        textField.heightAnchor.constraint(equalToConstant: 44).isActive = true
        sendButton.pressedBackground = Theme.Color.accentPressed
        sendButton.addTarget(self, action: #selector(sendTapped), for: .touchUpInside)
        textModeButton.accessibilityLabel = L("text_mode_description")
        textModeButton.addTarget(self, action: #selector(textModeTapped), for: .touchUpInside)
        refreshTextModeButton()

        let textRow = UIStackView(arrangedSubviews: [textField, textModeButton, sendButton])
        textRow.axis = .horizontal
        textRow.spacing = 8
        textRow.alignment = .center
        textRow.isLayoutMarginsRelativeArrangement = true
        textRow.layoutMargins = UIEdgeInsets(top: 0, left: 12, bottom: 0, right: 12)

        panelStack.axis = .vertical
        panelStack.spacing = 8
        panelStack.addArrangedSubview(keyRow)
        panelStack.addArrangedSubview(textRow)
        panelStack.translatesAutoresizingMaskIntoConstraints = false
        bottomPanel.addSubview(panelStack)
        bottomPanel.addSubview(panelLine)

        sessionContainer.addSubview(canvas)
        sessionContainer.addSubview(overlay)
        sessionContainer.addSubview(panelUnderlay)
        sessionContainer.addSubview(bottomPanel)
        sessionContainer.addSubview(topBar)
        sessionContainer.addSubview(toastLabel)

        let collapsed: NSLayoutConstraint = bottomPanel.heightAnchor.constraint(equalToConstant: 0)
        collapsed.isActive = true
        panelCollapsed = collapsed
        let panelBottom: NSLayoutConstraint = panelStack.bottomAnchor.constraint(equalTo: bottomPanel.bottomAnchor, constant: -8)
        panelBottom.priority = UILayoutPriority(999)
        let overlayPreferredWidth: NSLayoutConstraint = overlayCard.widthAnchor.constraint(equalToConstant: 260)
        overlayPreferredWidth.priority = .defaultHigh

        let safe: UILayoutGuide = view.safeAreaLayoutGuide
        let hairline: CGFloat = 1.0 / max(1.0, UIScreen.main.scale)

        NSLayoutConstraint.activate([
            sessionContainer.topAnchor.constraint(equalTo: view.topAnchor),
            sessionContainer.bottomAnchor.constraint(equalTo: view.bottomAnchor),
            sessionContainer.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            sessionContainer.trailingAnchor.constraint(equalTo: view.trailingAnchor),

            topBar.topAnchor.constraint(equalTo: sessionContainer.topAnchor),
            topBar.leadingAnchor.constraint(equalTo: sessionContainer.leadingAnchor),
            topBar.trailingAnchor.constraint(equalTo: sessionContainer.trailingAnchor),
            barStack.topAnchor.constraint(equalTo: safe.topAnchor, constant: 7),
            barStack.bottomAnchor.constraint(equalTo: topBar.bottomAnchor, constant: -7),
            barStack.heightAnchor.constraint(equalToConstant: 34),
            barStack.leadingAnchor.constraint(equalTo: safe.leadingAnchor, constant: 12),
            barStack.trailingAnchor.constraint(equalTo: safe.trailingAnchor, constant: -12),
            topLine.leadingAnchor.constraint(equalTo: topBar.leadingAnchor),
            topLine.trailingAnchor.constraint(equalTo: topBar.trailingAnchor),
            topLine.bottomAnchor.constraint(equalTo: topBar.bottomAnchor),
            topLine.heightAnchor.constraint(equalToConstant: hairline),

            statusChip.heightAnchor.constraint(equalToConstant: 30),
            statusDot.widthAnchor.constraint(equalToConstant: 8),
            statusDot.heightAnchor.constraint(equalToConstant: 8),
            statusDot.leadingAnchor.constraint(equalTo: statusChip.leadingAnchor, constant: 10),
            statusDot.centerYAnchor.constraint(equalTo: statusChip.centerYAnchor),
            statusLabel.leadingAnchor.constraint(equalTo: statusDot.trailingAnchor, constant: 6),
            statusLabel.trailingAnchor.constraint(equalTo: statusChip.trailingAnchor, constant: -12),
            statusLabel.centerYAnchor.constraint(equalTo: statusChip.centerYAnchor),
            demoChip.heightAnchor.constraint(equalToConstant: 30),

            canvas.topAnchor.constraint(equalTo: topBar.bottomAnchor),
            canvas.leadingAnchor.constraint(equalTo: safe.leadingAnchor),
            canvas.trailingAnchor.constraint(equalTo: safe.trailingAnchor),
            canvas.bottomAnchor.constraint(equalTo: bottomPanel.topAnchor),

            overlay.topAnchor.constraint(equalTo: canvas.topAnchor),
            overlay.bottomAnchor.constraint(equalTo: canvas.bottomAnchor),
            overlay.leadingAnchor.constraint(equalTo: canvas.leadingAnchor),
            overlay.trailingAnchor.constraint(equalTo: canvas.trailingAnchor),
            overlayCard.centerXAnchor.constraint(equalTo: overlay.centerXAnchor),
            overlayCard.centerYAnchor.constraint(equalTo: overlay.centerYAnchor),
            overlayPreferredWidth,
            overlayCard.leadingAnchor.constraint(greaterThanOrEqualTo: overlay.leadingAnchor, constant: 20),
            overlayStack.topAnchor.constraint(equalTo: overlayCard.topAnchor, constant: 24),
            overlayStack.bottomAnchor.constraint(equalTo: overlayCard.bottomAnchor, constant: -20),
            overlayStack.leadingAnchor.constraint(equalTo: overlayCard.leadingAnchor, constant: 20),
            overlayStack.trailingAnchor.constraint(equalTo: overlayCard.trailingAnchor, constant: -20),

            toastLabel.topAnchor.constraint(equalTo: topBar.bottomAnchor, constant: 8),
            toastLabel.centerXAnchor.constraint(equalTo: sessionContainer.centerXAnchor),
            toastLabel.leadingAnchor.constraint(greaterThanOrEqualTo: safe.leadingAnchor, constant: 16),
            toastLabel.widthAnchor.constraint(lessThanOrEqualToConstant: 440),

            bottomPanel.leadingAnchor.constraint(equalTo: sessionContainer.leadingAnchor),
            bottomPanel.trailingAnchor.constraint(equalTo: sessionContainer.trailingAnchor),
            // 鍵盤出來時整個底部往上移，文字列留在鍵盤上方
            bottomPanel.bottomAnchor.constraint(equalTo: view.keyboardLayoutGuide.topAnchor),
            panelStack.topAnchor.constraint(equalTo: bottomPanel.topAnchor, constant: 8),
            panelStack.leadingAnchor.constraint(equalTo: safe.leadingAnchor),
            panelStack.trailingAnchor.constraint(equalTo: safe.trailingAnchor),
            panelBottom,
            panelLine.topAnchor.constraint(equalTo: bottomPanel.topAnchor),
            panelLine.leadingAnchor.constraint(equalTo: bottomPanel.leadingAnchor),
            panelLine.trailingAnchor.constraint(equalTo: bottomPanel.trailingAnchor),
            panelLine.heightAnchor.constraint(equalToConstant: hairline),

            panelUnderlay.topAnchor.constraint(equalTo: bottomPanel.topAnchor),
            panelUnderlay.bottomAnchor.constraint(equalTo: sessionContainer.bottomAnchor),
            panelUnderlay.leadingAnchor.constraint(equalTo: sessionContainer.leadingAnchor),
            panelUnderlay.trailingAnchor.constraint(equalTo: sessionContainer.trailingAnchor),
        ])
    }

    // MARK: 狀態

    private var inputAllowed: Bool {
        switch displayState {
        case .connected, .unstable:
            return true
        case .idle, .connecting, .reconnecting, .failed:
            return false
        }
    }

    /// 把一個狀態畫到畫面上。示範模式時傳進來的是示範的狀態
    private func render(_ state: SessionController.State, animated: Bool) {
        displayState = state
        let isDemo: Bool = demo != nil

        let active: Bool
        var chipText = ""
        var chipColor: UIColor = Theme.Color.warning
        var pulsing = false
        var overlayShown = false

        switch state {
        case .idle:
            active = false
            setError(nil)
        case .connecting:
            active = true
            chipText = L("chip_connecting")
            pulsing = true
            overlayShown = true
            overlayTitle.text = L("overlay_connecting")
            overlayDetail.text = hostText
            overlayDetail.isHidden = hostText.isEmpty
            overlayStopButton.isHidden = true
        case .connected:
            active = true
            chipText = L("chip_connected")
            chipColor = Theme.Color.success
        case .unstable:
            active = true
            chipText = L("chip_unstable")
        case .reconnecting(let attempt):
            active = true
            chipText = L("chip_reconnecting")
            pulsing = true
            overlayShown = true
            overlayTitle.text = L("overlay_reconnecting")
            overlayDetail.text = L("overlay_attempt", String(attempt))
            overlayDetail.isHidden = false
            overlayStopButton.isHidden = false
        case .failed(let message):
            active = false
            setError(message)
        }

        if active {
            statusLabel.text = chipText
            statusDot.backgroundColor = chipColor
            statusChip.accessibilityLabel = chipText
            setDotPulsing(pulsing)
            clearConnectNotice()
        } else {
            setDotPulsing(false)
            hideToast(animated: false)
        }
        setOverlay(visible: overlayShown, animated: animated && active)

        demoChip.isHidden = !isDemo
        let stopTitle: String = isDemo ? L("demo_exit") : L("disconnect")
        disconnectButton.setTitle(stopTitle, for: .normal)
        overlayStopButton.setTitle(stopTitle, for: .normal)
        sasButton.isHidden = isDemo || !active || !(controller?.isWindowsHost ?? false)

        // 還沒連上（或正在重連）時按鍵和文字送不出去，先讓它們不能按
        let allowed: Bool = inputAllowed
        panelStack.isUserInteractionEnabled = allowed
        panelStack.alpha = allowed ? 1.0 : 0.45
        if !allowed {
            if !sticky.isEmpty {
                // 工作階段不在了，核心已經自己放開所有按鍵
                sticky.forget()
                refreshStickyKeys()
            }
            if textField.isFirstResponder {
                textField.resignFirstResponder()
            }
        }
        if !active {
            setPanel(open: false, animated: false)
        }

        setPage(session: active, animated: animated)
        updateIdleTimer()
    }

    /// 看遠端畫面時不讓螢幕自己關掉（可以在設定裡關掉這個行為；示範模式不算）
    private func updateIdleTimer() {
        let realSession: Bool
        switch controller?.state ?? .idle {
        case .idle, .failed:
            realSession = false
        case .connecting, .connected, .unstable, .reconnecting:
            realSession = true
        }
        UIApplication.shared.isIdleTimerDisabled = realSession && demo == nil && AppSettings.shared.keepScreenOn
    }

    private func setPage(session: Bool, animated: Bool) {
        guard session != showingSession else { return }
        showingSession = session
        pageToken += 1
        let token: Int = pageToken
        let incoming: UIView = session ? sessionContainer : connectContainer
        let outgoing: UIView = session ? connectContainer : sessionContainer

        incoming.isHidden = false
        guard animated else {
            incoming.alpha = 1
            incoming.transform = .identity
            outgoing.alpha = 0
            outgoing.isHidden = true
            return
        }
        incoming.transform = CGAffineTransform(scaleX: 0.98, y: 0.98)
        UIView.animate(
            withDuration: Theme.Motion.screen,
            delay: 0,
            options: [.curveEaseOut, .beginFromCurrentState, .allowUserInteraction],
            animations: {
                incoming.alpha = 1
                incoming.transform = .identity
                outgoing.alpha = 0
            },
            completion: { [weak self] _ in
                guard let self = self, token == self.pageToken else { return }
                outgoing.isHidden = true
            }
        )
    }

    private func setOverlay(visible: Bool, animated: Bool) {
        if visible {
            overlaySpinner.startAnimating()
        }
        guard visible != overlayVisible else { return }
        overlayVisible = visible
        if visible {
            overlay.isHidden = false
        }
        let finish: () -> Void = { [weak self] in
            guard let self = self, !self.overlayVisible else { return }
            self.overlay.isHidden = true
            self.overlaySpinner.stopAnimating()
        }
        guard animated else {
            overlay.alpha = visible ? 1 : 0
            finish()
            return
        }
        UIView.animate(
            withDuration: Theme.Motion.overlay,
            delay: 0,
            options: [.curveEaseOut, .beginFromCurrentState],
            animations: {
                self.overlay.alpha = visible ? 1 : 0
            },
            completion: { _ in
                finish()
            }
        )
    }

    private func setDotPulsing(_ on: Bool) {
        dotPulsing = on
        statusDot.layer.removeAnimation(forKey: "pulse")
        guard on else { return }
        let pulse = CABasicAnimation(keyPath: "opacity")
        pulse.fromValue = 1.0
        pulse.toValue = 0.3
        pulse.duration = 0.7
        pulse.autoreverses = true
        pulse.repeatCount = .infinity
        pulse.timingFunction = CAMediaTimingFunction(name: .easeInEaseOut)
        statusDot.layer.add(pulse, forKey: "pulse")
    }

    // MARK: 底部的按鍵列和文字列

    private func setPanel(open: Bool, animated: Bool) {
        guard open != panelOpen else { return }
        panelOpen = open
        if !open && textField.isFirstResponder {
            textField.resignFirstResponder()
        }
        keyboardButton.normalBackground = open ? Theme.Color.accent : Theme.Color.surfaceHigh
        keyboardButton.pressedBackground = open ? Theme.Color.accentPressed : Theme.Color.stroke
        keyboardButton.tintColor = open ? Theme.Color.onAccent : Theme.Color.textPrimary
        let traits: UIAccessibilityTraits = open ? [.button, .selected] : [.button]
        keyboardButton.accessibilityTraits = traits
        panelCollapsed?.isActive = !open
        let apply: () -> Void = {
            self.panelUnderlay.alpha = open ? 1 : 0
            self.view.layoutIfNeeded()
        }
        guard animated else {
            panelUnderlay.alpha = open ? 1 : 0
            return
        }
        UIView.animate(
            withDuration: Theme.Motion.screen,
            delay: 0,
            options: [.curveEaseOut, .beginFromCurrentState, .allowUserInteraction],
            animations: apply,
            completion: nil
        )
    }

    private func refreshStickyKeys() {
        var codes: Set<String> = []
        for modifier in sticky.held {
            codes.insert(modifier.code)
        }
        keyRow.setHighlighted(codes: codes)
    }

    /// 把按鍵事件送給主機。示範模式什麼都不送
    private func dispatchKeys(_ events: [StickyModifiers.KeyEvent]) {
        guard demo == nil, !events.isEmpty else { return }
        controller?.send(keyEvents: events)
    }

    private func keyTapped(code: String) {
        guard inputAllowed else { return }
        let events: [StickyModifiers.KeyEvent] = sticky.tap(code: code)
        dispatchKeys(events)
        refreshStickyKeys()
        if AppSettings.shared.hapticsEnabled {
            keyHaptic.selectionChanged()
        }
    }

    /// 把輸入列裡已經確定的文字送到主機。輸入列是空的就送一個 Enter。
    private func sendTypedText() {
        // 輸入法還在組字（注音、倉頡選字中）時不送，等使用者確定
        guard textField.markedTextRange == nil else { return }
        guard inputAllowed else { return }
        let text: String = textField.text ?? ""
        if text.isEmpty {
            if sticky.isEmpty {
                if demo == nil {
                    controller?.sendEnter()
                }
            } else {
                // 有按住的修飾鍵：Enter 要帶著它們一起送，送完就放開
                dispatchKeys(sticky.tap(code: "Enter"))
                refreshStickyKeys()
            }
            return
        }
        if demo == nil {
            controller?.sendText(text)
        }
        textField.text = ""
        // 送出文字之後，按住的修飾鍵就放開
        if !sticky.isEmpty {
            dispatchKeys(sticky.releaseAll())
            refreshStickyKeys()
        }
    }

    // MARK: 按鈕

    @objc private func connectTapped() {
        guard let controller = controller, demo == nil else { return }
        let address: String = (addressField.text ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        guard !address.isEmpty else {
            setError(L("problem_empty"))
            return
        }
        view.endEditing(true)
        setError(nil)
        clearNotice()
        hostText = address
        controller.connect(address: address, token: tokenField.text)
    }

    @objc private func disconnectTapped() {
        if demo != nil {
            exitDemo()
            return
        }
        // 先把還按著的修飾鍵放開，再中斷
        if !sticky.isEmpty {
            dispatchKeys(sticky.releaseAll())
            refreshStickyKeys()
        }
        controller?.stop()
    }

    @objc private func keyboardTapped() {
        setPanel(open: !panelOpen, animated: true)
    }

    @objc private func sendTapped() {
        sendTypedText()
    }

    @objc private func sasTapped() {
        guard demo == nil else { return }
        controller?.sendCtrlAltDel()
    }

    @objc private func settingsTapped() {
        view.endEditing(true)
        presentSettings(animated: true, expanded: false)
    }

    @objc private func demoTapped() {
        view.endEditing(true)
        enterDemo(.session, animated: true)
    }

    private func presentSettings(animated: Bool, expanded: Bool) {
        guard presentedViewController == nil else { return }
        let settings = SettingsViewController()
        settings.modalPresentationStyle = .pageSheet
        if let sheet = settings.sheetPresentationController {
            let detents: [UISheetPresentationController.Detent] = expanded ? [.large()] : [.medium(), .large()]
            sheet.detents = detents
            sheet.prefersGrabberVisible = true
        }
        present(settings, animated: animated, completion: nil)
    }

    // MARK: 示範模式

    /// 啟動參數 `-demo <state>`（自動化截圖用）
    private func applyLaunchDemo() {
        guard let state = DemoState.launchState else { return }
        switch state {
        case .connect:
            break
        case .error:
            setError(DemoState.sampleError, isSample: true)
        case .settings:
            openSettingsOnAppear = true
        case .connecting, .reconnecting, .unstable, .session, .keys:
            enterDemo(state, animated: false)
        }
    }

    #if DEBUG
    /// 只有 Debug 版有，給自動化測試直接連到測試主機用（模擬器沒辦法用指令點畫面）：
    ///     xcrun simctl launch booted com.example.taildesk -connectAddress http://192.168.1.10:7444 -connectToken <權杖>
    /// 再加 `-connectType <文字>` 會在連上之後把這段文字送給主機，`-connectTypeDelay <秒>` 是連上之後等多久才送。
    /// 走的是跟按「連線」、按「送出」一樣的路。Release 版沒有這段。
    private var launchTypeText: String?

    private func applyLaunchConnect() {
        let defaults = UserDefaults.standard
        guard demo == nil, let address = defaults.string(forKey: "connectAddress"), !address.isEmpty else { return }
        addressField.text = address
        tokenField.text = defaults.string(forKey: "connectToken")
        launchTypeText = defaults.string(forKey: "connectType")
        launchTraceStart = Date()
        launchTrace("launch-connect requested")
        connectTapped()
    }

    /// 自動化連線時把狀態變化記到 Documents/connect-trace.txt（只有狀態和秒數，沒有位址和 token）
    private var launchTraceStart: Date?

    private func launchTrace(_ line: String) {
        guard let start = launchTraceStart,
              let dir = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask).first else { return }
        let url: URL = dir.appendingPathComponent("connect-trace.txt")
        let stamp: String = String(format: "%.2f", Date().timeIntervalSince(start))
        let text: String = "\(stamp) \(line)\n"
        guard let data = text.data(using: .utf8) else { return }
        if let handle = try? FileHandle(forWritingTo: url) {
            handle.seekToEndOfFile()
            handle.write(data)
            try? handle.close()
        } else {
            try? data.write(to: url)
        }
    }

    private func sendLaunchTextIfConnected(_ state: SessionController.State) {
        launchTrace("state=\(state)")
        guard state == .connected, let text = launchTypeText else { return }
        launchTypeText = nil
        let raw: Double = UserDefaults.standard.double(forKey: "connectTypeDelay")
        let delay: Double = raw > 0 ? min(raw, 60) : 6
        DispatchQueue.main.asyncAfter(deadline: .now() + delay) { [weak self] in
            guard let self = self, self.demo == nil, self.controller?.state == .connected else { return }
            self.controller?.sendText(text)
            self.launchTrace("text sent (\(text.count) characters)")
        }
        scheduleLaunchExtras()
    }

    /// `-connectKeysDelay <秒>`：連上之後過幾秒打開按鍵列（跟按鍵盤鈕一樣）。
    /// `-connectLandscapeDelay <秒>`：連上之後過幾秒收起按鍵列、把畫面轉成橫向（iOS 16 以上）。
    private var launchExtrasScheduled = false

    private func scheduleLaunchExtras() {
        guard !launchExtrasScheduled else { return }
        launchExtrasScheduled = true
        let defaults = UserDefaults.standard
        let keysDelay: Double = defaults.double(forKey: "connectKeysDelay")
        if keysDelay > 0 {
            DispatchQueue.main.asyncAfter(deadline: .now() + min(keysDelay, 120)) { [weak self] in
                guard let self = self, self.demo == nil, self.controller?.state == .connected else { return }
                self.setPanel(open: true, animated: false)
                self.launchTrace("key row opened")
            }
        }
        let landscapeDelay: Double = defaults.double(forKey: "connectLandscapeDelay")
        if landscapeDelay > 0 {
            DispatchQueue.main.asyncAfter(deadline: .now() + min(landscapeDelay, 120)) { [weak self] in
                guard let self = self, self.demo == nil, self.controller?.state == .connected else { return }
                self.setPanel(open: false, animated: false)
                self.view.endEditing(true)
                if #available(iOS 16.0, *), let scene = self.view.window?.windowScene {
                    scene.requestGeometryUpdate(.iOS(interfaceOrientations: .landscapeRight)) { [weak self] error in
                        self?.launchTrace("landscape refused: \(error.localizedDescription)")
                    }
                    self.setNeedsUpdateOfSupportedInterfaceOrientations()
                    self.launchTrace("landscape requested")
                } else {
                    self.launchTrace("landscape not available")
                }
            }
        }
    }
    #endif

    /// 進到示範的工作階段頁。不連網路、不建立工作階段；controller 維持在沒有連線的狀態
    private func enterDemo(_ state: DemoState, animated: Bool) {
        guard state.showsSessionPage else { return }
        guard let current = controller?.state, current == .idle || isFailed(current) else { return }
        demo = state
        hostText = DemoState.hostLabel
        canvas.isDemo = true
        sticky.forget()
        refreshStickyKeys()
        textField.text = ""
        render(state.sessionState, animated: animated)
        if state == .keys {
            // 按鍵列和文字列打開、Ctrl 亮著；不叫出系統鍵盤
            setPanel(open: true, animated: false)
            _ = sticky.toggle(.control)
            refreshStickyKeys()
        }
    }

    private func exitDemo() {
        guard demo != nil else { return }
        demo = nil
        hostText = ""
        canvas.isDemo = false
        canvas.resetRemoteCursor()
        sticky.forget()
        refreshStickyKeys()
        textField.text = ""
        render(controller?.state ?? .idle, animated: true)
    }

    private func isFailed(_ state: SessionController.State) -> Bool {
        if case .failed = state {
            return true
        }
        return false
    }

    // MARK: App 的狀態

    @objc private func appDidEnterBackground() {
        // 退到背景時不能讓修飾鍵在主機上一直按著
        guard !sticky.isEmpty else { return }
        dispatchKeys(sticky.releaseAll())
        refreshStickyKeys()
    }

    @objc private func appDidBecomeActive() {
        // 退到背景時動畫會被系統拿掉，回來要再加一次
        if dotPulsing {
            setDotPulsing(true)
        }
        if overlayVisible {
            overlaySpinner.startAnimating()
        }
    }

    @objc private func settingsChanged() {
        updateIdleTimer()
        refreshTextModeButton()
    }

    /// 切換文字輸入模式：文字（整段送）⇄ 按鍵（一個字元一組按鍵，給不接受文字注入的
    /// 欄位用，例如 macOS 鎖定畫面的密碼欄）。還沒選過時按鈕顯示「自動」（依主機平台），
    /// 第一次點就切到跟自動相反的那種。選擇存進設定，重連也套用；活著的工作階段即時生效。
    @objc private func textModeTapped() {
        let current = AppSettings.shared.textInputMode
            ?? (controller?.hostPlatform.lowercased() == "linux" ? .keys : .text)
        let next: TextInputMode = current == .text ? .keys : .text
        AppSettings.shared.textInputMode = next
        if demo == nil {
            controller?.setTextInputMode(next)
        }
        refreshTextModeButton()
    }

    private func refreshTextModeButton() {
        let title: String
        switch AppSettings.shared.textInputMode {
        case nil:
            title = L("text_mode_auto")
        case .text:
            title = L("text_mode_text")
        case .keys:
            title = L("text_mode_keys")
        }
        textModeButton.setTitle(title, for: .normal)
    }

    // MARK: UITextFieldDelegate

    func textFieldShouldReturn(_ field: UITextField) -> Bool {
        if field === addressField {
            tokenField.becomeFirstResponder()
        } else if field === tokenField {
            connectTapped()
        } else if field === textField {
            sendTypedText()
        }
        return false
    }

    // MARK: SessionControllerDelegate

    func sessionController(_ controller: SessionController, didChange state: SessionController.State) {
        // 示範模式不會有真的工作階段；萬一有狀態進來，先離開示範再照實呈現
        if demo != nil {
            demo = nil
            canvas.isDemo = false
        }
        render(state, animated: true)
        #if DEBUG
        sendLaunchTextIfConnected(state)
        #endif
    }

    func sessionController(_ controller: SessionController, didPost notice: String) {
        #if DEBUG
        launchTrace("notice=\(notice)")
        #endif
        showNotice(notice)
    }

    func sessionController(_ controller: SessionController, needsTokenWith message: String) {
        // 錯的權杖不留著，也不自動重試。訊息已經跟著 failed 狀態顯示在卡片裡
        tokenField.text = ""
        tokenField.becomeFirstResponder()
    }

    func sessionControllerDidUpdateHost(_ controller: SessionController) {
        sasButton.isHidden = demo != nil || !showingSession || !controller.isWindowsHost
    }

    // MARK: 訊息

    /// 連線卡片裡的錯誤訊息。`isSample` 只有示範模式的範例會用，會多一行說明
    private func setError(_ text: String?, isSample: Bool = false) {
        let message: String = text ?? ""
        errorLabel.text = message
        errorLabel.isHidden = message.isEmpty
        sampleCaptionLabel.isHidden = message.isEmpty || !isSample
    }

    /// SessionController 發的提示：連線頁顯示在卡片裡，工作階段頁顯示在頂端列下面。幾秒後自己消失
    private func showNotice(_ text: String) {
        noticeClearWork?.cancel()
        connectNoticeLabel.text = text
        connectNoticeLabel.isHidden = false
        toastLabel.text = text
        if showingSession {
            toastVisible = true
            toastLabel.isHidden = false
            UIView.animate(
                withDuration: Theme.Motion.overlay,
                delay: 0,
                options: [.curveEaseOut, .beginFromCurrentState],
                animations: {
                    self.toastLabel.alpha = 1
                },
                completion: nil
            )
        }
        let work = DispatchWorkItem { [weak self] in
            self?.clearNotice()
        }
        noticeClearWork = work
        DispatchQueue.main.asyncAfter(deadline: .now() + MainViewController.noticeSeconds, execute: work)
    }

    private func clearNotice() {
        noticeClearWork?.cancel()
        noticeClearWork = nil
        clearConnectNotice()
        hideToast(animated: true)
    }

    private func clearConnectNotice() {
        connectNoticeLabel.text = nil
        connectNoticeLabel.isHidden = true
    }

    private func hideToast(animated: Bool) {
        guard toastVisible else { return }
        toastVisible = false
        let finish: () -> Void = { [weak self] in
            guard let self = self, !self.toastVisible else { return }
            self.toastLabel.isHidden = true
        }
        guard animated else {
            toastLabel.alpha = 0
            finish()
            return
        }
        UIView.animate(
            withDuration: Theme.Motion.overlay,
            delay: 0,
            options: [.curveEaseOut, .beginFromCurrentState],
            animations: {
                self.toastLabel.alpha = 0
            },
            completion: { _ in
                finish()
            }
        )
    }

    // MARK: PerfProbeHost

    func perfProbeScrollKeys(toEnd: Bool, duration: TimeInterval) {
        keyRow.scrollForProbe(toEnd: toEnd, duration: duration)
    }

    func perfProbePulse() {
        canvas.pulseForProbe()
    }
}
