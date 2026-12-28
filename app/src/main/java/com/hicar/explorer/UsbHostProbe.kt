package com.hicar.explorer

import android.annotation.SuppressLint

import android.app.PendingIntent
import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build

/** Explicit USB diagnostics. Discovery and the ADB interface bridge require separate flags. */
internal object UsbHostProbe {
    fun start(context: Context, debugBridge: Boolean = false, hiCarDiscovery: Boolean = false, report: (String) -> Unit) {
        val app = context.applicationContext
        val manager = app.getSystemService(Context.USB_SERVICE) as? UsbManager
        if (manager == null) { report("USB Host manager unavailable"); return }
        val devices = manager.deviceList.values.toList()
        report("USB Host enumerated ${devices.size} device(s)")
        devices.forEach { device ->
            report("USB VID=%04x PID=%04x, interfaces=%d".format(device.vendorId, device.productId, device.interfaceCount))
            for (i in 0 until device.interfaceCount) {
                val intf = device.getInterface(i)
                report("USB interface ${intf.id}: class=${intf.interfaceClass}, subclass=${intf.interfaceSubclass}, protocol=${intf.interfaceProtocol}, endpoints=${intf.endpointCount}")
                for (j in 0 until intf.endpointCount) {
                    val ep = intf.getEndpoint(j)
                    report("USB endpoint address=${ep.address}, type=${ep.type}, maxPacket=${ep.maxPacketSize}")
                }
            }
        }
        val phone = devices.firstOrNull { it.vendorId == 0x12d1 }
        if (phone == null) { report("Huawei phone not enumerated; no USB transfer attempted"); return }
        @SuppressLint("MissingPermission")
    fun query(device: UsbDevice) {
            Thread({
                try {
                    val connection = manager.openDevice(device)
                    if (connection == null) { report("USB openDevice returned null"); return@Thread }
                    try {
                        // Android Open Accessory GET_PROTOCOL, an IN request only.
                        // No SEND_STRING(52), START(53), endpoint claims or bulk OUT.
                        val version = ByteArray(2)
                        val count = connection.controlTransfer(0xc0, 51, 0, 0, version, version.size, 1500)
                        if (count == 2) {
                            val protocol = (version[0].toInt() and 255) or ((version[1].toInt() and 255) shl 8)
                            report("USB control transfer succeeded: AOA protocol=$protocol; HiCar handshake not verified")
                        } else {
                            report("USB open succeeded; AOA GET_PROTOCOL returned $count; HiCar protocol still unknown")
                        }
                        if (hiCarDiscovery) {
                            // Huawei f_accessory.c CONFIG_USB_HICAR_SUPPORT: SEND_STRING,
                            // index ACCESSORY_STRING_EXTRA_DATA (0xa0) -> ACCESSORY=SEND.
                            // Phone HwUsbHiCarManager validates this header before dispatch.
                            // Same model/submodel as our BLE advertisement. Device ID is
                            // a stable diagnostic identity; OEM ID derivation is not established.
                            val address = BluetoothAdapter.getDefaultAdapter()?.address
                            require(address != null && address != "02:00:00:00:00:00") { "Bluetooth address unavailable" }
                            val mac = address.split(":").map { it.toInt(16).toByte() }.toByteArray()
                            require(mac.size == 6)
                            val frame = com.hicar.explorer.usb.UsbDiscovery.frame(mac)
                            val sent = connection.controlTransfer(0x40, 52, 0, 0xa0, frame, frame.size, 2000)
                            report("Huawei HiCar USB discovery frame sent=$sent/${frame.size}; phone-side acceptance requires verification")
                        }
                    } finally { connection.close() }
                    if (debugBridge) UsbDebugBridge.run(manager, device, report)
                } catch (e: Exception) { report("USB query failed: ${e.javaClass.simpleName}") }
            }, "HiCar-UsbProbe").start()
        }
        if (manager.hasPermission(phone)) { query(phone); return }
        val action = "${app.packageName}.USB_PROBE_PERMISSION"
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (intent?.action != action) return
                app.unregisterReceiver(this)
                val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                report("USB device permission granted=$granted")
                if (granted) query(phone)
            }
        }
        if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(receiver, IntentFilter(action), Context.RECEIVER_NOT_EXPORTED)
        else app.registerReceiver(receiver, IntentFilter(action))
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
        val permissionIntent = PendingIntent.getBroadcast(app, 51, Intent(action).setPackage(app.packageName), flags)
        try {
            report("Requesting permission to query Huawei USB device")
            manager.requestPermission(phone, permissionIntent)
        } catch (e: Exception) {
            app.unregisterReceiver(receiver)
            report("USB permission request failed: ${e.javaClass.simpleName}")
        }
    }
}
