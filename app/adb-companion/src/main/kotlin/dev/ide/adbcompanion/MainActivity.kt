package dev.ide.adbcompanion

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * The companion's only screen. Pairing itself is driven from CodeAssist (Settings → Wireless debugging); this
 * says where things stand, asks for the notification permission pairing needs, and can forget the pairing.
 */
class MainActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var allow: Button
    private lateinit var forget: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = dp(24)
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        column.addView(text(getString(R.string.app_name), 22f))
        column.addView(text(getString(R.string.intro), 15f).apply { setPadding(0, dp(12), 0, dp(16)) })
        status = text("", 15f).also(column::addView)
        allow = Button(this).apply {
            text = getString(R.string.allow_notifications)
            setOnClickListener { askForNotifications() }
        }.also(column::addView)
        forget = Button(this).apply {
            text = getString(R.string.forget)
            setOnClickListener { Pairing.forget(applicationContext); refresh() }
        }.also(column::addView)
        column.addView(Button(this).apply {
            text = getString(R.string.open_codeassist)
            setOnClickListener {
                packageManager.getLaunchIntentForPackage("com.tyron.code")?.let(::startActivity)
            }
        })
        // Edge to edge (Android 15+ draws under the bars): pad the content clear of them, and keep it a readable
        // width on a tablet or an unfolded phone.
        val root = ScrollView(this).apply {
            addView(column, android.widget.FrameLayout.LayoutParams(
                minOf(resources.displayMetrics.widthPixels, dp(560)),
                android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER_HORIZONTAL,
            ))
            setOnApplyWindowInsetsListener { v, insets ->
                if (Build.VERSION.SDK_INT >= 30) {
                    val bars = insets.getInsets(
                        android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout(),
                    )
                    v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                } else {
                    @Suppress("DEPRECATION")
                    v.setPadding(insets.systemWindowInsetLeft, insets.systemWindowInsetTop, insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
                }
                insets
            }
        }
        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun refresh() {
        val notifications = Pairing.notificationsEnabled(this)
        status.text = when {
            !WirelessAdb.isSupported -> getString(R.string.status_unsupported)
            WirelessAdb.isPaired(this) -> getString(R.string.status_paired)
            else -> getString(R.string.status_not_paired)
        }
        allow.visibility = if (notifications || !WirelessAdb.isSupported) Button.GONE else Button.VISIBLE
        forget.visibility = if (WirelessAdb.isPaired(this)) Button.VISIBLE else Button.GONE
    }

    private fun askForNotifications() {
        // The system dialog first (Android 13+), once; after that, or below 13, the app's notification settings.
        if (Build.VERSION.SDK_INT >= 33 && !asked &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            asked = true
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
            return
        }
        startActivity(
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName),
        )
    }

    private var asked = false

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        refresh()
    }

    private fun text(value: String, sp: Float) = TextView(this).apply {
        text = value
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        gravity = Gravity.START
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
}
