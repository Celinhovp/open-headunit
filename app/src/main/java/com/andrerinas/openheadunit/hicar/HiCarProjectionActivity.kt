@file:Suppress("NewApi", "InlinedApi") // Guarded by the API 21 gate in HiCarProjectionActivity / services

package com.andrerinas.openheadunit.hicar

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.andrerinas.openheadunit.R
import com.andrerinas.openheadunit.app.BaseActivity
import com.andrerinas.openheadunit.utils.AppLog
import com.andrerinas.openheadunit.utils.ToastUtils
import com.google.android.material.appbar.MaterialToolbar
import com.hicar.explorer.HiCarConnectionService
import com.hicar.explorer.HiCarPrefs
import com.hicar.explorer.HiCarServer
import com.hicar.explorer.UsbConnectionService
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * OpenHeadUnit-styled screen for the autonomous Huawei HiCar receiver.
 *
 * The protocol engine (BLE discovery, HiChain authentication, Wi-Fi P2P / USB NCM,
 * RTSP/H.264 video, UIBC touch, DMSDP audio) lives in com.hicar.explorer and runs in
 * [HiCarConnectionService], so projection survives leaving this Activity.
 */
class HiCarProjectionActivity : BaseActivity() {

    companion object {
        private const val TAG = "HiCarProjection"
        private const val PERM_REQUEST_CODE = 100
        private const val MIN_HICAR_API = 21

        fun intent(context: Context): Intent = Intent(context, HiCarProjectionActivity::class.java)
    }

    private lateinit var surfaceView: SurfaceView
    private lateinit var standby: View
    private lateinit var statusBadge: TextView
    private lateinit var headline: TextView
    private lateinit var instructions: TextView
    private lateinit var statusDetail: TextView
    private lateinit var footerBle: TextView
    private lateinit var footerWifi: TextView
    private lateinit var usbButton: TextView
    private lateinit var debugOverlay: View
    private lateinit var debugLog: TextView
    private lateinit var debugScroll: ScrollView

    private var connectionService: HiCarConnectionService? = null
    private var serviceBound = false
    private var usbStateRegistered = false
    private var isProjecting = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private var pendingPlayPauseRunnable: Runnable? = null

    private val connectionListener = object : HiCarConnectionService.Listener {
        override fun onConnectionState(state: HiCarServer.ConnectionState, detail: String) {
            updateConnectionState(state, detail)
            val connected = state == HiCarServer.ConnectionState.CONNECTED ||
                state == HiCarServer.ConnectionState.PROJECTING
            footerWifi.text = if (UsbConnectionService.enabled) {
                getString(if (connected) R.string.hicar_usb_connected else R.string.hicar_usb_active)
            } else {
                getString(if (connected) R.string.hicar_wifi_connected else R.string.hicar_wifi_waiting)
            }
        }

        override fun onBleState(advertising: Boolean) {
            footerBle.text = getString(if (advertising) R.string.hicar_ble_on else R.string.hicar_ble_off)
        }

        override fun onLog(line: String) {
            appendDebug(line)
        }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val service = (binder as HiCarConnectionService.LocalBinder).service
            connectionService = service
            service.addListener(connectionListener)
            attachVideoSurface()
            if (service.shouldRequestDiscoverability()) requestDiscoverability()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            connectionService = null
            updateConnectionState(HiCarServer.ConnectionState.DISCONNECTED, getString(R.string.hicar_service_stopped))
        }
    }

    private val usbStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) = updateUsbState()
    }

    private val requiredPermissions: Array<String>
        get() {
            val perms = mutableListOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION,
                Manifest.permission.ACCESS_WIFI_STATE,
                Manifest.permission.CHANGE_WIFI_STATE,
                Manifest.permission.RECORD_AUDIO
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                perms.add(Manifest.permission.BLUETOOTH_ADVERTISE)
                perms.add(Manifest.permission.BLUETOOTH_CONNECT)
                perms.add(Manifest.permission.BLUETOOTH_SCAN)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                perms.add(Manifest.permission.NEARBY_WIFI_DEVICES)
                perms.add(Manifest.permission.POST_NOTIFICATIONS)
            }
            return perms.toTypedArray()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_hicar_projection)
        initViews()
        initSurfaceView()
        ContextCompat.registerReceiver(
            this, usbStateReceiver, IntentFilter(UsbConnectionService.ACTION_STATE),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        usbStateRegistered = true
        updateUsbState()
        checkAndRequestPermissions()
    }

    private fun initViews() {
        surfaceView = findViewById(R.id.hicar_surface)
        standby = findViewById(R.id.hicar_standby)
        statusBadge = findViewById(R.id.hicar_status_badge)
        headline = findViewById(R.id.hicar_headline)
        instructions = findViewById(R.id.hicar_instructions)
        statusDetail = findViewById(R.id.hicar_status_detail)
        footerBle = findViewById(R.id.hicar_footer_ble)
        footerWifi = findViewById(R.id.hicar_footer_wifi)
        usbButton = findViewById(R.id.hicar_usb_button)
        debugOverlay = findViewById(R.id.hicar_debug_overlay)
        debugLog = findViewById(R.id.hicar_debug_log)
        debugScroll = findViewById(R.id.hicar_debug_scroll)

        findViewById<MaterialToolbar>(R.id.hicar_toolbar).setNavigationOnClickListener { finish() }
        usbButton.setOnClickListener { toggleUsb() }
        findViewById<View>(R.id.hicar_settings_button).setOnClickListener { showSettingsDialog() }
        findViewById<View>(R.id.hicar_debug_button).setOnClickListener {
            debugOverlay.visibility = View.VISIBLE
        }
        findViewById<View>(R.id.hicar_debug_close).setOnClickListener {
            debugOverlay.visibility = View.GONE
        }
        findViewById<View>(R.id.hicar_debug_copy).setOnClickListener {
            val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("HiCar Log", debugLog.text.toString()))
            ToastUtils.showToast(this, R.string.hicar_toast_copied)
        }
        findViewById<View>(R.id.hicar_debug_clear).setOnClickListener { debugLog.text = "" }
    }

    private fun toggleUsb() {
        if (Build.VERSION.SDK_INT < MIN_HICAR_API) return
        if (UsbConnectionService.enabled) {
            getSharedPreferences("hicar_usb", MODE_PRIVATE).edit().putBoolean("enabled", false).apply()
            stopService(Intent(this, UsbConnectionService::class.java))
        } else if (hasMissingPermissions()) {
            ToastUtils.showToast(this, R.string.hicar_toast_permissions, Toast.LENGTH_LONG, force = true)
            checkAndRequestPermissions()
        } else {
            try {
                getSharedPreferences("hicar_usb", MODE_PRIVATE).edit().putBoolean("enabled", true).apply()
                ContextCompat.startForegroundService(this, Intent(this, UsbConnectionService::class.java))
            } catch (e: Exception) {
                AppLog.e("HiCarProjection: cannot start USB", e)
                ToastUtils.showToast(this, R.string.hicar_toast_usb_error, Toast.LENGTH_LONG, force = true)
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun initSurfaceView() {
        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) = attachVideoSurface()
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) =
                attachVideoSurface()
            override fun surfaceDestroyed(holder: SurfaceHolder) {
                connectionService?.detachVideoSurface(holder.surface)
            }
        })

        surfaceView.setOnTouchListener { v, event ->
            v.parent?.requestDisallowInterceptTouchEvent(true)
            val w = v.width.toFloat()
            val h = v.height.toFloat()
            if (w <= 0f || h <= 0f) return@setOnTouchListener false

            fun pointers(excludeIndex: Int = -1): List<HiCarServer.TouchPointer> {
                val cfg = HiCarPrefs.load(this)
                val list = ArrayList<HiCarServer.TouchPointer>()
                for (i in 0 until event.pointerCount) {
                    if (i == excludeIndex) continue
                    val pid = event.getPointerId(i)
                    val px = ((event.getX(i) / w) * cfg.width).toInt().coerceIn(0, cfg.width)
                    val py = ((event.getY(i) / h) * cfg.height).toInt().coerceIn(0, cfg.height)
                    list.add(HiCarServer.TouchPointer(pid, px, py))
                }
                return list
            }

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN ->
                    connectionService?.server?.sendTouchEvents(0, pointers())
                MotionEvent.ACTION_MOVE ->
                    connectionService?.server?.sendTouchEvents(2, pointers())
                MotionEvent.ACTION_POINTER_UP -> {
                    val remaining = pointers(excludeIndex = event.actionIndex)
                    if (remaining.isNotEmpty()) connectionService?.server?.sendTouchEvents(2, remaining)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                    connectionService?.server?.sendTouchEvents(1, pointers())
            }
            true
        }
    }

    private fun attachVideoSurface() {
        val surface = surfaceView.holder.surface
        if (surface.isValid) connectionService?.attachVideoSurface(surface)
    }

    private fun startReceiver() {
        val intent = Intent(this, HiCarConnectionService::class.java)
        ContextCompat.startForegroundService(this, intent)
        if (!serviceBound) {
            serviceBound = bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
        }
    }

    @SuppressLint("MissingPermission")
    private fun requestDiscoverability() {
        if (Build.VERSION.SDK_INT < 18) return
        val bm = getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = bm?.adapter
        if (adapter != null && adapter.scanMode != BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE) {
            try {
                startActivity(Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE).apply {
                    putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 3600)
                })
            } catch (e: Exception) {
                appendDebug(getString(R.string.hicar_discoverable_failed, e.message.orEmpty()))
            }
        }
    }

    private fun showSettingsDialog() {
        val current = HiCarPrefs.load(this)
        val resValues = arrayOf(1920 to 1080, 1280 to 720, 854 to 480)
        val resLabels = arrayOf("1920 × 1080 (1080P)", "1280 × 720 (720P)", "854 × 480 (480P)")
        val fpsValues = arrayOf(15, 24, 30, 60)
        val brValues = arrayOf(2_000_000, 3_000_000, 5_000_000, 8_000_000, 10_000_000, 15_000_000)
        val dpiValues = arrayOf(120, 160, 200, 240)

        fun spinnerRow(label: String, items: Array<String>, selectedIdx: Int): Pair<LinearLayout, Spinner> {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(0, 10, 0, 10)
            }
            val tv = TextView(this).apply {
                text = label
                textSize = 15f
                setTextColor(ContextCompat.getColor(this@HiCarProjectionActivity, R.color.text_primary))
                layoutParams = LinearLayout.LayoutParams(
                    0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                )
            }
            val sp = Spinner(this).apply {
                adapter = android.widget.ArrayAdapter(
                    this@HiCarProjectionActivity, android.R.layout.simple_spinner_dropdown_item, items
                )
                setSelection(selectedIdx.coerceAtLeast(0))
            }
            row.addView(tv)
            row.addView(sp)
            return row to sp
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(36, 20, 36, 8)
        }
        val fpsLabels = fpsValues.map { "$it FPS" }.toTypedArray()
        val brLabels = brValues.map { "${it / 1_000_000} Mbps" }.toTypedArray()
        val dpiLabels = dpiValues.map { "$it DPI" }.toTypedArray()
        val micLabels = arrayOf(
            getString(R.string.hicar_mic_phone), getString(R.string.hicar_mic_car)
        )
        val (resRow, spRes) = spinnerRow(
            getString(R.string.hicar_resolution), resLabels,
            resValues.indexOfFirst { it.first == current.width && it.second == current.height }
        )
        val (fpsRow, spFps) = spinnerRow(getString(R.string.hicar_fps), fpsLabels, fpsValues.indexOf(current.fps))
        val (brRow, spBr) = spinnerRow(getString(R.string.hicar_bitrate), brLabels, brValues.indexOf(current.bitrateBps))
        val (dpiRow, spDpi) = spinnerRow(getString(R.string.hicar_dpi), dpiLabels, dpiValues.indexOf(current.dpi))
        val (micRow, spMic) = spinnerRow(
            getString(R.string.hicar_mic), micLabels, if (current.useCarMic) 1 else 0
        )
        container.addView(resRow)
        container.addView(fpsRow)
        container.addView(brRow)
        container.addView(dpiRow)
        container.addView(micRow)

        AlertDialog.Builder(this)
            .setTitle(R.string.hicar_settings_title)
            .setView(container)
            .setPositiveButton(R.string.hicar_save) { _, _ ->
                val (w, h) = resValues[spRes.selectedItemPosition]
                val cfg = HiCarPrefs.VideoConfig(
                    width = w,
                    height = h,
                    fps = fpsValues[spFps.selectedItemPosition],
                    bitrateBps = brValues[spBr.selectedItemPosition],
                    dpi = dpiValues[spDpi.selectedItemPosition],
                    useCarMic = spMic.selectedItemPosition == 1
                )
                HiCarPrefs.save(this, cfg)
                ToastUtils.showToast(this, getString(R.string.hicar_toast_saved, cfg.width, cfg.height, cfg.fps), Toast.LENGTH_LONG, force = true)
            }
            .setNeutralButton(R.string.hicar_reset_defaults) { _, _ ->
                val d = HiCarPrefs.defaults()
                HiCarPrefs.save(this, d)
                ToastUtils.showToast(this, getString(R.string.hicar_toast_reset, d.width, d.height, d.fps), Toast.LENGTH_LONG, force = true)
            }
            .setNegativeButton(R.string.hicar_cancel, null)
            .show()
    }

    private fun updateConnectionState(state: HiCarServer.ConnectionState, detail: String) {
        when (state) {
            HiCarServer.ConnectionState.IDLE -> {
                isProjecting = false
                exitImmersiveMode()
                showStandby()
                statusBadge.text = getString(R.string.hicar_state_idle)
                headline.text = getString(R.string.hicar_headline_idle)
                statusDetail.text = detail
            }
            HiCarServer.ConnectionState.CONNECTING -> {
                statusBadge.text = getString(R.string.hicar_state_connecting)
                headline.text = getString(R.string.hicar_headline_connecting)
                statusDetail.text = detail
            }
            HiCarServer.ConnectionState.CONNECTED -> {
                statusBadge.text = getString(R.string.hicar_state_connected)
                headline.text = getString(R.string.hicar_headline_connected)
                statusDetail.text = detail
            }
            HiCarServer.ConnectionState.PROJECTING -> {
                if (!isProjecting) {
                    isProjecting = true
                    enterImmersiveMode()
                    standby.visibility = View.GONE
                    surfaceView.visibility = View.VISIBLE
                }
            }
            HiCarServer.ConnectionState.DISCONNECTED -> {
                isProjecting = false
                exitImmersiveMode()
                showStandby()
                statusBadge.text = getString(R.string.hicar_state_disconnected)
                headline.text = getString(R.string.hicar_headline_disconnected)
                statusDetail.text = detail
            }
        }
        appendDebug("[STATE] $state - $detail")
    }

    private fun showStandby() {
        surfaceView.visibility = View.GONE
        standby.visibility = View.VISIBLE
        standby.animate().alpha(1f).setDuration(250).start()
    }

    private fun updateUsbState() {
        usbButton.setText(if (UsbConnectionService.enabled) R.string.hicar_usb_stop else R.string.hicar_usb_start)
        instructions.setText(if (UsbConnectionService.enabled) R.string.hicar_instructions_usb else R.string.hicar_instructions_wireless)
        if (UsbConnectionService.enabled) {
            footerWifi.text = getString(if (isProjecting) R.string.hicar_usb_connected else R.string.hicar_usb_active)
            if (!isProjecting) statusDetail.text = UsbConnectionService.detail
        } else {
            footerWifi.text = getString(R.string.hicar_wifi_waiting)
        }
    }

    private fun appendDebug(text: String) {
        val line = "[${timeFormat.format(Date())}] $text"
        Log.i(TAG, line)
        debugLog.append("$line\n")
        if (debugLog.length() > 60000) debugLog.text = debugLog.text.takeLast(45000)
        debugScroll.post { debugScroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun hasMissingPermissions(): Boolean =
        requiredPermissions.any { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }

    private fun checkAndRequestPermissions() {
        if (Build.VERSION.SDK_INT < MIN_HICAR_API) {
            statusDetail.setText(R.string.hicar_unsupported_api)
            findViewById<View>(R.id.hicar_usb_button).isEnabled = false
            return
        }
        val missing = requiredPermissions.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            startReceiver()
            if (!UsbConnectionService.enabled &&
                getSharedPreferences("hicar_usb", MODE_PRIVATE).getBoolean("enabled", false)
            ) {
                toggleUsb()
            }
        } else {
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), PERM_REQUEST_CODE)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == PERM_REQUEST_CODE) {
            val denied = permissions.zip(grantResults.toList())
                .filter { it.second != PackageManager.PERMISSION_GRANTED }
                .map { it.first.substringAfterLast('.') }
            if (denied.isEmpty()) {
                startReceiver()
            } else {
                val names = denied.joinToString(", ")
                ToastUtils.showToast(this, getString(R.string.hicar_toast_denied, names), Toast.LENGTH_LONG, force = true)
            }
        }
    }

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        if (isProjecting && event.keyCode == android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) {
            if (event.action == android.view.KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                val pending = pendingPlayPauseRunnable
                if (pending != null) {
                    mainHandler.removeCallbacks(pending)
                    pendingPlayPauseRunnable = null
                    connectionService?.server?.sendVoiceClick()
                } else {
                    val r = Runnable {
                        pendingPlayPauseRunnable = null
                        connectionService?.server?.sendKeyClick(android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
                    }
                    pendingPlayPauseRunnable = r
                    mainHandler.postDelayed(r, 400L)
                }
            }
            return true
        }
        if (isProjecting && event.keyCode in intArrayOf(
                android.view.KeyEvent.KEYCODE_MEDIA_NEXT,
                android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS
            )
        ) {
            if (event.action == android.view.KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                connectionService?.server?.sendKeyClick(event.keyCode)
            }
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    @Suppress("DEPRECATION")
    private fun enterImmersiveMode() {
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            )
    }

    @Suppress("DEPRECATION")
    private fun exitImmersiveMode() {
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LAYOUT_STABLE
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && isProjecting) enterImmersiveMode()
    }

    override fun onDestroy() {
        if (usbStateRegistered) unregisterReceiver(usbStateReceiver)
        connectionService?.detachVideoSurface(surfaceView.holder.surface)
        connectionService?.removeListener(connectionListener)
        if (serviceBound) {
            unbindService(serviceConnection)
            serviceBound = false
        }
        connectionService = null
        mainHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }
}
