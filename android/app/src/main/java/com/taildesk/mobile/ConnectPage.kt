// SPDX-License-Identifier: AGPL-3.0-only

package com.taildesk.mobile

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Rect
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.Space
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.Executors

/**
 * 連線頁（page_connect.xml）：電腦清單、加裝置的表單、Tailscale 匯入和喚醒。
 * 建立工作階段的是 [MainActivity]，這裡只決定連哪一台、用哪個 token（[Actions.startSession]）。
 *
 * 全部在主執行緒上用；網路的事在 [pool] 裡跑，結果經過 [onMain] 回來，[close] 之後不會再碰畫面。
 */
class ConnectPage(
    private val activity: Activity,
    private val settings: AppSettings,
    private val secureStore: SecureStore,
    private val actions: Actions
) {
    interface Actions {
        /** [address] 是不含 token 的位址，[displayId] 是上次在這台選的螢幕（沒選過是 null） */
        fun startSession(endpoint: HostEndpoint, address: String, token: String, displayId: String?)
        fun chooseDisplay(displays: List<HostDisplay>, selectedId: String?, address: String)
        fun openFiles(host: SavedHost)
        fun openSettings()
        fun openDemo()
    }

    private class Row(val view: View) {
        val dot: View = view.findViewById(R.id.host_dot)
        val name: TextView = view.findViewById(R.id.host_name)
        val status: TextView = view.findViewById(R.id.host_status)
        val error: TextView = view.findViewById(R.id.host_error)
        val action: Button = view.findViewById(R.id.host_action)
        val more: View = view.findViewById(R.id.host_more)
    }

    private val page: View = activity.findViewById(R.id.connect_page)
    private val content: View = activity.findViewById(R.id.connect_content)
    private val message: TextView = activity.findViewById(R.id.connect_message)
    private val demoCaption: TextView = activity.findViewById(R.id.demo_caption)
    private val foundCard: View = activity.findViewById(R.id.found_card)
    private val foundText: TextView = activity.findViewById(R.id.found_text)
    private val form: View = activity.findViewById(R.id.add_panel)
    private val formIntro: View = activity.findViewById(R.id.saved_hosts_empty)
    private val hostInput: EditText = activity.findViewById(R.id.host_input)
    private val tokenInput: EditText = activity.findViewById(R.id.token_input)
    private val chooseDisplayButton: Button = activity.findViewById(R.id.choose_display_button)
    private val importButton: Button = activity.findViewById(R.id.tailscale_import_button)
    private val list: LinearLayout = activity.findViewById(R.id.saved_hosts_list)

    private val handler = Handler(Looper.getMainLooper())
    private val pool = Executors.newFixedThreadPool(HostProber.THREADS)
    private val prober = HostProber(
        object : HostProber.Later {
            override fun now() = SystemClock.elapsedRealtime()
            override fun post(delayMs: Long, block: () -> Unit): () -> Unit {
                val job = Runnable { block() }
                handler.postDelayed(job, delayMs)
                return { handler.removeCallbacks(job) }
            }
        },
        object : HostProber.Listener {
            override fun onProbed(address: String, result: Discovery.ProbeResult) = learn(address, result)
            override fun onRoundDone() = roundDone()
        },
        pool = pool
    )
    private val importer = TailscaleImport(
        object : TailscaleImport.Credentials {
            override val id get() = secureStore.get(SecureStore.TAILSCALE_CLIENT_ID)
            override val secret get() = secureStore.get(SecureStore.TAILSCALE_CLIENT_SECRET)
            override fun save(id: String, secret: String): Boolean =
                secureStore.put(SecureStore.TAILSCALE_CLIENT_ID, id) &&
                    secureStore.put(SecureStore.TAILSCALE_CLIENT_SECRET, secret)

            override fun clear() {
                secureStore.remove(SecureStore.TAILSCALE_CLIENT_ID)
                secureStore.remove(SecureStore.TAILSCALE_CLIENT_SECRET)
            }
        },
        pool
    )

    private var closed = false
    private var started = false
    private var inSession = false

    /** 每台最近一次的答案（排序和挑代送喚醒封包的電腦用），和這一輪已經有的答案（顯示用） */
    private val known = HashMap<String, Discovery.ProbeResult>()
    private val answers = HashMap<String, Discovery.ProbeResult>()
    private val rows = HashMap<String, Row>()
    private var order: List<SavedHost> = emptyList()
    private var columns = 1

    /** 上次連這台失敗的原因，寫在它那一列上 */
    private val errors = HashMap<String, String>()

    /** 喚醒封包正在送的電腦；送出之後由 [prober] 等它醒來 */
    private val sendingWake = HashSet<String>()

    /** 主機列出來的 tailnet 電腦；只留在記憶體裡 */
    private var peers: List<FoundHost> = emptyList()
    private var peersAsked = false
    private var fullToldFor: String? = null

    private var tailscaleUp = false
    private var tailscaleWoken = false
    private var probeOnceMore = false
    private val network = activity.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) = onMain { tailscaleChanged() }
        override fun onLost(network: Network) = onMain { tailscaleChanged() }
    }

    /** 不是 null 的時候清單顯示示範用的假電腦：不探測、不存、點了開示範畫面 */
    private var demo: List<Pair<SavedHost, Discovery.ProbeResult>>? = null

    init {
        activity.findViewById<View>(R.id.connect_button).setOnClickListener { connectFromForm() }
        tokenInput.onEnter(EditorInfo.IME_ACTION_GO) { connectFromForm() }
        activity.findViewById<View>(R.id.refresh_button).setOnClickListener { refresh() }
        activity.findViewById<View>(R.id.add_button).setOnClickListener { setFormOpen(form.visibility != View.VISIBLE) }
        activity.findViewById<View>(R.id.settings_button).setOnClickListener {
            hideKeyboard()
            actions.openSettings()
        }
        activity.findViewById<View>(R.id.demo_button).setOnClickListener { actions.openDemo() }
        activity.findViewById<View>(R.id.found_choose_button).setOnClickListener { choosePeers() }
        chooseDisplayButton.setOnClickListener { formAddress()?.let { askDisplays(it, formToken()) } }
        activity.findViewById<View>(R.id.save_host_button).setOnClickListener { saveFromForm() }
        activity.findViewById<View>(R.id.add_device_button).setOnClickListener { addByName() }
        importButton.setOnClickListener { importFromTailscale() }

        tailscaleUp = TailscaleNetProbe.findTailscaleVpnIpv4(activity) != null
        page.addOnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
            if (right - left != oldRight - oldLeft) page.post { fitWidth() }
        }
        renderList()
        setFormOpen(settings.savedHosts.isEmpty())
    }

    // ---- 生命週期 ----

    fun onStart() {
        started = true
        val vpn = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        network.registerNetworkCallback(vpn, networkCallback)
        tailscaleChanged()
        resume()
    }

    fun onStop() {
        started = false
        network.unregisterNetworkCallback(networkCallback)
        prober.pause()
    }

    fun close() {
        closed = true
        prober.close()
        handler.removeCallbacksAndMessages(null)
    }

    fun onSessionStarted() {
        inSession = true
        peersAsked = false
        prober.pause()
        showMessage(null)
    }

    /** 回到清單。[error] 是 null 代表使用者自己離開的 */
    fun onSessionEnded(address: String, error: String? = null, needToken: Boolean = false) {
        inSession = false
        val saved = SavedHosts.find(settings.savedHosts, address)
        val onRow = error != null && saved != null && !needToken
        if (error != null && saved != null && onRow) errors[saved.address] = error
        renderList()
        if (started) resume()
        if (error == null || onRow) {
            setFormOpen(order.isEmpty())
            if (onRow) rows[address]?.let { scrollTo(it.view) }
            return
        }
        // 還沒存的電腦沒有自己的列；要 token 的時候也得回到表單
        setFormOpen(true)
        // 使用者打的就是這台的話原樣留著，網址裡可能帶著 token
        if (SavedHosts.identity(hostInput.text.toString()) != address) hostInput.setText(address)
        showMessage(error, isError = true)
        if (needToken) {
            tokenInput.setText("")
            tokenInput.requestFocus()
        }
    }

    /** 主機認證過、讀到狀態了：記下這台，連同 token 和喚醒要用的資料。重連時會再來一次 */
    fun onHostSeen(
        address: String,
        token: String,
        hostName: String,
        hostVersion: String,
        statusUrl: String,
        lan: List<Discovery.LanInterface>,
        wakeablePeers: List<Discovery.WakeablePeer>
    ) {
        errors.remove(address)
        var hosts = settings.savedHosts
        if (SavedHosts.isFull(hosts, address)) {
            if (fullToldFor != address) tell(activity.getString(R.string.hosts_full, SavedHosts.MAX_HOSTS))
            fullToldFor = address
        } else {
            hosts = SavedHosts.afterConnect(hosts, address, hostName, preferredDisplayFor(address))
            if (token.isNotEmpty() && !secureStore.put(SecureStore.hostTokenKey(address), token)) {
                tell(activity.getString(R.string.tailscale_credential_save_failed))
            }
        }
        Discovery.wakeTarget(lan)?.let {
            hosts = SavedHosts.withWolInfo(hosts, address, it.mac, it.broadcast, it.subnet)
        }
        for (peer in wakeablePeers) {
            // 名稱唯一、目標還沒 MAC 才配，免得把 MAC 寫到錯的裝置
            val match = Discovery.wakeablePeerMatch(hosts, wakeablePeers, peer, excludeAddress = address) ?: continue
            hosts = SavedHosts.withWolInfo(
                hosts, match.address, peer.mac, peer.broadcast, peer.subnet, onlyIfNoMac = true
            )
        }
        save(hosts)
        (Discovery.tailnetSuffixFromStatusUrl(statusUrl) ?: Discovery.tailnetSuffixFromStatusUrl(address))
            ?.let { settings.tailnetSuffix = it }
        if (!peersAsked && PeerList.offeredBy(address, hostVersion)) {
            peersAsked = true
            // 等畫面出來再問：主機要先探測每一台才回答
            handler.postDelayed({ readPeers(address) }, PEERS_DELAY_MS)
        }
    }

    /** 返回鍵：示範清單或打開的表單先收掉。沒有東西可收回 false */
    fun back(): Boolean = when {
        demo != null -> {
            endDemo()
            true
        }
        form.visibility == View.VISIBLE && settings.savedHosts.isNotEmpty() -> {
            setFormOpen(false)
            true
        }
        else -> false
    }

    // ---- 訊息和示範 ----

    fun showMessage(text: String?, isError: Boolean = false) {
        if (demo == null) demoCaption.visibility = View.GONE
        message.text = text.orEmpty()
        message.visibility = if (text.isNullOrEmpty()) View.GONE else View.VISIBLE
        message.setBackgroundResource(if (isError) R.drawable.bg_error else R.drawable.bg_info)
        message.setTextColor(activity.getColor(if (isError) R.color.danger else R.color.text_primary))
        if (!text.isNullOrEmpty()) scrollTo(message)
    }

    private fun scrollTo(view: View) {
        view.post { view.requestRectangleOnScreen(Rect(0, 0, view.width, view.height)) }
    }

    /** 範例訊息旁邊一定有「示範模式：範例訊息」，不會被當成真的錯誤 */
    fun showDemoError() {
        showMessage(activity.getString(R.string.end_unreachable), isError = true)
        demoCaption.setText(R.string.demo_sample_caption)
        demoCaption.visibility = View.VISIBLE
    }

    fun showDemoComputers() {
        prober.pause()
        demo = HostRows.demo()
        showMessage(null)
        demoCaption.setText(R.string.demo_mode)
        demoCaption.visibility = View.VISIBLE
        setFormOpen(false)
        foundCard.visibility = View.GONE
        renderList()
    }

    fun endDemo() {
        val hadList = demo != null
        demo = null
        if (demoCaption.visibility == View.VISIBLE) showMessage(null)
        if (!hadList) return
        renderList()
        setFormOpen(settings.savedHosts.isEmpty())
        if (started) resume()
    }

    /** 主機拒絕時給使用者看的字；主機有說明就一起顯示 */
    fun refusedText(status: Int, detail: String): String = when {
        status == 429 -> activity.getString(R.string.end_too_many_attempts)
        detail.isNotBlank() -> activity.getString(R.string.end_host_refused_detail, detail, status)
        else -> activity.getString(R.string.end_host_refused, status)
    }

    // ---- 清單 ----

    private fun fitWidth() {
        if (closed || page.width == 0) return
        val cap = dp(LIST_MAX_WIDTH_DP)
        setWidth(content, if (page.width > cap) cap else ViewGroup.LayoutParams.MATCH_PARENT)
        val formCap = dp(FORM_MAX_WIDTH_DP)
        setWidth(form, if (page.width - dp(32) > formCap) formCap else ViewGroup.LayoutParams.MATCH_PARENT)
        val wanted = HostRows.columns((page.width / activity.resources.displayMetrics.density).toInt())
        if (wanted != columns) {
            columns = wanted
            renderList()
        }
    }

    private fun setWidth(view: View, width: Int) {
        if (view.layoutParams.width == width) return
        view.layoutParams = view.layoutParams.apply { this.width = width }
    }

    /** 重建清單。只有名稱或狀態變了時用 [updateRow]，捲動位置和焦點才不會跳掉 */
    private fun renderList() {
        order = currentOrder()
        list.removeAllViews()
        rows.clear()
        for (line in order.chunked(columns)) {
            val lineView = LinearLayout(activity)
            lineView.isBaselineAligned = false
            for (i in 0 until columns) {
                // 空格用 Space：普通的 View 會把最後一列撐到整頁高
                val view = line.getOrNull(i)?.let { makeRow(it, lineView) } ?: Space(activity)
                val params = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
                if (i > 0) params.marginStart = dp(8)
                lineView.addView(view, params)
            }
            val params = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
            params.topMargin = dp(8)
            list.addView(lineView, params)
        }
        formIntro.visibility = if (order.isEmpty()) View.VISIBLE else View.GONE
        updateFound()
    }

    private fun currentOrder(): List<SavedHost> =
        demo?.let { fakes -> HostRows.ordered(fakes.map { it.first }, fakes.associate { it.first.address to it.second }) }
            ?: HostRows.ordered(settings.savedHosts, known)

    private fun makeRow(host: SavedHost, parent: ViewGroup): View {
        val row = Row(activity.layoutInflater.inflate(R.layout.row_host, parent, false))
        rows[host.address] = row
        row.more.contentDescription = activity.getString(R.string.device_more, host.name)
        if (demo == null) {
            row.view.setOnClickListener { connectTo(host) }
            row.view.setOnLongClickListener {
                showMenu(host.address, row.more)
                true
            }
            row.more.setOnClickListener { showMenu(host.address, row.more) }
        } else {
            row.view.setOnClickListener { actions.openDemo() }
        }
        updateRow(host, row)
        return row.view
    }

    private fun updateRow(address: String) {
        val host = SavedHosts.find(settings.savedHosts, address) ?: return
        rows[host.address]?.let { updateRow(host, it) }
    }

    private fun updateRows(hosts: List<SavedHost>) {
        for (host in hosts) rows[host.address]?.let { updateRow(host, it) }
    }

    private fun updateRow(host: SavedHost, row: Row) {
        val fake = demo?.firstOrNull { it.first == host }?.second
        val answer = fake ?: answers[host.address]
        val state = HostRows.state(
            host, answer, tailscaleUp || fake != null,
            waking = host.address in sendingWake || prober.isWatched(host.address),
            hasToken = secureStore.has(SecureStore.hostTokenKey(host.address))
        )
        val latency = answer?.latencyMs ?: 0
        val (text, color) = when (state) {
            HostRows.State.CHECKING -> activity.getString(R.string.device_probing) to R.color.text_tertiary
            HostRows.State.WAITING_FOR_TAILSCALE ->
                activity.getString(R.string.device_waiting_tailscale) to R.color.warning
            HostRows.State.ONLINE -> activity.getString(R.string.device_online_latency, latency) to R.color.success
            HostRows.State.VIEWING -> activity.getString(R.string.device_viewing_latency, latency) to R.color.accent
            HostRows.State.NEEDS_PAIRING -> activity.getString(R.string.device_needs_pairing) to R.color.warning
            HostRows.State.OFFLINE -> activity.getString(R.string.device_offline) to R.color.text_tertiary
            HostRows.State.WAKING -> activity.getString(R.string.device_waking) to R.color.warning
        }
        val error = errors[host.address]
        row.name.text = host.name
        row.status.text = text
        row.dot.backgroundTintList = ColorStateList.valueOf(activity.getColor(color))
        row.error.text = error.orEmpty()
        row.error.visibility = if (error == null) View.GONE else View.VISIBLE
        row.view.contentDescription = listOfNotNull(host.name, text, error).joinToString(", ")
        val wakeable = state == HostRows.State.OFFLINE && host.mac != null
        row.action.visibility = if (error != null || wakeable) View.VISIBLE else View.GONE
        if (error != null) {
            row.action.setText(R.string.retry)
            row.action.setOnClickListener { connectTo(host) }
        } else {
            row.action.setText(R.string.device_wake)
            row.action.setOnClickListener { if (demo == null) wake(host.address) }
        }
        row.action.contentDescription = "${row.action.text} ${host.name}"
    }

    private fun showMenu(address: String, anchor: View) {
        val host = SavedHosts.find(settings.savedHosts, address) ?: return
        val menu = PopupMenu(activity, anchor)
        fun item(text: Int, run: () -> Unit) {
            menu.menu.add(text).setOnMenuItemClickListener {
                run()
                true
            }
        }
        item(R.string.files_title) { actions.openFiles(host) }
        item(R.string.device_rename) {
            askName(R.string.device_rename, host.name) {
                save(SavedHosts.rename(settings.savedHosts, address, it))
                updateRow(address)
            }
        }
        item(R.string.choose_display) { askDisplays(address, storedToken(address)) }
        if (host.mac != null && answers[address]?.online != true) item(R.string.device_wake) { wake(address) }
        item(R.string.device_forget) { forget(host) }
        menu.show()
    }

    private fun forget(host: SavedHost) {
        AlertDialog.Builder(activity)
            .setTitle(host.name)
            .setMessage(R.string.device_forget_message)
            .setPositiveButton(R.string.device_forget) { _, _ ->
                save(SavedHosts.remove(settings.savedHosts, host.address))
                secureStore.remove(SecureStore.hostTokenKey(host.address))
                settings.ignoredPeers += host.address
                errors.remove(host.address)
                renderList()
                if (order.isEmpty()) setFormOpen(true)
                tell(activity.getString(R.string.host_deleted))
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    // ---- 探測 ----

    private fun resume() {
        if (inSession || demo != null || closed) return
        if (HostRows.needsProbe(order, answers, prober.isStale)) probeAll()
    }

    /** 清單上的「重新整理」 */
    private fun refresh() {
        if (demo != null) endDemo()
        errors.clear()
        tailscaleWoken = false
        showMessage(null)
        probeAll()
    }

    private fun probeAll() {
        val hosts = settings.savedHosts
        if (inSession || demo != null || hosts.isEmpty()) return
        if (!tailscaleUp && !tailscaleWoken && hosts.any { SavedHosts.needsTailscale(it.address) }) wakeTailscale()
        answers.clear()
        prober.probeAll(hosts.map { it.address })
        updateRows(hosts)
    }

    private fun learn(address: String, result: Discovery.ProbeResult) {
        known[address] = result
        answers[address] = result
        var hosts = settings.savedHosts
        val host = SavedHosts.find(hosts, address) ?: return
        // 離線之後才問不到 MAC，所以在線時就先記下來
        Discovery.wakeTarget(result.lan)?.let {
            hosts = SavedHosts.withWolInfo(hosts, address, it.mac, it.broadcast, it.subnet)
        }
        // 主機自己報的名字比從位址猜的好；使用者取過的名字不動
        if (host.name == SavedHosts.defaultName(address)) hosts = SavedHosts.rename(hosts, address, result.deviceName)
        save(hosts)
        updateRow(address)
    }

    private fun roundDone() {
        if (currentOrder().map { it.address } != order.map { it.address }) renderList()
        if (!probeOnceMore) return
        probeOnceMore = false
        // Tailscale 剛接上時，前幾秒還找不到所有電腦
        val missing = settings.savedHosts.any {
            SavedHosts.needsTailscale(it.address) && answers[it.address]?.online != true
        }
        if (missing) handler.postDelayed({ if (started) probeAll() }, TAILSCALE_AGAIN_MS)
    }

    /**
     * 請官方 App 接上 Tailscale。CONNECT_VPN 是它唯一開放的介面之一，沒有回傳值；
     * 接上了會由 [networkCallback] 知道。絕不送 DISCONNECT。
     */
    private fun wakeTailscale() {
        tailscaleWoken = true
        runCatching {
            activity.sendBroadcast(Intent("com.tailscale.ipn.CONNECT_VPN").setPackage("com.tailscale.ipn"))
        }
    }

    private fun tailscaleChanged() {
        val up = TailscaleNetProbe.findTailscaleVpnIpv4(activity) != null
        if (up == tailscaleUp) return
        tailscaleUp = up
        updateRows(settings.savedHosts)
        if (!up) return
        probeOnceMore = true
        handler.postDelayed({ if (started) probeAll() }, TAILSCALE_SETTLE_MS)
    }

    // ---- 喚醒 ----

    /** 送出只代表封包離開代送的那台，不保證到得了；所以之後一直問到它醒來或 2 分鐘到 */
    private fun wake(address: String) {
        val host = SavedHosts.find(settings.savedHosts, address) ?: return
        val mac = host.mac ?: return
        if (address in sendingWake) return
        val relays = Discovery.pickRelayHosts(settings.savedHosts, known, host)
        if (relays.isEmpty()) {
            tell(activity.getString(R.string.device_wake_no_relay))
            return
        }
        sendingWake += address
        updateRow(address)
        inBackground({ HostWaker.send(mac, host.broadcast, relays) }) { result ->
            sendingWake -= address
            when (result) {
                is HostWaker.Result.Sent -> {
                    tell(activity.getString(R.string.device_wake_sent, result.via))
                    prober.watch(address, startPaused = !started || inSession || demo != null) { awake ->
                        wakeEnded(address, awake)
                    }
                }
                is HostWaker.Result.Failed -> tell(
                    activity.getString(
                        when (result.kind) {
                            WakeErrorKind.FORBIDDEN -> R.string.device_wake_forbidden
                            WakeErrorKind.BAD_MAC -> R.string.device_wake_bad_mac
                            else -> R.string.device_wake_failed
                        }
                    )
                )
            }
            updateRow(address)
        }
    }

    private fun wakeEnded(address: String, awake: Boolean) {
        if (awake) renderList() else updateRow(address)
        val host = SavedHosts.find(settings.savedHosts, address) ?: return
        if (!awake) showMessage(activity.getString(R.string.device_wake_no_answer, host.name))
    }

    // ---- 連線 ----

    /** token 從安全儲存取，不填進輸入框（截圖和無障礙服務看不到）。位址不能用就說明原因、回 false */
    fun connectTo(host: SavedHost): Boolean = connect(host.address, storedToken(host.address))

    private fun connectFromForm() {
        val address = formAddress() ?: return
        connect(address, formToken().ifEmpty { storedToken(address) })
    }

    private fun connect(address: String, token: String): Boolean {
        val endpoint = endpoint(address) ?: return false
        hideKeyboard()
        errors.remove(address)
        actions.startSession(endpoint, address, token, preferredDisplayFor(address))
        return true
    }

    private fun storedToken(address: String): String =
        secureStore.get(SecureStore.hostTokenKey(address)).orEmpty()

    private fun formToken(): String =
        tokenInput.text.toString().trim().ifEmpty { Discovery.extractToken(hostInput.text.toString()).orEmpty() }

    /** 表單裡的位址，不含 token；不能用就說明原因、回 null */
    private fun formAddress(): String? {
        val text = hostInput.text.toString()
        return if (endpoint(text) == null) null else SavedHosts.identity(text)
    }

    private fun endpoint(address: String): HostEndpoint? = when (val parsed = HostEndpoint.parse(address)) {
        is HostEndpoint.Parsed.Ok -> parsed.endpoint
        is HostEndpoint.Parsed.Rejected -> {
            showError(
                when (parsed.problem) {
                    HostEndpoint.Problem.EMPTY -> R.string.problem_empty
                    HostEndpoint.Problem.MALFORMED -> R.string.problem_malformed
                    HostEndpoint.Problem.UNSUPPORTED_SCHEME -> R.string.problem_scheme
                    HostEndpoint.Problem.CLEARTEXT_NOT_PRIVATE_IPV4 -> R.string.problem_cleartext
                }
            )
            null
        }
    }

    /** 這台主機上次選的螢幕 id：先看已儲存主機的紀錄，再看連線前選的那個 */
    private fun preferredDisplayFor(address: String): String? {
        val key = SavedHosts.identity(address)
        return SavedHosts.find(settings.savedHosts, key)?.displayId
            ?: settings.preferredDisplay?.takeIf { it.first == key }?.second
    }

    /** 使用者在對話框選了螢幕（連線前或連線中）：這是唯一會記下螢幕的地方 */
    fun onDisplayChosen(address: String, displayId: String) {
        settings.preferredDisplay = address to displayId
        val hosts = settings.savedHosts
        SavedHosts.find(hosts, address)?.let { save(SavedHosts.upsert(hosts, it.copy(displayId = displayId))) }
    }

    /** 連線前先選螢幕：向主機問一次 `/api/status`，不建立工作階段 */
    private fun askDisplays(address: String, token: String) {
        val endpoint = endpoint(address) ?: return
        if (!chooseDisplayButton.isEnabled) return
        setBusy(chooseDisplayButton, true)
        showMessage(null)
        inBackground({
            runCatching {
                val api = TailRemoteApiClient(endpoint.url)
                api.authenticateIfNeeded(token)
                api.fetchStatus().displays
            }
        }) { result ->
            setBusy(chooseDisplayButton, false)
            if (inSession) return@inBackground
            result.fold(
                onSuccess = { displays ->
                    if (displays.isEmpty()) {
                        showError(R.string.display_none_found)
                    } else {
                        actions.chooseDisplay(displays, preferredDisplayFor(address), address)
                    }
                },
                onFailure = { error ->
                    val text = when {
                        error !is HttpStatusException -> activity.getString(R.string.end_unreachable)
                        error.status == 401 -> activity.getString(R.string.end_need_token)
                        else -> refusedText(error.status, error.detail)
                    }
                    showMessage(text, isError = true)
                }
            )
        }
    }

    // ---- 加電腦 ----

    private fun setFormOpen(open: Boolean) {
        form.visibility = if (open) View.VISIBLE else View.GONE
        if (!open) {
            hideKeyboard()
            hostInput.setText("")
            tokenInput.setText("")
        }
    }

    private fun isFull(address: String): Boolean {
        val full = SavedHosts.isFull(settings.savedHosts, address)
        if (full) showMessage(activity.getString(R.string.hosts_full, SavedHosts.MAX_HOSTS), isError = true)
        return full
    }

    /** 把表單裡的位址存下來、不連線；token 不會被存進去 */
    private fun saveFromForm() {
        val address = formAddress() ?: return
        if (isFull(address)) return
        val existing = SavedHosts.find(settings.savedHosts, address)
        askName(R.string.save_host, existing?.name ?: SavedHosts.defaultName(address)) { name ->
            save(SavedHosts.upsert(settings.savedHosts, SavedHost(name, address, preferredDisplayFor(address))))
            added(1)
        }
    }

    private fun added(count: Int) {
        setFormOpen(false)
        renderList()
        showMessage(activity.getString(R.string.devices_added, count))
        probeAll()
    }

    private fun askName(title: Int, current: String, onName: (String) -> Unit) {
        val input = field(R.string.host_name_hint, current)
        input.setSelection(input.text.length)
        AlertDialog.Builder(activity)
            .setTitle(title)
            .setView(fields(input))
            .setPositiveButton(title) { _, _ -> onName(input.text.toString()) }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /**
     * 用短名加裝置：suffix 從連過的主機學到，或使用者自己貼完整 suffix。
     * 探測不帶 token；Tailscale 沒接上時先警告，名稱可能漏到公開 DNS。
     */
    private fun addByName() {
        val name = field(R.string.device_name_hint)
        val suffix = field(R.string.device_suffix_hint, settings.tailnetSuffix.orEmpty())
        AlertDialog.Builder(activity)
            .setTitle(R.string.device_add_by_name)
            .setMessage(if (tailscaleUp) R.string.device_add_message else R.string.device_tailscale_off_warning)
            .setView(fields(name, suffix))
            .setPositiveButton(R.string.device_add) { _, _ ->
                val origin = Discovery.candidateOrigin(name.text.toString(), suffix.text.toString())
                if (origin == null) showError(R.string.device_add_invalid) else confirmAndAdd(origin)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun confirmAndAdd(address: String) {
        if (isFull(address)) return
        Discovery.tailnetSuffixFromStatusUrl(address)?.let { settings.tailnetSuffix = it }
        showMessage(activity.getString(R.string.device_probing))
        inBackground({ TailRemoteApiClient(address).probeDevice() }) { result ->
            // 401 和 403 也讓它加：連線時再配對
            if (result.online) {
                val name = result.deviceName.ifEmpty { SavedHosts.defaultName(address).substringBefore('.') }
                save(SavedHosts.add(settings.savedHosts, listOf(SavedHost(name, address))))
                added(1)
            } else {
                showError(R.string.device_not_found)
            }
        }
    }

    // ---- 找到的電腦：Tailscale 匯入和主機的 /api/peers ----

    /**
     * Tailscale API 唯讀匯入：貼 OAuth client ID 和 secret（只需要 devices:core:read）。
     * 已有憑證時可以重新匯入、重貼或清除，不會被壞憑證鎖死。
     */
    private fun importFromTailscale() {
        val id = secureStore.get(SecureStore.TAILSCALE_CLIENT_ID).orEmpty()
        val secret = secureStore.get(SecureStore.TAILSCALE_CLIENT_SECRET).orEmpty()
        if (id.isEmpty() || secret.isEmpty()) {
            askCredential(id)
            return
        }
        AlertDialog.Builder(activity)
            .setTitle(R.string.tailscale_import)
            .setMessage(R.string.tailscale_import_message)
            .setPositiveButton(R.string.tailscale_import) { _, _ -> runImport(id, secret) }
            .setNeutralButton(R.string.tailscale_replace_credential) { _, _ -> askCredential(id) }
            .setNegativeButton(R.string.tailscale_clear_credential) { _, _ ->
                secureStore.remove(SecureStore.TAILSCALE_CLIENT_ID)
                secureStore.remove(SecureStore.TAILSCALE_CLIENT_SECRET)
                showMessage(activity.getString(R.string.tailscale_credential_cleared))
            }
            .show()
    }

    private fun askCredential(prefill: String) {
        val id = field(R.string.tailscale_client_id_hint, prefill)
        val secret = field(R.string.tailscale_client_secret_hint)
        secret.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        AlertDialog.Builder(activity)
            .setTitle(R.string.tailscale_import)
            .setMessage(R.string.tailscale_import_message)
            .setView(fields(id, secret))
            .setPositiveButton(R.string.tailscale_import) { _, _ ->
                val newId = id.text.toString().trim()
                val newSecret = secret.text.toString().trim()
                if (newId.isEmpty() || newSecret.isEmpty()) {
                    showError(R.string.tailscale_import_invalid)
                } else {
                    runImport(newId, newSecret)
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun runImport(id: String, secret: String) {
        if (!importButton.isEnabled) return
        setBusy(importButton, true)
        showMessage(activity.getString(R.string.tailscale_importing))
        // 自己的執行緒：它要等 pool 裡的探測，不能佔著 pool 的位置
        Thread({
            val outcome = importer.run(id, secret)
            onMain {
                setBusy(importButton, false)
                if (!inSession) imported(outcome)
            }
        }, "taildesk-import").start()
    }

    private fun imported(outcome: TailscaleImport.Outcome) {
        when (outcome) {
            is TailscaleImport.Outcome.Found -> {
                val new = PeerList.unknown(outcome.hosts, settings.savedHosts)
                val notes = ArrayList<String>()
                if (new.isEmpty()) notes += activity.getString(R.string.found_none)
                if (outcome.skipped > 0) {
                    notes += activity.getString(R.string.tailscale_import_skipped, outcome.skipped)
                }
                if (!outcome.credentialSaved) {
                    notes += activity.getString(R.string.tailscale_credential_save_failed)
                }
                val note = notes.joinToString("\n")
                showMessage(note, isError = !outcome.credentialSaved)
                if (new.isNotEmpty()) choose(new, note, ticked = true) {}
            }
            TailscaleImport.Outcome.ScopeMissing -> showError(R.string.tailscale_import_scope_failed)
            TailscaleImport.Outcome.CredentialRefused, TailscaleImport.Outcome.Failed ->
                showError(R.string.tailscale_import_failed)
        }
    }

    private fun readPeers(address: String) = inBackground({ PeerList.fetch(address) }) { found ->
        // 舊版主機不提供、或這次沒回答：上次找到的留著
        if (found != null) peers = found
        updateFound()
    }

    private fun newPeers() = PeerList.unknown(peers, settings.savedHosts, settings.ignoredPeers)

    private fun updateFound() {
        val count = if (demo == null) newPeers().size else 0
        foundCard.visibility = if (count == 0) View.GONE else View.VISIBLE
        foundText.text = activity.getString(R.string.found_devices, count)
    }

    /** 沒勾的那幾台以後不再自動提起；按取消就什麼都不記 */
    private fun choosePeers() {
        val offered = newPeers()
        if (offered.isEmpty()) return
        choose(offered, "", ticked = false) { left -> settings.ignoredPeers += left.map { it.host.address } }
    }

    /**
     * 沒有使用者按「加入」，找到的電腦不會進清單。[ticked]：使用者自己的 Tailscale 帳號列出來的先勾好；
     * 一台主機說的不先勾，要使用者看過位址自己選
     */
    private fun choose(
        found: List<FoundHost>,
        note: String,
        ticked: Boolean,
        onLeftOut: (List<FoundHost>) -> Unit
    ) {
        val checked = BooleanArray(found.size) { ticked }
        val labels = found.map { item ->
            val state = if (item.online) "" else " · " + activity.getString(R.string.device_offline)
            "${item.host.name}$state\n${item.host.address.substringAfter("://")}"
        }
        // 一台都沒勾時「加入」不能按：不然會變成全部不要
        fun allowAdd(dialog: AlertDialog) {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = checked.any { it }
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.found_title)
            .setMultiChoiceItems(labels.toTypedArray<CharSequence>(), checked) { shown, i, on ->
                checked[i] = on
                allowAdd(shown as AlertDialog)
            }
            .setNeutralButton(R.string.found_select_all, null)
            .setPositiveButton(R.string.found_add) { _, _ ->
                val (wanted, left) = found.withIndex().partition { checked[it.index] }
                val before = settings.savedHosts
                val after = SavedHosts.add(before, wanted.map { it.value.host })
                save(after)
                onLeftOut(left.map { it.value })
                val count = after.size - before.size
                if (count > 0) added(count) else updateFound()
                val texts = ArrayList<String>()
                if (count > 0) texts += activity.getString(R.string.devices_added, count)
                val full = count < wanted.size
                if (full) texts += activity.getString(R.string.hosts_full, SavedHosts.MAX_HOSTS)
                if (note.isNotEmpty()) texts += note
                showMessage(texts.joinToString("\n"), isError = full)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
        allowAdd(dialog)
        // 自己接：預設的處理按了就關掉視窗
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener {
            for (i in checked.indices) {
                checked[i] = true
                dialog.listView.setItemChecked(i, true)
            }
            allowAdd(dialog)
        }
    }

    // ---- 小工具 ----

    /** [work] 在背景跑，[done] 回主執行緒；頁面關了就不再回來 */
    private fun <T> inBackground(work: () -> T, done: (T) -> Unit) {
        if (closed) return
        pool.execute {
            val result = work()
            onMain { done(result) }
        }
    }

    private fun onMain(block: () -> Unit) {
        handler.post { if (!closed && !activity.isFinishing && !activity.isDestroyed) block() }
    }

    private fun save(hosts: List<SavedHost>) {
        if (hosts != settings.savedHosts) settings.savedHosts = hosts
    }

    private fun showError(text: Int) = showMessage(activity.getString(text), isError = true)

    /** 清單在畫面上就寫在上面；系統的 toast 只有兩行，長的句子會被切掉 */
    private fun tell(text: String) =
        if (inSession) Toast.makeText(activity, text, Toast.LENGTH_LONG).show() else showMessage(text)

    private fun setBusy(button: Button, busy: Boolean) {
        button.isEnabled = !busy
        button.alpha = if (busy) 0.45f else 1f
    }

    private fun field(hint: Int, text: String = ""): EditText = EditText(activity).apply {
        this.hint = activity.getString(hint)
        setText(text)
        setSingleLine()
    }

    private fun fields(vararg inputs: EditText): View = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(8), dp(20), 0)
        inputs.forEach { addView(it) }
    }

    private fun hideKeyboard() {
        val keyboard = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        keyboard.hideSoftInputFromWindow(page.windowToken, 0)
    }

    private fun dp(value: Int): Int = (value * activity.resources.displayMetrics.density + 0.5f).toInt()

    private companion object {
        const val LIST_MAX_WIDTH_DP = 1200
        const val FORM_MAX_WIDTH_DP = 520
        const val PEERS_DELAY_MS = 3_000L
        const val TAILSCALE_SETTLE_MS = 1_000L
        const val TAILSCALE_AGAIN_MS = 5_000L
    }
}
