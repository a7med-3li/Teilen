package com.teilen.app.ui.main

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.view.HapticFeedbackConstants
import android.view.View
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.teilen.app.R
import com.teilen.app.core.Server
import com.teilen.app.service.ClipboardWatchService

/**
 * Controller for the 3-step first-launch onboarding walkthrough.
 */
class OnboardingWizard(private val activity: MainActivity) {

    private var currentOnboardingSlide = 1

    fun checkFirstLaunch() {
        val prefs = activity.getSharedPreferences("teilen", Context.MODE_PRIVATE)
        val completed = prefs.getBoolean("has_completed_onboarding", false)
        if (!completed) {
            show(isReplay = false)
        }
    }

    fun show(isReplay: Boolean = false) {
        val overlay = activity.findViewById<View>(R.id.onboarding_overlay) ?: return
        overlay.visibility = View.VISIBLE
        overlay.alpha = 0f
        overlay.animate().alpha(1f).setDuration(250).start()

        val btnBack = overlay.findViewById<View>(R.id.onboarding_btn_back)
        val btnSkip = overlay.findViewById<View>(R.id.onboarding_btn_skip)
        val btnNext = overlay.findViewById<View>(R.id.onboarding_btn_next)
        val btnEnter = overlay.findViewById<View>(R.id.onboarding_btn_enter)

        val dot1 = overlay.findViewById<View>(R.id.onboarding_dot_1)
        val dot2 = overlay.findViewById<View>(R.id.onboarding_dot_2)
        val dot3 = overlay.findViewById<View>(R.id.onboarding_dot_3)

        val slide1 = overlay.findViewById<View>(R.id.onboarding_slide_1)
        val slide2 = overlay.findViewById<View>(R.id.onboarding_slide_2)
        val slide3 = overlay.findViewById<View>(R.id.onboarding_slide_3)

        // Slide 2 controls
        val txtWebUrl = overlay.findViewById<TextView>(R.id.onboarding_web_url)
        val btnCopyUrl = overlay.findViewById<View>(R.id.onboarding_btn_copy_url)
        val btnEnterCode = overlay.findViewById<View>(R.id.onboarding_btn_enter_code)
        val btnShareLink = overlay.findViewById<View>(R.id.onboarding_btn_share_link)

        txtWebUrl?.text = Server.get(activity)

        btnCopyUrl?.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            val cm = activity.getSystemService(ClipboardManager::class.java)
            cm?.setPrimaryClip(ClipData.newPlainText("Teilen Web URL", Server.get(activity)))
            Toast.makeText(activity, "Web URL copied to clipboard", Toast.LENGTH_SHORT).show()
        }

        btnEnterCode?.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            activity.promptManualPairCode()
        }

        btnShareLink?.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, Server.get(activity))
            }
            activity.startActivity(Intent.createChooser(shareIntent, activity.getString(R.string.btn_share_link)))
        }

        // Slide 3 controls
        val switchClip = overlay.findViewById<Switch>(R.id.onboarding_switch_clipboard)
        switchClip?.isChecked = ClipboardWatchService.isWatching(activity)
        switchClip?.setOnCheckedChangeListener { _, isChecked ->
            if (isChecked) {
                if (activity.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                    activity.requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), MainActivity.REQ_NOTIFICATIONS)
                } else {
                    activity.setWatching(true)
                    ClipboardWatchService.start(activity)
                }
            } else {
                activity.setWatching(false)
                ClipboardWatchService.stop(activity)
            }
        }

        fun updateSlideUI(slide: Int) {
            currentOnboardingSlide = slide
            slide1?.visibility = if (slide == 1) View.VISIBLE else View.GONE
            slide2?.visibility = if (slide == 2) View.VISIBLE else View.GONE
            slide3?.visibility = if (slide == 3) View.VISIBLE else View.GONE

            btnBack?.visibility = if (slide > 1) View.VISIBLE else View.INVISIBLE

            if (slide == 3) {
                btnNext?.visibility = View.GONE
                btnEnter?.visibility = View.VISIBLE
            } else {
                btnNext?.visibility = View.VISIBLE
                btnEnter?.visibility = View.GONE
            }

            fun styleDot(dot: View?, active: Boolean) {
                dot ?: return
                val params = dot.layoutParams
                params.width = if (active) (24 * activity.resources.displayMetrics.density).toInt() else (8 * activity.resources.displayMetrics.density).toInt()
                dot.layoutParams = params
                dot.setBackgroundResource(if (active) R.drawable.bg_segmented_selected else R.drawable.bg_button_outline)
            }
            styleDot(dot1, slide == 1)
            styleDot(dot2, slide == 2)
            styleDot(dot3, slide == 3)
        }

        fun completeOnboarding() {
            activity.getSharedPreferences("teilen", Context.MODE_PRIVATE).edit()
                .putBoolean("has_completed_onboarding", true)
                .apply()
            overlay.animate().alpha(0f).setDuration(250).withEndAction {
                overlay.visibility = View.GONE
                activity.selectTab(MainActivity.Tab.SEND)
            }.start()
        }

        btnBack?.setOnClickListener {
            if (currentOnboardingSlide > 1) {
                updateSlideUI(currentOnboardingSlide - 1)
            }
        }

        btnNext?.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            if (currentOnboardingSlide < 3) {
                updateSlideUI(currentOnboardingSlide + 1)
            }
        }

        btnEnter?.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
            completeOnboarding()
        }

        btnSkip?.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            completeOnboarding()
        }

        updateSlideUI(1)
    }
}
