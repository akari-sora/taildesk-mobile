// SPDX-License-Identifier: AGPL-3.0-only

package com.taildesk.mobile

enum class TransferState {
    WAITING, RUNNING, DONE, FAILED, CANCELLED;

    val isOver: Boolean get() = this == DONE || this == FAILED || this == CANCELLED
}

/** 傳不成的原因；給使用者看的字在 [TransferTexts] */
enum class TransferFailure {
    NETWORK,

    /** 太久沒有新的資料，自己切斷的 */
    STALLED,

    /** 主機拒絕，[Transfer.detail] 是它說的原因 */
    REFUSED,

    /** 主機要 token（HTTP 401） */
    NEEDS_TOKEN,

    /** 主機已經不提供這個檔案了（HTTP 404） */
    GONE,
    NO_SPACE,

    /** 手機上的來源讀不出來 */
    UNREADABLE,

    /** 收到了但存不進手機 */
    NOT_SAVED
}

/** 送到電腦的哪裡；[id] 是主機 API 的寫法 */
enum class SendTo(val id: String) {
    DOWNLOADS("downloads"),
    DESKTOP("desktop"),

    /** 主機的剪貼簿：全部送完之後在電腦上按貼上 */
    CLIPBOARD("clipboard");

    companion object {
        fun fromId(id: String?): SendTo = entries.firstOrNull { it.id == id } ?: DOWNLOADS
    }
}

/**
 * 一個檔案的一次傳輸。不可變，進度更新時換一個新的，任何執行緒都可以拿著看。
 *
 * @property source 送出時是手機上的 content URI，收下時是主機給的 token（等於通行證，不寫紀錄）
 * @property size 位元組；-1 是不知道
 * @property saved 完成之後：收下的是手機上的 URI，送出的是主機上的路徑
 */
data class Transfer(
    val id: Int,
    val batch: Int,
    val sending: Boolean,
    val address: String,
    val computer: String,
    val name: String,
    val size: Long,
    val source: String,
    val sendTo: SendTo? = null,
    val state: TransferState = TransferState.WAITING,
    val done: Long = 0,
    val bytesPerSecond: Long = 0,
    val failure: TransferFailure? = null,
    val detail: String = "",
    val saved: String? = null
) {
    /** 0 到 1000；大小不知道時是 -1 */
    val permille: Int get() = if (size > 0) (done.coerceIn(0, size) * 1000 / size).toInt() else -1

    /** 照現在的速度還要幾秒；算不出來是 -1 */
    val secondsLeft: Long
        get() = if (size <= 0 || bytesPerSecond <= 0) -1 else ((size - done).coerceAtLeast(0) + bytesPerSecond - 1) / bytesPerSecond

    /** 紀錄檔裡不能有檔名、位址和 token */
    override fun toString() = "Transfer($id, $state, $done/$size)"
}

/**
 * 檔案傳輸的清單和順序：誰先傳、傳到哪、好了沒有。不碰網路也不碰畫面，可以在 JVM 上測。
 * 實際去傳的是 [TransferCenter]。任何執行緒都可以呼叫。
 *
 * 兩個方向各自最多同時 [parallel] 個：兩個大檔案在往上送的時候，要收的檔案不用排隊。
 */
class TransferQueue(private val parallel: Int = 2) {
    class New(val name: String, val size: Long, val source: String)

    private val items = LinkedHashMap<Int, Transfer>()
    private val speeds = HashMap<Int, SpeedMeter>()
    private var nextId = 1
    private var nextBatch = 1

    /** 這一輪的第一個編號，見 [round] */
    private var roundStart = 1

    /** 一次加進來的是一批：送到剪貼簿的要整批送完才能一起放上去 */
    @Synchronized
    fun add(sending: Boolean, address: String, computer: String, files: List<New>, sendTo: SendTo? = null): List<Transfer> {
        startRound()
        val batch = nextBatch++
        return files.map { file ->
            Transfer(nextId++, batch, sending, address, computer, file.name, file.size, file.source, sendTo)
                .also { items[it.id] = it }
        }
    }

    /** 下一個可以開始的，馬上算成進行中；沒有或已經滿了是 null */
    @Synchronized
    fun takeNext(sending: Boolean): Transfer? {
        if (items.values.count { it.sending == sending && it.state == TransferState.RUNNING } >= parallel) return null
        val next = items.values.firstOrNull { it.sending == sending && it.state == TransferState.WAITING } ?: return null
        speeds[next.id] = SpeedMeter()
        return next.copy(state = TransferState.RUNNING).also { items[it.id] = it }
    }

    /** [size] 是傳到一半才知道的大小（主機回的長度）；[nowMs] 是單調時鐘 */
    @Synchronized
    fun progress(id: Int, done: Long, nowMs: Long, size: Long? = null) = change(id, TransferState.RUNNING) {
        val speed = speeds[id]?.add(nowMs, done) ?: 0
        it.copy(done = done, bytesPerSecond = speed, size = size?.takeIf { known -> known >= 0 } ?: it.size)
    }

    @Synchronized
    fun finished(id: Int, saved: String?) = change(id, TransferState.RUNNING) {
        it.copy(state = TransferState.DONE, size = it.done, bytesPerSecond = 0, saved = saved)
    }

    @Synchronized
    fun failed(id: Int, failure: TransferFailure, detail: String = "") = change(id, TransferState.RUNNING) {
        it.copy(state = TransferState.FAILED, bytesPerSecond = 0, failure = failure, detail = detail)
    }

    /** 回 true 代表正在傳，呼叫端要把連線切斷 */
    @Synchronized
    fun cancel(id: Int): Boolean {
        val item = items[id] ?: return false
        if (item.state.isOver) return false
        items[id] = item.copy(state = TransferState.CANCELLED, bytesPerSecond = 0)
        return item.state == TransferState.RUNNING
    }

    /**
     * 失敗或取消的重來一次，從頭傳，排在最後面。換一個新的編號：上一次的執行緒可能還在收尾，
     * 它晚到的結果不能算到這一次頭上。
     */
    @Synchronized
    fun retry(id: Int): Transfer? {
        val item = items[id] ?: return null
        if (item.state != TransferState.FAILED && item.state != TransferState.CANCELLED) return null
        startRound()
        items.remove(id)
        return item.copy(
            id = nextId++, state = TransferState.WAITING, done = 0, failure = null, detail = "", saved = null
        ).also { items[it.id] = it }
    }

    /** 檔案都到了，但主機沒能放上剪貼簿：這一批都不算成功 */
    @Synchronized
    fun clipboardFailed(batch: Int, detail: String) {
        for (item in items.values.filter { it.batch == batch && it.state == TransferState.DONE }) {
            items[item.id] = item.copy(state = TransferState.FAILED, failure = TransferFailure.REFUSED, detail = detail)
        }
    }

    /** 還沒開始、送去或來自 [address] 的都算失敗 */
    @Synchronized
    fun failWaiting(address: String, failure: TransferFailure) {
        for (item in items.values.filter { it.address == address && it.state == TransferState.WAITING }) {
            items[item.id] = item.copy(state = TransferState.FAILED, failure = failure)
        }
    }

    /** 清掉結束的。要放上電腦剪貼簿的那一批還沒全部傳完時，已經傳好的留著，不然會漏放 */
    @Synchronized
    fun clearOver() {
        val open = items.values.filter { !it.state.isOver && it.sendTo == SendTo.CLIPBOARD }.map { it.batch }.toSet()
        items.values.removeAll { it.state.isOver && !(it.batch in open && it.state == TransferState.DONE) }
        speeds.keys.retainAll(items.keys)
    }

    /** 上次全部傳完之後才加進來的。App 開著一整天，通知也只算這一次的 */
    @Synchronized
    fun round(): List<Transfer> = items.values.filter { it.id >= roundStart }

    private fun startRound() {
        if (items.values.none { !it.state.isOver }) roundStart = nextId
    }

    @Synchronized
    fun get(id: Int): Transfer? = items[id]

    @Synchronized
    fun all(): List<Transfer> = items.values.toList()

    val isActive: Boolean
        @Synchronized get() = items.values.any { !it.state.isOver }

    /**
     * 這一批要放上主機剪貼簿的路徑：整批都結束、而且至少成功一個才有，不然是 null。
     * 有的取消或失敗，成功的還是放上去；失敗的重試成功之後會連同之前的再放一次。
     */
    @Synchronized
    fun clipboardPaths(batch: Int): List<String>? {
        val group = items.values.filter { it.batch == batch }
        if (group.any { it.sendTo != SendTo.CLIPBOARD || !it.state.isOver }) return null
        return group.mapNotNull { item -> item.saved.takeIf { item.state == TransferState.DONE } }.ifEmpty { null }
    }

    private fun change(id: Int, from: TransferState, block: (Transfer) -> Transfer) {
        val item = items[id] ?: return
        // 取消之後晚到的進度和結果不算
        if (item.state == from) items[id] = block(item)
    }
}

/** 最近幾秒的平均速度。只看最後兩個點會跳來跳去，看全部又反應太慢 */
class SpeedMeter(private val windowMs: Long = 3_000) {
    private val points = ArrayDeque<Pair<Long, Long>>()

    /** 加一個點，回目前每秒幾個位元組；點還不夠是 0 */
    fun add(nowMs: Long, total: Long): Long {
        points.addLast(nowMs to total)
        while (points.size > 2 && nowMs - points[1].first >= windowMs) points.removeFirst()
        val (since, before) = points.first()
        val span = nowMs - since
        return if (span < MIN_SPAN_MS) 0 else (total - before).coerceAtLeast(0) * 1000 / span
    }

    private companion object {
        const val MIN_SPAN_MS = 300L
    }
}

/** 通知和標題用的總進度 */
class TransferSummary(items: List<Transfer>) {
    private val counted = items.filter { it.state != TransferState.CANCELLED }
    val running = counted.count { !it.state.isOver }
    val done = counted.count { it.state == TransferState.DONE }
    val failed = counted.count { it.state == TransferState.FAILED }
    val total = counted.size

    /** 還沒結束的那些合起來的千分比；有一個不知道大小就是 -1 */
    val permille: Int = counted.filter { !it.state.isOver }.let { left ->
        val size = left.sumOf { it.size.coerceAtLeast(0) }
        if (left.isEmpty() || size <= 0 || left.any { it.size < 0 }) -1
        else (left.sumOf { it.done.coerceIn(0, it.size) } * 1000 / size).toInt()
    }
}

/** 電腦給的檔名不能直接拿來用：裡面可能有路徑、控制字元，或讓副檔名看起來不一樣的方向字元 */
object FileNames {
    private const val MAX_LENGTH = 120

    /** 檔案系統一個名稱最多 255 個位元組，一個中文字是三個。留一些給重複時加的編號和還沒收完時的副檔名 */
    private const val MAX_BYTES = 200

    fun safe(name: String): String {
        val clean = name.substringAfterLast('/').substringAfterLast('\\')
            .filterNot { it.isISOControl() || it in FORBIDDEN || it in DIRECTION_MARKS }
            .trim().trimStart('.').trimEnd('.', ' ')
        if (clean.isEmpty()) return "file"
        if (fits(clean)) return clean
        val extension = clean.substringAfterLast('.', "").takeIf { it.isNotEmpty() && it.length <= 10 }
        val end = extension?.let { ".$it" }.orEmpty()
        var stem = clean.dropLast(end.length).take(MAX_LENGTH)
        // 不能切在一個字的中間（表情符號是兩個 Char）
        while (stem.last().isHighSurrogate() || !fits(stem + end)) stem = stem.dropLast(1)
        return stem + end
    }

    private fun fits(name: String) = name.length <= MAX_LENGTH && name.toByteArray().size <= MAX_BYTES

    /** 同名的加編號：`a.txt` → `a (1).txt` */
    fun unique(name: String, taken: (String) -> Boolean): String {
        if (!taken(name)) return name
        val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
        return generateSequence(1) { it + 1 }
            .map { "${name.substring(0, dot)} ($it)${name.substring(dot)}" }
            .first { !taken(it) }
    }

    private const val FORBIDDEN = "<>:\"|?*"
    private const val DIRECTION_MARKS = "\u200E\u200F\u202A\u202B\u202C\u202D\u202E\u2066\u2067\u2068\u2069"
}
