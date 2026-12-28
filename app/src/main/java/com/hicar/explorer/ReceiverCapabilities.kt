@file:Suppress("NewApi", "InlinedApi") // Guarded by the API 21 gate in HiCarProjectionActivity / services

package com.hicar.explorer

import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodecList
import android.os.Build

/** Read-only diagnostics using APIs available on KitKat; never starts recording. */
internal object ReceiverCapabilities {
    @Suppress("DEPRECATION")
    fun describe(context: Context): List<String> {
        val result = mutableListOf("Android ${Build.VERSION.RELEASE}, API ${Build.VERSION.SDK_INT}, ${Build.MANUFACTURER} ${Build.MODEL}")
        val pm = context.packageManager
        result += "Features: Bluetooth=${pm.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH)}, " +
            "BLE=${pm.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)}, " +
            "P2P=${pm.hasSystemFeature(PackageManager.FEATURE_WIFI_DIRECT)}, " +
            "microphone=${pm.hasSystemFeature(PackageManager.FEATURE_MICROPHONE)}"
        result += "BLE discovery: ${if (Build.VERSION.SDK_INT >= 21) "framework advertising API available; hardware support still required" else "no public advertising API; legacy discovery needs validation"}"
        if (Build.VERSION.SDK_INT < 21) result += LegacyBleProbe.describe(context)
        try {
            for (index in 0 until MediaCodecList.getCodecCount()) {
                val codec = MediaCodecList.getCodecInfoAt(index)
                for (type in codec.supportedTypes) {
                    if (!type.equals("video/avc", true) && !type.equals("audio/mp4a-latm", true)) continue
                    if (type.equals("video/avc", true) && codec.isEncoder) continue
                    val profiles = codec.getCapabilitiesForType(type).profileLevels
                        .joinToString { "${it.profile}/${it.level}" }
                    result += "Codec: ${codec.name}, $type, ${if (codec.isEncoder) "encoder" else "decoder"}, profile/level=[$profiles]"
                }
            }
        } catch (e: Exception) {
            result += "Codec enumeration failed: ${e.javaClass.simpleName}"
        }
        for (rate in intArrayOf(16000, 48000)) {
            try {
                val size = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                result += "Mono PCM16 $rate Hz minimum buffer=$size (format query only; microphone access unverified)"
            } catch (e: Exception) {
                result += "Recording format query failed at $rate Hz: ${e.javaClass.simpleName}"
            }
        }
        return result
    }
}
