package com.p2pscreen.app.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.slider.Slider
import com.p2pscreen.app.App
import com.p2pscreen.app.R
import com.p2pscreen.app.databinding.P2psActivitySettingsBinding
import com.p2pscreen.app.session.SessionManager
import com.p2pscreen.app.settings.AppSettings
import com.p2pscreen.app.settings.OrientationMode
import com.p2pscreen.core.geometry.FitMode
import com.p2pscreen.core.gesture.TouchMode
import com.p2pscreen.core.protocol.QualityLevel

/**
 * 设置页。条目在代码里生成（每类条目一个样式），改动立即保存并生效；
 * 会话进行中时通知它重新读取设置。
 *
 * 这里没有任何凭据类的选项：配对码和令牌只在一次连接里使用，不落盘。
 */
class SettingsActivity : AppCompatActivity() {
    private lateinit var binding: P2psActivitySettingsBinding

    private val settings: AppSettings get() = App.settings
    private val list: LinearLayout get() = binding.settingsList

    /** 只在用户主动点「开启通知权限」时申请（Android 13+）。 */
    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        rebuild()
        if (!granted) toast(getString(R.string.settings_error_no_notification))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = P2psActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.toolbar.setNavigationOnClickListener { finish() }
    }

    override fun onResume() {
        super.onResume()
        rebuild()
    }

    private fun rebuild() {
        list.removeAllViews()

        section(R.string.pref_section_touch)
        choiceRow(
            titleRes = R.string.pref_touch_mode,
            entries = listOf(
                R.string.pref_touch_mode_absolute to TouchMode.ABSOLUTE,
                R.string.pref_touch_mode_trackpad to TouchMode.TRACKPAD,
            ),
            current = settings.touchMode,
        ) {
            settings.touchMode = it
            changed()
        }
        switchRow(R.string.pref_natural_scroll, R.string.pref_natural_scroll_summary, settings.naturalScroll) {
            settings.naturalScroll = it
            changed()
        }
        sliderRow(R.string.pref_scroll_speed, settings.scrollSpeed) {
            settings.scrollSpeed = it
            changed()
        }
        switchRow(R.string.pref_inertia, R.string.pref_inertia_summary, settings.inertia) {
            settings.inertia = it
            changed()
        }
        sliderRow(R.string.pref_trackpad_speed, settings.trackpadSpeed) {
            settings.trackpadSpeed = it
            changed()
        }
        choiceRow(
            titleRes = R.string.pref_pan_when_zoomed,
            entries = listOf(
                R.string.pref_pan_when_zoomed_pan to true,
                R.string.pref_pan_when_zoomed_scroll to false,
            ),
            current = settings.panWhenZoomed,
        ) {
            settings.panWhenZoomed = it
            changed()
        }
        switchRow(R.string.pref_touch_feedback, R.string.pref_touch_feedback_summary, settings.touchFeedback) {
            settings.touchFeedback = it
            changed()
        }

        section(R.string.pref_section_display)
        choiceRow(
            titleRes = R.string.pref_fit_mode,
            entries = listOf(
                R.string.pref_fit_fit to FitMode.FIT,
                R.string.pref_fit_stretch to FitMode.STRETCH,
                R.string.pref_fit_crop to FitMode.CROP,
            ),
            current = settings.fitMode,
        ) {
            settings.fitMode = it
            changed()
        }
        choiceRow(
            titleRes = R.string.pref_orientation,
            entries = listOf(
                R.string.pref_orientation_system to OrientationMode.SYSTEM,
                R.string.pref_orientation_landscape to OrientationMode.LANDSCAPE,
            ),
            current = settings.orientation,
        ) {
            settings.orientation = it
            changed()
        }
        choiceRow(
            titleRes = R.string.pref_quality,
            entries = listOf(
                R.string.pref_quality_auto to QualityLevel.AUTO,
                R.string.pref_quality_high to QualityLevel.HIGH,
                R.string.pref_quality_medium to QualityLevel.MEDIUM,
                R.string.pref_quality_low to QualityLevel.LOW,
            ),
            current = settings.quality,
        ) {
            settings.quality = it
            changed()
        }
        switchRow(R.string.pref_haptics, R.string.pref_haptics_summary, settings.haptics) {
            settings.haptics = it
            changed()
        }

        section(R.string.pref_section_keyboard)
        actionRow(getString(R.string.pref_device_name), settings.deviceName, ::editDeviceName)
        switchRow(R.string.pref_auto_ime, R.string.pref_auto_ime_summary, settings.autoImeKeyboard) {
            settings.autoImeKeyboard = it
            changed()
        }
        switchRow(R.string.pref_send_hides_ime, R.string.pref_send_hides_ime_summary, settings.sendHidesIme) {
            settings.sendHidesIme = it
            changed()
        }

        section(R.string.pref_section_connection)
        switchRow(R.string.pref_show_stats, R.string.pref_show_stats_summary, settings.showStats) {
            settings.showStats = it
            changed()
        }
        switchRow(R.string.pref_keep_in_background, R.string.pref_keep_in_background_summary, settings.keepInBackground) {
            settings.keepInBackground = it
            changed()
        }
        if (needsNotificationPermission()) {
            actionRow(getString(R.string.pref_notifications), getString(R.string.pref_notifications_summary)) {
                notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        actionRow(getString(R.string.pref_clear_recent), "") { confirmClearRecent() }
    }

    private fun needsNotificationPermission(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED

    /** 一个设置改了：立刻应用到进行中的会话。 */
    private fun changed() {
        SessionManager.current.value?.applySettings()
    }

    // ------------------------------------------------------------------ 条目

    private fun section(titleRes: Int) {
        list.addView(
            TextView(this).apply {
                setText(titleRes)
                setPadding(dp(20f), dp(20f), dp(20f), dp(4f))
                setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_LabelLarge)
                setTextColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorPrimary))
            },
        )
    }

    private fun switchRow(titleRes: Int, summaryRes: Int, checked: Boolean, onChange: (Boolean) -> Unit) {
        val row = newRow()
        val toggle = SwitchCompat(this).apply {
            isChecked = checked
            contentDescription = getString(titleRes)
            setOnClickListener { onChange(isChecked) }
        }
        row.addView(textColumn(getString(titleRes), getString(summaryRes)), weight())
        row.addView(toggle)
        // 点整行等同于点开关。
        row.setOnClickListener { toggle.performClick() }
        list.addView(row)
    }

    private fun <T> choiceRow(titleRes: Int, entries: List<Pair<Int, T>>, current: T, onPick: (T) -> Unit) {
        val row = newRow()
        val currentLabel = entries.firstOrNull { it.second == current }?.first ?: 0
        row.addView(textColumn(getString(titleRes), getString(currentLabel)), weight())
        row.setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle(titleRes)
                .setSingleChoiceItems(
                    entries.map { getString(it.first) }.toTypedArray(),
                    entries.indexOfFirst { it.second == current },
                ) { dialog, which ->
                    val picked = entries[which].second
                    if (picked != current) onPick(picked)
                    dialog.dismiss()
                }
                .setNegativeButton(getString(R.string.common_cancel), null)
                .show()
        }
        list.addView(row)
    }

    private fun sliderRow(titleRes: Int, value: Float, onChange: (Float) -> Unit) {
        val row = newRow()
        fun label(v: Float) = getString(R.string.pref_speed_format, v)
        val column = textColumn(getString(titleRes), label(value))
        val summary = column.getChildAt(1) as TextView
        row.addView(column, weight())
        row.addView(
            Slider(this).apply {
                valueFrom = AppSettings.MIN_SPEED
                valueTo = AppSettings.MAX_SPEED
                stepSize = 0.25f
                this.value = value
                addOnChangeListener { _, v, fromUser ->
                    summary.text = label(v)
                    if (fromUser) onChange(v)
                }
            },
            LinearLayout.LayoutParams(dp(150f), ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        list.addView(row)
    }

    private fun actionRow(title: String, summary: String, onClick: () -> Unit) {
        val row = newRow()
        row.addView(textColumn(title, summary), weight())
        row.setOnClickListener { onClick() }
        list.addView(row)
    }

    private fun newRow(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        val horizontal = dp(20f)
        val vertical = dp(10f)
        setPadding(horizontal, vertical, horizontal, vertical)
        minimumHeight = dp(56f)
        isClickable = true
        isFocusable = true
        background = ContextCompat.getDrawable(this@SettingsActivity, resolveDrawable(android.R.attr.selectableItemBackground))
    }

    private fun weight() = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)

    /** 标题 + 说明。说明为空时只显示标题。 */
    private fun textColumn(title: String, summary: CharSequence): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        addView(
            TextView(this@SettingsActivity).apply {
                text = title
                setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyLarge)
            },
        )
        addView(
            TextView(this@SettingsActivity).apply {
                text = summary
                visibility = if (summary.isEmpty()) View.GONE else View.VISIBLE
                setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
                setTextColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurfaceVariant))
            },
        )
    }

    // ------------------------------------------------------------------ 设备名、最近连接

    private fun editDeviceName() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            setText(settings.deviceName)
            setSelection(text.length)
            hint = "Android"
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20f), dp(8f), dp(20f), 0)
            addView(input)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.pref_device_name)
            .setView(container)
            .setPositiveButton(getString(R.string.settings_save)) { _, _ ->
                settings.deviceName = input.text?.toString()?.trim().orEmpty()
                rebuild()
                changed()
            }
            .setNegativeButton(getString(R.string.common_cancel), null)
            .show()
        input.requestFocus()
    }

    private fun confirmClearRecent() {
        MaterialAlertDialogBuilder(this)
            .setMessage(R.string.settings_clear_confirm)
            .setPositiveButton(getString(R.string.settings_clear_ok)) { _, _ ->
                for (target in settings.recentTargets) settings.removeRecentTarget(target)
                toast(getString(R.string.pref_cleared))
            }
            .setNegativeButton(getString(R.string.common_cancel), null)
            .show()
    }

    // ------------------------------------------------------------------ 工具

    private fun dp(value: Float) = dpInt(value)

    private fun resolveDrawable(attr: Int): Int {
        val typed = TypedValue()
        theme.resolveAttribute(attr, typed, true)
        return typed.resourceId
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }
}
