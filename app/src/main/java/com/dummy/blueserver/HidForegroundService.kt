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
import androidx.core.content.ContextCompat

class HidForegroundService : Service() {

    private companion object {
        const val TAG = "HidForegroundService"
        const val CHANNEL_ID = "hid_server"
        const val NOTIFICATION_ID = 1001
        const val PREFS_NAME = "hid_server"
        const val KEY_LAST_HOST = "last_host"
        const val REGISTER_RETRY_DELAY_MS = 1000L
        const val REGISTRATION_TIMEOUT_MS = 10_000L
        const val RECONNECT_TIMEOUT_MS = 15_000L
        const val RECONNECT_INITIAL_DELAY_MS = 1000L
        const val RECONNECT_READY_RETRY_MS = 1000L
        const val PROFILE_CALLBACK_TIMEOUT_MS = 3000L
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var prefs: SharedPreferences

    private var hidDevice: BluetoothHidDevice? = null
    private var host: BluetoothDevice? = null
    private var appRegistered = false
    private var registerAttempts = 0
    private var registrationPending = false
    private var reconnectAttempt = 0
    private var reconnectScheduled = false

    private val registrationTimeoutRunnable = Runnable {
        if (registrationPending) {
            Log.w(TAG, "HID registration timed out; retrying")
            registrationPending = false
            if (!appRegistered) {
                scheduleRegisterRetry()
            }
        }
    }

    private val reconnectRunnable = Runnable {
        reconnectScheduled = false
        attemptReconnect()
    }

    private val reconnectTimeoutRunnable = Runnable {
        if (host == null) {
            Log.d(TAG, "Reconnect timed out; scheduling next attempt")
            scheduleReconnectBackoff()
        }
    }

    private val adapter: BluetoothAdapter?
        get() = (getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    private val bluetoothStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)) {
                BluetoothAdapter.STATE_ON -> {
                    host = null
                    reconnectAttempt = 0
                    registerAttempts = 0
                    registrationPending = false
                    reconnectScheduled = false
                    cancelReconnect()
                    mainHandler.removeCallbacks(registrationTimeoutRunnable)
                    connectProfile()
                    postReconnect(RECONNECT_INITIAL_DELAY_MS)
                }
                BluetoothAdapter.STATE_OFF -> {
                    cancelReconnect()
                    mainHandler.removeCallbacks(registrationTimeoutRunnable)
                    unregisterHid()
                    closeProfile()
                    host = null
                    appRegistered = false
                    reconnectAttempt = 0
                    registerAttempts = 0
                    registrationPending = false
                    reconnectScheduled = false
                    updateNotification()
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        createNotificationChannel()

        if (!startForegroundCompat()) return

        if (!hasConnectPermission()) {
            Log.e(TAG, "BLUETOOTH_CONNECT is not granted; stopping")
            stopSelf()
            return
        }

        registerBluetoothStateReceiver()
        connectProfile()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (hasConnectPermission()) {
            if (hidDevice == null) {
                connectProfile()
            } else if (!appRegistered && !registrationPending) {
                registerAttempts = 0
                registerAppWithRetry()
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        cancelReconnect()
        try {
            unregisterReceiver(bluetoothStateReceiver)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "Bluetooth state receiver was not registered", e)
        }
        unregisterHid()
        closeProfile()
        mainHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun connectProfile() {
        if (!hasConnectPermission()) return
        val adapter = adapter ?: return
        if (!adapter.isEnabled) {
            Log.d(TAG, "Bluetooth is off; waiting")
            return
        }
        if (hidDevice != null) {
            if (!appRegistered && !registrationPending) {
                registerAppWithRetry()
            }
            return
        }
        val requested = try {
            adapter.getProfileProxy(this, profileListener, BluetoothProfile.HID_DEVICE)
        } catch (e: SecurityException) {
            Log.e(TAG, "Missing permission for getProfileProxy", e)
            false
        }
        if (!requested) {
            Log.w(TAG, "getProfileProxy failed; retrying")
            mainHandler.postDelayed({ connectProfile() }, REGISTER_RETRY_DELAY_MS)
        } else {
            mainHandler.postDelayed({
                if (hidDevice == null && adapter?.isEnabled == true) {
                    Log.w(TAG, "Profile proxy callback timeout; retrying")
                    connectProfile()
                }
            }, PROFILE_CALLBACK_TIMEOUT_MS)
        }
    }

    private fun closeProfile() {
        if (!hasConnectPermission()) {
            hidDevice = null
            appRegistered = false
            return
        }
        val bluetoothAdapter = adapter
        val device = hidDevice
        if (bluetoothAdapter == null || device == null) {
            hidDevice = null
            appRegistered = false
            return
        }
        try {
            bluetoothAdapter.closeProfileProxy(BluetoothProfile.HID_DEVICE, device)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to close HID profile proxy", e)
        }
        hidDevice = null
        appRegistered = false
    }

    private val profileListener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
            if (profile != BluetoothProfile.HID_DEVICE) return
            hidDevice = proxy as BluetoothHidDevice
            appRegistered = false
            registrationPending = false
            mainHandler.removeCallbacks(registrationTimeoutRunnable)
            registerAppWithRetry()
        }

        override fun onServiceDisconnected(profile: Int) {
            if (profile != BluetoothProfile.HID_DEVICE) return
            hidDevice = null
            host = null
            appRegistered = false
            updateNotification()
            postReconnect(RECONNECT_INITIAL_DELAY_MS)
        }
    }

    private fun registerAppWithRetry() {
        if (appRegistered || registrationPending) return
        if (!hasConnectPermission()) return
        val adapter = adapter ?: return
        if (!adapter.isEnabled) {
            Log.d(TAG, "Bluetooth is off; skipping HID registration")
            return
        }
        val device = hidDevice ?: return
        registerAttempts += 1

        val sdp = BluetoothHidDeviceAppSdpSettings(
            "Android HID Server",
            "Android Bluetooth keyboard",
            "Dummy",
            BluetoothHidDevice.SUBCLASS1_KEYBOARD,
            HidConstants.REPORT_DESCRIPTOR
        )

        val sent = try {
            device.registerApp(
                sdp,
                null,
                null,
                ContextCompat.getMainExecutor(this),
                hidCallback
            )
        } catch (e: SecurityException) {
            Log.e(TAG, "Missing permission for registerApp", e)
            false
        }

        if (sent) {
            registrationPending = true
            mainHandler.removeCallbacks(registrationTimeoutRunnable)
            mainHandler.postDelayed(registrationTimeoutRunnable, REGISTRATION_TIMEOUT_MS)
        } else {
            scheduleRegisterRetry()
        }
    }

    private fun scheduleRegisterRetry() {
        if (appRegistered || registrationPending) return
        val adapter = adapter ?: return
        if (!adapter.isEnabled) return
        mainHandler.removeCallbacks(registrationTimeoutRunnable)
        mainHandler.postDelayed({ registerAppWithRetry() }, REGISTER_RETRY_DELAY_MS)
    }

    private val hidCallback = object : BluetoothHidDevice.Callback() {
        override fun onAppStatusChanged(pluggedDevice: BluetoothDevice?, registered: Boolean) {
            Log.d(TAG, "onAppStatusChanged registered=$registered, device=$pluggedDevice")
            registrationPending = false
            mainHandler.removeCallbacks(registrationTimeoutRunnable)

            if (registered) {
                appRegistered = true
                registerAttempts = 0
                host = pluggedDevice
                updateNotification()
                val connected = tryAutoReconnect()
                if (!connected && host == null) {
                    postReconnect(RECONNECT_INITIAL_DELAY_MS)
                }
            } else {
                appRegistered = false
                host = null
                cancelReconnect()
                updateNotification()
                if (adapter?.isEnabled == true) {
                    scheduleRegisterRetry()
                }
            }
        }

        override fun onConnectionStateChanged(device: BluetoothDevice, state: Int) {
            Log.d(TAG, "onConnectionStateChanged ${device.address}, state=$state")
            when (state) {
                BluetoothProfile.STATE_CONNECTED -> {
                    appRegistered = true
                    host = device
                    reconnectAttempt = 0
                    cancelReconnect()
                    prefs.edit().putString(KEY_LAST_HOST, device.address).apply()
                    updateNotification()
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    if (device == host) {
                        host = null
                        updateNotification()
                    }
                    scheduleReconnectBackoff()
                }
            }
        }

        override fun onVirtualCableUnplug(device: BluetoothDevice) {
            Log.d(TAG, "onVirtualCableUnplug ${device.address}")
            if (device == host) {
                host = null
                updateNotification()
            }
            scheduleReconnectBackoff()
        }
    }

    private fun tryAutoReconnect(): Boolean {
        if (!hasConnectPermission()) return false
        if (host != null) return true
        val address = prefs.getString(KEY_LAST_HOST, null) ?: return false
        val adapter = adapter ?: return false
        if (!adapter.isEnabled) return false

        val device = try {
            adapter.getRemoteDevice(address)
        } catch (e: IllegalArgumentException) {
            Log.e(TAG, "Invalid saved host address: $address", e)
            null
        } ?: return false

        val sent = try {
            hidDevice?.connect(device) ?: false
        } catch (e: SecurityException) {
            Log.e(TAG, "Missing permission for connect", e)
            false
        }
        if (sent) {
            mainHandler.removeCallbacks(reconnectTimeoutRunnable)
            mainHandler.postDelayed(reconnectTimeoutRunnable, RECONNECT_TIMEOUT_MS)
        }
        return sent
    }

    private fun postReconnect(delayMs: Long) {
        if (!hasConnectPermission()) return
        val adapter = adapter ?: return
        if (!adapter.isEnabled) return
        if (host != null) return
        if (prefs.getString(KEY_LAST_HOST, null) == null) return
        if (reconnectScheduled) return

        reconnectScheduled = true
        Log.d(TAG, "Scheduling reconnect in ${delayMs}ms (attempt=$reconnectAttempt)")
        mainHandler.postDelayed(reconnectRunnable, delayMs)
    }

    private fun scheduleReconnectBackoff() {
        if (!hasConnectPermission()) return
        val adapter = adapter ?: return
        if (!adapter.isEnabled) return
        if (host != null) return
        if (prefs.getString(KEY_LAST_HOST, null) == null) return
        if (reconnectScheduled) return

        val delay = reconnectDelay(reconnectAttempt)
        reconnectAttempt += 1
        reconnectScheduled = true
        Log.d(TAG, "Scheduling reconnect in ${delay}ms (attempt=$reconnectAttempt)")
        mainHandler.postDelayed(reconnectRunnable, delay)
    }

    private fun reconnectDelay(attempt: Int): Long {
        return when (attempt) {
            0 -> 5_000L
            1 -> 10_000L
            2 -> 30_000L
            3 -> 60_000L
            4 -> 120_000L
            else -> 300_000L
        }
    }

    private fun attemptReconnect() {
        if (!hasConnectPermission()) return
        if (host != null) {
            reconnectAttempt = 0
            return
        }
        val adapter = adapter ?: return
        if (!adapter.isEnabled) return
        val address = prefs.getString(KEY_LAST_HOST, null) ?: return
        val device = try {
            adapter.getRemoteDevice(address)
        } catch (e: IllegalArgumentException) {
            Log.e(TAG, "Invalid saved host address: $address", e)
            null
        }
        if (device == null) {
            Log.w(TAG, "No saved host device; waiting for new pairing")
            return
        }

        val hid = hidDevice
        if (hid == null) {
            Log.d(TAG, "HID profile proxy not ready; retrying profile connection")
            connectProfile()
            postReconnect(RECONNECT_READY_RETRY_MS)
            return
        }

        val sent = try {
            hid.connect(device)
        } catch (e: SecurityException) {
            Log.e(TAG, "Missing permission for reconnect", e)
            false
        }
        Log.d(TAG, "Reconnect attempt to ${device.address}: $sent")
        if (sent) {
            mainHandler.removeCallbacks(reconnectTimeoutRunnable)
            mainHandler.postDelayed(reconnectTimeoutRunnable, RECONNECT_TIMEOUT_MS)
        } else {
            scheduleReconnectBackoff()
        }
    }

    private fun cancelReconnect() {
        reconnectScheduled = false
        mainHandler.removeCallbacks(reconnectRunnable)
        mainHandler.removeCallbacks(reconnectTimeoutRunnable)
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

    private fun startForegroundCompat(): Boolean {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                ServiceCompat.startForeground(
                    this,
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                )
                return true
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start connectedDevice foreground service", e)
                try {
                    startForeground(NOTIFICATION_ID, notification)
                    return true
                } catch (fallbackError: Exception) {
                    Log.e(TAG, "Failed to start foreground service", fallbackError)
                    stopSelf()
                    return false
                }
            }
        }
        return try {
            startForeground(NOTIFICATION_ID, notification)
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start foreground service", e)
            stopSelf()
            false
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
