package com.hicar.explorer

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import android.view.Surface
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Owns the wireless session independently of any Activity or video view. */
class HiCarConnectionService : Service() {
    interface Listener {
        fun onConnectionState(state: HiCarServer.ConnectionState, detail: String)
        fun onBleState(advertising: Boolean)
        fun onLog(line: String)
    }

    inner class LocalBinder : Binder() {
        val service: HiCarConnectionService get() = this@HiCarConnectionService
    }

    companion object {
        private const val TAG = "HiCarConnectionService"
        private const val CHANNEL_ID = "hicar_connection"
        private const val NOTIFICATION_ID = 1
        const val ACTION_USB_READY = "com.hicar.explorer.USB_READY"
        const val ACTION_USB_LOST = "com.hicar.explorer.USB_LOST"
        private const val PREF_WIRELESS_ENABLED = "wireless_enabled"
    }

    private val handler = Handler(Looper.getMainLooper())
    private val listeners = mutableSetOf<Listener>()
    private val recentLogs = ArrayDeque<String>()
    private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private lateinit var bleAdvertiser: BleAdvertiser
    private lateinit var btServer: HiCarBtServer
    lateinit var server: HiCarServer
        private set
    private var started = false
    private var advertising = false
    @Volatile private var wirelessEnabled = true
    private var discoveryRequested = false
    private var destroyed = false
    private var legacyTestStarted = false
    private var usbTestStarted = false
    private var usbNetworkTestStarted = false
    private var state = HiCarServer.ConnectionState.IDLE
    private var stateDetail = "Waiting for a Huawei phone"

    private var videoSurface: Surface? = null

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT < 21) { stopSelf(); return }
        wirelessEnabled = getSharedPreferences("hicar_prefs", MODE_PRIVATE).getBoolean(PREF_WIRELESS_ENABLED, true)
        bleAdvertiser = BleAdvertiser(applicationContext, object : BleAdvertiser.Callback {
            override fun onStatusChanged(advertising: Boolean, detail: String) = dispatch {
                this@HiCarConnectionService.advertising = advertising
                listeners.toList().forEach { it.onBleState(advertising) }
                log("[BLE] $detail")
            }
        })
        btServer = HiCarBtServer(applicationContext, object : HiCarBtServer.Callback {
            override fun onStatus(detail: String) = dispatch { log("[BT-SERVER] $detail") }
            override fun onRfcommData(source: String, data: ByteArray) = Unit
            override fun onUsbDmsdpSocket(socket: java.net.Socket) {
                server.handleUsbDmsdpSocket(socket)
            }
        })
        server = HiCarServer(applicationContext, btServer, object : HiCarServer.Callback {
            override fun onStateChanged(state: HiCarServer.ConnectionState, detail: String) = dispatch {
                this@HiCarConnectionService.state = state
                stateDetail = detail
                listeners.toList().forEach { it.onConnectionState(state, detail) }
                log("[STATE] $state - $detail")
                if (started && (Build.VERSION.SDK_INT < 33 ||
                        ContextCompat.checkSelfPermission(this@HiCarConnectionService, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)) {
                    notificationManager().notify(NOTIFICATION_ID, notification())
                }
            }
            override fun onMdnsStatusChanged(registered: Boolean, detail: String) = dispatch { log("[mDNS] $detail") }
            override fun onTcpStatusChanged(running: Boolean, detail: String) = dispatch { log("[TCP] $detail") }
            override fun onDataReceived(clientInfo: String, data: ByteArray) = Unit
        })
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (Build.VERSION.SDK_INT < 21) { stopSelf(); return START_NOT_STICKY }
        var usbReady = false
        if (intent?.action == ACTION_USB_READY) {
            val local = UsbConnectionService.localIp
            val peer = UsbConnectionService.peerIp
            if (local != null && peer != null) {
                try {
                    bleAdvertiser.stopAdvertising()
                    server.setUsbNetwork(local, peer)
                    usbReady = true
                    log("[USB] App IP stack ready; using USB for HiCar authentication and media")
                } catch (e: Exception) {
                    log("[USB] Listener setup failed: ${e.message}")
                    stopService(Intent(this, UsbConnectionService::class.java))
                }
            }
        }
        if (intent?.action == ACTION_USB_LOST) {
            server.setUsbNetwork(null, null)
            if (started && wirelessEnabled) bleAdvertiser.startAdvertising()
            log("[USB] Transport disconnected; waiting for the next USB session")
        }
        if (intent?.getBooleanExtra("test_usb_network", false) == true && !usbNetworkTestStarted) {
            usbNetworkTestStarted = true
            Thread({ UsbNetworkCapabilityProbe.run(applicationContext) { line ->
                dispatch { log("[USB-NET-TEST] $line") }
            } }, "HiCar-UsbNetworkProbe").start()
        }
        if (intent?.getBooleanExtra("test_usb_host", false) == true && !usbTestStarted) {
            usbTestStarted = true
            UsbHostProbe.start(applicationContext, intent.getBooleanExtra("test_usb_adb", false),
                intent.getBooleanExtra("test_usb_hicar", false)) {
                line -> dispatch { log("[USB-TEST] $line") }
            }
        }
        if (Build.VERSION.SDK_INT < 21 && intent?.getBooleanExtra("test_legacy_ble", false) == true && !legacyTestStarted) {
            legacyTestStarted = true
            Thread({ LegacyBleProbe.testAdvertising { line -> dispatch { log("[LEGACY-TEST] $line") } } },
                "HiCar-LegacyBleTest").start()
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, "HiCar wireless connection", NotificationManager.IMPORTANCE_LOW)
            notificationManager().createNotificationChannel(channel)
        }
        // Start while the Activity is visible and RECORD_AUDIO is granted so voice
        // input remains available after navigating away on Android 11+ as well.
        // Android 14+ throws if FOREGROUND_SERVICE_TYPE_MICROPHONE is claimed without RECORD_AUDIO.
        val micGranted = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val types = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
                (if (micGranted) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0)
            startForeground(NOTIFICATION_ID, notification(), types)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            startForeground(NOTIFICATION_ID, notification())
        }
        if (!started) {
            started = true
            Thread({
                ReceiverCapabilities.describe(applicationContext).forEach { line ->
                    dispatch { log("[CAPABILITY] $line") }
                }
            }, "HiCar-Capabilities").start()
            btServer.start()
            server.start()
            if (wirelessEnabled) {
                bleAdvertiser.startAdvertising()
            } else {
                log("[BLE] Wireless mode disabled by user; skipping BLE advertising")
            }
            log("[SYSTEM] Receiver engine started; session survives closing the screen")
        } else {
            log("[SYSTEM] Reusing running receiver engine")
        }
        if (usbReady && UsbConnectionService.localIp != null) {
            sendBroadcast(Intent(UsbConnectionService.ACTION_ENGINE_READY).setPackage(packageName)
                .putExtra("epoch", intent?.getIntExtra("epoch", -1) ?: -1))
        }
        // Do not silently restart a microphone service after a process kill.
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = LocalBinder()

    fun addListener(listener: Listener) {
        listeners.add(listener)
        recentLogs.toList().forEach { listener.onLog(it) }
        listener.onBleState(advertising)
        listener.onConnectionState(state, stateDetail)
        log("[UI] Attached to existing engine (state=$state)")
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
        log("[UI] Detached; wireless session retained")
    }

    fun isWirelessEnabled(): Boolean = wirelessEnabled

    fun setWirelessEnabled(enabled: Boolean) {
        if (wirelessEnabled == enabled) return
        wirelessEnabled = enabled
        getSharedPreferences("hicar_prefs", MODE_PRIVATE).edit()
            .putBoolean(PREF_WIRELESS_ENABLED, enabled)
            .apply()
        if (!started) return
        if (enabled) {
            if (UsbConnectionService.localIp == null) {
                bleAdvertiser.startAdvertising()
                log("[WIRELESS] Wi-Fi wireless connection enabled")
            } else {
                log("[WIRELESS] Wi-Fi ready; USB is active, advertising resumes when USB disconnects")
            }
        } else {
            bleAdvertiser.stopAdvertising()
            log("[WIRELESS] Wi-Fi wireless connection disabled")
        }
    }

    fun shouldRequestDiscoverability(): Boolean {
        if (!wirelessEnabled || discoveryRequested || state == HiCarServer.ConnectionState.PROJECTING) return false
        discoveryRequested = true
        return true
    }

    fun attachVideoSurface(surface: Surface) {
        if (videoSurface === surface) return
        videoSurface = surface
        server.setSurface(surface)
        log("[VIDEO] View attached to running session")
    }

    fun detachVideoSurface(surface: Surface) {
        if (videoSurface !== surface) return
        videoSurface = null
        server.setSurface(null)
        log("[VIDEO] View detached; transport and audio retained")
    }

    private fun dispatch(block: () -> Unit) {
        handler.post { if (!destroyed) block() }
    }

    private fun log(message: String) {
        val line = "[${timeFormat.format(Date())}] $message"
        recentLogs.addLast(line)
        while (recentLogs.size > 300) recentLogs.removeFirst()
        listeners.toList().forEach { it.onLog(line) }
    }

    private fun notificationManager() = getSystemService(NOTIFICATION_SERVICE) as NotificationManager

    private fun notification(): Notification {
        val openApp = PendingIntent.getActivity(this, 0, Intent(this, com.andrerinas.openheadunit.hicar.HiCarProjectionActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("HiCar connection")
            .setContentText(if (state == HiCarServer.ConnectionState.PROJECTING) "Projection active, tap to return" else "Receiver running, waiting for a Huawei phone")
            .setContentIntent(openApp)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }

    override fun onDestroy() {
        destroyed = true
        handler.removeCallbacksAndMessages(null)
        listeners.clear()
        if (::bleAdvertiser.isInitialized) bleAdvertiser.stopAdvertising()
        if (::server.isInitialized) {
            server.stop()
            server.setSurface(null)
        }
        if (::btServer.isInitialized) btServer.stop()
        videoSurface = null
        Log.i(TAG, "Receiver engine stopped")
        super.onDestroy()
    }
}
