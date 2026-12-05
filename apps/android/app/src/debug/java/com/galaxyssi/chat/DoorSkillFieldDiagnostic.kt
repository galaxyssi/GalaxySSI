package com.galaxyssi.chat

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** A field is not a reader identity. Never convert this signal into an open command. */
class DoorSkillFieldDiagnostic : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != "com.android.nfc_extras.action.RF_FIELD_ON_DETECTED" ||
            !checking.compareAndSet(false, true)) return
        val pending = goAsync()
        val app = context.applicationContext
        val received = System.currentTimeMillis()
        thread(name = "DoorSkillFieldDiagnostic") {
            try {
                val state = runCatching {
                    when {
                        DoorAccessNativeTool.configuration(app) == null -> "skill_unavailable"
                        !app.getSharedPreferences("door_access_credentials_v1", Context.MODE_PRIVATE)
                            .contains("secret") -> "credentials_absent"
                        else -> "configured"
                    }
                }.getOrDefault("check_failed")
                app.getSharedPreferences("door_skill_field_diagnostic", Context.MODE_PRIVATE)
                    .edit().putLong("last_field_ms", received).putString("skill_state", state).commit()
                Log.i("DoorSkillFieldDiagnostic", "field_on state=$state dry_run=true")
            } finally {
                checking.set(false)
                pending.finish()
            }
        }
    }

    private companion object {
        val checking = AtomicBoolean()
    }
}
