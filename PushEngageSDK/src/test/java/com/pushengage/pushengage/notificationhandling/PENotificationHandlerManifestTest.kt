package com.pushengage.pushengage.notificationhandling

import android.content.ComponentName
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Pins the manifest declaration of [PENotificationHandlerActivity], the activity every
 * notification tap and action button starts (QA issue #55).
 *
 * With the app's default task affinity, a tap made while the app was closed creates a task
 * whose root intent is the handler. The handler then opens an in-app screen in that task and
 * finishes. Every later tap starts the handler with FLAG_ACTIVITY_NEW_TASK, and Android finds
 * that task (same affinity, same root component) and only brings it to the front: the
 * handler never runs, so the link is not opened and no click is recorded, until the user
 * swipes the app away. An empty affinity gives each tap its own short-lived task.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class PENotificationHandlerManifestTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val info = context.packageManager.getActivityInfo(
        ComponentName(context, PENotificationHandlerActivity::class.java), 0
    )

    @Test
    fun handler_doesNotShareTheAppsTask() {
        assertNotEquals(
            "PENotificationHandlerActivity must declare android:taskAffinity=\"\" so a tap never resurfaces the app's task instead of running",
            context.packageName, info.taskAffinity
        )
    }

    @Test
    fun handler_staysOutOfRecentsAndHistory() {
        assertTrue("excludeFromRecents", info.flags and android.content.pm.ActivityInfo.FLAG_EXCLUDE_FROM_RECENTS != 0)
        assertTrue("noHistory", info.flags and android.content.pm.ActivityInfo.FLAG_NO_HISTORY != 0)
        assertFalse("not exported", info.exported)
    }
}
