// SPDX-License-Identifier: AGPL-3.0-only

package com.taildesk.mobile

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.system.ErrnoException
import android.system.OsConstants
import android.webkit.MimeTypeMap
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 收下的檔案存在手機的 Download/TailDesk。傳完之前別的 App 看不到；沒傳完就刪掉，不會留下半個檔案。
 * Android 10 起走 MediaStore，不需要權限；Android 9 要 WRITE_EXTERNAL_STORAGE（[needsPermission]）。
 */
class PhoneDownloads(private val context: Context) {
    interface Saving {
        /** 寫不進去時丟 [NotSavedException] */
        val out: OutputStream

        /** 完成，回可以打開的 URI；系統沒給是 null */
        fun finish(): Uri?
        fun abandon()
    }

    /** [size] 是 -1 代表不知道 */
    fun start(name: String, size: Long): Saving {
        val clean = FileNames.safe(name)
        @Suppress("DEPRECATION")
        val free = Environment.getExternalStorageDirectory().usableSpace
        // 0 也可能是問不到，那就試試看
        if (size > 0 && free in 1 until size) throw NotSavedException(noSpace = true)
        val mime = MimeTypeMap.getSingleton()
            .getMimeTypeFromExtension(clean.substringAfterLast('.', "").lowercase()) ?: "application/octet-stream"
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) InMediaStore(clean, mime) else InFolder(clean, mime)
        } catch (e: NotSavedException) {
            throw e
        } catch (e: Exception) {
            throw NotSavedException(isFull(e))
        }
    }

    private inner class InMediaStore(name: String, mime: String) : Saving {
        private val resolver = context.contentResolver
        private val row: Uri = resolver.insert(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/$FOLDER")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
        ) ?: throw NotSavedException(noSpace = false)

        override val out: OutputStream = try {
            Guarded(resolver.openOutputStream(row) ?: throw NotSavedException(noSpace = false))
        } catch (e: Exception) {
            abandon()
            throw e
        }

        override fun finish(): Uri {
            val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            if (resolver.update(row, done, null, null) == 0) throw NotSavedException(noSpace = false)
            return row
        }

        override fun abandon() {
            runCatching { resolver.delete(row, null, null) }
        }
    }

    private inner class InFolder(name: String, private val mime: String) : Saving {
        @Suppress("DEPRECATION")
        private val folder = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), FOLDER)
        private val part: File
        private val file: File

        init {
            if (!folder.isDirectory && !folder.mkdirs()) throw NotSavedException(noSpace = false)
            // createNewFile 是「沒有才建」：兩個同名的檔案同時收也不會寫到同一個
            file = File(folder, FileNames.unique(name) { !File(folder, it).createNewFile() })
            part = File(folder, ".${file.name}.part")
        }

        override val out: OutputStream = try {
            Guarded(FileOutputStream(part))
        } catch (e: Exception) {
            abandon()
            throw e
        }

        override fun finish(): Uri? {
            if (!part.renameTo(file)) throw NotSavedException(noSpace = false)
            var found: Uri? = null
            val scanned = CountDownLatch(1)
            MediaScannerConnection.scanFile(context, arrayOf(file.path), arrayOf(mime)) { _, uri ->
                found = uri
                scanned.countDown()
            }
            scanned.await(SCAN_WAIT_S, TimeUnit.SECONDS)
            return found
        }

        override fun abandon() {
            part.delete()
            file.delete()
        }
    }

    /** 寫檔的錯誤和網路的錯誤都是 IOException，要分得出來 */
    private class Guarded(private val to: OutputStream) : OutputStream() {
        override fun write(b: Int) = guard { to.write(b) }
        override fun write(b: ByteArray, off: Int, len: Int) = guard { to.write(b, off, len) }
        override fun flush() = guard { to.flush() }
        override fun close() = guard { to.close() }

        private fun guard(block: () -> Unit) = try {
            block()
        } catch (e: IOException) {
            throw NotSavedException(isFull(e))
        }
    }

    companion object {
        const val FOLDER = "TailDesk"
        private const val SCAN_WAIT_S = 5L

        /** Android 9 存進公用的下載資料夾要權限 */
        val needsPermission: Boolean get() = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q

        private fun isFull(e: Throwable): Boolean =
            generateSequence(e) { it.cause }.any { it is ErrnoException && it.errno == OsConstants.ENOSPC }
    }
}
