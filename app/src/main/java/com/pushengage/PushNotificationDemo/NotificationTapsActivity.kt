package com.pushengage.PushNotificationDemo

import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

/**
 * Lists every tap the app's notification open handler received this process, newest first,
 * and shows which way this build's manifest switch is set. Sample-app only.
 *
 * Switch the build with `./gradlew :app:installDebug -PpeAutoHandleDeeplinkUrl=false`
 * (the app opens links) or without it (the SDK opens links).
 */
class NotificationTapsActivity : AppCompatActivity(), SdkEventLog.Listener {

    private lateinit var list: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "Notification taps"
        val pad = (16 * resources.displayMetrics.density).toInt()
        val header = TextView(this).apply {
            textSize = 14f
            text = "com.pushengage.auto_handle_deeplink_url: ${NotificationTapDemo.autoHandleSwitch(this@NotificationTapsActivity)}\n" +
                    "Tap a PushEngage notification (body or button); each tap the handler receives appears here."
        }
        val clear = Button(this).apply {
            text = "Clear"
            setOnClickListener { SdkEventLog.get().clear() }
        }
        list = TextView(this).apply {
            textSize = 13f
            setTextIsSelectable(true)
        }
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            addView(header)
            addView(clear)
            addView(list)
        }
        setContentView(ScrollView(this).apply { addView(column) })
    }

    override fun onResume() {
        super.onResume()
        SdkEventLog.get().addListener(this)
        onLogChanged()
    }

    override fun onPause() {
        super.onPause()
        SdkEventLog.get().removeListener(this)
    }

    override fun onLogChanged() {
        val taps = SdkEventLog.get().snapshot().filter { it.tag == NotificationTapDemo.LOG_TAG }.asReversed()
        list.text = if (taps.isEmpty()) {
            "\nNo taps yet."
        } else {
            taps.joinToString(separator = "\n\n", prefix = "\n") {
                "${SdkEventLog.formatTimestamp(it.timestampMs)}  ${it.message}"
            }
        }
    }
}
