/*
 * SPDX-FileCopyrightText: 2026 kingD2N
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lunaris.dolby.service

import android.content.Context
import android.content.SharedPreferences
import android.hardware.display.DisplayManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.os.Handler
import android.util.Log
import android.view.Display
import java.util.concurrent.Executor
import java.util.function.Consumer
import org.lunaris.dolby.DolbyConstants
import org.lunaris.dolby.R
import org.lunaris.dolby.data.DolbyRepository
import org.lunaris.dolby.utils.ToastHelper

/**
 * Pindah ke profil Video saat video HDR / Dolby Vision diputar, lalu kembali
 * ke profil sebelumnya setelah video selesai.
 *
 * Video HDR dikenali dari rasio HDR/SDR layar (naik di atas 1 saat ada
 * lapisan HDR di layar) ditambah pemutaran media yang sedang aktif, supaya
 * foto HDR atau video tanpa suara tidak ikut memicu.
 */
class HdrVideoProfileController(
    private val context: Context,
    private val repository: DolbyRepository,
    private val handler: Handler
) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences("dolby_prefs", Context.MODE_PRIVATE)
    private val audioManager: AudioManager? = context.getSystemService(AudioManager::class.java)
    private val display: Display? = context.getSystemService(DisplayManager::class.java)
        ?.getDisplay(Display.DEFAULT_DISPLAY)
    private val executor = Executor { handler.post(it) }

    private var started = false
    private var hdrVisible = false
    private var mediaActive = false

    private val hdrListener = Consumer<Display> { d -> onHdrRatioChanged(d.hdrSdrRatio) }

    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == DolbyConstants.PREF_HDR_AUTO_PROFILE || key == DolbyConstants.PREF_ENABLE) {
            scheduleEvaluate(0L)
        }
    }

    private val evaluateRunnable = Runnable { evaluate() }

    private val isFeatureEnabled: Boolean
        get() = prefs.getBoolean(DolbyConstants.PREF_HDR_AUTO_PROFILE, true)

    private val isDolbyEnabled: Boolean
        get() = prefs.getBoolean(DolbyConstants.PREF_ENABLE, false)

    private val isSwitched: Boolean
        get() = prefs.getInt(DolbyConstants.PREF_HDR_SAVED_PROFILE, -1) >= 0

    fun start() {
        if (started) return
        val d = display
        if (d == null || !d.isHdrSdrRatioAvailable) {
            Log.w(TAG, "HDR/SDR ratio not available on this display, HDR auto profile disabled")
            // Profil bisa tertinggal di Video kalau layanan mati saat video HDR diputar.
            restoreProfile()
            return
        }
        started = true
        d.registerHdrSdrRatioChangedListener(executor, hdrListener)
        prefs.registerOnSharedPreferenceChangeListener(prefListener)
        hdrVisible = d.hdrSdrRatio > HDR_RATIO_THRESHOLD
        mediaActive = isMediaPlaying(audioManager?.activePlaybackConfigurations)
        Log.d(TAG, "Started (hdr=$hdrVisible, media=$mediaActive)")
        scheduleEvaluate(0L)
    }

    fun stop() {
        if (!started) return
        started = false
        handler.removeCallbacks(evaluateRunnable)
        try {
            display?.unregisterHdrSdrRatioChangedListener(hdrListener)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to unregister HDR listener", e)
        }
        prefs.unregisterOnSharedPreferenceChangeListener(prefListener)
    }

    fun onPlaybackChanged(configs: List<AudioPlaybackConfiguration>?) {
        if (!started) return
        val active = isMediaPlaying(configs)
        if (active != mediaActive) {
            mediaActive = active
            DolbyConstants.dlog(TAG, "Media playback active: $active")
            scheduleEvaluate()
        }
    }

    private fun onHdrRatioChanged(ratio: Float) {
        val visible = ratio > HDR_RATIO_THRESHOLD
        if (visible != hdrVisible) {
            hdrVisible = visible
            DolbyConstants.dlog(TAG, "HDR on screen: $visible (ratio=$ratio)")
            scheduleEvaluate()
        }
    }

    private fun wantsVideoProfile(): Boolean =
        isFeatureEnabled && isDolbyEnabled && hdrVisible && mediaActive

    /** Masuk ke profil Video sedikit ditunda, keluar lebih lama, supaya kedipan singkat diabaikan. */
    private fun scheduleEvaluate(delay: Long = if (wantsVideoProfile()) ENTER_DELAY_MS else EXIT_DELAY_MS) {
        handler.removeCallbacks(evaluateRunnable)
        handler.postDelayed(evaluateRunnable, delay)
    }

    private fun evaluate() {
        val want = started && wantsVideoProfile()
        if (want && !isSwitched) {
            switchToVideoProfile()
        } else if (!want && isSwitched) {
            restoreProfile()
        }
    }

    private fun currentProfile(): Int =
        prefs.getString(DolbyConstants.PREF_PROFILE, "0")?.toIntOrNull() ?: 0

    private fun switchToVideoProfile() {
        val current = currentProfile()
        prefs.edit().putInt(DolbyConstants.PREF_HDR_SAVED_PROFILE, current).apply()
        if (current == VIDEO_PROFILE) {
            DolbyConstants.dlog(TAG, "HDR video started, already on Video profile")
            return
        }
        Log.d(TAG, "HDR video started, switching profile $current -> $VIDEO_PROFILE")
        repository.setCurrentProfile(VIDEO_PROFILE)
        showToast(context.getString(R.string.dolby_hdr_auto_toast_on, profileName(VIDEO_PROFILE)))
    }

    private fun restoreProfile() {
        val saved = prefs.getInt(DolbyConstants.PREF_HDR_SAVED_PROFILE, -1)
        if (saved < 0) return
        prefs.edit().remove(DolbyConstants.PREF_HDR_SAVED_PROFILE).apply()
        val current = currentProfile()
        // Kalau pengguna mengganti profil sendiri selama video, pilihan itu dipertahankan.
        if (saved == VIDEO_PROFILE || current != VIDEO_PROFILE) {
            DolbyConstants.dlog(TAG, "HDR video ended, keeping profile $current")
            return
        }
        Log.d(TAG, "HDR video ended, restoring profile $saved")
        repository.setCurrentProfile(saved)
        showToast(context.getString(R.string.dolby_hdr_auto_toast_off, profileName(saved)))
    }

    private fun isMediaPlaying(configs: List<AudioPlaybackConfiguration>?): Boolean =
        configs?.any {
            it.isActive && it.audioAttributes.usage == AudioAttributes.USAGE_MEDIA
        } == true

    private fun profileName(profile: Int): String {
        val names = context.resources.getStringArray(R.array.dolby_profile_entries)
        val values = context.resources.getStringArray(R.array.dolby_profile_values)
        val index = values.indexOfFirst { it.toIntOrNull() == profile }
        return if (index >= 0) names[index] else profile.toString()
    }

    private fun showToast(message: String) {
        if (prefs.getBoolean(PREF_SHOW_TOASTS, true)) {
            ToastHelper.showToast(context, message)
        }
    }

    companion object {
        private const val TAG = "HdrVideoProfile"
        private const val VIDEO_PROFILE = 1
        private const val HDR_RATIO_THRESHOLD = 1.01f
        private const val ENTER_DELAY_MS = 1500L
        private const val EXIT_DELAY_MS = 5000L
        private const val PREF_SHOW_TOASTS = "app_profile_show_toasts"
    }
}
