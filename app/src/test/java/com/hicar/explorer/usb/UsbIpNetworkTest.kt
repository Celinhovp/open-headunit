package com.hicar.explorer.usb

import com.hicar.explorer.NearbyStreamReader
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeNotNull
import org.junit.Before
import org.junit.Test
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Runs the production JNI bridge and Socket adapters against independent IPv4 wire packets. */
class UsbIpNetworkTest {
    private val host = "192.168.66.2"
    private val peer = "192.168.66.1"
    private val outgoing = LinkedBlockingQueue<ByteArray>()
    private val failures = LinkedBlockingQueue<Exception>()
    private val executor = Executors.newCachedThreadPool()
    private lateinit var network: UsbIpNetwork

    @Before fun start() {
        assumeNotNull(System.getProperty("hicar.usb.native.path"))
        network = UsbIpNetwork(host, peer, hex("ffffff00"), { outgoing.add(it) }, { failures.add(it) })
        UsbTransport.attach(network)
        network.start()
    }
    @After fun finish() {
        if (::network.isInitialized) network.close()
        executor.shutdownNow()
        assertTrue("IP timer/sender failed: $failures", failures.isEmpty())
    }

    @Test fun incomingSocketPreservesAddressesAndFullDuplexStreams() {
        UsbTransport.listen(host, 8899).use { listener ->
            network.input(tcp(40000,8899,1000,0,2))
            val synack = packet()
            val ack = number(synack,24)+1
            network.input(tcp(40000,8899,1001,ack,16))
            listener.soTimeout = 500
            listener.accept().use { socket ->
                assertEquals(host, socket.localAddress.hostAddress)
                assertEquals(peer, socket.inetAddress.hostAddress)
                assertEquals(8899, socket.localPort)
                assertEquals(40000, socket.port)
                socket.soTimeout = 500
                network.input(tcp(40000,8899,1001,ack,24,"hello".toByteArray()))
                val buffer = ByteArray(5)
                assertEquals(2, socket.getInputStream().read(buffer,0,2))
                assertEquals(3, socket.getInputStream().read(buffer,2,3))
                assertEquals("hello", String(buffer))
                socket.getOutputStream().write("reply".toByteArray())
                val response = packet(payloadOnly = true)
                val header = 20+(response[32].toInt() ushr 4 and 15)*4
                assertEquals("reply",String(response.copyOfRange(header,response.size)))
                network.input(tcp(40000,8899,1006,ack+5,17))
                assertEquals(-1,socket.getInputStream().read())
            }
        }
    }

    @Test fun dynamicListenerAndOutgoingSocketUseTheNativeNetwork() {
        network.listen(0).use { dynamic -> assertTrue(dynamic.localPort in 1..65535) }
        UsbTransport.socket(host).use { socket ->
            socket.reuseAddress = true
            socket.bind(InetSocketAddress(host,50000))
            socket.tcpNoDelay = true
            val connect = executor.submit { socket.connect(InetSocketAddress(peer,43210),500) }
            val syn = packet()
            assertEquals(50000,word(syn,20)); assertEquals(43210,word(syn,22))
            network.input(tcp(43210,50000,900,number(syn,24)+1,18))
            connect.get(1,TimeUnit.SECONDS)
            assertTrue(socket.isConnected)
            assertEquals(43210,socket.port)
            socket.soTimeout = 30
            try { socket.getInputStream().read(); fail("Expected read timeout") }
            catch (_: SocketTimeoutException) { }
        }
        UsbTransport.socket(host).use { socket ->
            try { socket.connect(InetSocketAddress("192.168.66.9",8899)); fail("Foreign endpoint allowed") }
            catch (_: SocketException) { }
        }
    }

    @Test fun authenticationReaderSurvivesTcpFragmentationAndCoalescedRecords() {
        network.listen(8899).use { listener ->
            network.input(tcp(40000,8899,1000,0,2))
            val ack = number(packet(),24)+1
            network.input(tcp(40000,8899,1001,ack,16))
            listener.soTimeout = 500
            listener.accept().use { socket ->
                socket.soTimeout = 500
                val ccmp = hex("7f808080805d82")
                val json = "{\"operation\":\"auth\"}".toByteArray()
                val first = ccmp.copyOfRange(0,3)
                val rest = ccmp.copyOfRange(3,ccmp.size)+json
                network.input(tcp(40000,8899,1001,ack,24,first))
                network.input(tcp(40000,8899,1004,ack,24,rest))
                val stream = socket.getInputStream().buffered()
                val reader = NearbyStreamReader()
                assertArrayEquals(ccmp,reader.read(stream))
                assertArrayEquals(json,reader.read(stream))
            }
        }
    }

    @Test fun udpAdapterReceivesTruncatesAndSendsToOnlyItsPeer() {
        UsbTransport.datagram(host,5002,usb = true).use { socket ->
            socket.connect(InetAddress.getByName(peer),40002)
            val buffer = ByteArray(16)
            val incoming = DatagramPacket(buffer,4,3)
            val receive = executor.submit { socket.receive(incoming) }
            network.input(udp(40002,5002,"abcdef".toByteArray()))
            receive.get(1,TimeUnit.SECONDS)
            assertEquals(3,incoming.length)
            assertEquals("abc",String(buffer,4,3))
            assertEquals(peer,incoming.address.hostAddress)
            assertEquals(40002,incoming.port)
            val data = "voice".toByteArray()
            socket.send(DatagramPacket(data,data.size,InetAddress.getByName(peer),40002))
            val response = packet()
            assertEquals(17,response[9].toInt())
            assertEquals(5002,word(response,20)); assertEquals(40002,word(response,22))
            assertEquals("voice",String(response.copyOfRange(28,response.size)))
        }
    }

    @Test fun closingNetworkWakesAcceptAndUdpReceiveAndRejectsStaleHandles() {
        val listener = network.listen(8899)
        val udp = network.datagram(5002)
        val accepted = executor.submit<Boolean> {
            try { listener.accept(); false } catch (_: SocketException) { true }
        }
        val received = executor.submit<Boolean> {
            try { udp.receive(DatagramPacket(ByteArray(50),50)); false } catch (_: SocketException) { true }
        }
        network.close()
        assertTrue(accepted.get(1,TimeUnit.SECONDS))
        assertTrue(received.get(1,TimeUnit.SECONDS))
        assertTrue(listener.isClosed); assertTrue(udp.isClosed)
        try { UsbTransport.socket(host); fail("Stale USB route allowed") } catch (_: SocketException) { }
        listener.close(); udp.close()
        // Reusing the same address and fixed port must not reuse the old socket identity.
        network = UsbIpNetwork(host,peer,hex("ffffff00"),{ outgoing.add(it) },{ failures.add(it) })
        UsbTransport.attach(network)
        network.start()
        network.listen(8899).use { assertEquals(8899,it.localPort) }
    }

    @Test fun duplicatePortFailsWithoutDamagingTheExistingListener() {
        network.listen(8899).use { listener ->
            try { network.listen(8899); fail("Duplicate listener allowed") } catch (_: SocketException) { }
            network.input(tcp(40000,8899,1000,0,2))
            val synack=packet()
            network.input(tcp(40000,8899,1001,number(synack,24)+1,16))
            listener.soTimeout = 500
            listener.accept().use { assertEquals(40000,it.port) }
        }
    }

    private fun packet(payloadOnly: Boolean = false): ByteArray {
        val until=System.nanoTime()+TimeUnit.SECONDS.toNanos(2)
        while(System.nanoTime()<until) {
            val p=outgoing.poll(100,TimeUnit.MILLISECONDS) ?: continue
            if(payloadOnly && p[9].toInt()==6 && p.size<=20+(p[32].toInt() ushr 4 and 15)*4) continue
            return p
        }
        throw AssertionError("No native output packet")
    }
    private fun tcp(source: Int,dest: Int,seq: Long,ack: Long,flags: Int,data: ByteArray = byteArrayOf()): ByteArray {
        val segment=ByteArray(20+data.size)
        put16(segment,0,source); put16(segment,2,dest); put32(segment,4,seq); put32(segment,8,ack)
        segment[12]=0x50; segment[13]=flags.toByte(); put16(segment,14,65535)
        data.copyInto(segment,20)
        val pseudo=0xc0a8+0x4201+0xc0a8+0x4202+6+segment.size
        put16(segment,16,checksum(segment,0,segment.size,pseudo))
        return ip(6,segment)
    }
    private fun udp(source: Int,dest: Int,data: ByteArray): ByteArray {
        val segment=ByteArray(8+data.size)
        put16(segment,0,source); put16(segment,2,dest); put16(segment,4,segment.size); data.copyInto(segment,8)
        return ip(17,segment)
    }
    private fun ip(protocol: Int,data: ByteArray): ByteArray {
        val p=ByteArray(20+data.size); p[0]=0x45; p[8]=64; p[9]=protocol.toByte()
        put16(p,2,p.size); hex("c0a84201c0a84202").copyInto(p,12)
        put16(p,10,checksum(p,0,20)); data.copyInto(p,20); return p
    }
    private fun checksum(p: ByteArray,offset: Int,size: Int,initial: Int=0): Int {
        var sum=initial
        for(i in 0 until size step 2) sum+=(p[offset+i].toInt() and 255)*256+if(i+1<size) p[offset+i+1].toInt() and 255 else 0
        while(sum>65535) sum=(sum and 65535)+(sum ushr 16)
        return sum xor 65535
    }
    private fun word(b: ByteArray,p: Int)=(b[p].toInt() and 255)*256+(b[p+1].toInt() and 255)
    private fun number(b: ByteArray,p: Int)=(word(b,p).toLong() shl 16) or word(b,p+2).toLong()
    private fun put16(b: ByteArray,p: Int,v: Int) { b[p]=(v ushr 8).toByte(); b[p+1]=v.toByte() }
    private fun put32(b: ByteArray,p: Int,v: Long) { put16(b,p,(v ushr 16).toInt()); put16(b,p+2,v.toInt()) }
    private fun hex(s: String)=s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}
