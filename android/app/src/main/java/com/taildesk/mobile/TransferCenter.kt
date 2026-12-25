// SPDX-License-Identifier: AGPL-3.0-only

package com.taildesk.mobile

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.OpenableColumns
import java.io.FileInputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/** 檔案要送去或來自哪一台。[token] 是 null 時用存著的 */
class TransferPeer(val address: String, val name: String, val token: String? = null)

/**
 * 整個 App 的檔案傳輸：照 [TransferQueue] 的順序實際去傳。跟畫面的工作階段無關，
 * 只走 HTTP，所以沒有連著看畫面也能傳，工作階段斷了也不會跟著斷。
 *
 * App 不在最前面時靠 [TransferService] 活著。[send]、[receive] 和按鈕的動作都在主執行緒呼叫；
 * 傳輸在自己的執行緒上跑，畫面用 [Listener] 知道有新的進度。
 */
class TransferCenter private constructor(private val context: Context) {
    fun interface Listener {
        /** 主執行緒；最快每 [NOTIFY_MS] 毫秒一次 */
        fun onTransfersChanged()
    }

    private val queue = TransferQueue()
    private val pool = Executors.newCachedThreadPool { r -> Thread(r, "taildesk-files") }
    private val handler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<Listener>()
    private val downloads = PhoneDownloads(context)

    /** 進行中的連線，取消和看門狗用 */
    private val calls = ConcurrentHashMap<Int, TransferCall>()

    /** 每台電腦一個，認證過的 Cookie 才能共用 */
    private val clients = HashMap<String, SignedIn<TailRemoteApiClient>>()

    /** 使用者這次連線打的 token，還沒存或存不下的時候用；只在記憶體裡 */
    private val tokens = ConcurrentHashMap<String, String>()
    private val batchIds = ConcurrentHashMap<Int, String>()

    /** 選好了、還在問檔名和大小的批數 */
    private val preparing = AtomicInteger()

    /** 檔案傳完了、還在收尾（放上電腦的剪貼簿）的個數。這段時間服務要留著 */
    private val settling = AtomicInteger()

    /** 全部取消過幾次：還在問檔名的那一批不能在取消之後才排進來 */
    private var cancelRound = 0
    private val adding = Any()
    private var notifyPosted = false
    private var lastNotify = 0L

    val items: List<Transfer> get() = queue.all()

    /** 這一輪的：上次全部傳完之後才加進來的。通知只算這些 */
    val round: List<Transfer> get() = queue.round()
    val isActive: Boolean get() = preparing.get() > 0 || settling.get() > 0 || queue.isActive

    fun addListener(listener: Listener) {
        listeners += listener
    }

    fun removeListener(listener: Listener) {
        listeners -= listener
    }

    // ---- 使用者的動作（主執行緒） ----

    fun send(to: TransferPeer, files: List<Uri>, where: SendTo) {
        if (files.isEmpty()) return
        to.token?.let { tokens[to.address] = it }
        // 讀取權是給收到選擇結果的 Activity 的；交給服務之後，使用者把 App 滑掉也讀得到
        preparing.incrementAndGet()
        val round = synchronized(adding) { cancelRound }
        startService(files)
        pool.execute {
            // 問檔名和大小可能要等（雲端硬碟）
            val described = files.map { describe(it) }
            synchronized(adding) {
                if (round == cancelRound) queue.add(true, to.address, to.name, described, where)
            }
            preparing.decrementAndGet()
            pump()
        }
    }

    fun receive(from: TransferPeer, files: List<HostFile>) {
        if (files.isEmpty()) return
        from.token?.let { tokens[from.address] = it }
        queue.add(false, from.address, from.name, files.map { TransferQueue.New(FileNames.safe(it.name), it.size, it.token) })
        pump()
        startService(emptyList())
    }

    fun cancel(id: Int) {
        settling.incrementAndGet()
        val running = queue.cancel(id)
        pool.execute {
            if (running) calls[id]?.cut()
            settle(id)
        }
    }

    fun cancelAll() {
        synchronized(adding) { cancelRound++ }
        for (item in queue.all()) if (!item.state.isOver) cancel(item.id)
        changed()
    }

    fun retry(id: Int) {
        val again = queue.retry(id) ?: return
        pump()
        startService(if (again.sending) listOf(Uri.parse(again.source)) else emptyList())
    }

    fun clearOver() {
        queue.clearOver()
        batchIds.keys.retainAll(queue.all().map { it.batch }.toSet())
        changed()
    }

    // ---- 傳輸 ----

    /** 有空位就開始下一個；任何執行緒 */
    private fun pump() {
        for (sending in arrayOf(true, false)) {
            while (true) {
                val next = queue.takeNext(sending) ?: break
                val call = TransferCall()
                calls[next.id] = call
                pool.execute { run(next, call) }
            }
        }
        handler.post(watchdog)
        changed()
    }

    private fun run(item: Transfer, call: TransferCall) {
        var saved: String? = null
        val failure = try {
            // 拿到號碼到這裡之間可能已經按了取消
            if (queue.get(item.id)?.state != TransferState.RUNNING) throw IOException("cancelled")
            saved = attempt(item, call)
            null
        } catch (e: HttpStatusException) {
            when (e.status) {
                401 -> TransferFailure.NEEDS_TOKEN to ""
                404 -> (if (item.sending) TransferFailure.REFUSED else TransferFailure.GONE) to e.detail.ifEmpty { "HTTP 404" }
                else -> TransferFailure.REFUSED to e.detail.ifEmpty { "HTTP ${e.status}" }
            }
        } catch (e: UnreadableException) {
            TransferFailure.UNREADABLE to ""
        } catch (e: NotSavedException) {
            (if (e.noSpace) TransferFailure.NO_SPACE else TransferFailure.NOT_SAVED) to ""
        } catch (e: IOException) {
            (if (call.isCut) TransferFailure.STALLED else TransferFailure.NETWORK) to ""
        } catch (e: Exception) {
            // 例外的訊息裡可能有網址或檔名，不留
            DebugLog.d { "transfer failed: ${e.javaClass.simpleName}" }
            TransferFailure.NETWORK to ""
        } finally {
            calls.remove(item.id, call)
        }
        settling.incrementAndGet()
        // 使用者取消的不會變成完成或失敗：那時已經不是進行中了
        if (failure == null) queue.finished(item.id, saved) else queue.failed(item.id, failure.first, failure.second)
        // 排在後面、送去或來自同一台的也不用試了：每試一次，電腦就多記一次認證失敗
        if (failure?.first == TransferFailure.NEEDS_TOKEN) queue.failWaiting(item.address, TransferFailure.NEEDS_TOKEN)
        settle(item.id)
        pump()
    }

    private fun attempt(item: Transfer, call: TransferCall): String? {
        val client = synchronized(clients) {
            clients.getOrPut(item.address) {
                SignedIn {
                    TailRemoteApiClient(item.address).also {
                        val token = tokens[item.address] ?: SecureStore(context).get(SecureStore.hostTokenKey(item.address))
                        it.authenticateIfNeeded(token)
                    }
                }
            }
        }
        return client.run(refusalMayBeLost = { item.sending && !call.isCut && it !is UnreadableException }) {
            transfer(item, it, call)
        }
    }

    private fun transfer(item: Transfer, api: TailRemoteApiClient, call: TransferCall): String? {
        var told = 0L
        val onMoved = { done: Long ->
            val now = SystemClock.elapsedRealtime()
            if (now - told >= PROGRESS_MS) {
                told = now
                queue.progress(item.id, done, now)
                changed()
            }
        }
        if (item.sending) {
            open(Uri.parse(item.source)).use { source ->
                queue.progress(item.id, 0, SystemClock.elapsedRealtime(), source.length)
                var sent = 0L
                val path = api.upload(
                    item.name, item.sendTo ?: SendTo.DOWNLOADS, batchIds.getOrPut(item.batch) { newBatchId() },
                    source.length, source, call
                ) {
                    sent = it
                    onMoved(it)
                }
                queue.progress(item.id, sent, SystemClock.elapsedRealtime())
                return path
            }
        }
        var saving: PhoneDownloads.Saving? = null
        try {
            var received = 0L
            api.download(item.source, call, { length ->
                queue.progress(item.id, 0, SystemClock.elapsedRealtime(), length)
                downloads.start(item.name, length).also { saving = it }.out
            }) {
                received = it
                onMoved(it)
            }
            queue.progress(item.id, received, SystemClock.elapsedRealtime())
            // 最後一刻取消的也要把檔案收掉
            if (queue.get(item.id)?.state != TransferState.RUNNING) throw IOException("cancelled")
            return saving?.finish()?.toString()
        } catch (e: Exception) {
            saving?.abandon()
            throw e
        }
    }

    /** 這一個結束了：如果是要放上剪貼簿的那一批的最後一個，就請主機放上去。之前要先加過 [settling] */
    private fun settle(id: Int) {
        try {
            changed()
            val item = queue.get(id) ?: return
            val paths = queue.clipboardPaths(item.batch) ?: return
            val client = synchronized(clients) { clients[item.address] } ?: return
            runCatching { client.run { it.putFilesOnClipboard(paths) } }.onFailure {
                DebugLog.d { "clipboard commit failed: ${it.javaClass.simpleName}" }
                queue.clipboardFailed(item.batch, (it as? HttpStatusException)?.detail.orEmpty())
            }
        } finally {
            settling.decrementAndGet()
            changed()
        }
    }

    /** 太久沒有資料動的連線切斷：網路斷了的時候，寫入不會自己回來 */
    private val watchdog = object : Runnable {
        override fun run() {
            handler.removeCallbacks(this)
            if (calls.isEmpty()) return
            for (call in calls.values) if (call.isStalled()) pool.execute { call.cut() }
            handler.postDelayed(this, WATCHDOG_MS)
        }
    }

    private fun newBatchId() =
        "tr-${System.currentTimeMillis().toString(36)}-${Random.nextInt(1, Int.MAX_VALUE).toString(36)}"

    // ---- 手機上的檔案 ----

    private fun describe(uri: Uri): TransferQueue.New {
        var name: String? = null
        var size = -1L
        runCatching {
            context.contentResolver.query(
                uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null
            )?.use { row ->
                if (row.moveToFirst()) {
                    name = row.getString(0)
                    if (!row.isNull(1)) size = row.getLong(1)
                }
            }
        }
        return TransferQueue.New(FileNames.safe(name ?: uri.lastPathSegment.orEmpty()), size, uri.toString())
    }

    /** @property length 檔案真正的長度；-1 是不知道（例如雲端硬碟邊下載邊給） */
    private class Source(from: InputStream, val length: Long) : FilterInputStream(from) {
        override fun read(): Int = guard { super.read() }
        override fun read(b: ByteArray, off: Int, len: Int): Int = guard { super.read(b, off, len) }

        private fun guard(block: () -> Int): Int = try {
            block()
        } catch (e: IOException) {
            throw UnreadableException("read failed")
        }
    }

    /** 查詢給的大小可能不準，所以長度以打開的檔案為準 */
    private fun open(uri: Uri): Source = try {
        val file = context.contentResolver.openAssetFileDescriptor(uri, "r") ?: throw UnreadableException("no file")
        val length = file.length
        // 整個檔案就是內容時直接讀，不經過 AssetFileDescriptor 的包裝
        val whole = file.startOffset == 0L && length >= 0 && length == file.parcelFileDescriptor.statSize
        val stream = if (whole) object : FileInputStream(file.fileDescriptor) {
            override fun close() {
                super.close()
                file.close()
            }
        } else file.createInputStream()
        Source(stream, length)
    } catch (e: UnreadableException) {
        throw e
    } catch (e: Exception) {
        // 沒有讀取權、檔案刪掉了、提供者壞掉
        throw UnreadableException(e.javaClass.simpleName)
    }

    // ---- 通知 ----

    /** 任何執行緒；合併成每 [NOTIFY_MS] 毫秒最多一次 */
    private fun changed() {
        handler.post {
            if (notifyPosted) return@post
            notifyPosted = true
            handler.postDelayed({
                notifyPosted = false
                lastNotify = SystemClock.uptimeMillis()
                for (listener in listeners) listener.onTransfersChanged()
            }, (lastNotify + NOTIFY_MS - SystemClock.uptimeMillis()).coerceAtLeast(0))
        }
    }

    /** 服務起不來（App 剛好到了背景）也照傳，只是系統隨時可能把程序收掉 */
    private fun startService(files: List<Uri>) {
        // 一個 Intent 裝不下太多 URI
        val groups = files.chunked(URIS_PER_INTENT).ifEmpty { listOf(emptyList()) }
        for (group in groups) {
            val intent = Intent(context, TransferService::class.java)
            if (group.isNotEmpty()) {
                val clip = ClipData.newRawUri("", group.first())
                for (uri in group.drop(1)) clip.addItem(ClipData.Item(uri))
                intent.clipData = clip
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val started = runCatching { context.startForegroundService(intent) }.isSuccess
            // 有的來源不准轉讓讀取權：不帶檔案再試一次
            if (!started && group.isNotEmpty()) {
                runCatching { context.startForegroundService(Intent(context, TransferService::class.java)) }
            }
        }
    }

    companion object {
        const val NOTIFY_MS = 250L
        private const val PROGRESS_MS = 200L
        private const val WATCHDOG_MS = 5_000L
        private const val URIS_PER_INTENT = 100

        @Volatile
        private var instance: TransferCenter? = null

        fun get(context: Context): TransferCenter = instance ?: synchronized(this) {
            instance ?: TransferCenter(context.applicationContext).also { instance = it }
        }

        /** 沒用過傳輸就不要為了看有沒有在傳而建立它 */
        val existing: TransferCenter? get() = instance
    }
}
