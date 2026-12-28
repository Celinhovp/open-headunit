package com.hicar.explorer.usb

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.util.Log
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** CDC NCM host in userspace: no root, shell commands or system network configuration. */
internal class UsbNcmDevice private constructor(
    val device: UsbDevice, private val connection: UsbDeviceConnection,
    private val control: UsbInterface, private val data: UsbInterface,
    private val input: UsbEndpoint, private val output: UsbEndpoint,
    val mac: ByteArray, val parameters: NcmCodec.Parameters
) : Closeable {
    private val closed = AtomicBoolean(false)
    private var sequence = 0
    private val writeLock = Any()
    private val sentBlocks = AtomicLong()
    private val receivedBlocks = AtomicLong()
    private val receivedFrames = AtomicLong()
    private val decoder = NcmCodec.Decoder(minOf(16384, parameters.inMaxSize), 1514)

    @Synchronized
    fun readFrames(): List<ByteArray> {
        if (closed.get()) throw IOException("USB NCM connection closed")
        // API 19 bulkTransfer hides detach, stall and protocol errors behind -1.
        // usbfs returns an empty block only for an idle read; other errors end the session.
        val block = NativeIp.usbRead(connection.fileDescriptor, input.address, 16384, 1000)
        if (block.isEmpty()) return emptyList()
        val count = receivedBlocks.incrementAndGet()
        val frames = decoder.feed(block)
        receivedFrames.addAndGet(frames.size.toLong())
        if (count <= 8) Log.i("HiCarUsb", "NCM RX block=$count bytes=${block.size} frames=${frames.size}")
        return frames
    }

    fun send(frame: ByteArray) = synchronized(writeLock) {
        if (closed.get()) throw IOException("USB NCM connection closed")
        require(frame.size in 14..1514)
        val block = NcmCodec.encode(frame, parameters, sequence++ and 65535)
        if (block.size > 16384) throw IOException("USB NCM output block exceeds API 19 bulk limit")
        // Preserve the kernel errno; API 19's bulkTransfer collapses all failures to -1.
        val count = NativeIp.usbWrite(connection.fileDescriptor, output.address, block, 3000)
        if (count != block.size) throw IOException("USB NCM write incomplete ($count/${block.size})")
        val number = sentBlocks.incrementAndGet()
        if (number <= 8) Log.i("HiCarUsb", "NCM TX block=$number bytes=$count ethernetType=${EthernetPackets.u16(frame, 12).toString(16)}")
        if (block.size % output.maxPacketSize == 0) {
            NativeIp.usbWrite(connection.fileDescriptor, output.address, ByteArray(0), 1000)
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        Log.i("HiCarUsb", "NCM closed TX=${sentBlocks.get()} RX=${receivedBlocks.get()} frames=${receivedFrames.get()}")
        try { connection.releaseInterface(data) } catch (_: Exception) {}
        try { connection.releaseInterface(control) } catch (_: Exception) {}
        connection.close()
    }

    companion object {
        fun isNcm(device: UsbDevice): Boolean = (0 until device.interfaceCount).any {
            device.getInterface(it).let { intf -> intf.interfaceClass == 2 && intf.interfaceSubclass == 13 }
        }

        fun open(manager: UsbManager, device: UsbDevice, fallbackMac: ByteArray): UsbNcmDevice {
            val interfaces = (0 until device.interfaceCount).map { device.getInterface(it) }
            val control = interfaces.firstOrNull { it.interfaceClass == 2 && it.interfaceSubclass == 13 }
                ?: throw IOException("Phone has not exposed CDC NCM")
            val connection = manager.openDevice(device) ?: throw IOException("USB permission or connection unavailable")
            var data: UsbInterface? = null
            try {
                val raw = connection.rawDescriptors
                var offset = 0
                var currentId = -1
                var currentAlt = -1
                var dataId = control.id + 1
                var alternate = 1
                val dataAlternates = ArrayList<Pair<Int, Int>>()
                var macIndex = 0
                var capabilities = 0
                while (offset + 2 <= raw.size) {
                    val length = raw[offset].toInt() and 255
                    if (length < 2 || offset + length > raw.size) break
                    val type = raw[offset + 1].toInt() and 255
                    if (type == 4 && length >= 9) {
                        currentId = raw[offset + 2].toInt() and 255
                        currentAlt = raw[offset + 3].toInt() and 255
                        if ((raw[offset + 5].toInt() and 255) == 10 && (raw[offset + 4].toInt() and 255) >= 2)
                            dataAlternates.add(currentId to currentAlt)
                    }
                    if (type == 0x24 && currentId == control.id && length >= 3) {
                        when (raw[offset + 2].toInt() and 255) {
                            6 -> if (length >= 5) dataId = raw[offset + 4].toInt() and 255
                            15 -> if (length >= 13) macIndex = raw[offset + 3].toInt() and 255
                            26 -> if (length >= 6) capabilities = raw[offset + 5].toInt() and 255
                        }
                    }
                    offset += length
                }
                alternate = dataAlternates.firstOrNull { it.first == dataId }?.second
                    ?: throw IOException("CDC NCM data alternate descriptor unavailable")
                data = interfaces.firstOrNull { it.id == dataId && it.interfaceClass == 10 && it.endpointCount >= 2 }
                    ?: throw IOException("CDC NCM data alternate interface unavailable")
                val endpoints = (0 until data.endpointCount).map { data.getEndpoint(it) }
                val input = endpoints.firstOrNull { it.type == UsbConstants.USB_ENDPOINT_XFER_BULK && it.direction == UsbConstants.USB_DIR_IN }
                    ?: throw IOException("CDC NCM bulk IN unavailable")
                val output = endpoints.firstOrNull { it.type == UsbConstants.USB_ENDPOINT_XFER_BULK && it.direction == UsbConstants.USB_DIR_OUT }
                    ?: throw IOException("CDC NCM bulk OUT unavailable")
                fun interfaceState(stage: String) {
                    val alt = ByteArray(1)
                    val result = connection.controlTransfer(0x81, 10, 0, data.id, alt, 1, 1000)
                    val drivers = runCatching {
                        "${NativeIp.usbDriver(connection.fileDescriptor, control.id)}/${NativeIp.usbDriver(connection.fileDescriptor, data.id)}"
                    }.getOrElse { "unavailable: ${it.message}" }
                    Log.i("HiCarUsb", "NCM $stage driver=$drivers, alt=${if (result == 1) alt[0].toInt() and 255 else -1}")
                }
                interfaceState("before claim")
                if (!connection.claimInterface(control, true)) throw IOException("Unable to claim CDC NCM control interface")
                if (!connection.claimInterface(data, true)) throw IOException("Unable to claim CDC NCM data interface")
                // Immediately restore data alternate setting to minimize the alt=0 carrier-drop window
                // caused by kernel cdc_ncm unbind before NTB control transfers.
                NativeIp.selectUsbAlternate(connection.fileDescriptor, data.id, alternate)
                interfaceState("after immediate alt=$alternate")
                val bytes = ByteArray(28)
                val size = connection.controlTransfer(0xa1, 0x80, 0, control.id, bytes, bytes.size, 1500)
                if (size < 28) throw IOException("GET_NTB_PARAMETERS failed ($size)")
                val parameters = NcmCodec.Parameters.parse(bytes)
                if (parameters.formats and 1 == 0) throw IOException("Phone does not support NTB16")
                if (parameters.formats and 2 != 0 && connection.controlTransfer(0x21, 0x84, 0, control.id, null, 0, 1000) < 0)
                    throw IOException("Unable to select NTB16")
                val inputSize = minOf(16384, parameters.inMaxSize)
                val inputSizeBytes = byteArrayOf(inputSize.toByte(), (inputSize ushr 8).toByte(), 0, 0)
                if (connection.controlTransfer(0x21, 0x86, 0, control.id, inputSizeBytes, 4, 1000) != 4)
                    throw IOException("Unable to negotiate NCM input size")
                if (capabilities and 0x10 != 0 && connection.controlTransfer(0x21, 0x8a, 0, control.id, null, 0, 1000) < 0)
                    throw IOException("Unable to disable NCM CRC mode")
                Log.i("HiCarUsb", "NCM interface=${data.id} alternate=$alternate, IN=${input.address}, OUT=${output.address}")
                if (capabilities and 1 != 0 && connection.controlTransfer(0x21, 0x43, 0x000e, control.id, null, 0, 1000) < 0)
                    throw IOException("Unable to set CDC Ethernet packet filter")
                val mac = readMac(connection, macIndex) ?: fallbackMac
                Log.i("HiCarUsb", "NCM ready parameters=$parameters, MAC=${mac.joinToString(":") { "%02x".format(it) }}")
                return UsbNcmDevice(device, connection, control, data, input, output, mac, parameters)
            } catch (e: Exception) {
                try { data?.let { connection.releaseInterface(it) } } catch (_: Exception) {}
                try { connection.releaseInterface(control) } catch (_: Exception) {}
                connection.close()
                throw e
            }
        }

        private fun readMac(connection: UsbDeviceConnection, index: Int): ByteArray? {
            if (index == 0) return null
            val bytes = ByteArray(255)
            val langs = connection.controlTransfer(0x80, 6, 0x0300, 0, bytes, bytes.size, 1000)
            val lang = if (langs >= 4) (bytes[2].toInt() and 255) or ((bytes[3].toInt() and 255) shl 8) else 0x0409
            val count = connection.controlTransfer(0x80, 6, 0x0300 or index, lang, bytes, bytes.size, 1000)
            val length = bytes[0].toInt() and 255
            if (count < 26 || bytes[1].toInt() != 3 || length !in 26..count || length % 2 != 0) return null
            val text = String(bytes, 2, length - 2, Charsets.UTF_16LE)
            if (!text.matches(Regex("[0-9a-fA-F]{12}"))) return null
            return ByteArray(6) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        }
    }
}
