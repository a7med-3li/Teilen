package com.teilen.app.ui.main

import android.app.AlertDialog
import android.graphics.Typeface
import android.view.HapticFeedbackConstants
import android.view.View
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Spinner
import android.widget.TextView
import com.teilen.app.R
import com.teilen.app.core.Server

/**
 * Controller for the TTL (Time-To-Live) segmented pill selector and custom expiration dialog.
 */
class TtlSelector(
    private val activity: MainActivity,
    private val spinner: Spinner,
    private val ttlPill10m: TextView,
    private val ttlPill30m: TextView,
    private val ttlPill1h: TextView,
    private val ttlPill4h: TextView,
    private val ttlPill24h: TextView,
    private val ttlPillCustom: TextView,
    private val onTtlChanged: (Long) -> Unit
) {
    private val ttls = listOf(600L, 1800L, 3600L, 14400L, 86400L)
    var selectedTtlSeconds: Long = 3600L
        private set

    fun setup() {
        spinner.adapter = ArrayAdapter(
            activity,
            android.R.layout.simple_spinner_dropdown_item,
            ttls.map { Server.label(it) }
        )

        ttlPill10m.setOnClickListener { selectTtl(600L, it) }
        ttlPill30m.setOnClickListener { selectTtl(1800L, it) }
        ttlPill1h.setOnClickListener { selectTtl(3600L, it) }
        ttlPill4h.setOnClickListener { selectTtl(14400L, it) }
        ttlPill24h.setOnClickListener { selectTtl(86400L, it) }
        ttlPillCustom.setOnClickListener { showCustomTtlDialog() }

        selectTtl(3600L, ttlPill1h)
    }

    fun selectTtl(seconds: Long, clickedView: View) {
        activity.performHaptic(clickedView, HapticFeedbackConstants.CLOCK_TICK)
        selectedTtlSeconds = seconds
        onTtlChanged(seconds)
        val pills = listOf(
            ttlPill10m to 600L,
            ttlPill30m to 1800L,
            ttlPill1h to 3600L,
            ttlPill4h to 14400L,
            ttlPill24h to 86400L
        )
        for ((pill, ttlVal) in pills) {
            val selected = ttlVal == seconds
            pill.setBackgroundResource(
                if (selected) R.drawable.bg_segmented_selected else android.R.color.transparent
            )
            pill.setTextColor(
                activity.getColor(if (selected) R.color.accent else R.color.pill_unselected_text)
            )
            pill.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
        }
        ttlPillCustom.setBackgroundResource(android.R.color.transparent)
        ttlPillCustom.setTextColor(activity.getColor(R.color.pill_unselected_text))
        ttlPillCustom.setTypeface(null, Typeface.NORMAL)
        ttlPillCustom.text = "Custom"
    }

    fun showCustomTtlDialog() {
        activity.performHaptic(ttlPillCustom, HapticFeedbackConstants.CLOCK_TICK)
        val input = EditText(activity).apply {
            hint = "Minutes (e.g. 90)"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setText("90")
        }
        val container = FrameLayout(activity).apply {
            setPadding(48, 24, 48, 12)
            addView(input)
        }
        AlertDialog.Builder(activity)
            .setTitle("Set Custom Expiration")
            .setMessage("Enter the item lifetime in minutes (e.g. 90 for 1.5 hours):")
            .setView(container)
            .setPositiveButton("Set") { _, _ ->
                val minutes = input.text.toString().toLongOrNull() ?: 90L
                val ttlSec = (minutes * 60L).coerceIn(60L, 30L * 86400L)
                selectCustomTtl(ttlSec)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .create().apply { setCanceledOnTouchOutside(true) }
            .show()
    }

    private fun selectCustomTtl(seconds: Long) {
        selectedTtlSeconds = seconds
        onTtlChanged(seconds)
        val pills = listOf(ttlPill10m, ttlPill30m, ttlPill1h, ttlPill4h, ttlPill24h)
        for (pill in pills) {
            pill.setBackgroundResource(android.R.color.transparent)
            pill.setTextColor(activity.getColor(R.color.pill_unselected_text))
            pill.setTypeface(null, Typeface.NORMAL)
        }
        ttlPillCustom.setBackgroundResource(R.drawable.bg_segmented_selected)
        ttlPillCustom.setTextColor(activity.getColor(R.color.accent))
        ttlPillCustom.setTypeface(null, Typeface.BOLD)
        val mins = seconds / 60
        ttlPillCustom.text = when {
            mins < 60 -> "${mins}m"
            mins < 1440 -> "${mins / 60}h"
            else -> "${mins / 1440}d"
        }
    }
}
