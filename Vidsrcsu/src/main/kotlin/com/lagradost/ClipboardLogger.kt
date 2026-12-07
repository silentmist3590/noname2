package com.lagradost

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.lagradost.cloudstream3.CommonActivity
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * ClipboardLogger tối ưu cho TV Android 7 (API 24) RAM 1GB:
 * - Tương thích plugin không gọi init(context) (tự lấy CommonActivity.activity hoặc ActivityThread).
 * - Giữ nguyên hàm appContext() cho mã cũ.
 * - Đồng bộ ArrayDeque<String>, debounce 600ms qua Handler(Looper.getMainLooper()).
 * - Giới hạn 14.000 ký tự (Binder-safe, tránh TransactionTooLargeException so với 60KB cũ).
 */
object ClipboardLogger {
    private const val TAG = "Vidsrcsu-Log"
    private const val MAX_LINES = 150
    private const val MAX_CLIP_CHARS = 14_000
    private const val DEBOUNCE_MS = 600L

    @Volatile
    private var cachedContext: Context? = null
    private val lock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val lines = ArrayDeque<String>(MAX_LINES + 8)

    @Volatile
    private var flushScheduled = false

    private val flushRunnable = Runnable {
        flushScheduled = false
        writeClipboardOnMain(buildSnapshot())
    }

    fun init(context: Context?) {
        val appCtx = context?.applicationContext ?: return
        cachedContext = appCtx
    }

    /** Lấy Context an toàn không phụ thuộc CloudStreamApp/AcraApplication. */
    fun appContext(): Context? {
        cachedContext?.let { return it }
        try {
            val act = CommonActivity.activity
            if (act != null) {
                return (act.applicationContext ?: act).also { cachedContext = it }
            }
        } catch (_: Throwable) {}
        try {
            val at = Class.forName("android.app.ActivityThread")
            val app = at.getMethod("currentApplication").invoke(null) as? Context
            if (app != null) {
                cachedContext = app.applicationContext ?: app
                return cachedContext
            }
        } catch (_: Throwable) {}
        return null
    }

    private fun nowStamp(): String {
        return try {
            SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        } catch (_: Throwable) {
            "00:00:00"
        }
    }

    fun logAndCopy(title: String, message: String) {
        val entry = "[${nowStamp()}][$title] $message"
        Log.d(TAG, entry)
        synchronized(lock) {
            lines.addLast(entry)
            while (lines.size > MAX_LINES) {
                lines.removeFirst()
            }
        }
        scheduleFlush()
    }

    fun error(title: String, message: String, e: Throwable? = null) {
        val detail = if (e != null) {
            "$message | ${e.javaClass.simpleName}: ${e.message ?: "unknown"}"
        } else {
            message
        }
        logAndCopy("ERR:$title", detail)
    }

    fun flushNow() {
        mainHandler.removeCallbacks(flushRunnable)
        flushScheduled = false
        val text = buildSnapshot()
        if (Looper.myLooper() == Looper.getMainLooper()) {
            writeClipboardOnMain(text)
        } else {
            mainHandler.post { writeClipboardOnMain(text) }
        }
    }

    fun reset(header: String = "") {
        synchronized(lock) {
            lines.clear()
            if (header.isNotBlank()) lines.addLast(header)
        }
        mainHandler.removeCallbacks(flushRunnable)
        flushScheduled = false
        val initial = buildSnapshot()
        mainHandler.post {
            try {
                val ctx = appContext() ?: return@post
                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return@post
                cm.setPrimaryClip(ClipData.newPlainText(TAG, initial))
            } catch (e: Throwable) {
                Log.w(TAG, "reset clipboard failed: ${e.message}")
            }
        }
    }

    private fun scheduleFlush() {
        if (flushScheduled) return
        flushScheduled = true
        mainHandler.postDelayed(flushRunnable, DEBOUNCE_MS)
    }

    private fun buildSnapshot(): String {
        val joined = synchronized(lock) {
            lines.joinToString("\n")
        }
        return if (joined.length <= MAX_CLIP_CHARS) {
            joined
        } else {
            "...(cắt bớt)\n" + joined.takeLast(MAX_CLIP_CHARS - 16)
        }
    }

    private fun writeClipboardOnMain(text: String) {
        try {
            val ctx = appContext() ?: return
            val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
            cm.setPrimaryClip(ClipData.newPlainText(TAG, text))
        } catch (e: Throwable) {
            Log.w(TAG, "setPrimaryClip failed: ${e.message}")
        }
    }
}
