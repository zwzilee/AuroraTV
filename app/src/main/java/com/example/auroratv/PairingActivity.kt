package com.example.auroratv

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** The add-server screen uses the same QR + configuration columns as first login. */
class PairingActivity : Activity() {
    private var panel: PhonePairingPanel? = null
    private var form: ServerLoginForm? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(36), dp(20), dp(36), dp(16))
            setBackgroundColor(Color.rgb(9, 13, 20))
        }
        val header = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        header.addView(TextView(this).apply {
            text = "添加 Emby 服务器"; textSize = 28f; setTextColor(Color.WHITE)
        }, LinearLayout.LayoutParams(0, dp(44), 1f))
        val back = Button(this).apply {
            id = android.view.View.generateViewId()
            text = "返回"; textSize = 17f; isAllCaps = false; isFocusable = true
            setTextColor(Color.WHITE); FocusBackground.apply(this, dp(10).toFloat())
            setOnClickListener { setResult(RESULT_CANCELED); finish() }
        }
        header.addView(back, LinearLayout.LayoutParams(dp(110), dp(44)))
        root.addView(header)
        val columns = LinearLayout(this)
        val fields = ServerLoginForm(this) { _, saved ->
            setResult(RESULT_OK, Intent().putExtra(EXTRA_PROFILE_ID, saved.id))
            finish()
        }
        val pairing = PhonePairingPanel(this) { profile ->
            fields.fill(profile.url, profile.username)
            fields.urlField.requestFocus()
        }
        form = fields
        panel = pairing
        val selected = runCatching { ServerProfiles(this).selected() }.getOrNull()
        fields.fill(selected?.url.orEmpty(), selected?.username.orEmpty())
        fields.connectFocus(pairing.refreshButton)
        fields.urlField.nextFocusUpId = back.id
        columns.addView(pairing.view, LinearLayout.LayoutParams(0, -2, 0.42f))
        columns.addView(fields.view, LinearLayout.LayoutParams(0, -2, 0.58f))
        root.addView(columns)
        setContentView(ScrollView(this).apply { setBackgroundColor(Color.rgb(9, 13, 20)); addView(root) })
        fields.urlField.requestFocus()
    }

    override fun onStart() { super.onStart(); panel?.start() }
    override fun onStop() { panel?.stop(); super.onStop() }
    override fun onDestroy() { panel?.close(); form?.close(); super.onDestroy() }
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    companion object {
        const val EXTRA_PROFILE_ID = "profile_id"
    }
}
