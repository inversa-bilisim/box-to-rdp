// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Inversa

package tr.inversa.boxtordp

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.storage.StorageManager
import android.os.storage.StorageVolume
import java.util.concurrent.Executor

/**
 * Tells the session when a stick is plugged in or pulled out while it is running.
 *
 * Two independent sources are used on purpose: the modern StorageVolumeCallback and the old
 * ACTION_MEDIA_* broadcasts. Which of them an operator-locked box actually delivers is one of the
 * questions this build is meant to answer, so both are logged with their origin.
 */
class StorageWatcher(private val context: Context, private val onChange: (String) -> Unit) {

    private val mainExecutor = Executor { it.run() }
    private var volumeCallback: Any? = null

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action?.removePrefix("android.intent.action.") ?: return
            onChange("broadcast $action ${intent.data?.path ?: ""}")
        }
    }

    fun start() {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_MEDIA_MOUNTED)
            addAction(Intent.ACTION_MEDIA_UNMOUNTED)
            addAction(Intent.ACTION_MEDIA_EJECT)
            addAction(Intent.ACTION_MEDIA_REMOVED)
            addAction(Intent.ACTION_MEDIA_BAD_REMOVAL)
            addDataScheme("file")
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            context.registerReceiver(receiver, filter)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val callback = object : StorageManager.StorageVolumeCallback() {
                override fun onStateChanged(volume: StorageVolume) {
                    onChange("volume callback ${volume.uuid ?: "?"} is now ${volume.state}")
                }
            }
            context.getSystemService(StorageManager::class.java)
                ?.registerStorageVolumeCallback(mainExecutor, callback)
            volumeCallback = callback
        }
    }

    fun stop() {
        try {
            context.unregisterReceiver(receiver)
        } catch (e: IllegalArgumentException) {
            // was never registered
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            (volumeCallback as? StorageManager.StorageVolumeCallback)?.let {
                context.getSystemService(StorageManager::class.java)
                    ?.unregisterStorageVolumeCallback(it)
            }
        }
        volumeCallback = null
    }
}
