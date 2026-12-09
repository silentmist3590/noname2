package com.lagradost

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.lagradost.cloudstream3.CommonActivity

object ClipboardLogger {
    private const val TAG = "VidLinkPlugin"

    private fun getContext(): Context? {
        return try {
            CommonActivity.activity
        } catch (_: Throwable) {
            null
        }
    }

    fun log(tag: String, message: String) {
        Log.d(TAG, "[$tag] $message")
    }

    fun logAndCopy(title: String, message: String) {
        val logMessage = "=== [$title] ===\n$message\n==================="
        Log.d(TAG, logMessage)
        val ctx = getContext() ?: return
        try {
            Handler(Looper.getMainLooper()).post {
                try {
                    val clipboard = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    val clip = ClipData.newPlainText("Plugin Log", logMessage)
                    clipboard?.setPrimaryClip(clip)
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to copy to clipboard", e)
                }
            }
        } catch (_: Exception) {
        }
    }

    fun reset() {
        val ctx = getContext() ?: return
        try {
            Handler(Looper.getMainLooper()).post {
                try {
                    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    cm?.setPrimaryClip(ClipData.newPlainText("", ""))
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to reset clipboard: ${e.message}")
                }
            }
        } catch (_: Exception) {
        }
    }
}
