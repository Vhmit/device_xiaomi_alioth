/*
 * Copyright (C) 2024-2025 The LineageOS Project
 *
 * SPDX-License-Identifier: Apache-2.0
 */

package co.aospa.dolby

import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.os.IBinder

class DspVolumeService : Service() {
    private lateinit var audioManager: AudioManager

    private val volumeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.getIntExtra(AudioManager.EXTRA_VOLUME_STREAM_TYPE, -1) !=
                AudioManager.STREAM_MUSIC
            ) return

            val volume = intent.getIntExtra(AudioManager.EXTRA_VOLUME_STREAM_VALUE, -1)
            if (volume >= 0) sendVolumeToDsp(volume)
        }
    }

    override fun onCreate() {
        super.onCreate()
        audioManager = getSystemService(AudioManager::class.java)!!
        registerReceiver(
            volumeReceiver,
            IntentFilter(AudioManager.VOLUME_CHANGED_ACTION),
            Context.RECEIVER_NOT_EXPORTED,
        )
        sendVolumeToDsp(audioManager.getStreamVolume(AudioManager.STREAM_MUSIC))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        unregisterReceiver(volumeReceiver)
        super.onDestroy()
    }

    private fun sendVolumeToDsp(volume: Int) {
        audioManager.setParameters("volume_change=$volume;flags=8")
    }
}
