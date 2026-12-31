package com.taildesk.mobile

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.PointerIcon
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.ViewConfiguration
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.widget.FrameLayout
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 遠端畫面加觸控板。所有方法都在主執行緒上用。
 *
 * 畫面：解碼器把影像拉滿整個 Surface，所以這裡把 [surfaceView] 排進「畫面矩形」
 * （影像等比例縮放後置中的那一塊），四周留黑邊。
 * 還不知道影像大小之前，畫面矩形就是整個 View，跟以前一樣。
 *
 * 縮放和平移不用重新排版：[surfaceView] 和示範圖永遠排在沒有縮放的畫面矩形
 * （[basePicture]），放大時只改它們的 scaleX／scaleY／translationX／translationY，
 * 由合成器縮放。捏合和游標跟隨每一幀都不會觸發 layout，解碼器的 Surface 尺寸
 * 也不會反覆改變（代價是放大時影像由 GPU 放大，不會用更大的 Surface 重解）。
 * 平移存的是相對 [basePicture] 寬高的比例（見 [ZoomMath]），旋轉、摺疊展開、
 * 鍵盤壓縮或主機解析度改變後，放大看的相對區域不變。
 * [picture] 是套上縮放平移之後的視覺矩形，游標、漣漪、捲動指示都畫在它上面，
 * 和影像的變換一致。
 *
 * 游標：[cursorX]、[cursorY] 是相對於畫面矩形的 0 到 1，送給主機的就是這兩個值，
 * 本地的游標箭頭也畫在畫面矩形裡面。手指移動的距離除以畫面矩形的寬高，
 * 所以手指移一段、螢幕上的游標就移同樣一段（再乘上加速），有沒有黑邊手感都一樣。
 *
 * 手勢的判定和狀態機在 [GestureLogic]（純邏輯，有單元測試），縮放數學在 [ZoomMath]；
 * 這個 View 只把 MotionEvent 換成事件丟進去，再執行回傳的動作：
 * - 單指移動：移游標。畫面放大時同樣的手指距離游標走得更細。
 * - 單指輕點：左鍵點一下。
 * - 單指按住 350 ms：計時到就按住左鍵（震動加拖曳圓環，不用等移動），移動就是拖曳，放開手指放開左鍵。
 * - 輕點後 300 ms 內再按下並移動：按住左鍵拖曳（雙擊按住拖曳）；第二下不移動就放開則是雙擊。
 * - 雙指捏合：縮放畫面 1 到 4 倍，以雙指中心為錨點，中心移動同時平移；
 *   縮回接近 1 倍在抬指時吸附置中歸位（捏合中不吸附）。
 * - 放大時移游標（拖曳中也一樣）：游標接近可視區邊緣，畫面自動平移跟著走（AnyDesk 式邊緣跟隨），
 *   只補到游標回到邊距內、不置中；游標在可視區內就不搶畫面，手動平移的位置不會被拉回來。
 * - 雙指同方向移動：捲動（以像素為單位）。捏合和捲動哪個先明顯超過門檻就鎖定哪個，這次觸控不再切換。
 * - 雙指輕點：右鍵點一下。放大時連續兩次雙指輕點：重置縮放回 1 倍（第二次不送右鍵）。
 * - 三指輕點：中鍵點一下。雙指／三指輕點都要在 400 ms 內、每一指都沒滑超過門檻。
 * - 三指退回雙指：雙指基準用剩下兩指的位置重設，捲動／縮放不會跳。
 * - 換工作階段或退到背景時手勢世代作廢（[releaseHeldInput]）：手指還按著的話，
 *   這串觸控剩下的事件全部略過，舊連線的手勢不會在新連線上繼續送輸入。
 *
 * 手勢的回饋（都畫在這個 View 自己的 dispatchDraw 裡，先把輸入送出去才更新回饋）：
 * - 輕點：游標位置一圈往外擴散再淡掉的圓環（180 ms）；右鍵是兩圈。
 * - 拖曳：游標外面一圈固定的圓環，放開就消失。
 * - 雙指捲動：畫面矩形邊上一條短短的指示，往捲動的方向偏，放開後淡掉。
 * 畫筆和路徑都先建好，onDraw 和 onTouch 裡不配置物件（手勢事件的清單除外）；
 * 只有動畫還在跑的時候才要求下一幀。歷史取樣點合併成一次游標移動送出。
 *
 * 示範模式（[setDemoMode]）：不綁工作階段、不呼叫任何原生函式，影像的位置換成 [DemoPatternView]，
 * 游標和手勢的回饋照常在本機動，什麼都不送。
 */
class RemoteSessionView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : FrameLayout(context, attrs) {
    val surfaceView = SurfaceView(context)

    /**
     * 目前綁定的工作階段。原生呼叫一律經過 [SessionHandle.use]：
     * handle 已經（或正在）被 destroy 時整個呼叫會被略過，不會碰到已經釋放的記憶體。
     */
    private var session: SessionHandle? = null

    /**
     * 只看不動：手指、滑鼠、筆和鍵盤什麼都不送給主機，單指和雙指移動改成平移放大的畫面。
     * 打開之前先 [releaseHeldInput]，按著的東西才放得開。
     */
    var viewOnly = false
        set(value) {
            field = value
            // 之後收不到滑鼠，藏在黑邊的系統指標要先還回來
            if (value) leaveAbsoluteMouse()
        }

    /** 要送輸入時用的工作階段 */
    private val input: SessionHandle? get() = if (viewOnly) null else session

    private var videoWidth = 0
    private var videoHeight = 0

    /** 畫面矩形，單位是這個 View 的像素。已經套上縮放和平移，可以超出 View 邊界（靠 clip 裁掉） */
    private val picture = Rect()

    /** 沒有縮放時的畫面矩形（等比例置中），子 View 永遠排在這裡，[picture] 由它加縮放平移算出來 */
    private val basePicture = Rect()

    /** 畫面縮放倍率，1 到 4 */
    private var zoomScale = 1f

    /** 放大後畫面中心相對 [basePicture] 中心的偏移，存相對 [basePicture] 寬高的比例（見 [ZoomMath]） */
    private var panFractionX = 0f
    private var panFractionY = 0f

    /** 主機自己把游標畫進影像時，本地就不畫 */
    private var streamFrameRate = 0
    private var cursorEmbedded = false

    private var pointing = CursorPresentation.FINGER

    /** 主機的游標形狀，換成系統指標的種類 */
    private var hostCursorType = CursorShapes.TYPE_ARROW

    /** 實體鍵盤、滑鼠、觸控板和輸入法 */
    val hardware = HardwareInput(this)

    /** 螢幕上黏著的修飾鍵（[StickyModifiers]），和實體鍵盤的合在一起送 */
    var stickyMask = 0

    /** 螢幕鍵盤和按鍵列蓋住的高度，像素。畫面往上移，不重排、不換 Surface */
    var coveredBottom = 0
        set(value) {
            if (field == value) return
            field = value
            onZoomChanged()
        }

    /** 畫面佔的矩形變了（影像大小、縮放、旋轉、摺疊）。排版途中也會來，收到之後不要馬上重排 */
    var onPictureChanged: () -> Unit = {}
    private val lastPicture = Rect()

    /** 畫面現在佔的矩形；還不知道影像多大是 null */
    val pictureEdges: SideKeys.Edges?
        get() = if (videoWidth <= 0 || videoHeight <= 0) null
        else SideKeys.Edges(picture.left, picture.top, picture.right, picture.bottom)

    /** 現在往上移了多少像素（正值） */
    private var liftPx = 0f

    private var cursorX = 0.5f
    private var cursorY = 0.5f

    /** 手寫筆這一筆按住的滑鼠鍵；-1 代表筆沒落下。筆走絕對定位，不進手勢狀態機 */
    private var stylusButton = -1
    private var stylusPointerId = -1

    /** 落在黑邊／畫面還沒量好而被忽略的那支筆：它的事件吞到抬起為止，不進手指手勢 */
    private var ignoredStylusPointerId = -1

    /** 筆接手／落下期間還有手指按著：手指事件吞到全部抬起，筆抬起後手掌放開不誤觸點擊 */
    private var swallowFingersUntilAllLifted = false

    /** 手勢狀態機。長按計時器由這裡排，時間到把事件丟回去 */
    private val gesture = GestureLogic(
        touchSlopPx = ViewConfiguration.get(context).scaledTouchSlop.toFloat(),
        doubleTapSlopPx = GestureLogic.DOUBLE_TAP_SLOP_DP * resources.displayMetrics.density
    )

    /** 鎖住滑鼠時觸控板報的是原始的手指位置，用同一套手勢，另外一份狀態 */
    private val padGesture = GestureLogic(
        touchSlopPx = ViewConfiguration.get(context).scaledTouchSlop.toFloat() / 2f,
        doubleTapSlopPx = GestureLogic.DOUBLE_TAP_SLOP_DP * resources.displayMetrics.density
    )

    private val longPressRunnable = Runnable {
        execute(gesture.handle(GestureLogic.Event.LongPressTimer(SystemClock.uptimeMillis())))
    }

    // ---- 設定（MainActivity 從 AppSettings 套進來） ----

    /** 指標速度：乘在原本的加速上（慢 0.7、標準 1.0、快 1.4） */
    var pointerGainMultiplier: Float
        get() = gesture.pointerGainMultiplier
        set(value) {
            gesture.pointerGainMultiplier = value
            padGesture.pointerGainMultiplier = value
        }

    /** 這一次觸控送了幾次游標移動、其中幾次有送進工作階段。只給 [DebugLog] 用 */
    private var debugMoves = 0
    private var debugMovesSent = 0

    /** 捲動方向反過來 */
    /** 指哪點哪（[GestureLogic.direct]）。鎖住滑鼠時的觸控板不受影響 */
    var directTouch: Boolean
        get() = gesture.direct
        set(value) {
            if (gesture.direct == value) return
            execute(gesture.invalidateGesture())
            gesture.direct = value
            onPicture = true
        }

    /** 指哪點哪時，這一下有沒有點在畫面上。點在黑邊上的什麼都不送 */
    private var onPicture = true

    var reverseScroll: Boolean
        get() = gesture.reverseScroll
        set(value) {
            gesture.reverseScroll = value
            padGesture.reverseScroll = value
        }

    /** 輕點、右鍵、開始拖曳時要不要震一下 */
    var hapticsEnabled = true

    // ---- 示範模式 ----

    private var demoMode = false
    private val demoPattern = DemoPatternView(context)

    // ---- 回饋要用的狀態和畫筆 ----

    private val density = resources.displayMetrics.density

    /** 游標箭頭，尖端在 (0, 0) */
    private val cursorPath = Path()

    private val cursorFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    private val cursorOutlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColor(R.color.bg)
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 2.5f * density
    }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColor(R.color.text_primary)
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
    }
    private val dragRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColor(R.color.accent)
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
    }
    private val dragFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColor(R.color.accent_tint)
        style = Paint.Style.FILL
    }
    private val scrollTrackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColor(R.color.surface_high)
        style = Paint.Style.FILL
    }
    private val scrollThumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColor(R.color.accent)
        style = Paint.Style.FILL
    }

    private val composingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColor(R.color.text_primary)
        textSize = 17f * resources.displayMetrics.scaledDensity
    }
    private val composingBackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColor(R.color.surface_high)
        style = Paint.Style.FILL
    }

    /** 0 = 沒有，1 = 左鍵（一圈），2 = 右鍵（兩圈）。位置存游標比例，畫的時候才換像素，縮放中也不偏 */
    private var rippleKind = RIPPLE_NONE
    private var rippleStartMs = 0L
    private var rippleCursorX = 0f
    private var rippleCursorY = 0f

    /** 捲動指示：手指還在捲的時候一直顯示，放開之後從 [scrollFadeStartMs] 開始淡掉 */
    private var scrollIndicatorOn = false
    private var scrollIndicatorShown = false
    private var scrollFadeStartMs = 0L
    private var scrollHorizontal = false

    /** 指示裡那一小段往哪邊偏，-1 到 1 */
    private var scrollLean = 0f

    init {
        setWillNotDraw(false)
        // 實體鍵盤的按鍵送給有焦點的 View
        isFocusable = true
        isFocusableInTouchMode = true
        defaultFocusHighlightEnabled = false
        // 影像四周的邊，用頁面的底色
        setBackgroundColor(context.getColor(R.color.bg))
        addView(surfaceView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        demoPattern.visibility = GONE
        addView(demoPattern, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        // 箭頭的形狀，單位是 dp 乘上螢幕密度
        val d = density * 1.15f
        cursorPath.moveTo(0f, 0f)
        cursorPath.lineTo(0f, 16.0f * d)
        cursorPath.lineTo(4.2f * d, 12.4f * d)
        cursorPath.lineTo(7.0f * d, 18.6f * d)
        cursorPath.lineTo(9.6f * d, 17.4f * d)
        cursorPath.lineTo(6.9f * d, 11.4f * d)
        cursorPath.lineTo(12.0f * d, 11.4f * d)
        cursorPath.close()

        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                applyFrameRate()
                session?.use { NativeBridge.attachSurface(it, holder.surface) }
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                // 摺疊機展開、旋轉或畫面矩形改變時換輸出 Surface，不中斷連線。
                // 縮放和平移只改 View 變換，不會走到這裡，解碼器不用反覆換 Surface。
                session?.use { NativeBridge.attachSurface(it, holder.surface) }
            }

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                // 回去之後系統就會收掉 Surface，所以要確定解碼器已經放開它：
                // handle 正在別的執行緒上 destroy 的話，等它做完（wait = true）
                session?.use(wait = true) { NativeBridge.attachSurface(it, null) }
            }
        })
    }

    /**
     * 換一個工作階段，或用 null 解除綁定。
     * 換成另一個工作階段時留著原本的影像大小和游標位置（重連時畫面不會跳一下）；解除綁定時全部歸零。
     * 換之前先作廢手勢世代（[releaseHeldInput]）：拖曳的左鍵放開送給舊工作階段，
     * 手指還按著的話這串觸控剩下的事件不會送進新工作階段。
     */
    fun bindSession(handle: SessionHandle?) {
        if (handle === session) return
        releaseHeldInput()
        session = handle
        DebugLog.d { "bindSession bound=${handle != null}" }
        if (handle == null) {
            // 影像大小留著：最後一張畫面還在後面，歸零會把它拉滿整頁。下一個工作階段的第一張會換掉
            cursorEmbedded = false
            hostCursorType = CursorShapes.TYPE_ARROW
            pointWith(CursorPresentation.FINGER)
            updatePointerIcon()
            resetPosition()
            wantEveryPointerEvent(false)
        } else {
            wantEveryPointerEvent(true)
            val surface = surfaceView.holder.surface
            if (surface != null && surface.isValid) {
                handle.use { NativeBridge.attachSurface(it, surface) }
            }
        }
        invalidate()
    }

    /** 換了一台螢幕：游標回中央、縮放歸零，不要把上一台的位置帶過去 */
    fun resetPosition() {
        cursorX = 0.5f
        cursorY = 0.5f
        zoomScale = 1f
        panFractionX = 0f
        panFractionY = 0f
        requestLayout()
        invalidate()
    }

    /** 主機每秒給幾張。超過 60 才跟系統要快一點的更新率；其他時候讓系統自己決定，手指在動時它會調快 */
    fun setStreamFrameRate(fps: Int) {
        if (streamFrameRate == fps) return
        streamFrameRate = fps
        applyFrameRate()
    }

    private fun applyFrameRate() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val surface = surfaceView.holder.surface ?: return
        if (!surface.isValid) return
        // 剛好被系統收掉的 Surface 會丟 IllegalStateException
        runCatching {
            surface.setFrameRate(
                if (streamFrameRate > 60) streamFrameRate.toFloat() else 0f,
                Surface.FRAME_RATE_COMPATIBILITY_DEFAULT
            )
        }
    }

    /** 主機回報的影像大小（[NativeBridge.Listener.onVideoSize]，已經轉到主執行緒） */
    fun setVideoSize(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        if (width == videoWidth && height == videoHeight) return
        videoWidth = width
        videoHeight = height
        requestLayout()
        invalidate()
    }

    /** 主機有沒有把游標畫進影像（[NativeBridge.HOST_CURSOR_EMBEDDED]） */
    fun setCursorEmbedded(embedded: Boolean) {
        if (cursorEmbedded == embedded) return
        cursorEmbedded = embedded
        DebugLog.d { "cursorEmbedded=$embedded" }
        updatePointerIcon()
        invalidate()
    }

    /** 主機的游標形狀（CSS 名稱）。只有系統指標會換形狀 */
    fun setCursorShape(name: String) {
        hostCursorType = CursorShapes.iconType(name)
        updatePointerIcon()
        if (pointing == CursorPresentation.MOUSE_EDGE) invalidate()
    }

    private fun updatePointerIcon() {
        // 主機已畫游標或絕對滑鼠在黑邊：藏起系統指標，顯示主機的實際位置。
        val type = pointing.systemIcon(hostCursorType, cursorEmbedded)
        pointerIcon = PointerIcon.getSystemIcon(context, type)
    }

    /**
     * 作廢目前的手勢並放開還按著的東西。換工作階段、退到背景和重連時用：
     * 拖曳中的左鍵在這裡放開（送給目前綁定的工作階段），手勢狀態清齊、世代加一，
     * 手指還按著的話這串觸控剩下的事件全部略過，直到全部抬起。
     */
    fun releaseHeldInput() {
        // 筆的鍵先放給目前綁定的工作階段，再作廢手指手勢；兩邊都不放會卡鍵到新連線
        releaseStylusButton()
        ignoredStylusPointerId = -1
        swallowFingersUntilAllLifted = false
        execute(gesture.invalidateGesture())
        execute(padGesture.invalidateGesture(), fromPad = true)
        hardware.releaseAll()
        invalidate()
    }

    /** 放開筆按住的鍵（送給目前工作階段）並清筆狀態。沒落筆就什麼都不做 */
    private fun releaseStylusButton() {
        if (stylusButton < 0) return
        input?.use { NativeBridge.mouseButton(it, false, stylusButton, cursorX, cursorY) }
        stylusButton = -1
        stylusPointerId = -1
    }

    /** 只清筆狀態不送放開：工作階段已經沒了，送也送不到，狀態不能留著污染下一串觸控 */
    private fun clearStylusState() {
        stylusButton = -1
        stylusPointerId = -1
        ignoredStylusPointerId = -1
        swallowFingersUntilAllLifted = false
    }

    /** 現在是不是放大中。返回鍵先重置縮放再離開工作階段用 */
    val isZoomed: Boolean
        get() = zoomScale > 1f

    /** 重置縮放回 1 倍並置中 */
    fun resetZoom() {
        if (zoomScale == 1f && panFractionX == 0f && panFractionY == 0f) return
        zoomScale = 1f
        panFractionX = 0f
        panFractionY = 0f
        onZoomChanged()
    }

    /**
     * 開或關示範模式。開的時候影像換成本機畫的測試圖（當成 1920x1080 的畫面來排），
     * 不會呼叫任何原生函式；要在沒有綁工作階段的時候用。
     */
    fun setDemoMode(on: Boolean) {
        if (demoMode == on) return
        releaseHeldInput()
        demoMode = on
        surfaceView.visibility = if (on) GONE else VISIBLE
        demoPattern.visibility = if (on) VISIBLE else GONE
        if (session == null) {
            videoWidth = if (on) DEMO_VIDEO_WIDTH else 0
            videoHeight = if (on) DEMO_VIDEO_HEIGHT else 0
        }
        cursorEmbedded = false
        pointWith(CursorPresentation.FINGER)
        updatePointerIcon()
        cursorX = 0.5f
        cursorY = 0.5f
        rippleKind = RIPPLE_NONE
        scrollIndicatorOn = false
        scrollIndicatorShown = false
        requestLayout()
        invalidate()
    }

    private fun computePicture(viewWidth: Int, viewHeight: Int) {
        var left = 0
        var top = 0
        var width = viewWidth
        var height = viewHeight
        if (videoWidth > 0 && videoHeight > 0 && viewWidth > 0 && viewHeight > 0) {
            val scale = min(viewWidth.toFloat() / videoWidth, viewHeight.toFloat() / videoHeight)
            width = (videoWidth * scale).roundToInt().coerceIn(1, viewWidth)
            height = (videoHeight * scale).roundToInt().coerceIn(1, viewHeight)
            left = (viewWidth - width) / 2
            top = (viewHeight - height) / 2
        }
        basePicture.set(left, top, left + width, top + height)
        applyZoomTransform()
    }

    /**
     * 由 [basePicture] 加縮放和平移比例算出 [picture]，並把平移比例夾住：
     * 放大後畫面要蓋住原本的畫面矩形，不可拖出露出大片黑邊。
     * 這裡不吸附回 1 倍——吸附只在抬指結束捏合時做（[snapZoomIfNeeded]），
     * 捏合中倍率可以停在 1.05 以下。View 尺寸變（旋轉、摺疊展開）時
     * 倍率和平移比例保留，換回像素時相對區域不變，比例在這裡重新夾一次。
     */
    private fun applyZoomTransform() {
        zoomScale = ZoomMath.clampZoom(zoomScale)
        panFractionX = ZoomMath.clampPanFraction(panFractionX, zoomScale, roomX)
        panFractionY = ZoomMath.clampPanFraction(panFractionY, zoomScale, roomY)
        val width = basePicture.width() * zoomScale
        val height = basePicture.height() * zoomScale
        val panX = ZoomMath.panPxFromFraction(panFractionX, basePicture.width().toFloat())
        val panY = ZoomMath.panPxFromFraction(panFractionY, basePicture.height().toFloat())
        val picLeft = basePicture.exactCenterX() + panX - width / 2f
        var picTop = basePicture.exactCenterY() + panY - height / 2f
        liftPx = if (coveredBottom > 0) {
            ZoomMath.shiftAboveKeyboard(
                picTop, picTop + height, picTop + cursorY * height,
                (measuredHeight - coveredBottom).toFloat(), ZoomMath.CURSOR_FOLLOW_MARGIN_DP * density
            )
        } else {
            0f
        }
        picTop -= liftPx
        picture.set(
            picLeft.roundToInt(),
            picTop.roundToInt(),
            (picLeft + width).roundToInt(),
            (picTop + height).roundToInt()
        )
        if (picture != lastPicture) {
            lastPicture.set(picture)
            removeCallbacks(tellPicture)
            post(tellPicture)
        }
    }

    private val tellPicture = Runnable { onPictureChanged() }

    private val roomX: Float
        get() = ZoomMath.room(measuredWidth.toFloat(), basePicture.width().toFloat())
    private val roomY: Float
        get() = ZoomMath.room(measuredHeight.toFloat(), basePicture.height().toFloat())

    /**
     * 把縮放和平移套到子 View 的變換上，不重新排版：
     * 子 View 排在 [basePicture]、中心就是 base 中心，scale 以中心為軸放大，
     * 再用 translation 平移，視覺矩形就和 [picture] 一致，超出 View 的部分靠 clip 裁掉。
     */
    private fun applyChildTransform() {
        val panX = ZoomMath.panPxFromFraction(panFractionX, basePicture.width().toFloat())
        val panY = ZoomMath.panPxFromFraction(panFractionY, basePicture.height().toFloat()) - liftPx
        surfaceView.scaleX = zoomScale
        surfaceView.scaleY = zoomScale
        surfaceView.translationX = panX
        surfaceView.translationY = panY
        demoPattern.scaleX = zoomScale
        demoPattern.scaleY = zoomScale
        demoPattern.translationX = panX
        demoPattern.translationY = panY
    }

    /** 縮放或平移變了：重算視覺矩形、套子 View 變換、重畫。不觸發 layout */
    private fun onZoomChanged() {
        applyZoomTransform()
        applyChildTransform()
        // 滑鼠沒動，畫面也可能變大到蓋住黑邊，或縮回去露出黑邊
        if (followsMouse) presentMouse()
        postInvalidateOnAnimation()
    }

    /** 捏合結束時呼叫：倍率接近 1 就吸附回 1 並置中歸位 */
    private fun snapZoomIfNeeded() {
        if (ZoomMath.snapZoom(zoomScale) == 1f) resetZoom()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        computePicture(measuredWidth, measuredHeight)
        // 子 View 永遠量成沒有縮放的畫面矩形大小，放大靠變換，Surface 尺寸不反覆變
        val widthSpec = MeasureSpec.makeMeasureSpec(basePicture.width(), MeasureSpec.EXACTLY)
        val heightSpec = MeasureSpec.makeMeasureSpec(basePicture.height(), MeasureSpec.EXACTLY)
        surfaceView.measure(widthSpec, heightSpec)
        demoPattern.measure(widthSpec, heightSpec)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        computePicture(right - left, bottom - top)
        surfaceView.layout(basePicture.left, basePicture.top, basePicture.right, basePicture.bottom)
        demoPattern.layout(basePicture.left, basePicture.top, basePicture.right, basePicture.bottom)
        applyChildTransform()
        // 左右邊緣不要被系統返回手勢搶走：在畫面邊緣移游標、拖曳、捏合時
        // 不會誤觸返回。離開工作階段用上方「中斷」按鈕。
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            val edge = (EDGE_GESTURE_EXCLUSION_DP * density).toInt()
            systemGestureExclusionRects = listOf(
                Rect(0, 0, edge, bottom - top),
                Rect(right - left - edge, 0, right - left, bottom - top)
            )
        }
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        if (session == null && !demoMode) return
        val now = SystemClock.uptimeMillis()
        var animating = false

        val px = picture.left + cursorX * picture.width()
        val py = picture.top + cursorY * picture.height()

        // 拖曳中：游標外面一圈固定的圓環
        if (gesture.isDraggingLeft) {
            val radius = DRAG_RING_DP * density
            canvas.drawCircle(px, py, radius, dragFillPaint)
            canvas.drawCircle(px, py, radius, dragRingPaint)
        }

        // 輕點：往外擴散再淡掉的圓環，右鍵多一圈小的。位置用游標比例換像素，縮放中也對得上
        if (rippleKind != RIPPLE_NONE) {
            val t = (now - rippleStartMs).toFloat() / RIPPLE_MS
            if (t >= 1f || t < 0f) {
                rippleKind = RIPPLE_NONE
            } else {
                // 減速：一開始快，後面慢
                val eased = 1f - (1f - t) * (1f - t)
                ringPaint.alpha = ((1f - t) * 230f).toInt()
                val outer = (RIPPLE_START_DP + (RIPPLE_END_DP - RIPPLE_START_DP) * eased) * density
                val rippleX = picture.left + rippleCursorX * picture.width()
                val rippleY = picture.top + rippleCursorY * picture.height()
                canvas.drawCircle(rippleX, rippleY, outer, ringPaint)
                if (rippleKind == RIPPLE_RIGHT) {
                    canvas.drawCircle(rippleX, rippleY, outer * 0.58f, ringPaint)
                }
                animating = true
            }
        }

        // 雙指捲動的指示
        if (scrollIndicatorShown) {
            var fade = 1f
            if (!scrollIndicatorOn) {
                fade = 1f - (now - scrollFadeStartMs).toFloat() / SCROLL_FADE_MS
                if (fade <= 0f) {
                    scrollIndicatorShown = false
                } else {
                    animating = true
                }
            }
            if (scrollIndicatorShown) drawScrollIndicator(canvas, fade.coerceIn(0f, 1f))
        }

        // 本地畫游標，不用等影像（offer 裡 showCursor = false）。主機自己畫進影像時不畫，
        // 絕對滑鼠在影像內用系統指標；黑邊則顯示遠端實際夾住的位置，不多畫一個箭頭。
        if (pointing.drawsLocal(hostCursorType, cursorEmbedded)) {
            canvas.save()
            canvas.translate(px, py)
            canvas.drawPath(cursorPath, cursorOutlinePaint)
            canvas.drawPath(cursorPath, cursorFillPaint)
            canvas.restore()
        }

        hardware.composing?.let { drawComposing(canvas, it, px, py) }

        if (animating) postInvalidateOnAnimation()
    }

    /** 輸入法還沒送出的字，畫在游標旁邊；遠端看不到，要讓打字的人看得到 */
    private fun drawComposing(canvas: Canvas, text: String, px: Float, py: Float) {
        val pad = 8f * density
        val textWidth = composingPaint.measureText(text)
        val boxHeight = composingPaint.textSize + pad * 1.5f
        val left = (px + 4f * density).coerceIn(0f, (width - textWidth - pad * 2).coerceAtLeast(0f))
        val limit = (height - coveredBottom - boxHeight).coerceAtLeast(0f)
        val top = (py + 24f * density).coerceIn(0f, limit)
        canvas.drawRoundRect(left, top, left + textWidth + pad * 2, top + boxHeight, pad, pad, composingBackPaint)
        val baseline = top + pad * 0.5f + composingPaint.textSize
        canvas.drawText(text, left + pad, baseline, composingPaint)
        canvas.drawRect(left + pad, baseline + 3f * density, left + pad + textWidth, baseline + 4.5f * density, composingPaint)
    }

    /** 畫面矩形的右邊（直的捲動）或下邊（橫的捲動）一條短短的軌道，裡面那一段往捲動的方向偏 */
    private fun drawScrollIndicator(canvas: Canvas, fade: Float) {
        val thickness = SCROLL_THICKNESS_DP * density
        val length = SCROLL_LENGTH_DP * density
        val thumb = length * 0.42f
        val margin = SCROLL_MARGIN_DP * density
        val radius = thickness / 2f
        val travel = (length - thumb) / 2f
        scrollTrackPaint.alpha = (fade * 215f).toInt()
        scrollThumbPaint.alpha = (fade * 255f).toInt()
        if (scrollHorizontal) {
            val left = (picture.exactCenterX() - length / 2f)
                .coerceIn(margin, (width - margin - length).coerceAtLeast(margin))
            val bottom = min(picture.bottom.toFloat(), height.toFloat()) - margin
            val top = bottom - thickness
            canvas.drawRoundRect(left, top, left + length, bottom, radius, radius, scrollTrackPaint)
            val thumbLeft = left + travel + scrollLean * travel
            canvas.drawRoundRect(thumbLeft, top, thumbLeft + thumb, bottom, radius, radius, scrollThumbPaint)
        } else {
            val right = min(picture.right.toFloat(), width.toFloat()) - margin
            val left = right - thickness
            val top = (picture.exactCenterY() - length / 2f)
                .coerceIn(margin, (height - margin - length).coerceAtLeast(margin))
            canvas.drawRoundRect(left, top, right, top + length, radius, radius, scrollTrackPaint)
            val thumbTop = top + travel + scrollLean * travel
            canvas.drawRoundRect(left, thumbTop, right, thumbTop + thumb, radius, radius, scrollThumbPaint)
        }
    }

    private fun startRipple(kind: Int) {
        rippleKind = kind
        rippleStartMs = SystemClock.uptimeMillis()
        rippleCursorX = cursorX
        rippleCursorY = cursorY
    }

    /** 捲動已經送出去之後呼叫：更新指示往哪邊偏 */
    private fun noteScroll(dx: Float, dy: Float) {
        scrollHorizontal = abs(dx) > abs(dy)
        val amount = if (scrollHorizontal) dx else dy
        val target = (amount / (SCROLL_FULL_LEAN_DP * density)).coerceIn(-1f, 1f)
        scrollLean = (scrollLean * 0.6f + target * 0.4f).coerceIn(-1f, 1f)
        scrollIndicatorOn = true
        scrollIndicatorShown = true
    }

    private fun endScrollIndicator() {
        if (!scrollIndicatorOn) return
        scrollIndicatorOn = false
        scrollFadeStartMs = SystemClock.uptimeMillis()
    }

    private fun haptic(kind: Int) {
        if (hapticsEnabled) performHapticFeedback(kind)
    }

    /**
     * 執行 [GestureLogic] 回傳的動作，照順序：先把輸入送出去，再更新回饋。
     * 一批動作只要求重畫一次。
     */
    private fun execute(actions: List<GestureLogic.Action>, fromPad: Boolean = false) {
        if (actions.isEmpty()) return
        for (action in actions) {
            when (action) {
                is GestureLogic.Action.MoveCursor ->
                    if (viewOnly) dragPicture(action.dxFraction * picture.width(), action.dyFraction * picture.height())
                    else moveCursor(action.dxFraction, action.dyFraction)
                is GestureLogic.Action.PointAt -> if (!viewOnly) {
                    // 拖曳中拉到黑邊上，就停在畫面的邊緣
                    onPicture = moveCursorTo(action.x, action.y, clampOutside = dragging)
                    followCursorLater = true
                }
                is GestureLogic.Action.Click -> if (!viewOnly && (fromPad || onPicture)) {
                    click(action.button)
                    if (action.button == NativeBridge.BUTTON_LEFT) {
                        haptic(HapticFeedbackConstants.KEYBOARD_TAP)
                        startRipple(RIPPLE_LEFT)
                    } else {
                        haptic(HapticFeedbackConstants.CONTEXT_CLICK)
                        startRipple(RIPPLE_RIGHT)
                    }
                }
                GestureLogic.Action.StartDrag -> if (!viewOnly && (fromPad || onPicture)) {
                    dragging = true
                    session?.use {
                        NativeBridge.mouseButton(it, true, NativeBridge.BUTTON_LEFT, cursorX, cursorY)
                    }
                    DebugLog.d { "drag start at=$cursorX,$cursorY" }
                    haptic(HapticFeedbackConstants.LONG_PRESS)
                }
                GestureLogic.Action.ReleaseDrag -> if (dragging) {
                    dragging = false
                    input?.use {
                        NativeBridge.mouseButton(it, false, NativeBridge.BUTTON_LEFT, cursorX, cursorY)
                    }
                }
                is GestureLogic.Action.Scroll -> if (viewOnly) dragPicture(-action.dxPx, -action.dyPx) else {
                    session?.use { NativeBridge.wheel(it, action.dxPx, action.dyPx, true) }
                    noteScroll(action.dxPx, action.dyPx)
                }
                is GestureLogic.Action.Pinch -> applyPinch(action)
                GestureLogic.Action.ResetZoom -> {
                    resetZoom()
                    haptic(HapticFeedbackConstants.CONTEXT_CLICK)
                }
                GestureLogic.Action.SnapZoom -> snapZoomIfNeeded()
                // 手指擱在觸控板上不動很平常，不能當成按住
                is GestureLogic.Action.ScheduleLongPress -> if (!fromPad) {
                    removeCallbacks(longPressRunnable)
                    postDelayed(longPressRunnable, action.delayMs)
                }
                GestureLogic.Action.CancelLongPress -> if (!fromPad) removeCallbacks(longPressRunnable)
                GestureLogic.Action.EndScrollIndicator -> endScrollIndicator()
            }
        }
        postInvalidateOnAnimation()
    }

    /** 左鍵真的按下去了 */
    private var dragging = false

    /** 直接觸控、下面被鍵盤蓋住：畫面要跟著游標上下移，但手指還在上面時不能動，不然指的位置會一直跑掉 */
    private var followCursorLater = false

    private fun followCursorNow() {
        if (!followCursorLater) return
        followCursorLater = false
        if (coveredBottom > 0) onZoomChanged()
    }

    /** 只看不動時，放大的畫面跟著手指走 */
    private fun dragPicture(dx: Float, dy: Float) {
        if (zoomScale <= 1f || basePicture.width() <= 0 || basePicture.height() <= 0) return
        panFractionX += ZoomMath.panFractionFromPx(dx, basePicture.width().toFloat())
        panFractionY += ZoomMath.panFractionFromPx(dy, basePicture.height().toFloat())
        onZoomChanged()
    }

    /** 游標移動一段（畫面比例）：更新位置、邊緣跟隨、把位置送給主機 */
    private fun moveCursor(dxFraction: Float, dyFraction: Float) {
        cursorX = (cursorX + dxFraction).coerceIn(0f, 1f)
        cursorY = (cursorY + dyFraction).coerceIn(0f, 1f)
        followCursorIfNeeded()
        val sent = session?.use { NativeBridge.pointerMove(it, cursorX, cursorY) } != null
        debugMoves++
        if (sent) debugMovesSent++
    }

    /**
     * 放大時畫面跟著游標走（AnyDesk 式邊緣跟隨）：游標越過可視區邊緣的邊距才平移，
     * 平移量剛好把游標補回邊距線上，不置中、不用動畫，跟手指同一幀，畫面不會跳也不會抖。
     * 游標還在邊距內就完全不動——手動 pinch 平移到別處後，移游標不會把畫面搶回來。
     * 平移一樣走 [applyZoomTransform] 的 clamp，游標在畫面角落時 pan 到上限、游標貼邊即可。
     * 邊距取 56dp 與可視寬高 12% 的較大者、最多可視的 25%（[ZoomMath.followMargin]）。
     */
    private fun followCursorIfNeeded() {
        // 鍵盤開著時畫面跟著游標上下移
        if (coveredBottom > 0) onZoomChanged()
        if (zoomScale <= 1f) return
        val baseWidth = basePicture.width().toFloat()
        val baseHeight = basePicture.height().toFloat()
        if (baseWidth <= 0f || baseHeight <= 0f) return
        val viewWidth = width.toFloat()
        val viewHeight = (height - coveredBottom).toFloat()
        val marginX = ZoomMath.followMargin(viewWidth, ZoomMath.CURSOR_FOLLOW_MARGIN_DP * density)
        val marginY = ZoomMath.followMargin(viewHeight, ZoomMath.CURSOR_FOLLOW_MARGIN_DP * density)
        val px = picture.left + cursorX * picture.width()
        val py = picture.top + cursorY * picture.height()
        val shiftX = ZoomMath.followShift(
            px, 0f, viewWidth, marginX, zoomScale
        )
        val shiftY = ZoomMath.followShift(
            py, 0f, viewHeight, marginY, zoomScale
        )
        if (shiftX == 0f && shiftY == 0f) return
        panFractionX += ZoomMath.panFractionFromPx(shiftX, baseWidth)
        panFractionY += ZoomMath.panFractionFromPx(shiftY, baseHeight)
        onZoomChanged()
    }

    /** 捏合一步：以雙指中心為錨點縮放，中心移動同時平移（[ZoomMath.pinchAnchorPan]） */
    private fun applyPinch(action: GestureLogic.Action.Pinch) {
        val baseWidth = basePicture.width().toFloat()
        val baseHeight = basePicture.height().toFloat()
        if (baseWidth <= 0f || baseHeight <= 0f) return
        if (action.lastSpan <= 0f || action.span <= 0f) return
        // 上一個中心下的畫面內容，縮放後要落在新的中心下。錨點夾在內容範圍內，
        // 在黑邊上捏合時錨點貼邊，不會算出內容外的平移
        val fx = ZoomMath.anchorFraction(
            action.lastCenterX, picture.left.toFloat(), picture.width().toFloat()
        )
        val fy = ZoomMath.anchorFraction(
            action.lastCenterY, picture.top.toFloat(), picture.height().toFloat()
        )
        zoomScale = ZoomMath.clampZoom(zoomScale * action.span / action.lastSpan)
        val panX = ZoomMath.pinchAnchorPan(
            action.centerX, fx, baseWidth, zoomScale, basePicture.exactCenterX()
        )
        val panY = ZoomMath.pinchAnchorPan(
            action.centerY, fy, baseHeight, zoomScale, basePicture.exactCenterY()
        )
        panFractionX = ZoomMath.panFractionFromPx(panX, baseWidth)
        panFractionY = ZoomMath.panFractionFromPx(panY, baseHeight)
        onZoomChanged()
    }

    private fun click(button: Int) {
        val sent = session?.use {
            NativeBridge.mouseButton(it, true, button, cursorX, cursorY)
            NativeBridge.mouseButton(it, false, button, cursorX, cursorY)
        } != null
        DebugLog.d { "click button=$button at=$cursorX,$cursorY sent=$sent" }
    }

    /**
     * 手寫筆懸停（S Pen 還沒碰到螢幕）：游標直接跟著筆尖走，不按鍵。
     * 主機的 mouse move 本來就支援無按鍵移動，這條路不用新協定。
     */
    override fun onHoverEvent(event: MotionEvent): Boolean {
        if (!acceptsInput) return false
        if (hardware.isMouse(event)) return hardware.onMouseMotion(event)
        if (!StylusLogic.isStylus(event.getToolType(0))) return super.onHoverEvent(event)
        pointWith(CursorPresentation.FINGER)
        // 手指拖曳中懸停不搶游標；ENTER 和 MOVE 都移，進場第一點就跟上
        if (StylusLogic.hoverShouldMove(stylusButton >= 0, gesture.isGestureActive) &&
            (event.actionMasked == MotionEvent.ACTION_HOVER_MOVE ||
                event.actionMasked == MotionEvent.ACTION_HOVER_ENTER)
        ) {
            moveCursorTo(event.x, event.y, clampOutside = false)
        }
        return true
    }

    /**
     * 絕對定位：View 座標直接換成畫面比例，游標跳到筆尖底下並送出。回傳有沒有真的移。
     * 絕對定位不做邊緣跟隨：跟隨平移畫面後筆尖底下的內容就換了，下一個取樣點
     * 用新矩形重算會跳一截、筆跡在 zoom 邊緣抖。放大時筆能寫的範圍就是可視區。
     * [clampOutside] 為 false 時黑邊上的點直接忽略（落筆／懸停不誤點邊緣）；
     * 筆已落下拖曳中為 true，拖到黑邊夾在邊緣繼續送。
     * [redraw] 為 false 給歷史取樣點用：只送移動，不重畫。
     */
    private fun moveCursorTo(
        viewX: Float, viewY: Float,
        clampOutside: Boolean = true,
        redraw: Boolean = true
    ): Boolean {
        if (!clampOutside && !StylusLogic.isInsidePicture(
                viewX, viewY,
                picture.left.toFloat(), picture.top.toFloat(),
                picture.width().toFloat(), picture.height().toFloat()
            )
        ) return false
        val norm = StylusLogic.normInPicture(
            viewX, viewY,
            picture.left.toFloat(), picture.top.toFloat(),
            picture.width().toFloat(), picture.height().toFloat()
        ) ?: return false
        cursorX = norm.first
        cursorY = norm.second
        input?.use { NativeBridge.pointerMove(it, cursorX, cursorY) }
        if (redraw) postInvalidateOnAnimation()
        return true
    }

    /**
     * 手寫筆事件：落筆＝游標到筆尖並按住鍵（側鍵／橡皮擦換鍵，見 [StylusLogic]），
     * 移動＝拖曳，抬筆＝放開。筆落下期間手指事件全部忽略（手掌壓到螢幕不會亂點）。
     * 回傳 true 代表這串事件由筆處理完，不進手指手勢狀態機。
     */
    private fun handleStylusEvent(event: MotionEvent): Boolean {
        val action = event.actionMasked
        // 被忽略的那支筆（落在黑邊）：事件吞到它抬起為止，不進手指手勢
        if (ignoredStylusPointerId >= 0) {
            val upId = when (action) {
                MotionEvent.ACTION_POINTER_UP -> event.getPointerId(event.actionIndex)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> ignoredStylusPointerId
                else -> -1
            }
            if (upId == ignoredStylusPointerId) ignoredStylusPointerId = -1
            // 筆還沒抬起時手指事件也吞：手掌壓著不該在筆旁邊亂點
            if (stylusButton < 0) return true
        }
        if (stylusButton < 0) {
            // 筆還沒落下：只有筆的 Down 才接手，手指事件照常走手勢
            if (action != MotionEvent.ACTION_DOWN &&
                action != MotionEvent.ACTION_POINTER_DOWN
            ) return false
            val index = if (action == MotionEvent.ACTION_POINTER_DOWN) event.actionIndex else 0
            if (!StylusLogic.isStylus(event.getToolType(index))) return false
            // 筆接手前先作廢手指手勢：放拖曳鍵、取消長按計時器；手指還按著的話
            // 這串觸控剩下的手指事件被世代作廢吞掉，直到全部抬起，不會在筆抬起後接續舊手勢
            execute(gesture.invalidateGesture())
            if (event.pointerCount > 1) swallowFingersUntilAllLifted = true
            if (!moveCursorTo(event.getX(index), event.getY(index), clampOutside = false)) {
                // 黑邊或畫面還沒量好：不送 down、不進筆狀態，這支筆吞到抬起
                ignoredStylusPointerId = event.getPointerId(index)
                return true
            }
            stylusPointerId = event.getPointerId(index)
            // 側鍵在落筆當下判讀、整筆不換鍵；寫到一半按側鍵（ACTION_BUTTON_PRESS）不處理，
            // 部分裝置 DOWN 的 buttonState 帶不帶得到側鍵未實機驗證
            stylusButton = StylusLogic.buttonFor(event.getToolType(index), event.buttonState)
            input?.use { NativeBridge.mouseButton(it, true, stylusButton, cursorX, cursorY) }
            return true
        }
        // 筆已落下：只認筆的那個 pointer，其餘（手掌、手指）一律吞掉
        if (action == MotionEvent.ACTION_POINTER_DOWN) swallowFingersUntilAllLifted = true
        val index = event.findPointerIndex(stylusPointerId)
        when (action) {
            MotionEvent.ACTION_MOVE -> {
                if (index >= 0) {
                    // 歷史取樣點只送移動（不重畫），最後一點才重畫；240Hz 筆一幀十幾個點不疊副作用
                    for (h in 0 until event.historySize) {
                        moveCursorTo(
                            event.getHistoricalX(index, h),
                            event.getHistoricalY(index, h),
                            redraw = false
                        )
                    }
                    moveCursorTo(event.getX(index), event.getY(index))
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP,
            MotionEvent.ACTION_CANCEL -> {
                val upPointerId = if (action == MotionEvent.ACTION_POINTER_UP) {
                    event.getPointerId(event.actionIndex)
                } else {
                    stylusPointerId
                }
                if (StylusLogic.shouldReleaseOnUp(action, upPointerId, stylusPointerId)) {
                    if (index >= 0) moveCursorTo(event.getX(index), event.getY(index))
                    releaseStylusButton()
                }
            }
        }
        return true
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        // 沒有工作階段時不接觸控；示範模式例外，游標和回饋照常在本機動。
        // 先清筆狀態：session 解綁後抬筆事件到不了這裡，狀態留著會永遠卡住
        if (session == null && !demoMode) {
            clearStylusState()
            return false
        }
        if (event.actionMasked == MotionEvent.ACTION_DOWN) takeFocus()
        if (hardware.isMouse(event)) return viewOnly || hardware.onMouseTouch(event)
        if (event.actionMasked == MotionEvent.ACTION_DOWN) pointWith(CursorPresentation.FINGER)
        // 只看不動時，筆和手指一樣用來縮放和平移
        if (!viewOnly && handleStylusEvent(event)) return true
        if (swallowFingersUntilAllLifted) {
            if (event.actionMasked == MotionEvent.ACTION_UP ||
                event.actionMasked == MotionEvent.ACTION_CANCEL
            ) swallowFingersUntilAllLifted = false
            return true
        }
        fingerEvent(event, gesture, fromPad = false)
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) followCursorNow()
        return true
    }

    /** 手指的觸控，和鎖住滑鼠時觸控板上的手指，走同一套手勢 */
    private fun fingerEvent(event: MotionEvent, gesture: GestureLogic, fromPad: Boolean) {
        fun execute(actions: List<GestureLogic.Action>) = this.execute(actions, fromPad)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                debugMoves = 0
                debugMovesSent = 0
                DebugLog.d {
                    "touch down at=${event.x},${event.y} bound=${session != null} embedded=$cursorEmbedded " +
                        "cursor=$cursorX,$cursorY picture=${picture.width()}x${picture.height()} " +
                        "gain=$pointerGainMultiplier generation=${gesture.generation}"
                }
                execute(
                    gesture.handle(
                        GestureLogic.Event.Down(
                            event.x, event.y, event.eventTime, event.getPointerId(0)
                        )
                    )
                )
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                execute(
                    gesture.handle(
                        GestureLogic.Event.PointerDown(pointersOf(event), event.eventTime)
                    )
                )
            }
            MotionEvent.ACTION_MOVE -> {
                if (event.pointerCount == 1) {
                    // 整批歷史取樣點一次丟進狀態機，合併成一次游標移動送出、重畫一次
                    val samples = ArrayList<GestureLogic.Pointer>(event.historySize + 1)
                    val pointerId = event.getPointerId(0)
                    for (h in 0 until event.historySize) {
                        samples += GestureLogic.Pointer(
                            pointerId, event.getHistoricalX(0, h), event.getHistoricalY(0, h)
                        )
                    }
                    samples += GestureLogic.Pointer(pointerId, event.x, event.y)
                    execute(
                        gesture.handle(
                            GestureLogic.Event.MoveSingle(
                                samples,
                                picture.width().toFloat(),
                                picture.height().toFloat(),
                                cursorX,
                                cursorY
                            )
                        )
                    )
                } else {
                    execute(gesture.handle(GestureLogic.Event.MoveMulti(pointersOf(event))))
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                execute(
                    gesture.handle(
                        GestureLogic.Event.PointerUp(
                            pointersOf(event), event.actionIndex, event.eventTime, zoomScale
                        )
                    )
                )
            }
            MotionEvent.ACTION_UP -> {
                DebugLog.d {
                    "touch end moves=$debugMoves sent=$debugMovesSent cursor=$cursorX,$cursorY " +
                        "dragging=${gesture.isDraggingLeft}"
                }
                execute(gesture.handle(GestureLogic.Event.Up(event.x, event.y, event.eventTime)))
            }
            MotionEvent.ACTION_CANCEL -> {
                execute(gesture.handle(GestureLogic.Event.Cancel(event.eventTime)))
            }
        }
    }

    // ---- 實體鍵盤、滑鼠、觸控板（判斷在 [HardwareInput]，這裡只送出和更新畫面） ----

    override fun dispatchKeyEventPreIme(event: KeyEvent): Boolean =
        hardware.onKeyBeforeInputMethod(event) || super.dispatchKeyEventPreIme(event)

    override fun dispatchKeyEvent(event: KeyEvent): Boolean = hardware.onKey(event) || super.dispatchKeyEvent(event)

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (acceptsInput && hardware.isMouse(event)) return hardware.onMouseMotion(event)
        return super.onGenericMotionEvent(event)
    }

    /**
     * Recover only an unhandled absolute mouse wheel over a real letterbox.
     * [HardwareInput.onMouseMotion] leaves out the controls of the app, as it does for every other wheel event.
     */
    fun forwardUnhandledEdgeScroll(event: MotionEvent): Boolean {
        if (!acceptsInput || !isShown || !hasWindowFocus() || hasPointerCapture() ||
            event.actionMasked != MotionEvent.ACTION_SCROLL || !hardware.isMouse(event) || picture.isEmpty) return false
        val location = IntArray(2)
        getLocationInWindow(location)
        val x = event.x - location[0]
        val y = event.y - location[1]
        if (!MouseMath.isVisibleLetterboxTarget(
                x, y, width.toFloat(), height.toFloat(), coveredBottom.toFloat(),
                picture.left.toFloat(), picture.top.toFloat(), picture.width().toFloat(), picture.height().toFloat()
            )) return false
        val local = MotionEvent.obtain(event)
        return try {
            local.offsetLocation(-location[0].toFloat(), -location[1].toFloat())
            hardware.onMouseMotion(local)
        } finally {
            local.recycle()
        }
    }

    override fun onCapturedPointerEvent(event: MotionEvent): Boolean = hardware.onLockedPointer(event)

    override fun onPointerCaptureChange(hasCapture: Boolean) {
        super.onPointerCaptureChange(hasCapture)
        // Android may keep its system pointer hidden after release until the
        // first absolute event. Keep drawing our last position during that gap.
        pointWith(if (hasCapture) CursorPresentation.LOCKED_MOUSE else CursorPresentation.FINGER)
        hardware.onLockChanged(hasCapture)
    }

    override fun onCheckIsTextEditor(): Boolean = hardware.usesInputMethod

    override fun onCreateInputConnection(info: EditorInfo): InputConnection? = hardware.createInputConnection(info)

    /** 螢幕鍵盤正開著給輸入框用：點畫面不能把焦點拿走，不然它會收起來 */
    var softKeyboardOpen = false

    fun takeFocus() {
        if (!softKeyboardOpen && !isFocused) requestFocus()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) leaveAbsoluteMouse()
        hardware.onWindowFocus(hasWindowFocus)
    }

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        // 之後的「放開」會送到別的地方
        if (!gainFocus) hardware.releaseAll()
    }

    /** 有工作階段（或示範）時才收實體鍵盤和滑鼠 */
    val acceptsInput: Boolean get() = (session != null || demoMode) && !viewOnly

    private fun pointWith(what: CursorPresentation) {
        if (pointing == what) return
        pointing = what
        updatePointerIcon()
        invalidate()
    }

    /** 離開 View 時不用藏住本機指標；若正在鎖定，不讓遲到的 hover exit 改變模式。 */
    fun leaveAbsoluteMouse() {
        mouseX = Float.NaN
        pointWith(pointing.mouseExit())
    }

    /** 滑鼠在 View 的 ([viewX], [viewY])：主機的游標直接到那裡，放大時畫面跟著平移 */
    fun pointAt(viewX: Float, viewY: Float) {
        if (!viewX.isFinite() || !viewY.isFinite() || picture.isEmpty || width <= 0 || height <= 0) return
        val x = MouseMath.hostFraction(viewX, width.toFloat(), picture.left.toFloat(), picture.width().toFloat())
        val y = MouseMath.hostFraction(viewY, height.toFloat(), picture.top.toFloat(), picture.height().toFloat())
        cursorX = x
        cursorY = y
        if (zoomScale > 1f) {
            panFractionX = MouseMath.panForPointer(x, zoomScale, roomX)
            panFractionY = MouseMath.panForPointer(y, zoomScale, roomY)
            onZoomChanged()
        }
        mouseX = viewX
        mouseY = viewY
        presentMouse()
        input?.use { NativeBridge.pointerMove(it, cursorX, cursorY) }
        if (pointing == CursorPresentation.MOUSE_EDGE) postInvalidateOnAnimation()
    }

    /** 沒鎖住的滑鼠在這個 View 的哪裡；離開了是 NaN */
    private var mouseX = Float.NaN
    private var mouseY = Float.NaN

    val followsMouse: Boolean get() = pointing.followsMouse

    /** 滑鼠在黑邊就換成我們畫的箭頭，停在電腦的游標真正的位置。旁邊有 App 的按鈕時留著系統的，才看得到自己指著哪裡 */
    private fun presentMouse() {
        if (mouseX.isNaN()) return
        val inLetterbox = MouseMath.isInLetterbox(mouseX, width.toFloat(), picture.left.toFloat(), picture.width().toFloat()) ||
            MouseMath.isInLetterbox(mouseY, height.toFloat(), picture.top.toFloat(), picture.height().toFloat())
        pointWith(CursorPresentation.absolute(inLetterbox && controls?.isNear(mouseX, mouseY) != true))
    }

    /** 蓋在畫面上的 App 按鈕；座標是這個 View 裡的 */
    interface Controls {
        fun isOver(x: Float, y: Float): Boolean
        fun isNear(x: Float, y: Float): Boolean
    }

    var controls: Controls? = null

    fun isOverControl(x: Float, y: Float): Boolean = controls?.isOver(x, y) == true

    /** 鎖住的滑鼠移動了幾個像素 */
    fun nudge(dxPx: Float, dyPx: Float) {
        if (picture.width() <= 0 || picture.height() <= 0) return
        val gain = pointerGainMultiplier
        moveCursor(dxPx * gain / picture.width(), dyPx * gain / picture.height())
        postInvalidateOnAnimation()
    }

    fun mouseButton(button: Int, down: Boolean) {
        input?.use { NativeBridge.mouseButton(it, down, button, cursorX, cursorY) }
    }

    /** dy 正值往下捲。捲動指示只給手指看，滑鼠不用 */
    fun wheel(dx: Float, dy: Float) {
        input?.use { NativeBridge.wheel(it, dx, dy, true) }
    }

    fun magnifyHost(phase: Int, amount: Float) {
        input?.use { NativeBridge.magnify(it, phase, amount) }
    }

    /** 本機放大，游標底下的那一點不動 */
    fun zoomAtCursor(factor: Float) {
        val px = picture.left + cursorX * picture.width()
        val py = picture.top + cursorY * picture.height()
        applyPinch(GestureLogic.Action.Pinch(px, py, px, py, span = factor, lastSpan = 1f))
        if (followsMouse) {
            panFractionX = MouseMath.panForPointer(cursorX, zoomScale, roomX)
            panFractionY = MouseMath.panForPointer(cursorY, zoomScale, roomY)
            onZoomChanged()
        }
    }

    fun endZoom() = snapZoomIfNeeded()

    fun sendKeys(ops: List<HardwareKeyboard.Op>) {
        if (ops.isEmpty()) return
        input?.use {
            for (op in ops) when (op) {
                is HardwareKeyboard.Op.Mask -> NativeBridge.setModifiers(it, op.mods or stickyMask)
                is HardwareKeyboard.Op.Key -> NativeBridge.sendKey(it, op.down, op.repeat, op.code)
            }
        }
    }

    fun sendText(text: String) {
        val clean = text.replace("\u0000", "")
        if (clean.isNotEmpty()) input?.use { NativeBridge.sendText(it, clean) }
    }

    /** 鎖住滑鼠時觸控板的原始手指，座標已經換成畫面像素 */
    fun padFingers(event: MotionEvent) = fingerEvent(event, padGesture, fromPad = true)

    fun forgetPadFingers() = execute(padGesture.invalidateGesture(), fromPad = true)

    /** 目前游標在 View 上的位置，給輸入法的候選字視窗用 */
    val cursorViewX: Float get() = picture.left + cursorX * picture.width()
    val cursorViewY: Float get() = picture.top + cursorY * picture.height()

    /** 每個指標事件到了就給，不等下一幀：滑鼠和觸控都少等最多一幀 */
    fun wantEveryPointerEvent(on: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            requestUnbufferedDispatch(if (on) InputDevice.SOURCE_CLASS_POINTER else InputDevice.SOURCE_CLASS_NONE)
        }
    }

    private fun pointersOf(event: MotionEvent): List<GestureLogic.Pointer> {
        val pointers = ArrayList<GestureLogic.Pointer>(event.pointerCount)
        for (index in 0 until event.pointerCount) {
            pointers += GestureLogic.Pointer(
                event.getPointerId(index), event.getX(index), event.getY(index)
            )
        }
        return pointers
    }

    private companion object {
        const val EDGE_GESTURE_EXCLUSION_DP = 32f

        const val RIPPLE_NONE = 0
        const val RIPPLE_LEFT = 1
        const val RIPPLE_RIGHT = 2
        const val RIPPLE_MS = 180f
        const val RIPPLE_START_DP = 8f
        const val RIPPLE_END_DP = 28f
        const val DRAG_RING_DP = 15f

        const val SCROLL_FADE_MS = 280f
        const val SCROLL_THICKNESS_DP = 5f
        const val SCROLL_LENGTH_DP = 64f
        const val SCROLL_MARGIN_DP = 8f
        const val SCROLL_FULL_LEAN_DP = 14f

        /** 示範模式假裝的影像大小，只用來決定測試圖的長寬比 */
        const val DEMO_VIDEO_WIDTH = 1920
        const val DEMO_VIDEO_HEIGHT = 1080
    }
}
