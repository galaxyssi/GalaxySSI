package com.galaxyssi.chat

import android.app.Instrumentation
import android.content.Intent
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class StartupHandoffDeviceTest {
    @Test
    fun launcherOpensMainWithoutForwardingExternalArguments() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val launchIntent = requireNotNull(context.packageManager.getLaunchIntentForPackage(context.packageName))
        assertEquals(StartupActivity::class.java.name, launchIntent.component?.className)

        val marker = "startup-handoff-device-test"
        val monitor = instrumentation.addMonitor(MainActivity::class.java.name, null, false)
        val activity = try {
            context.startActivity(launchIntent.apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                putExtra(EXTRA_MARKER, marker)
                data = android.net.Uri.parse("https://example.invalid/launcher")
            })
            instrumentation.waitForMonitorWithTimeout(monitor, 20_000L) as? MainActivity
        } finally {
            instrumentation.removeMonitor(monitor)
        }

        assertNotNull("MainActivity was not opened by StartupActivity", activity)
        assertNull(activity?.intent?.getStringExtra(EXTRA_MARKER))
        assertNull(activity?.intent?.data)
        activity?.finish()
    }

    private companion object {
        const val EXTRA_MARKER = "galaxyssi_startup_test_marker"
    }
}
