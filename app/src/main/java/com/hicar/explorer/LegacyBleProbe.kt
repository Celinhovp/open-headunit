package com.hicar.explorer

import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.content.pm.PackageManager
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy

/** Read-only KitKat hidden-API probe. Never changes the adapter or advertising data. */
internal object LegacyBleProbe {
    /** Explicit diagnostic only; uses the same identity as the installed app. */
    fun testAdvertising(report: (String) -> Unit) {
        var adapter: BluetoothAdapter? = null
        var callback: Any? = null
        var callbackType: Class<*>? = null
        var accepted = false
        try {
            adapter = BluetoothAdapter.getDefaultAdapter() ?: error("No Bluetooth adapter")
            callbackType = Class.forName("android.bluetooth.BluetoothAdapter\$AdvertiseCallback")
            callback = Proxy.newProxyInstance(callbackType.classLoader, arrayOf(callbackType)) { proxy, method, args ->
                when (method.name) {
                    "equals" -> proxy === args?.get(0)
                    "hashCode" -> System.identityHashCode(proxy)
                    "toString" -> "HiCar legacy advertising diagnostic"
                    else -> { report("Hidden advertising callback ${method.name}: status=${args?.firstOrNull()}"); null }
                }
            }
            val scanData = BluetoothAdapter::class.java.getMethod("getAdvScanData").invoke(adapter)
            report("Hidden getAdvScanData returned ${if (scanData == null) "null" else "an object"}")
            accepted = BluetoothAdapter::class.java.getMethod("startAdvertising", callbackType)
                .invoke(adapter, callback) == true
            report("Hidden startAdvertising accepted=$accepted; external discovery still unverified")
            if (accepted) Thread.sleep(3000)
        } catch (e: Exception) {
            val cause = if (e is InvocationTargetException) e.targetException else e
            report("Hidden advertising attempt failed: ${cause.javaClass.simpleName}")
            cause.stackTrace.take(4).forEach { report("Hidden advertising location: ${it.className}.${it.methodName}:${it.lineNumber}") }
        } finally {
            if (accepted && adapter != null && callbackType != null && callback != null) {
                try {
                    BluetoothAdapter::class.java.getMethod("stopAdvertising", callbackType).invoke(adapter, callback)
                    report("Hidden diagnostic advertising stopped")
                } catch (_: Exception) { report("Hidden diagnostic stop failed") }
            }
        }
    }

    fun describe(context: Context): List<String> {
        val result = mutableListOf<String>()
        val adapterClass = BluetoothAdapter::class.java
        fun method(type: Class<*>, name: String, vararg args: Class<*>) {
            try {
                type.getMethod(name, *args)
                result += "Legacy BLE API ${type.simpleName}.$name: present"
            } catch (_: NoSuchMethodException) {
                result += "Legacy BLE API ${type.simpleName}.$name: absent"
            } catch (e: Exception) {
                result += "Legacy BLE API ${type.simpleName}.$name: ${e.javaClass.simpleName}"
            }
        }
        method(adapterClass, "getAdvScanData")
        try {
            val callback = Class.forName("android.bluetooth.BluetoothAdapter\$AdvertiseCallback")
            method(adapterClass, "startAdvertising", callback)
            method(adapterClass, "stopAdvertising", callback)
            val data = Class.forName("android.bluetooth.BluetoothAdvScanData")
            method(data, "setServiceData", ByteArray::class.java)
        } catch (e: ClassNotFoundException) {
            result += "Legacy BLE callback/data classes: absent (${e.message})"
        } catch (e: LinkageError) {
            result += "Legacy BLE callback/data classes: ${e.javaClass.simpleName}"
        }
        val granted = context.checkCallingOrSelfPermission("android.permission.BLUETOOTH_PRIVILEGED") ==
            PackageManager.PERMISSION_GRANTED
        result += "BLUETOOTH_PRIVILEGED granted to this app=$granted; reflection does not grant permissions"
        // This query crosses Binder on AOSP 4.4 and checks the same privileged
        // permission as startAdvertising. It does not start/stop an advertiser.
        try {
            val adapter = BluetoothAdapter.getDefaultAdapter()
            if (adapter == null || !adapter.isEnabled) {
                result += "Legacy BLE state query: skipped (Bluetooth unavailable or disabled)"
            } else {
                val state = adapterClass.getMethod("isAdvertising").invoke(adapter)
                result += "Legacy BLE state query: accepted, advertising=$state; TX capability still unverified"
            }
        } catch (e: InvocationTargetException) {
            result += "Legacy BLE state query: ${e.targetException.javaClass.simpleName}"
            // Class/method locations only; avoid dumping adapter identities or data.
            e.targetException.stackTrace.take(4).forEach {
                result += "Legacy BLE query location: ${it.className}.${it.methodName}:${it.lineNumber}"
            }
        } catch (_: NoSuchMethodException) {
            result += "Legacy BLE state query: hidden method absent"
        } catch (e: Exception) {
            result += "Legacy BLE state query: ${e.javaClass.simpleName}"
        } catch (e: LinkageError) {
            result += "Legacy BLE state query: ${e.javaClass.simpleName}"
        }
        return result
    }
}
