/*
 * SPDX-License-Identifier: Apache-2.0
 */

package co.aospa.dolby

import android.media.audiofx.AudioEffect
import android.media.audiofx.DynamicsProcessing

internal class UsbDolbyProcessing {
    private val effect = DynamicsProcessing(
        0,
        0,
        DynamicsProcessing.Config.Builder(
            DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION,
            2,
            true, FREQUENCIES.size,
            true, 1,
            false, 0,
            true,
        ).build(),
    )
    private var applied: Settings? = null

    fun applyProfile(profile: Int, boostBass: Boolean, levelVolume: Boolean) {
        val settings = Settings(profile, boostBass, levelVolume)
        check(effect.hasControl()) { "USB dynamics processing is already in use" }
        if (applied == settings && effect.enabled) return

        val gains = when (profile) {
            0 -> floatArrayOf(2f, 0.5f, 0f, 0.75f, 1f, 0.75f) // Dynamic
            1 -> floatArrayOf(1.5f, 0.25f, 0.75f, 3f, 1.25f, 0f) // Movie
            2 -> floatArrayOf(3f, 1f, 0f, -0.5f, 1.5f, 2.5f) // Music
            else -> FloatArray(FREQUENCIES.size)
        }
        if (boostBass) {
            gains[0] += 3f
            gains[1] += 1f
        }
        val eq = DynamicsProcessing.Eq(true, true, FREQUENCIES.size)
        FREQUENCIES.forEachIndexed { index, frequency ->
            eq.setBand(index, DynamicsProcessing.EqBand(true, frequency, gains[index]))
        }
        effect.setPreEqAllChannelsTo(eq)

        val compressor = DynamicsProcessing.Mbc(true, levelVolume, 1)
        compressor.setBand(
            0,
            DynamicsProcessing.MbcBand(
                true, 20000f, 12f, 180f, 2f, -30f, 6f, -90f, 1f, 0f, 3f,
            ),
        )
        effect.setMbcAllChannelsTo(compressor)
        check(effect.setEnabled(true) == AudioEffect.SUCCESS) { "Could not enable USB dynamics processing" }
        applied = settings
    }

    fun release() {
        try {
            if (applied != null && effect.hasControl()) effect.setEnabled(false)
        } finally {
            effect.release()
        }
    }

    private data class Settings(val profile: Int, val boostBass: Boolean, val levelVolume: Boolean)

    private companion object {
        val FREQUENCIES = floatArrayOf(100f, 250f, 1000f, 2500f, 6000f, 18000f)
    }
}
