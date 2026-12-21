package com.pushengage.pushengage.iam.util

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.annotation.RestrictTo
import com.pushengage.pushengage.iam.controller.IAMControllerFactory
import com.pushengage.pushengage.iam.controller.IAMControllerImpl
import com.pushengage.pushengage.iam.display.IAMDisplayManagerImpl
import com.pushengage.pushengage.logging.PELog
import com.pushengage.pushengage.logging.PESubsystem
import java.lang.ref.WeakReference

/**
 * Manages configuration changes and activity lifecycle for In-App Messages.
 * This class ensures that IAMs survive configuration changes and activity recreation.
 *
 * Late initialization: the React Native and Flutter wrappers initialize the SDK from
 * JS/Dart, which cannot run until the host activity has already resumed, and Android
 * never replays lifecycle callbacks — so [initialize] would register into silence and
 * IAM would hold no current activity until some later resume (in-app messages
 * undisplayable on first launch). [initialize] therefore asks [PEActivityTracker],
 * which has been watching since process start, for the already-resumed activity and
 * replays its lifecycle. A native host calling `PushEngage.Builder().build()` from
 * `Application.onCreate()` has no resumed activity yet, so nothing is replayed.
 *
 * Still public, with [RestrictTo], only because released wrapper bridges called
 * [onActivityResumed] directly to work around the above before the tracker existed.
 * Not a supported consumer API; `IAMApiSurfaceTest` allow-lists it. Make it
 * `internal` once no bridge references it.
 */
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
class IAMConfigurationManager private constructor() : Application.ActivityLifecycleCallbacks {
    
    private var displayManager: IAMDisplayManagerImpl? = null
    private var currentActivity: WeakReference<Activity>? = null

    // The class of the current activity while Android recreates it for a configuration change
    // (rotation, dark mode, language, font size...): set when it is destroyed, consumed by the
    // new instance's onActivityCreated.
    private var recreatingActivityClass: Class<out Activity>? = null

    // The activity recreated by a configuration change, waiting for onActivityStarted to take
    // over the displayed message: see onActivityCreated.
    private var pendingReattach: WeakReference<Activity>? = null

    // Started activities we have SEEN start. Backgrounding is detected when the
    // last of them stops — an ordinary A→B navigation keeps the app foreground
    // because B starts before A stops (guaranteed lifecycle ordering). A set of
    // instances (not a counter) so a stop for an activity that started before
    // this manager registered can't push the count negative. Weak keys: a
    // leaked entry must not pin an activity.
    private val startedActivities: MutableSet<Activity> =
        java.util.Collections.newSetFromMap(java.util.WeakHashMap())

    // Whether a resume has been delivered since [initialize]; gates the replay.
    @Volatile
    private var resumedSinceInit = false

    private val mainHandler = Handler(Looper.getMainLooper())

    companion object {
        @Volatile
        private var instance: IAMConfigurationManager? = null

        @JvmStatic
        fun getInstance(): IAMConfigurationManager {
            return instance ?: synchronized(this) {
                instance ?: IAMConfigurationManager().also { instance = it }
            }
        }
    }

    /**
     * Initializes the configuration manager with the application context
     * and display manager instance.
     */
    fun initialize(application: Application, displayManager: IAMDisplayManagerImpl) {
        this.displayManager = displayManager
        resumedSinceInit = false
        application.registerActivityLifecycleCallbacks(this)
        PELog.v(PESubsystem.IAM) { "IAM Configuration Manager initialized" }
        replayAlreadyResumedActivity()
    }

    /**
     * Delivers the resume that happened before [initialize] registered — see the
     * class KDoc. Posted to the main thread because wrappers call `build()` from
     * the JS/Dart thread, and re-checked there because the activity may have paused
     * or finished in between. Skipped if a real resume has arrived meanwhile (the
     * callbacks are live by then), so it never double-delivers.
     */
    private fun replayAlreadyResumedActivity() {
        if (PEActivityTracker.resumedActivity() == null) return
        mainHandler.post {
            if (displayManager == null || resumedSinceInit) return@post
            val activity = PEActivityTracker.resumedActivity() ?: return@post
            PELog.d(PESubsystem.IAM) { "IAM replaying missed resume for ${activity.javaClass.simpleName}" }
            // Created first, as a real launch would be: this seeds currentActivity, without
            // which the first rotation of this activity is not recognised as a recreation
            // and a displayed message stays on the destroyed instance.
            onActivityCreated(activity, null)
            onActivityStarted(activity)
            onActivityResumed(activity)
        }
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
        // A recreation is recognised by the destroyed activity, not by comparing
        // configurations: every recreating change counts (dark mode, language and font size
        // as well as rotation), and a screen opened after an activity that handles rotation
        // itself is not mistaken for one (that activity is not destroyed).
        val recreating = recreatingActivityClass
        recreatingActivityClass = null
        if (recreating != null && recreating == activity.javaClass) {
            // Re-attached in onActivityStarted, not here: this callback runs inside the
            // activity's super.onCreate(), before the app's setContentView(), which would
            // remove the message container from the content view again. The app's views
            // don't exist yet either, so the insets provider couldn't measure them.
            PELog.v(PESubsystem.IAM) { "Configuration change detected" }
            pendingReattach = WeakReference(activity)
        }
        currentActivity = WeakReference(activity)
    }

    override fun onActivityStarted(activity: Activity) {
        currentActivity = WeakReference(activity)
        startedActivities.add(activity)
        if (pendingReattach?.get() === activity) {
            pendingReattach = null
            // Through the same checks as every other re-attach: a message that is closing
            // stays closing (moving it re-displayed it, and the close animation's end then
            // removed the new copy), and nothing moves into an activity that is going away.
            displayManager?.reattachIfNotHostedBy(activity)
        }
    }

    override fun onActivityResumed(activity: Activity) {
        resumedSinceInit = true
        currentActivity = WeakReference(activity)
        
        // Get the controller instance
        val controller = IAMControllerFactory.getInstance()
        if (controller is IAMControllerImpl) {
            // Update the IAMControllerImpl with the new current activity
            controller.updateCurrentActivity(activity)
            
            // Resume the controller to reactivate queue processing and process auto triggers
            controller.resume()
            PELog.v(PESubsystem.IAM) { "IAM Controller resumed for activity ${activity.javaClass.simpleName}" }
            
            // Log that activity was set as current
            PELog.v(PESubsystem.IAM) { "Activity ${activity.javaClass.simpleName} resumed and set as current for IAM" }
        }
        
        // Resume the display manager when the app comes to the foreground
        displayManager?.resume()
        PELog.v(PESubsystem.IAM) { "IAM Display Manager resumed due to activity ${activity.javaClass.simpleName} resuming" }
    }

    override fun onActivityPaused(activity: Activity) {
        // Deliberately a no-op: an ordinary A→B navigation pauses A while the
        // app stays foreground (B's resume comes after A's pause), so pausing/
        // dismissing here consumed the message and recorded a false
        // "app_backgrounded" dismiss on every screen change. Real backgrounding
        // is detected in onActivityStopped, when the LAST started activity stops.
    }

    override fun onActivityStopped(activity: Activity) {
        // A rotation/config change relaunches the activity: it stops with no
        // successor started yet. Pausing then would DISMISS the displayed
        // message ("app_backgrounded"), completing it and advancing the queue —
        // a rotation must not consume a message. The re-attach to the new
        // activity is handled by onActivityCreated → onActivityStarted.
        if (activity.isChangingConfigurations) {
            PELog.v(PESubsystem.IAM) { "IAM pause skipped: ${activity.javaClass.simpleName} is changing configurations" }
            return
        }

        startedActivities.remove(activity)
        if (startedActivities.isNotEmpty()) {
            // Another activity is still started — this stop is part of an
            // in-app navigation, not a backgrounding.
            return
        }

        // Get the controller instance
        val controller = IAMControllerFactory.getInstance()
        if (controller is IAMControllerImpl) {
            // Pause the controller to stop queue processing
            controller.pause()
            PELog.v(PESubsystem.IAM) { "IAM Controller paused: app went to background from ${activity.javaClass.simpleName}" }
        }

        // Pause the display manager when the app goes to the background
        displayManager?.pause()
        PELog.v(PESubsystem.IAM) { "IAM Display Manager paused: app went to background from ${activity.javaClass.simpleName}" }
    }

    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {
        // No-op
    }

    override fun onActivityDestroyed(activity: Activity) {
        // The only place a config-changing activity leaves [startedActivities].
        // onActivityStopped returns early for it — pausing mid-rotation would
        // dismiss the displayed message — which left the entry to be reclaimed
        // whenever GC happened to collect the weak key. Until then the set looked
        // non-empty, so the next real stop read as an in-app navigation and IAM
        // stayed "foregrounded" with nothing on screen: the queue kept processing
        // and the auto-dismiss and trigger-delay timers kept running. Rotate, then
        // background before that GC, and the app was in that state.
        //
        // Safe here because a configuration change destroys the old activity
        // before creating the new one, so the set is empty in between and the new
        // activity re-adds itself in onActivityStarted. A plain finish() has
        // already been removed by onActivityStopped, making this a no-op.
        startedActivities.remove(activity)

        // The current activity destroyed for a configuration change is about to be recreated:
        // the new instance's onActivityCreated takes the displayed message over. Only the
        // current one: an activity further back that is relaunched when the user returns to it
        // is not hosting the message.
        if (currentActivity?.get() === activity) {
            recreatingActivityClass = if (activity.isChangingConfigurations) activity.javaClass else null
            currentActivity = null
        }
        if (pendingReattach?.get() === activity) {
            pendingReattach = null
        }
        // Keep the controller's current-activity reference in sync so it never
        // points at (and never displays into) a destroyed activity.
        val controller = IAMControllerFactory.getInstance()
        if (controller is IAMControllerImpl) {
            controller.onActivityDestroyed(activity)
        }
    }

    /**
     * Cleans up resources and unregisters callbacks
     */
    fun cleanup(application: Application) {
        application.unregisterActivityLifecycleCallbacks(this)
        displayManager = null
        currentActivity = null
        recreatingActivityClass = null
        pendingReattach = null
        startedActivities.clear()
        instance = null
        PELog.d(PESubsystem.IAM) { "IAM Configuration Manager cleaned up" }
    }
} 