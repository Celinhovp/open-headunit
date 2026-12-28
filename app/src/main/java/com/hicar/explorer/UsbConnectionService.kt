package com.hicar.explorer

import android.annotation.SuppressLint

import android.Manifest
import android.app.Service
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.hicar.explorer.usb.DhcpClient
import com.hicar.explorer.usb.EthernetPackets
import com.hicar.explorer.usb.UsbDiscovery
import com.hicar.explorer.usb.UsbEthernetLink
import com.hicar.explorer.usb.UsbIpNetwork
import com.hicar.explorer.usb.UsbTransport
import com.hicar.explorer.usb.UsbNcmDevice
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** App-owned USB network: CDC NCM Ethernet <-> lwIP, with no system VPN or routes. */
class UsbConnectionService : Service() {
    companion object {
        const val ACTION_STOP = "com.hicar.explorer.STOP_USB"
        const val ACTION_STATE = "com.hicar.explorer.USB_STATE"
        const val ACTION_LOG = "com.hicar.explorer.USB_LOG"
        const val ACTION_ENGINE_READY = "com.hicar.explorer.USB_ENGINE_READY"
        const val EXTRA_LOG_LINE = "line"
        const val CHANNEL = "hicar_usb"
        private const val PERMISSION = "com.hicar.explorer.USB_CONNECTION_PERMISSION"
        private const val TAG = "HiCarUsb"
        @Volatile var enabled = false
            private set
        @Volatile var detail = "USB disabled"
            private set
        @Volatile var localIp: String? = null
            private set
        @Volatile var peerIp: String? = null
            private set
    }
    private val handler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val epoch = AtomicInteger()
    @Volatile private var engineReady = false
    private lateinit var manager: UsbManager
    private var pendingPermission: String? = null
    private var permissionDeniedDevice: String? = null
    private var opening: String? = null
    private var discoveryPath: String? = null
    private var lastDiscovery = 0L
    private var nextAttempt = 0L
    private val retryPolicy = UsbRetryPolicy()
    @Volatile private var ncm: UsbNcmDevice? = null
    @Volatile private var ethernet: UsbEthernetLink? = null
    @Volatile private var ipNetwork: UsbIpNetwork? = null
    private val cleanup = Executors.newSingleThreadExecutor()
    private var registered = false

    override fun onCreate() {
        super.onCreate()
        manager = getSystemService(Context.USB_SERVICE) as UsbManager
        val filter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            addAction(PERMISSION)
            addAction(ACTION_ENGINE_READY)
        }
        ContextCompat.registerReceiver(this, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        registered = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (Build.VERSION.SDK_INT < 21) { stopSelf(); return START_NOT_STICKY }
        if (intent?.action == ACTION_STOP) {
            getSharedPreferences("hicar_usb", MODE_PRIVATE).edit().putBoolean("enabled", false).apply()
            stopSelf(); return START_NOT_STICKY
        }
        if (Build.VERSION.SDK_INT >= 26) {
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(
                NotificationChannel(CHANNEL, "HiCar USB connection", NotificationManager.IMPORTANCE_LOW))
        }
        enabled = true
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(2, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            @Suppress("DEPRECATION")
            startForeground(2, notification())
        }
        handler.removeCallbacks(poll)
        handler.post(poll)
        status("USB enabled, connect a Huawei phone")
        return START_NOT_STICKY
    }

    private val poll = object : Runnable {
        override fun run() {
            if (!enabled) return
            try {
                val phone = manager.deviceList.values.firstOrNull { it.vendorId == 0x12d1 }
                val current = ncm
                if (current != null && (phone == null || current.device.deviceName != phone.deviceName)) {
                    clearSession(); status("Phone disconnected, waiting for USB reconnect")
                }
                if (phone != null && ncm == null && opening == null && pendingPermission == null && SystemClock.elapsedRealtime() >= nextAttempt &&
                    retryPolicy.canAttempt(phone.deviceName) &&
                    permissionDeniedDevice != phone.deviceName) connect(phone)
                if (phone == null) { discoveryPath = null; permissionDeniedDevice = null }
            } catch (e: Exception) { status("USB check failed: ${e.javaClass.simpleName}") }
            handler.postDelayed(this, 750)
        }
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (!enabled || intent == null) return
            @Suppress("DEPRECATION") val device = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
            when (intent.action) {
                ACTION_ENGINE_READY -> {
                    if (intent.getIntExtra("epoch", -1) == epoch.get() && localIp != null) {
                        engineReady = true
                        usbLog("[USB] HiCar engine ready (epoch=${epoch.get()})")
                    }
                }
                PERMISSION -> {
                    if (device == null || device.deviceName != pendingPermission) return
                    pendingPermission = null
                    if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) {
                        usbLog("[USB] USB permission granted: ${device.deviceName}")
                        connect(device)
                    } else {
                        permissionDeniedDevice = device.deviceName
                        usbLog("[USB] USB permission denied: ${device.deviceName}")
                        status("USB permission denied; replug and allow phone access")
                    }
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    if (device?.vendorId != 0x12d1) return
                    if (device.deviceName == ncm?.device?.deviceName || device.deviceName == opening) clearSession()
                    if (discoveryPath == device.deviceName) discoveryPath = null
                    if (pendingPermission == device.deviceName) pendingPermission = null
                    permissionDeniedDevice = null
                }
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    if (device?.vendorId == 0x12d1) { discoveryPath = null; permissionDeniedDevice = null }
                }
            }
        }
    }

    private fun connect(device: UsbDevice) {
        if (!manager.hasPermission(device)) {
            pendingPermission = device.deviceName
            usbLog("[USB] Huawei device detected vid=0x${device.vendorId.toString(16)} pid=0x${device.productId.toString(16)}, requesting USB permission")
            status("Allow HiCar to access the USB phone")
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            val permission = PendingIntent.getBroadcast(this, 52, Intent(PERMISSION).setPackage(packageName), flags)
            try { manager.requestPermission(device, permission) }
            catch (e: Exception) {
                pendingPermission = null; permissionDeniedDevice = device.deviceName
                usbLog("[USB] USB permission request failed: ${e.javaClass.simpleName}: ${e.message}")
                status("USB permission request failed")
            }
            handler.postDelayed({
                if (pendingPermission == device.deviceName) {
                    pendingPermission = null; permissionDeniedDevice = device.deviceName
                    usbLog("[USB] USB permission request timed out (60s)")
                    status("USB permission timed out; replug and allow phone access")
                }
            }, 60000)
            return
        }
        if (!UsbNcmDevice.isNcm(device)) {
            if (discoveryPath == device.deviceName && SystemClock.elapsedRealtime() - lastDiscovery < 8000) return
            discoveryPath = device.deviceName; lastDiscovery = SystemClock.elapsedRealtime()
            opening = device.deviceName
            val token = epoch.get()
            usbLog("[USB] Sending HiCar USB discovery frame (pid=0x${device.productId.toString(16)})")
            worker.execute {
                try {
                    val mac = bluetoothMac()
                    val frame = UsbDiscovery.frame(mac)
                    val connection = manager.openDevice(device) ?: error("USB open failed")
                    try {
                        val protocol = ByteArray(2)
                        val r51 = connection.controlTransfer(0xc0, 51, 0, 0, protocol, 2, 1500)
                        check(r51 == 2) { "controlTransfer(51) returned $r51" }
                        val r52 = connection.controlTransfer(0x40, 52, 0, 0xa0, frame, frame.size, 2000)
                        check(r52 == frame.size) { "controlTransfer(52) returned $r52/${frame.size}" }
                    } finally { connection.close() }
                    usbLog("[USB] Discovery frame sent, waiting for phone to switch to NCM")
                    handler.post { if (token == epoch.get()) status("Phone discovered, allow HiCar connection on the phone") }
                } catch (e: Exception) {
                    usbLog("[USB] Discovery failed: ${e.javaClass.simpleName}: ${e.message}")
                    handler.post { if (token == epoch.get()) { nextAttempt = SystemClock.elapsedRealtime() + 3000; status("USB discovery failed: ${e.javaClass.simpleName}, retrying") } }
                } finally { handler.post { if (token == epoch.get()) opening = null } }
            }
            return
        }
        opening = device.deviceName
        val token = epoch.get()
        usbLog("[USB] NCM device detected (pid=0x${device.productId.toString(16)}), opening interface and starting DHCP")
        status("Phone switched USB mode, establishing data network")
        worker.execute {
            var connection: UsbNcmDevice? = null
            var link: UsbEthernetLink? = null
            try {
                val fallback = bluetoothMac().copyOf().apply { this[0] = ((this[0].toInt() or 2) and 0xfe).toByte() }
                val opened = UsbNcmDevice.open(manager, device, fallback)
                connection = opened
                synchronized(this) {
                    if (token != epoch.get()) { opened.close(); return@execute }
                    ncm = opened
                }
                val networkLink = UsbEthernetLink(opened.mac, { opened.send(it) }, { assigned ->
                    establishNetwork(assigned, token)
                }, { packet ->
                    if (token == epoch.get()) ipNetwork?.input(packet)
                }, { reason -> handler.post { if (token == epoch.get()) { clearSession(); status(reason) } } },
                    { engineReady && token == epoch.get() })
                link = networkLink
                synchronized(this) {
                    if (token != epoch.get()) return@execute
                    ethernet = networkLink
                }
                val startedAt = SystemClock.elapsedRealtime()
                while (token == epoch.get() && enabled) {
                    val now = SystemClock.elapsedRealtime()
                    networkLink.tick(now)
                    opened.readFrames().forEach { networkLink.receive(it, SystemClock.elapsedRealtime()) }
                    if (localIp == null && now - startedAt > 25000) error("USB DHCP timed out")
                }
            } catch (e: LinkageError) {
                Log.e(TAG, "USB native backend unavailable", e)
                usbLog("[USB] Failed to load native USB network library: ${e.message}")
                handler.post { if (token == epoch.get()) { clearSession(); status("USB network component could not be loaded from this APK") } }
            } catch (e: Exception) {
                Log.w(TAG, "USB network failed: ${e.javaClass.simpleName}: ${e.message}")
                usbLog("[USB] Network setup failed: ${e.javaClass.simpleName}: ${e.message}")
                handler.post { if (token == epoch.get()) {
                    val retry = retryPolicy.failed(device.deviceName)
                    clearSession()
                    nextAttempt = SystemClock.elapsedRealtime() + 3000
                    status(if (retry) "USB network not ready, retrying"
                        else "USB network setup failed; replug the phone or toggle USB off and on")
                } }
            } finally {
                link?.close()
                connection?.close()
            }
        }
    }

    private fun establishNetwork(lease: DhcpClient.Lease, token: Int) {
        if (token != epoch.get() || !enabled) return
        val local = EthernetPackets.ipText(lease.address)
        val peer = EthernetPackets.ipText(lease.server)
        val network = UsbIpNetwork(local, peer, lease.mask, { packet ->
            if (token == epoch.get()) ethernet?.transmitIp(packet)
        }, { error ->
            handler.post { if (token == epoch.get()) {
                Log.w(TAG, "USB IP stack failed", error)
                clearSession(); status("USB data link lost, waiting for reconnect")
            } }
        })
        synchronized(this) {
            if (token != epoch.get() || !enabled) { network.close(); return }
            try { UsbTransport.attach(network) } catch (e: Exception) { network.close(); throw e }
            ipNetwork = network
            localIp = local; peerIp = peer
            retryPolicy.connected()
        }
        network.start()
        usbLog("[USB] lwIP stack started: local=$local peer=$peer")
        handler.post { if (token == epoch.get()) {
            startService(Intent(this, HiCarConnectionService::class.java)
                .setAction(HiCarConnectionService.ACTION_USB_READY).putExtra("epoch", token))
            status("USB data network ready, connecting HiCar")
        } }
    }

    @SuppressLint("MissingPermission")
    private fun bluetoothMac(): ByteArray {
        val text = BluetoothAdapter.getDefaultAdapter()?.address ?: error("Bluetooth address unavailable")
        require(text != "02:00:00:00:00:00") { "Bluetooth address unavailable" }
        return text.split(':').map { it.toInt(16).toByte() }.toByteArray().also { require(it.size == 6) }
    }

    private fun clearSession() {
        val old = synchronized(this) {
            val hadNetwork = localIp != null
            epoch.incrementAndGet()
            engineReady = false
            opening = null
            localIp = null; peerIp = null
            val previous = Triple(ipNetwork, ethernet, ncm)
            ipNetwork = null; ethernet = null; ncm = null
            hadNetwork to previous
        }
        old.second.first?.close()
        old.second.second?.closeWithoutAnnouncement()
        // Kernel USB release may wait for an active bulk transfer. Keep it off the UI thread.
        cleanup.execute { try { old.second.third?.close() } catch (_: Exception) {} }
        if (old.first) startService(Intent(this, HiCarConnectionService::class.java)
            .setAction(HiCarConnectionService.ACTION_USB_LOST))
    }

    private fun status(text: String) {
        detail = text
        usbLog("[USB] $text")
        sendBroadcast(Intent(ACTION_STATE).setPackage(packageName))
        if (enabled && (Build.VERSION.SDK_INT < 33 ||
                ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)) {
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(2, notification())
        }
    }

    private fun usbLog(line: String) {
        Log.i(TAG, line)
        sendBroadcast(Intent(ACTION_LOG).setPackage(packageName).putExtra(EXTRA_LOG_LINE, line))
    }

    private fun notification() = NotificationCompat.Builder(this, CHANNEL)
        .setSmallIcon(android.R.drawable.stat_notify_sync).setContentTitle("HiCar USB connection")
        .setContentText(detail).setOngoing(true).setOnlyAlertOnce(true)
        .setContentIntent(PendingIntent.getActivity(this, 1,
            Intent(this, com.andrerinas.openheadunit.hicar.HiCarProjectionActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
        .addAction(0, "Stop USB", PendingIntent.getService(this, 2,
            Intent(this, UsbConnectionService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)).build()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        enabled = false
        handler.removeCallbacksAndMessages(null)
        if (registered) unregisterReceiver(receiver)
        clearSession()
        worker.shutdownNow()
        cleanup.shutdown()
        status("USB stopped")
        stopForeground(true)
        super.onDestroy()
    }
}
