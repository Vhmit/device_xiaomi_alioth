/*
 * Copyright (C) 2023-24 Paranoid Android
 *
 * SPDX-License-Identifier: Apache-2.0
 */

package co.aospa.dolby

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.util.Log

private const val TAG = "DolbyAtmos-Boot"
private const val RESTORE_ATTEMPTS = 3
private const val RESTORE_RETRY_DELAY_MS = 1_000L

class BootCompletedReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        Log.d(TAG, "Received intent: ${intent.action}")
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) {
            return
        }

        context.startService(Intent(context, DspVolumeService::class.java))

        Log.i(TAG, "Boot completed, starting dolby")
        val appContext = context.applicationContext
        val pendingResult = goAsync()
        val handler = Handler(appContext.mainLooper)

        fun restore(attempt: Int) {
            try {
                DolbyController.getInstance(appContext).onBootCompleted()
            } catch (e: RuntimeException) {
                Log.w(
                    TAG,
                    "Could not restore Dolby settings (attempt $attempt/$RESTORE_ATTEMPTS)",
                    e,
                )
                if (attempt < RESTORE_ATTEMPTS &&
                    handler.postDelayed({ restore(attempt + 1) }, RESTORE_RETRY_DELAY_MS)
                ) {
                    return
                }
            }
            pendingResult.finish()
        }

        restore(1)
    }
}
