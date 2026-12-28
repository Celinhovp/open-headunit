package com.hicar.explorer

import android.content.Context
import android.content.pm.PackageManager
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.IBinder
import java.io.File
import java.io.FileDescriptor
import java.lang.reflect.InvocationTargetException
import java.net.NetworkInterface
import java.util.Collections

/** Explicit, read-only checks under the receiver's real UID. Never configures an interface. */
internal object UsbNetworkCapabilityProbe {
    fun run(context: Context, report: (String) -> Unit) {
        report("uid=${android.os.Process.myUid()}; read-only; no USB claims or network changes")
        report("CONNECTIVITY_INTERNAL granted=" + (context.checkCallingOrSelfPermission(
            "android.permission.CONNECTIVITY_INTERNAL") == PackageManager.PERMISSION_GRANTED))
        check("process capabilities", report) {
            File("/proc/self/status").readLines().filter {
                it.startsWith("CapEff:") || it.startsWith("CapBnd:")
            }.joinToString("; ")
        }
        check("interfaces", report) {
            Collections.list(NetworkInterface.getNetworkInterfaces()).joinToString("; ") { iface ->
                "${iface.name}:up=${iface.isUp},addresses=" +
                    Collections.list(iface.inetAddresses).joinToString(",") { it.hostAddress.orEmpty() }
            }
        }
        check("network_management.getInterfaceConfig(lo)", report) {
            val manager = Class.forName("android.os.ServiceManager")
            val binder = manager.getMethod("getService", String::class.java)
                .invoke(null, "network_management") as? IBinder
                ?: error("network_management unavailable")
            val service = Class.forName("android.os.INetworkManagementService\$Stub")
                .getMethod("asInterface", IBinder::class.java).invoke(null, binder)
            Class.forName("android.os.INetworkManagementService")
                .getMethod("getInterfaceConfig", String::class.java).invoke(service, "lo")
            "read succeeded"
        }
        check("netd socket access", report) {
            val socket = LocalSocket()
            try {
                socket.connect(LocalSocketAddress("netd", LocalSocketAddress.Namespace.RESERVED))
                "connected; no commands sent"
            } finally { socket.close() }
        }
        // API 19 has libcore.io.Os but no public android.system.Os. Open/close only:
        // protocol 0 on AF_PACKET does not subscribe to or transmit Ethernet frames.
        socketProbe("IPv4 UDP socket", 2, 2, 17, report)
        socketProbe("AF_PACKET datagram socket", 17, 2, 0, report)
    }

    private fun socketProbe(label: String, family: Int, type: Int, protocol: Int, report: (String) -> Unit) {
        check(label, report) {
            val os = Class.forName("libcore.io.Libcore").getField("os").get(null)
            val api = Class.forName("libcore.io.Os")
            val descriptor = api.getMethod("socket", Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
                .invoke(os, family, type, protocol) as FileDescriptor
            api.getMethod("close", FileDescriptor::class.java).invoke(os, descriptor)
            "opened and closed; no traffic"
        }
    }

    private fun check(label: String, report: (String) -> Unit, block: () -> String) {
        try { report("$label: ${block()}") }
        catch (e: Exception) {
            var cause: Throwable = e
            while (cause is InvocationTargetException && cause.targetException != null) {
                cause = cause.targetException
            }
            report("$label: ${cause.javaClass.simpleName}: ${cause.message}")
        }
    }
}
