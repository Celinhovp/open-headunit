package com.hicar.explorer

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import com.hicar.explorer.usb.NativeIp
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicBoolean

/** One-session localhost diagnostic bridge, only for an explicitly requested USB probe. */
internal object UsbDebugBridge {
    fun run(manager: UsbManager, device: UsbDevice, report: (String) -> Unit) {
        val intf = (0 until device.interfaceCount).map { device.getInterface(it) }.firstOrNull {
            it.interfaceClass == 255 && it.interfaceSubclass == 66 && it.interfaceProtocol == 1
        } ?: run { report("USB diagnostic ADB interface absent"); return }
        val endpoints = (0 until intf.endpointCount).map { intf.getEndpoint(it) }
        val input = endpoints.firstOrNull { it.type == UsbConstants.USB_ENDPOINT_XFER_BULK && it.direction == UsbConstants.USB_DIR_IN } ?: return
        val output = endpoints.firstOrNull { it.type == UsbConstants.USB_ENDPOINT_XFER_BULK && it.direction == UsbConstants.USB_DIR_OUT } ?: return
        val connection = manager.openDevice(device) ?: return
        try {
            if (!connection.claimInterface(intf, false)) { report("USB diagnostic interface claim failed"); return }
            ServerSocket(7766, 1, InetAddress.getByName("127.0.0.1")).use { server ->
                server.soTimeout = 60000
                report("USB diagnostic bridge listening on localhost:7766 for one session")
                server.accept().use { socket ->
                    socket.soTimeout = 60000
                    val active = AtomicBoolean(true)
                    val worker = Thread({
                        try {
                            while (active.get()) {
                                val data = NativeIp.usbRead(connection.fileDescriptor, input.address, 16384, 1000)
                                if (data.isNotEmpty()) { socket.getOutputStream().write(data); socket.getOutputStream().flush() }
                            }
                        } catch (e: Exception) {
                            if (active.get()) report("USB diagnostic IN failed: ${e.javaClass.simpleName}: ${e.message}")
                        } finally { active.set(false); try { socket.close() } catch (_: Exception) {} }
                    }, "HiCar-UsbDebugIn").apply { start() }
                    try {
                        val stream = java.io.DataInputStream(socket.getInputStream())
                        while (active.get()) {
                            val header = ByteArray(24)
                            stream.readFully(header)
                            fun word(offset: Int) = (0..3).fold(0) { v, i -> v or ((header[offset+i].toInt() and 255) shl (8*i)) }
                            val size = word(12)
                            require(size in 0..1048576 && word(0) xor word(20) == -1)
                            val body = ByteArray(size)
                            stream.readFully(body)
                            check(NativeIp.usbWrite(connection.fileDescriptor, output.address, header, 5000) == header.size)
                            var offset = 0
                            while (offset < body.size) {
                                val count = minOf(16384, body.size - offset)
                                val part = body.copyOfRange(offset, offset + count)
                                check(NativeIp.usbWrite(connection.fileDescriptor, output.address, part, 5000) == part.size)
                                offset += count
                            }
                            if (body.isNotEmpty() && body.size % output.maxPacketSize == 0) {
                                NativeIp.usbWrite(connection.fileDescriptor, output.address, ByteArray(0), 1000)
                            }
                        }
                    } finally { active.set(false); socket.close(); worker.join(2000) }
                }
            }
        } catch (e: Exception) { report("USB diagnostic bridge ended: ${e.javaClass.simpleName}: ${e.message}") }
        finally { try { connection.releaseInterface(intf) } catch (_: Exception) {}; connection.close() }
    }
}
