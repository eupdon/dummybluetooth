package com.dummy.blueserver

import android.Manifest
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.core.content.ContextCompat

class MainActivity : Activity() {

    companion object {
        private const val REQUEST_REQUIRED_PERMISSIONS = 100
        private const val REQUEST_NOTIFICATION_PERMISSION = 101
        private const val REQUEST_DISCOVERABLE = 102
        private const val REQUEST_BATTERY_OPTIMIZATION = 103

        private const val PREFS_NAME = "hid_server"
        private const val KEY_LAST_HOST = "last_host"
        private const val KEY_DISCOVERABLE_REQUESTED = "discoverable_requested"
        private const val KEY_NOTIFICATION_ASKED = "notification_permission_asked"
        private const val KEY_BATTERY_OPTIMIZATION_ASKED = "battery_optimization_asked"

        private const val DISCOVERABLE_SECONDS = 300

        const val EXTRA_FORCE_DISCOVERABLE = "com.dummy.blueserver.EXTRA_FORCE_DISCOVERABLE"
    }

    private val prefs by lazy { getSharedPreferences(PREFS_NAME, MODE_PRIVATE) }
    private var forceDiscoverable = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        forceDiscoverable = intent.getBooleanExtra(EXTRA_FORCE_DISCOVERABLE, false)

        val missing = requiredPermissions().filterNot(::isGranted)
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), REQUEST_REQUIRED_PERMISSIONS)
            return
        }

        afterRequiredPermissions()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        when (requestCode) {
            REQUEST_REQUIRED_PERMISSIONS -> {
                val missingRequired = requiredPermissions().filterNot(::isGranted)
                if (missingRequired.isNotEmpty()) {
                    Toast.makeText(this, R.string.permission_denied, Toast.LENGTH_LONG).show()
                    finish()
                    return
                }
                afterRequiredPermissions()
            }
            REQUEST_NOTIFICATION_PERMISSION -> maybeRequestBatteryOptimization()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            REQUEST_BATTERY_OPTIMIZATION -> maybeRequestDiscoverable()
            REQUEST_DISCOVERABLE -> finish()
        }
    }

    private fun afterRequiredPermissions() {
        try {
            ContextCompat.startForegroundService(
                this,
                Intent(this, HidForegroundService::class.java)
            )
        } catch (e: Exception) {
            Log.e("MainActivity", "Failed to start HID service", e)
            Toast.makeText(this, R.string.service_start_failed, Toast.LENGTH_LONG).show()
        }
        maybeRequestNotificationPermission()
    }

    private fun maybeRequestNotificationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            maybeRequestBatteryOptimization()
            return
        }

        val permission = Manifest.permission.POST_NOTIFICATIONS
        if (isGranted(permission) || prefs.getBoolean(KEY_NOTIFICATION_ASKED, false)) {
            maybeRequestBatteryOptimization()
            return
        }

        prefs.edit().putBoolean(KEY_NOTIFICATION_ASKED, true).apply()
        requestPermissions(arrayOf(permission), REQUEST_NOTIFICATION_PERMISSION)
    }

    private fun maybeRequestBatteryOptimization() {
        val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        val exempt = powerManager.isIgnoringBatteryOptimizations(packageName)
        if (exempt || prefs.getBoolean(KEY_BATTERY_OPTIMIZATION_ASKED, false)) {
            maybeRequestDiscoverable()
            return
        }

        prefs.edit().putBoolean(KEY_BATTERY_OPTIMIZATION_ASKED, true).apply()
        Toast.makeText(this, R.string.battery_optimization_rationale, Toast.LENGTH_LONG).show()

        try {
            val intent = Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:$packageName")
            )
            startActivityForResult(intent, REQUEST_BATTERY_OPTIMIZATION)
        } catch (e: Exception) {
            maybeRequestDiscoverable()
        }
    }

    private fun maybeRequestDiscoverable() {
        val lastHost = prefs.getString(KEY_LAST_HOST, null)
        val alreadyRequested = prefs.getBoolean(KEY_DISCOVERABLE_REQUESTED, false)

        if (!forceDiscoverable && (lastHost != null || alreadyRequested)) {
            finish()
            return
        }

        val adapter = (getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        if (adapter == null || !adapter.isEnabled) {
            finish()
            return
        }

        if (!forceDiscoverable) {
            prefs.edit().putBoolean(KEY_DISCOVERABLE_REQUESTED, true).apply()
        }

        val intent = Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE).apply {
            putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, DISCOVERABLE_SECONDS)
        }

        try {
            startActivityForResult(intent, REQUEST_DISCOVERABLE)
        } catch (e: Exception) {
            finish()
        }
    }

    private fun requiredPermissions(): List<String> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            listOf(
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.BLUETOOTH_ADVERTISE
            )
        } else {
            emptyList()
        }
    }

    private fun isGranted(permission: String): Boolean {
        return ContextCompat.checkSelfPermission(this, permission) ==
            PackageManager.PERMISSION_GRANTED
    }
}
