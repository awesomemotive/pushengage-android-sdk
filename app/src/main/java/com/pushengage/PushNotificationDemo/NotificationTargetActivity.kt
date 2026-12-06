package com.pushengage.PushNotificationDemo

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.pushengage.pushengage.model.PENotificationOpenResult

/**
 * Stands in for the screen an app would open for a notification's link (a product page, say)
 * when it opens links itself. Sample-app only.
 */
class NotificationTargetActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "Opened by the app"
        val pad = (16 * resources.displayMetrics.density).toInt()
        setContentView(TextView(this).apply {
            setPadding(pad, pad, pad, pad)
            textSize = 16f
            setTextIsSelectable(true)
            text = "The app opened this screen from its notification open handler.\n\n" +
                    (intent.getStringExtra(EXTRA_DESCRIPTION) ?: "")
        })
    }

    companion object {
        private const val EXTRA_DESCRIPTION = "description"

        fun intent(context: Context, result: PENotificationOpenResult): Intent =
                Intent(context, NotificationTargetActivity::class.java)
                        .putExtra(EXTRA_DESCRIPTION, NotificationTapDemo.describe(result))
    }
}
