package com.pushengage.PushNotificationDemo

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.button.MaterialButtonToggleGroup
import com.pushengage.pushengage.Callbacks.PushEngageResponseCallback
import com.pushengage.pushengage.PushEngage
import com.pushengage.pushengage.iam.PEIAMInsets
import com.pushengage.pushengage.iam.PEIAMMessageInfo
import com.pushengage.pushengage.iam.PEIAMPosition
import org.json.JSONObject
import kotlin.math.roundToInt

/**
 * Banner insets demo (sample-app only), the same as the iOS example app's. A bottom navigation
 * layout like many shopping apps shows what `PushEngage.setIAMInsetsProvider` can do for
 * top and bottom banners:
 *  - Off: no provider, the standard layout (a bottom banner covers the bottom nav).
 *  - Fixed 120: the provider always returns the same space.
 *  - Bottom nav: the provider measures the visible bottom nav on every screen and rotation.
 *  - Per campaign: like Bottom nav, but one campaign (the last one shown) sits flush.
 * The log shows each time the SDK asks the provider, and what it returned.
 *
 * "Show banner" triggers the live campaign for the event (and trigger parameters) typed on the
 * In-App Messaging screen, so use the event of a campaign whose position is Bottom. The provider
 * is removed when the demo closes.
 *
 * Not exported: other apps on the device could otherwise start it with extras that set the
 * app-wide insets provider. Open it from the In-App Messaging screen.
 */
class BannerInsetsDemoActivity : AppCompatActivity() {

    enum class Mode(val title: String, val buttonId: Int) {
        OFF("Off", R.id.modeOff),
        FIXED("Fixed 120", R.id.modeFixed),
        BOTTOM_NAV("Bottom nav", R.id.modeBottomNav),
        PER_CAMPAIGN("Per campaign", R.id.modePerCampaign)
    }

    private lateinit var toolbar: MaterialToolbar
    private lateinit var shopTab: View
    private lateinit var emptyTab: View
    private lateinit var logView: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) {
            State.eventName = intent.getStringExtra(EXTRA_EVENT).orEmpty().trim()
            State.parametersJson = intent.getStringExtra(EXTRA_PARAMETERS)
            State.mode = Mode.values().getOrElse(intent.getIntExtra(EXTRA_MODE, Mode.BOTTOM_NAV.ordinal)) { Mode.BOTTOM_NAV }
            State.selectedTab = R.id.tab_shop
            State.clearLog()
        }
        setContentView(R.layout.activity_banner_insets_demo)
        toolbar = findViewById(R.id.toolbar)
        toolbar.setNavigationOnClickListener { finish() }
        shopTab = findViewById(R.id.shopTab)
        emptyTab = findViewById(R.id.emptyTab)
        logView = findViewById(R.id.tvProviderLog)
        bindControls(this, showsBottomNav = true)

        findViewById<BottomNavigationView>(R.id.banner_insets_bottom_nav).apply {
            selectedItemId = State.selectedTab
            setOnItemSelectedListener { item ->
                State.selectedTab = item.itemId
                showTab(item.itemId)
                true
            }
        }
        showTab(State.selectedTab)
        applyMode()
    }

    override fun onResume() {
        super.onResume()
        State.onLog = { runOnUiThread { renderLog(logView) } }
        renderLog(logView)
    }

    override fun onPause() {
        super.onPause()
        State.onLog = null
    }

    override fun onDestroy() {
        super.onDestroy()
        // Leave the rest of the app on the standard layout (not on rotation: the demo continues).
        if (isFinishing) PushEngage.setIAMInsetsProvider(null)
    }

    /** The toolbar belongs to the Shop tab, as the navigation bar does on iOS. */
    private fun showTab(tab: Int) {
        val isShop = tab == R.id.tab_shop
        shopTab.visibility = if (isShop) View.VISIBLE else View.GONE
        toolbar.visibility = if (isShop) View.VISIBLE else View.GONE
        emptyTab.visibility = if (isShop) View.GONE else View.VISIBLE
    }

    /** Demo state shared by both demo screens; survives rotation. */
    object State {
        var mode = Mode.BOTTOM_NAV
        var eventName = ""
        var parametersJson: String? = null
        var selectedTab = R.id.tab_shop
        @Volatile var onLog: (() -> Unit)? = null
        private val lines = ArrayDeque<String>()

        fun log(line: String) {
            synchronized(lines) {
                if (lines.size >= 4) lines.removeFirst()
                lines.addLast(line)
            }
            onLog?.invoke()
        }

        fun logLines(): List<String> = synchronized(lines) { lines.toList() }

        fun clearLog() {
            synchronized(lines) { lines.clear() }
        }

        /**
         * The last campaign the provider was asked about; Per campaign keeps it flush.
         * Remembered across launches so the case can be shown after a restart.
         */
        fun lastMessageId(context: Context): String? =
                prefs(context).getString("last_message_id", null)

        fun lastMessageId(context: Context, id: String) {
            prefs(context).edit().putString("last_message_id", id).apply()
        }

        private fun prefs(context: Context) =
                context.getSharedPreferences("banner_insets_demo", Context.MODE_PRIVATE)
    }

    companion object {
        const val EXTRA_EVENT = "event"
        const val EXTRA_PARAMETERS = "parameters"
        const val EXTRA_MODE = "mode"

        // --- the provider (static: it must not hold on to a demo activity across rotation) ---

        fun applyMode() {
            if (State.mode == Mode.OFF) {
                PushEngage.setIAMInsetsProvider(null)
                return
            }
            PushEngage.setIAMInsetsProvider { info ->
                val insets = insetsFor(info)
                val top = info.position == PEIAMPosition.TOP
                val edge = if (top) insets.top else insets.bottom
                State.log("${State.mode.title}: ${if (top) "top" else "bottom"} ${info.messageId.takeLast(6)} → $edge dp")
                if (State.mode != Mode.PER_CAMPAIGN) State.lastMessageId(info.activity, info.messageId)
                insets
            }
        }

        private fun insetsFor(info: PEIAMMessageInfo): PEIAMInsets = when (State.mode) {
            Mode.OFF -> PEIAMInsets.ZERO
            // The same space everywhere, like a one-line fixed setting.
            Mode.FIXED -> PEIAMInsets(120, 120)
            Mode.BOTTOM_NAV -> bottomNavInsets(info.activity)
            // One campaign sits flush at the bottom; every other one clears the bottom nav.
            Mode.PER_CAMPAIGN ->
                if (info.messageId == State.lastMessageId(info.activity)) PEIAMInsets.ZERO
                else bottomNavInsets(info.activity)
        }

        /** The README's recipe, measuring the bottom nav of the screen the banner is shown on. */
        private fun bottomNavInsets(activity: Activity): PEIAMInsets {
            val nav = activity.findViewById<View>(R.id.banner_insets_bottom_nav)
            if (nav == null || !nav.isShown) return PEIAMInsets.ZERO
            val density = activity.resources.displayMetrics.density
            // Leave out the bar's bottom padding: in an edge-to-edge app it is the system
            // navigation bar, which the SDK already keeps clear of.
            return PEIAMInsets(0, ((nav.height - nav.paddingBottom) / density).roundToInt())
        }

        // --- the controls (layout banner_insets_controls), shared with the screen without a bottom nav ---

        fun bindControls(activity: Activity, showsBottomNav: Boolean) {
            activity.findViewById<TextView>(R.id.tvEventInfo).text =
                    "Event: ${State.eventName}\nShows that campaign. Use one whose position is Bottom."
            activity.findViewById<Button>(R.id.btnShowBanner).setOnClickListener { showBanner() }

            val picker = activity.findViewById<MaterialButtonToggleGroup>(R.id.modePicker)
            val openPlain = activity.findViewById<Button>(R.id.btnOpenPlainScreen)
            val log = activity.findViewById<TextView>(R.id.tvProviderLog)
            if (!showsBottomNav) {
                picker.visibility = View.GONE
                openPlain.visibility = View.GONE
                log.visibility = View.GONE
                return
            }
            picker.check(State.mode.buttonId)
            picker.addOnButtonCheckedListener { _, checkedId, isChecked ->
                if (!isChecked) return@addOnButtonCheckedListener
                State.mode = Mode.values().first { it.buttonId == checkedId }
                applyMode()
            }
            openPlain.setOnClickListener {
                activity.startActivity(Intent(activity, BannerInsetsPlainActivity::class.java))
            }
        }

        fun renderLog(view: TextView) {
            val lines = State.logLines()
            view.text = if (lines.isEmpty()) "Provider calls appear here."
                        else "Provider calls:\n" + lines.joinToString("\n")
        }

        private fun showBanner() {
            val name = State.eventName
            val parameters = State.parametersJson?.takeIf { it.isNotBlank() }?.let { json ->
                try {
                    val obj = JSONObject(json)
                    obj.keys().asSequence().associateWith { obj.get(it) }
                } catch (e: Exception) {
                    null
                }
            }
            PushEngage.triggerIAMEvent(name, parameters, object : PushEngageResponseCallback {
                override fun onSuccess(responseObject: Any?) {
                    SdkEventLog.get().success("BannerInsetsDemo", "Triggered '$name'")
                }

                override fun onFailure(errorCode: Int?, errorMessage: String?) {
                    SdkEventLog.get().failure("BannerInsetsDemo", "Failed to trigger '$name': ${errorMessage ?: "unknown error"}")
                }
            })
        }
    }
}

/** The demo's screen without a bottom nav: in Bottom nav mode its banners get the standard layout. */
class BannerInsetsPlainActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_banner_insets_plain)
        findViewById<MaterialToolbar>(R.id.toolbar).setNavigationOnClickListener { finish() }
        BannerInsetsDemoActivity.bindControls(this, showsBottomNav = false)
    }
}
