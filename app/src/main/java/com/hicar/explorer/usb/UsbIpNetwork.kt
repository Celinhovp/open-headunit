package com.hicar.explorer.usb

import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** JNI has no Android dependencies, allowing the exact socket adapters to run in host tests. */
internal object NativeIp {
    init {
        System.loadLibrary("hicar_usb_ip")
    }
    external fun create(local: Int, peer: Int, mask: Int): Long
    external fun destroy(network: Long)
    external fun input(network: Long, packet: ByteArray)
    external fun tick(network: Long)
    external fun output(network: Long, timeout: Int): ByteArray
    external fun tcp(network: Long): Long
    external fun listen(network: Long, port: Int): Long
    external fun accept(socket: Long, timeout: Int): Long
    external fun bind(socket: Long, port: Int)
    external fun connect(socket: Long, port: Int, timeout: Int)
    external fun endpoints(socket: Long): IntArray
    external fun read(socket: Long, data: ByteArray, offset: Int, length: Int, timeout: Int): Int
    external fun write(socket: Long, data: ByteArray, offset: Int, length: Int, timeout: Int)
    external fun noDelay(socket: Long, enabled: Boolean)
    external fun reuseAddress(socket: Long, enabled: Boolean)
    external fun close(socket: Long)
    external fun udp(network: Long, port: Int): Long
    external fun send(socket: Long, port: Int, data: ByteArray, offset: Int, length: Int)
    external fun receive(socket: Long, maximum: Int, timeout: Int): ByteArray
    /** Switch through usbfs so the host kernel updates endpoint state as well as the phone. */
    external fun selectUsbAlternate(fileDescriptor: Int, interfaceId: Int, alternate: Int)
    external fun usbWrite(fileDescriptor: Int, endpoint: Int, data: ByteArray, timeout: Int): Int
    external fun usbRead(fileDescriptor: Int, endpoint: Int, maximum: Int, timeout: Int): ByteArray
    external fun usbDriver(fileDescriptor: Int, interfaceId: Int): String
}

internal class UsbIpNetwork(
    val localIp: String,
    val peerIp: String,
    mask: ByteArray,
    private val sendIp: (ByteArray) -> Unit,
    private val failed: (Exception) -> Unit
) : Closeable {
    internal val id = NativeIp.create(ipNumber(InetAddress.getByName(localIp).address),
        ipNumber(InetAddress.getByName(peerIp).address), ipNumber(mask))
    private val ended = AtomicBoolean()
    private val started = AtomicBoolean()
    val isClosed: Boolean get() = ended.get()
    private var timer: Thread? = null
    private var sender: Thread? = null

    fun start() {
        check(!isClosed)
        if (!started.compareAndSet(false, true)) return
        fun runGuarded(action: () -> Unit) {
            try { action() } catch (e: Exception) { if (!isClosed) failed(e) }
        }
        timer = Thread({ runGuarded {
            while (!isClosed) { NativeIp.tick(id); Thread.sleep(10) }
        } }, "HiCar-UsbIpTimer").apply { start() }
        sender = Thread({ runGuarded {
            while (!isClosed) {
                val packet = NativeIp.output(id, 100)
                if (packet.isNotEmpty() && !isClosed) sendIp(packet)
            }
        } }, "HiCar-UsbIpSend").apply { start() }
    }

    fun input(packet: ByteArray) { if (!isClosed) NativeIp.input(id, packet) }
    fun socket(): Socket = UsbTcpSocket(this, NativeIp.tcp(id))
    fun listen(port: Int): ServerSocket = UsbTcpListener(this, NativeIp.listen(id, port))
    fun datagram(port: Int): NetworkDatagram = UsbDatagram(this, NativeIp.udp(id, port))

    override fun close() {
        if (!ended.compareAndSet(false, true)) return
        UsbTransport.detach(this)
        // Wakes native read/write/connect/accept/output waiters before interrupting Java loops.
        NativeIp.destroy(id)
        timer?.interrupt(); sender?.interrupt()
    }

    companion object {
        internal fun ipNumber(bytes: ByteArray): Int {
            require(bytes.size == 4)
            return bytes.fold(0) { value, byte -> (value shl 8) or (byte.toInt() and 255) }
        }
    }
}

internal object UsbTransport {
    private val network = AtomicReference<UsbIpNetwork?>()
    fun attach(value: UsbIpNetwork) { check(network.compareAndSet(null, value)) { "USB network already attached" } }
    fun detach(value: UsbIpNetwork) { network.compareAndSet(value, null) }
    fun requireNetwork(localIp: String): UsbIpNetwork = network.get()?.takeIf { it.localIp == localIp && !it.isClosed }
        ?: throw SocketException("USB network is no longer available")
    fun socket(localIp: String): Socket = requireNetwork(localIp).socket()
    fun listen(localIp: String, port: Int): ServerSocket = requireNetwork(localIp).listen(port)
    fun datagram(localIp: String, port: Int, usb: Boolean = false): NetworkDatagram {
        return if (usb) requireNetwork(localIp).datagram(port)
        else SystemDatagram(DatagramSocket(InetSocketAddress(localIp, port)))
    }
}

/** Both native and system UDP expose the same packet contract to media code. */
internal interface NetworkDatagram : Closeable {
    val isClosed: Boolean
    val localSocketAddress: SocketAddress?
    fun connect(address: InetAddress, port: Int)
    fun send(packet: DatagramPacket)
    fun receive(packet: DatagramPacket)
}

private class SystemDatagram(private val socket: DatagramSocket) : NetworkDatagram {
    override val isClosed get() = socket.isClosed
    override val localSocketAddress get() = socket.localSocketAddress
    override fun connect(address: InetAddress, port: Int) = socket.connect(address, port)
    override fun send(packet: DatagramPacket) = socket.send(packet)
    override fun receive(packet: DatagramPacket) = socket.receive(packet)
    override fun close() = socket.close()
}

private class UsbTcpSocket(private val network: UsbIpNetwork, private val handle: Long,
                           connected: Boolean = false) : Socket() {
    private val ended = AtomicBoolean()
    private var connectedState = connected
    private var boundState = connected
    private var timeout = 0
    private var noDelay = false
    private var reuse = false
    private var receiveSize = 256 * 1024
    private fun checkOpen() { if (isClosed) throw SocketException("USB socket is closed") }
    private fun info(): IntArray { checkOpen(); return NativeIp.endpoints(handle) }
    override fun bind(bindpoint: SocketAddress?) {
        checkOpen()
        val endpoint = bindpoint as? InetSocketAddress ?: InetSocketAddress(network.localIp, 0)
        require(endpoint.address.isAnyLocalAddress || endpoint.address.hostAddress == network.localIp)
        NativeIp.bind(handle, endpoint.port); boundState = true
    }
    override fun connect(endpoint: SocketAddress) = connect(endpoint, 0)
    override fun connect(endpoint: SocketAddress, timeout: Int) {
        checkOpen(); require(timeout >= 0)
        val target = endpoint as? InetSocketAddress ?: throw SocketException("IPv4 USB endpoint required")
        if (target.address?.hostAddress != network.peerIp) throw SocketException("USB socket can connect only to its phone")
        NativeIp.connect(handle, target.port, timeout)
        connectedState = true; boundState = true
    }
    override fun getInputStream(): InputStream {
        checkOpen()
        return object : InputStream() {
            override fun read(): Int { val one = ByteArray(1); return if (read(one) < 0) -1 else one[0].toInt() and 255 }
            override fun read(data: ByteArray, offset: Int, length: Int): Int {
                checkOpen(); checkRange(data, offset, length)
                return NativeIp.read(handle, data, offset, length, timeout)
            }
            override fun close() = this@UsbTcpSocket.close()
        }
    }
    override fun getOutputStream(): OutputStream {
        checkOpen()
        return object : OutputStream() {
            override fun write(value: Int) = write(byteArrayOf(value.toByte()))
            override fun write(data: ByteArray, offset: Int, length: Int) {
                checkOpen(); checkRange(data, offset, length)
                var sent = 0
                while (sent < length) {
                    val count = minOf(length - sent, 32768)
                    NativeIp.write(handle, data, offset + sent, count, 15000)
                    sent += count
                }
            }
            override fun close() = this@UsbTcpSocket.close()
        }
    }
    override fun getInetAddress(): InetAddress? = if (connectedState) InetAddress.getByName(network.peerIp) else null
    override fun getLocalAddress(): InetAddress = InetAddress.getByName(network.localIp)
    override fun getPort(): Int = if (connectedState && !isClosed) info()[3] else 0
    override fun getLocalPort(): Int = if (boundState && !isClosed) info()[1] else -1
    override fun getLocalSocketAddress(): SocketAddress? = if (boundState) InetSocketAddress(localAddress, localPort) else null
    override fun getRemoteSocketAddress(): SocketAddress? = if (connectedState) InetSocketAddress(inetAddress, port) else null
    override fun setSoTimeout(value: Int) { require(value >= 0); checkOpen(); timeout = value }
    override fun getSoTimeout(): Int = timeout
    override fun setTcpNoDelay(value: Boolean) { checkOpen(); NativeIp.noDelay(handle, value); noDelay = value }
    override fun getTcpNoDelay(): Boolean = noDelay
    override fun setReuseAddress(value: Boolean) { checkOpen(); NativeIp.reuseAddress(handle, value); reuse = value }
    override fun getReuseAddress(): Boolean = reuse
    // TCP flow-control windows are configured in lwipopts.h; this is only a buffer hint.
    override fun setReceiveBufferSize(value: Int) { require(value > 0); receiveSize = value }
    override fun getReceiveBufferSize(): Int = receiveSize
    override fun isClosed(): Boolean = ended.get() || network.isClosed
    override fun isConnected(): Boolean = connectedState
    override fun isBound(): Boolean = boundState
    override fun close() { if (ended.compareAndSet(false, true)) NativeIp.close(handle) }
}

private class UsbTcpListener(private val network: UsbIpNetwork, private val handle: Long) : ServerSocket() {
    private val ended = AtomicBoolean()
    private var timeout = 0
    private val port = NativeIp.endpoints(handle)[1]
    override fun accept(): Socket = UsbTcpSocket(network, NativeIp.accept(handle, timeout), connected = true)
    override fun getLocalPort(): Int = port
    override fun getInetAddress(): InetAddress = InetAddress.getByName(network.localIp)
    override fun getLocalSocketAddress(): SocketAddress = InetSocketAddress(inetAddress, port)
    override fun setSoTimeout(value: Int) { require(value >= 0); timeout = value }
    override fun getSoTimeout(): Int = timeout
    override fun isClosed(): Boolean = ended.get() || network.isClosed
    override fun isBound(): Boolean = true
    override fun close() { if (ended.compareAndSet(false, true)) NativeIp.close(handle) }
}

private class UsbDatagram(private val network: UsbIpNetwork, private val handle: Long) : NetworkDatagram {
    private val ended = AtomicBoolean()
    private val localPort = NativeIp.endpoints(handle)[1]
    private var peerPort = 0
    override val isClosed get() = ended.get() || network.isClosed
    override val localSocketAddress get() = InetSocketAddress(network.localIp, localPort)
    override fun connect(address: InetAddress, port: Int) {
        require(address.hostAddress == network.peerIp && port in 1..65535); peerPort = port
    }
    override fun send(packet: DatagramPacket) {
        if (isClosed) throw SocketException("USB datagram socket is closed")
        if (packet.address?.hostAddress != network.peerIp || packet.port !in 1..65535 ||
            (peerPort != 0 && packet.port != peerPort)) throw SocketException("UDP destination does not match USB phone")
        NativeIp.send(handle, packet.port, packet.data, packet.offset, packet.length)
    }
    override fun receive(packet: DatagramPacket) {
        if (isClosed) throw SocketException("USB datagram socket is closed")
        do {
            val data = NativeIp.receive(handle, packet.length, 0)
            val port = (data[4].toInt() and 255) * 256 + (data[5].toInt() and 255)
            if (peerPort != 0 && port != peerPort) continue
            data.copyInto(packet.data, packet.offset, 6)
            packet.address = InetAddress.getByAddress(data.copyOf(4)); packet.port = port; packet.length = data.size - 6
            return
        } while (!isClosed)
        throw SocketException("USB datagram socket is closed")
    }
    override fun close() { if (ended.compareAndSet(false, true)) NativeIp.close(handle) }
}

private fun checkRange(data: ByteArray, offset: Int, length: Int) {
    if (offset < 0 || length < 0 || offset > data.size - length) throw IndexOutOfBoundsException()
}
