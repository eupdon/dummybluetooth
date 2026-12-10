package com.dummy.blueserver

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHidDevice
import android.bluetooth.BluetoothHidDeviceAppSdpSettings
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import java.util.concurrent.Executors

class HidForegroundService : Service() {

    private companion object {
        const val TAG = "HidForegroundService"
        const val CHANNEL_ID = "hid_server"
        const val NOTIFICATION_ID = 1001
        const val PREFS_NAME = "hid_server"
        const val KEY_LAST_HOST = "last_host"
        const val MAX_REGISTER_RETRIES = 5
        const val REGISTER_RETRY_DELAY_MS = 1000L
    }

    private val worker = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var prefs: SharedPreferences

    private var hidDevice: BluetoothHidDevice? = null
    private var host: BluetoothDevice? = null
    private var registerAttempts = 0
    private var registrationPending = false

    private val adapter: BluetoothAdapter?
        get() = (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter

    private val bluetoothStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)) {
                BluetoothAdapter.STATE_ON -> connectProfile()
                BluetoothAdapter.STATE_OFF -> {
                    unregisterHid()
                    closeProfile()
                    host = null
                    updateNotification()
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        createNotificationChannel()

        if (!hasConnectPermission()) {
            Log.e(TAG, "BLUETOOTH_CONNECT is not granted; stopping")
            stopSelf()
            return
        }

        startForegroundCompat()
        registerBluetoothStateReceiver()
        connectProfile()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        try {
            unregisterReceiver(bluetoothStateReceiver)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "Bluetooth state receiver was not registered", e)
        }
        unregisterHid()
        closeProfile()
        worker.shutdown()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun connectProfile() {
        val adapter = adapter ?: return
        if (!adapter.isEnabled) {
            Log.d(TAG, "Bluetooth is off; waiting")
            return
        }
        if (hidDevice != null) return
        try {
            adapter.getProfileProxy(this, profileListener, BluetoothProfile.HID_DEVICE)
        } catch (e: SecurityException) {
            Log.e(TAG, "Missing permission for getProfileProxy", e)
        }
    }

    private fun closeProfile() {
        val adapter = adapter ?: return
        val device = hidDevice ?: return
        try {
            adapter.closeProfileProxy(BluetoothProfile.HID_DEVICE, device)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to close HID profile proxy", e)
        }
        hidDevice = null
    }

    private val profileListener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
            if (profile != BluetoothProfile.HID_DEVICE) return
            hidDevice = proxy as BluetoothHidDevice
            registerAppWithRetry()
        }

        override fun onServiceDisconnected(profile: Int) {
            if (profile != BluetoothProfile.HID_DEVICE) return
            hidDevice = null
            host = null
            updateNotification()
        }
    }

    private fun registerAppWithRetry() {
        if (registrationPending) return
        val device = hidDevice ?: return
        if (registerAttempts >= MAX_REGISTER_RETRIES) return
        registerAttempts += 1

        val sdp = BluetoothHidDeviceAppSdpSettings(
            "Android HID Server",
            "Android Bluetooth keyboard",
            "Dummy",
            BluetoothHidDevice.SUBCLASS1_KEYBOARD,
            HidConstants.REPORT_DESCRIPTOR
        )

        val sent = try {
            device.registerApp(sdp, null, null, worker, hidCallback)
        } catch (e: SecurityException) {
            Log.e(TAG, "Missing permission for registerApp", e)
            false
        }

        if (sent) {
            registrationPending = true
        } else {
            mainHandler.postDelayed({ registerAppWithRetry() }, REGISTER_RETRY_DELAY_MS)
        }
    }

    private val hidCallback = object : BluetoothHidDevice.Callback() {
        override fun onAppStatusChanged(pluggedDevice: BluetoothDevice?, registered: Boolean) {
            Log.d(TAG, "onAppStatusChanged registered=$registered, device=$pluggedDevice")
            registrationPending = false

            if (registered) {
                registerAttempts = 0
                host = pluggedDevice
                updateNotification()
                tryAutoReconnect()
            } else {
                host = null
                updateNotification()
                if (registerAttempts < MAX_REGISTER_RETRIES) {
                    mainHandler.postDelayed(
                        { registerAppWithRetry() },
                        REGISTER_RETRY_DELAY_MS
                    )
                }
            }
        }

        override fun onConnectionStateChanged(device: BluetoothDevice, state: Int) {
            Log.d(TAG, "onConnectionStateChanged ${device.address}, state=$state")
            when (state) {
                BluetoothProfile.STATE_CONNECTED -> {
                    host = device
                    prefs.edit().putString(KEY_LAST_HOST, device.address).apply()
                    updateNotification()
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    if (device == host) {
                        host = null
                        updateNotification()
                    }
                }
            }
        }

        override fun onVirtualCableUnplug(device: BluetoothDevice) {
            Log.d(TAG, "onVirtualCableUnplug ${device.address}")
            if (device == host) {
                host = null
                updateNotification()
            }
        }
    }

    private fun tryAutoReconnect() {
        if (host != null) return
        val address = prefs.getString(KEY_LAST_HOST, null) ?: return
        val adapter = adapter ?: return

        val device = try {
            adapter.bondedDevices?.firstOrNull { it.address == address }
        } catch (e: SecurityException) {
            null
        } ?: return

        try {
            hidDevice?.connect(device)
        } catch (e: SecurityException) {
            Log.e(TAG, "Missing permission for connect", e)
        }
    }

    private fun unregisterHid() {
        try {
            hidDevice?.unregisterApp()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to unregister HID app", e)
        }
    }

    private fun registerBluetoothStateReceiver() {
        val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(bluetoothStateReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(bluetoothStateReceiver, filter)
        }
    }

    private fun hasConnectPermission(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        return checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notification_channel_description)
            setShowBadge(false)
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun startForegroundCompat() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                ServiceCompat.startForeground(
                    this,
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                )
            } catch (e: SecurityException) {
                Log.e(TAG, "Failed to start connectedDevice foreground service", e)
                startForeground(NOTIFICATION_ID, notification)
            }
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification() {
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, buildNotification())
    }

    private fun hostName(): String {
        val device = host ?: return ""
        return try {
            device.name ?: device.address
        } catch (e: SecurityException) {
            device.address
        }
    }

    private fun buildNotification(): Notification {
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val text = if (host != null) {
            getString(R.string.notification_connected, hostName())
        } else {
            getString(R.string.notification_waiting)
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }
}