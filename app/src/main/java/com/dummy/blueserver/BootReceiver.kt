package com.dummy.blueserver

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat

class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) {
            return
        }

        ChargingJobService.schedule(context)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            Log.w("BootReceiver", "BLUETOOTH_CONNECT not granted; skipping service start")
            return
        }

        try {
            ContextCompat.startForegroundService(
                context,
                Intent(context, HidForegroundService::class.java)
            )
        } catch (e: Exception) {
            Log.e("BootReceiver", "Failed to start HID service", e)
        }
    }
}
