package com.galaxyssi.chat

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.ContextThemeWrapper
import android.view.WindowManager
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/** A choice belongs to one live tool request. Closing, timeout and stop never choose a default. */
internal class SkydivePrompt(private val activity: () -> Activity?, private val stop: () -> Unit) {
    private var dialog: AlertDialog? = null
    val window get() = dialog?.takeIf { it.isShowing }?.window
    fun dismiss() { dialog?.dismiss(); dialog = null }

    suspend fun choose(title: String, choices: List<String>): Int? = withTimeoutOrNull(40_000L) {
        val local = activity()
        val host: Context = local ?: GalaxySSIAccessibilityService.targetService() ?: return@withTimeoutOrNull null
        val context = if (local != null) host else ContextThemeWrapper(host, android.R.style.Theme_Material_Light_Dialog_Alert)
        suspendCancellableCoroutine<Int?> { callback ->
            val sheet = AlertDialog.Builder(context).setTitle(title.take(280))
                .setItems(choices.toTypedArray()) { _, index -> if (callback.isActive) callback.resume(index) }
                .setNegativeButton(android.R.string.cancel, null)
                .setNeutralButton(R.string.skydive_stop) { _, _ -> stop() }.create()
            if (local == null) sheet.window?.setType(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)
            sheet.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            sheet.setOnDismissListener {
                if (dialog === sheet) dialog = null
                if (callback.isActive) callback.resume(null)
            }
            callback.invokeOnCancellation { Handler(Looper.getMainLooper()).post { sheet.dismiss() } }
            dialog = sheet
            sheet.show()
        }
    }

    suspend fun confirm(context: Context, detail: String): Boolean =
        choose(detail, listOf(context.getString(R.string.skydive_allow_once))) == 0
}
