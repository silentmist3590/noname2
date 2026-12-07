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
 * - Tương thích cả khi không gọi init(context) (tự lấy CommonActivity.activity).
 * - Đồng bộ ArrayDeque<String> với khóa lock, debounce 600ms qua Handler(Looper.getMainLooper()).
 * - Giới hạn 14.000 ký tự (Binder-safe, tránh TransactionTooLargeException & giật UI).
 */
object ClipboardLogger {
    private const val TAG = "VidFast-Log"
    private const val MAX_LINES = 150
    private const val MAX_CLIP_CHARS = 14_000
    private const val DEBOUNCE_MS = 600L

    @Volatile
    private var appContext: Context? = null
    private val lock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val lines = ArrayDeque<String>(MAX_LINES + 8)

    @Volatile
    private var flushScheduled = false

    private val flushRunnable = Runnable {
        flushInternal()
    }

    fun init(context: Context) {
        appContext = context.applicationContext ?: context
    }

    fun appContext(): Context? {
        appContext?.let { return it }
        val act = runCatching { CommonActivity.activity }.getOrNull()
        if (act != null) {
            appContext = act.applicationContext ?: act
            return appContext
        }
        return null
    }

    private fun nowStamp(): String = runCatching {
        SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
    }.getOrDefault("00:00:00")

    fun logAndCopy(title: String, message: String) {
        val entry = "[${nowStamp()}][$title] $message"
        Log.d(TAG, entry)
        synchronized(lock) {
            if (lines.size >= MAX_LINES) {
                lines.removeFirst()
            }
            lines.addLast(entry)
            if (!flushScheduled) {
                flushScheduled = true
                mainHandler.postDelayed(flushRunnable, DEBOUNCE_MS)
            }
        }
    }

    fun error(title: String, message: String, e: Throwable? = null) {
        val detail = if (e != null) {
            "$message | ${e.javaClass.simpleName}: ${e.message ?: "unknown"}"
        } else {
            message
        }
        Log.e(TAG, "[$title] $detail", e)
        logAndCopy("ERR/$title", detail)
    }

    fun flushNow() {
        mainHandler.removeCallbacks(flushRunnable)
        if (Looper.myLooper() == Looper.getMainLooper()) {
            flushInternal()
        } else {
            mainHandler.post(flushRunnable)
        }
    }

    fun reset(header: String = "") {
        synchronized(lock) {
            lines.clear()
            if (header.isNotBlank()) {
                lines.addLast("=== $header ===")
            }
            flushScheduled = false
        }
        mainHandler.removeCallbacks(flushRunnable)
        mainHandler.post {
            try {
                val ctx = appContext() ?: return@post
                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return@post
                val initText = if (header.isNotBlank()) "=== $header ===" else ""
                cm.setPrimaryClip(ClipData.newPlainText(TAG, initText))
            } catch (e: Throwable) {
                Log.w(TAG, "reset clipboard failed: ${e.message}")
            }
        }
    }

    private fun flushInternal() {
        val snapshot = synchronized(lock) {
            flushScheduled = false
            if (lines.isEmpty()) return
            val joined = lines.joinToString("\n")
            if (joined.length <= MAX_CLIP_CHARS) {
                joined
            } else {
                "...(cắt bớt)\n" + joined.takeLast(MAX_CLIP_CHARS - 16)
            }
        }
        try {
            val ctx = appContext() ?: return
            val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
            cm.setPrimaryClip(ClipData.newPlainText(TAG, snapshot))
        } catch (e: Throwable) {
            Log.w(TAG, "setPrimaryClip failed: ${e.message}")
        }
    }
}
