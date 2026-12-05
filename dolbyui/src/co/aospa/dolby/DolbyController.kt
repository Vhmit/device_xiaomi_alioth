/*
 * Copyright (C) 2023-24 Paranoid Android
 *
 * SPDX-License-Identifier: Apache-2.0
 */

package co.aospa.dolby

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioManager.AudioPlaybackCallback
import android.media.AudioPlaybackConfiguration
import android.os.Handler
import android.util.Log
import androidx.preference.PreferenceManager
import co.aospa.dolby.DolbyConstants.Companion.dlog
import co.aospa.dolby.DolbyConstants.DsParam

internal class DolbyController private constructor(private val context: Context) {
    private var usingSoftwareEffect = false
    private var dolbyEffect = createEffect(usingSoftwareEffect)
    private var usbProcessing: UsbDolbyProcessing? = null
    private val audioManager = context.getSystemService(AudioManager::class.java)!!
    private val handler = Handler(context.mainLooper)
    private val stereoWideningSupported =
        context.getResources().getBoolean(R.bool.dolby_stereo_widening_supported)

    // Restore current profile on every media session
    private val playbackCallback =
        object : AudioPlaybackCallback() {
            override fun onPlaybackConfigChanged(configs: List<AudioPlaybackConfiguration>) {
                val isPlaying =
                    configs.any {
                        it.playerState == AudioPlaybackConfiguration.PLAYER_STATE_STARTED
                    }
                dlog(TAG, "onPlaybackConfigChanged: isPlaying=$isPlaying")
                if (isPlaying) updateMediaRoute()
            }
        }

    private val mediaRouteListener =
        AudioManager.OnDevicesForAttributesChangedListener { _, _ -> updateMediaRoute() }

    private var registerCallbacks = false
        set(value) {
            if (field == value) return
            field = value
            dlog(TAG, "setRegisterCallbacks($value)")
            if (value) {
                audioManager.registerAudioPlaybackCallback(playbackCallback, handler)
                audioManager.addOnDevicesForAttributesChangedListener(
                    MEDIA_ATTRIBUTES,
                    context.mainExecutor,
                    mediaRouteListener,
                )
            } else {
                audioManager.unregisterAudioPlaybackCallback(playbackCallback)
                audioManager.removeOnDevicesForAttributesChangedListener(mediaRouteListener)
            }
        }

    var dsOn: Boolean
        get() = readEffect { dsOn }.also { dlog(TAG, "getDsOn: $it") }
        @Synchronized
        set(value) {
            dlog(TAG, "setDsOn: $value")
            selectEffectForMediaRoute()
            checkEffect()
            dolbyEffect.dsOn = value
            registerCallbacks = value
            if (value) setCurrentProfile() else releaseUsbProcessing()
        }

    var profile: Int
        get() = readEffect { profile }.also { dlog(TAG, "getProfile: $it") }
        @Synchronized
        set(value) {
            dlog(TAG, "setProfile: $value")
            checkEffect()
            dolbyEffect.profile = value
            updateUsbProcessing()
        }

    init {
        dlog(TAG, "initialized")
    }

    @Synchronized
    fun onBootCompleted() {
        dlog(TAG, "onBootCompleted")

        // Restore our main settings
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val enabled = prefs.getBoolean(DolbyConstants.PREF_ENABLE, false)
        selectEffectForMediaRoute()
        checkEffect()
        dolbyEffect.dsOn = enabled

        context.resources
            .getStringArray(R.array.dolby_profile_values)
            .map { it.toInt() }
            .forEach { profile ->
                // Reset dolby first to prevent it from loading bad settings
                dolbyEffect.resetProfileSpecificSettings(profile)
                // Now restore our profile-specific settings
                restoreSettings(profile)
            }

        // Finally restore the current profile.
        setCurrentProfile()
        registerCallbacks = enabled
    }

    private fun restoreSettings(profile: Int) {
        dlog(TAG, "restoreSettings(profile=$profile)")
        val prefs = context.getSharedPreferences("profile_$profile", Context.MODE_PRIVATE)
        setPreset(prefs.getString(DolbyConstants.PREF_PRESET, getPreset(profile))!!, profile)
        setIeqPreset(
            prefs.getString(DolbyConstants.PREF_IEQ, getIeqPreset(profile).toString())!!.toInt(),
            profile,
        )
        setHeadphoneVirtEnabled(
            prefs.getBoolean(DolbyConstants.PREF_HP_VIRTUALIZER, getHeadphoneVirtEnabled(profile)),
            profile,
        )
        setSpeakerVirtEnabled(
            prefs.getBoolean(DolbyConstants.PREF_SPK_VIRTUALIZER, getSpeakerVirtEnabled(profile)),
            profile,
        )
        getSavedStereoWideningLevel(profile)?.let {
            setStereoWideningAmount(it.toInt(), profile)
        }
        setDialogueEnhancerAmount(
            prefs
                .getString(
                    DolbyConstants.PREF_DIALOGUE,
                    getDialogueEnhancerAmount(profile).toString(),
                )!!
                .toInt(),
            profile,
        )
        setBassEnhancerEnabled(
            prefs.getBoolean(DolbyConstants.PREF_BASS, getBassEnhancerEnabled(profile)),
            profile,
        )
        setVolumeLevelerEnabled(
            prefs.getBoolean(DolbyConstants.PREF_VOLUME, getVolumeLevelerEnabled(profile)),
            profile,
        )
    }

    private fun createEffect(software: Boolean) =
        DolbyAudioEffect(EFFECT_PRIORITY, audioSession = 0, software = software)

    private fun isUsbMediaRoute(): Boolean =
        audioManager.getDevicesForAttributes(MEDIA_ATTRIBUTES).any {
            it.type == AudioDeviceInfo.TYPE_USB_DEVICE ||
                it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_USB_ACCESSORY
        }

    private fun selectEffectForMediaRoute(): Boolean {
        // USB playback uses usbv2 and does not pass through the Qualcomm DSP.
        val useSoftware = isUsbMediaRoute()
        if (!useSoftware) releaseUsbProcessing()
        if (useSoftware == usingSoftwareEffect) return false

        val replacement = try {
            createEffect(useSoftware)
        } catch (e: RuntimeException) {
            Log.w(TAG, "Could not switch Dolby effect for the media route", e)
            return false
        }
        if (!replacement.hasControl()) {
            replacement.release()
            return false
        }
        dolbyEffect.release()
        dolbyEffect = replacement
        usingSoftwareEffect = useSoftware
        Log.i(TAG, if (useSoftware) "Using software DAP for USB media" else "Using hardware DAP")
        return true
    }

    @Synchronized
    private fun updateMediaRoute() {
        if (!registerCallbacks) return
        if (selectEffectForMediaRoute()) dolbyEffect.dsOn = true
        setCurrentProfile()
    }

    private fun updateUsbProcessing() {
        if (!usingSoftwareEffect || !isUsbMediaRoute()) {
            releaseUsbProcessing()
            return
        }

        // The software DAP accepts these settings on USB but can return unchanged audio.
        try {
            if (!dolbyEffect.dsOn) {
                releaseUsbProcessing()
                return
            }
            val profile = dolbyEffect.profile
            val processing = usbProcessing ?: UsbDolbyProcessing().also { usbProcessing = it }
            processing.applyProfile(
                profile,
                dolbyEffect.getDapParameterBool(DsParam.BASS_ENHANCER_ENABLE, profile),
                dolbyEffect.getDapParameterBool(DsParam.VOLUME_LEVELER_ENABLE, profile),
            )
        } catch (e: RuntimeException) {
            releaseUsbProcessing()
            Log.w(TAG, "Could not apply USB audio profile", e)
        }
    }

    private fun releaseUsbProcessing() {
        val processing = usbProcessing ?: return
        usbProcessing = null
        processing.release()
    }

    // The route listener can replace the effect while the settings provider is reading it.
    private inline fun <T> readEffect(read: DolbyAudioEffect.() -> T): T =
        synchronized(this) { dolbyEffect.read() }

    private fun checkEffect() {
        if (!dolbyEffect.hasControl()) {
            Log.w(TAG, "lost control, recreating effect")
            dolbyEffect.release()
            dolbyEffect = createEffect(usingSoftwareEffect)
        }
    }

    private fun setCurrentProfile() {
        dlog(TAG, "setCurrentProfile")
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        profile = prefs.getString(DolbyConstants.PREF_PROFILE, "0" /*dynamic*/)!!.toInt()
    }

    @Synchronized
    fun setDsOnAndPersist(dsOn: Boolean) {
        this.dsOn = dsOn
        PreferenceManager.getDefaultSharedPreferences(context)
            .edit()
            .putBoolean(DolbyConstants.PREF_ENABLE, dsOn)
            .apply()
    }

    fun getProfileName(): String? {
        val profile = this.profile.toString()
        val profiles = context.resources.getStringArray(R.array.dolby_profile_values)
        val profileIndex = profiles.indexOf(profile)
        dlog(TAG, "getProfileName: profile=$profile index=$profileIndex")
        return if (profileIndex == -1) null
        else context.resources.getStringArray(R.array.dolby_profile_entries)[profileIndex]
    }

    @Synchronized
    fun resetProfileSpecificSettings() {
        dlog(TAG, "resetProfileSpecificSettings")
        checkEffect()
        dolbyEffect.resetProfileSpecificSettings()
        context.deleteSharedPreferences("profile_$profile")
        updateUsbProcessing()
    }

    fun getPreset(profile: Int = this.profile): String {
        val gains = readEffect { getDapParameter(DsParam.GEQ_BAND_GAINS, profile) }
        return gains.joinToString(separator = ",").also { dlog(TAG, "getPreset: $it") }
    }

    @Synchronized
    fun setPreset(value: String, profile: Int = this.profile) {
        dlog(TAG, "setPreset: $value")
        checkEffect()
        val gains = value.split(",").map { it.toInt() }.toIntArray()
        dolbyEffect.setDapParameter(DsParam.GEQ_BAND_GAINS, gains, profile)
    }

    fun getPresetName(): String {
        val presets = context.resources.getStringArray(R.array.dolby_preset_values)
        val presetIndex = presets.indexOf(getPreset())
        return if (presetIndex == -1) {
            "Custom"
        } else {
            context.resources.getStringArray(R.array.dolby_preset_entries)[presetIndex]
        }
    }

    fun getHeadphoneVirtEnabled(profile: Int = this.profile) =
        readEffect { getDapParameterBool(DsParam.HEADPHONE_VIRTUALIZER, profile) }.also {
            dlog(TAG, "getHeadphoneVirtEnabled: $it")
        }

    @Synchronized
    fun setHeadphoneVirtEnabled(value: Boolean, profile: Int = this.profile) {
        dlog(TAG, "setHeadphoneVirtEnabled: $value")
        checkEffect()
        dolbyEffect.setDapParameter(DsParam.HEADPHONE_VIRTUALIZER, value, profile)
    }

    fun getSpeakerVirtEnabled(profile: Int = this.profile) =
        readEffect { getDapParameterBool(DsParam.SPEAKER_VIRTUALIZER, profile) }.also {
            dlog(TAG, "getSpeakerVirtEnabled: $it")
        }

    @Synchronized
    fun setSpeakerVirtEnabled(value: Boolean, profile: Int = this.profile) {
        dlog(TAG, "setSpeakerVirtEnabled: $value")
        checkEffect()
        dolbyEffect.setDapParameter(DsParam.SPEAKER_VIRTUALIZER, value, profile)
    }

    fun getBassEnhancerEnabled(profile: Int = this.profile) =
        readEffect { getDapParameterBool(DsParam.BASS_ENHANCER_ENABLE, profile) }.also {
            dlog(TAG, "getBassEnhancerEnabled: $it")
        }

    @Synchronized
    fun setBassEnhancerEnabled(value: Boolean, profile: Int = this.profile) {
        dlog(TAG, "setBassEnhancerEnabled: $value")
        checkEffect()
        dolbyEffect.setDapParameter(DsParam.BASS_ENHANCER_ENABLE, value, profile)
        if (usingSoftwareEffect && profile == dolbyEffect.profile) updateUsbProcessing()
    }

    fun getVolumeLevelerEnabled(profile: Int = this.profile) =
        readEffect { getDapParameterBool(DsParam.VOLUME_LEVELER_ENABLE, profile) }.also {
            dlog(TAG, "getVolumeLevelerEnabled: $it")
        }

    @Synchronized
    fun setVolumeLevelerEnabled(value: Boolean, profile: Int = this.profile) {
        dlog(TAG, "setVolumeLevelerEnabled: $value")
        checkEffect()
        dolbyEffect.setDapParameter(DsParam.VOLUME_LEVELER_ENABLE, value, profile)
        if (usingSoftwareEffect && profile == dolbyEffect.profile) updateUsbProcessing()
    }

    fun getStereoWideningAmount(profile: Int = this.profile) =
        if (!stereoWideningSupported) {
            0
        } else {
            readEffect { getDapParameterInt(DsParam.STEREO_WIDENING_AMOUNT, profile) }.also {
                dlog(TAG, "getStereoWideningAmount: $it")
            }
        }

    fun getSavedStereoWideningLevel(profile: Int): String? {
        if (!stereoWideningSupported) return null
        val prefs = context.getSharedPreferences("profile_$profile", Context.MODE_PRIVATE)
        val level = prefs.getString(DolbyConstants.PREF_STEREO, null)
        return level?.takeIf { it in context.resources.getStringArray(R.array.dolby_stereo_values) }
    }

    fun setStereoWideningLevel(level: String) {
        val profile = this.profile
        setStereoWideningAmount(level.toInt(), profile)
        context.getSharedPreferences("profile_$profile", Context.MODE_PRIVATE)
            .edit()
            .putString(DolbyConstants.PREF_STEREO, level)
            .apply()
    }

    @Synchronized
    private fun setStereoWideningAmount(value: Int, profile: Int) {
        if (!stereoWideningSupported) return
        dlog(TAG, "setStereoWideningAmount: $value")
        checkEffect()
        dolbyEffect.setDapParameter(DsParam.STEREO_WIDENING_AMOUNT, value, profile)
    }

    fun getDialogueEnhancerAmount(profile: Int = this.profile): Int = readEffect {
        val enabled = getDapParameterBool(DsParam.DIALOGUE_ENHANCER_ENABLE, profile)
        val amount =
            if (enabled) {
                getDapParameterInt(DsParam.DIALOGUE_ENHANCER_AMOUNT, profile)
            } else 0
        dlog(TAG, "getDialogueEnhancerAmount: enabled=$enabled amount=$amount")
        amount
    }

    @Synchronized
    fun setDialogueEnhancerAmount(value: Int, profile: Int = this.profile) {
        dlog(TAG, "setDialogueEnhancerAmount: $value")
        checkEffect()
        dolbyEffect.setDapParameter(DsParam.DIALOGUE_ENHANCER_ENABLE, (value > 0), profile)
        dolbyEffect.setDapParameter(DsParam.DIALOGUE_ENHANCER_AMOUNT, value, profile)
    }

    fun getSavedDialogueEnhancerAmount(profile: Int): String? {
        val prefs = context.getSharedPreferences("profile_$profile", Context.MODE_PRIVATE)
        val amount = prefs.getString(DolbyConstants.PREF_DIALOGUE, null)
        return amount?.takeIf { it in context.resources.getStringArray(R.array.dolby_dialogue_values) }
    }

    fun getIeqPreset(profile: Int = this.profile) =
        readEffect { getDapParameterInt(DsParam.IEQ_PRESET, profile) }.also {
            dlog(TAG, "getIeqPreset: $it")
        }

    @Synchronized
    fun setIeqPreset(value: Int, profile: Int = this.profile) {
        dlog(TAG, "setIeqPreset: $value")
        checkEffect()
        dolbyEffect.setDapParameter(DsParam.IEQ_PRESET, value, profile)
    }

    companion object {
        private const val TAG = "DolbyController"
        private const val EFFECT_PRIORITY = 100
        private val MEDIA_ATTRIBUTES =
            AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build()

        @Volatile private var instance: DolbyController? = null

        fun getInstance(context: Context) =
            instance
                ?: synchronized(this) {
                    instance ?: DolbyController(context).also { instance = it }
                }
    }
}
