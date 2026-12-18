package com.strixx.gamepad

import android.content.Context
import android.content.DialogInterface
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.Typeface
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog

/**
 * Одноразовый (по умолчанию — при каждом запуске) дисклеймер о том, что приложение
 * полностью «вайбкоженое»: сгенерировано ИИ и не проходило нормальное тестирование.
 *
 * Показывается поверх оверлея подключения в [MainActivity.onCreate].
 */
object Disclaimer {

    private const val PREFS_NAME = "strixx_disclaimer"
    private const val KEY_DONT_SHOW = "dont_show"

    private const val TITLE = "Vibe-coded software"

    private const val MESSAGE =
        "StrixX Gamepad is 100% vibe-coded.\n\n" +
            "This app was generated entirely by an AI assistant. It never passed " +
            "professional QA, stress testing or hardware verification. Treat it as an " +
            "experimental prototype, not as a product.\n\n" +
            "What you should expect:\n" +
            "• Input may drop, double-fire or get stuck.\n" +
            "• Gyroscope and mouse movement may jitter, drift or lag.\n" +
            "• USB (adb reverse) and Wi-Fi connections may fail or need the server " +
            "to be restarted.\n" +
            "• Crashes, freezes, broken layouts and missing features are possible.\n" +
            "• Some keys or gamepad buttons may simply not work as intended.\n\n" +
            "Use it at your own risk. Do not use it in ranked or competitive matches, " +
            "and do not rely on it for anything that matters.\n\n" +
            "By tapping \"I understand\" you accept that nothing here is guaranteed to work."

    /** Показывает дисклеймер, если пользователь ещё не отказался от его показа. */
    fun showIfNeeded(activity: MainActivity) {
        val prefs = activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_DONT_SHOW, false)) return
        show(activity, prefs)
    }

    private fun show(activity: MainActivity, prefs: SharedPreferences) {
        val density = activity.resources.displayMetrics.density

        fun dp(value: Float): Int = (value * density + 0.5f).toInt()

        val content = LinearLayout(activity)
        content.orientation = LinearLayout.VERTICAL
        content.setPadding(dp(20f), dp(16f), dp(20f), dp(8f))

        val titleView = TextView(activity)
        titleView.text = TITLE
        titleView.setTextColor(Color.WHITE)
        titleView.textSize = 20f
        titleView.setTypeface(Typeface.DEFAULT, Typeface.BOLD)
        content.addView(titleView)

        val subtitleView = TextView(activity)
        subtitleView.text = "Read this before you press anything."
        subtitleView.setTextColor(0xFF9AA4B2.toInt())
        subtitleView.textSize = 12f
        subtitleView.setPadding(0, dp(4f), 0, dp(12f))
        content.addView(subtitleView)

        val messageView = TextView(activity)
        messageView.text = MESSAGE
        messageView.setTextColor(0xFFE6EAF0.toInt())
        messageView.textSize = 13f
        messageView.setLineSpacing(dp(2f).toFloat(), 1.05f)
        content.addView(messageView)

        val dontShowCheck = CheckBox(activity)
        dontShowCheck.text = "Don't show this again"
        dontShowCheck.setTextColor(Color.WHITE)
        dontShowCheck.textSize = 13f

        val checkParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        checkParams.topMargin = dp(12f)
        content.addView(dontShowCheck, checkParams)

        val scroll = ScrollView(activity)
        scroll.setFillViewport(false)
        scroll.addView(content)

        val dialog = AlertDialog.Builder(activity)
            .setView(scroll)
            .setCancelable(false)
            .setPositiveButton("I understand", null)
            .create()

        dialog.setCanceledOnTouchOutside(false)
        dialog.setOnShowListener {
            val button = dialog.getButton(DialogInterface.BUTTON_POSITIVE)
            button.setOnClickListener {
                prefs.edit()
                    .putBoolean(KEY_DONT_SHOW, dontShowCheck.isChecked)
                    .apply()
                dialog.dismiss()
            }
        }
        dialog.show()
    }
}
