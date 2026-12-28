@file:Suppress("NewApi", "InlinedApi") // Guarded by the API 21 gate in HiCarProjectionActivity / services

package com.hicar.explorer.media

import com.hicar.explorer.usb.NetworkDatagram
import com.hicar.explorer.usb.UsbTransport

import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaRecorder
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicBoolean

/**
 * MicRecorder - Virtual Microphone (VirMic) audio capture engine for HiCar / DMSDP.
 *
 * Captures audio from the physical microphone, encodes it into AAC-LC with ADTS headers
 * (as required by Huawei HiCar DMSDP FDK AAC decoder), and delivers real-time frames
 * to the DMSDP data channel.
 *
 * Includes API 19 buffer access; actual codec and microphone support is device dependent.
 */
class MicRecorder(private val context: Context) {

    companion object {
        private const val TAG = "MicRecorder"
        const val DEFAULT_SAMPLE_RATE = 16000
        const val HD_SAMPLE_RATE = 48000
        const val RTP_PORT = 50004
    }

    interface Callback {
        fun onAudioFrame(dataSessionId: Int, pcmData: ByteArray, offset: Int, length: Int)
        fun onRecordingStateChanged(isRecording: Boolean, reason: String)
    }

    var callback: Callback? = null
    var encryptPayload: ((ByteArray) -> ByteArray)? = null
    var onDiagnosticLog: ((String) -> Unit)? = null

    private var audioRecord: AudioRecord? = null
    private var aacEncoder: MediaCodec? = null
    private var recordThread: Thread? = null
    private val isRecording = AtomicBoolean(false)
    private var currentSessionId: Int = 0

    // Direct UDP Datagram RTP transmission for Huawei HiCar DMSDP
    private var udpSocket: NetworkDatagram? = null
    private var targetAddress: InetAddress? = null
    private var targetPort: Int = 0
    private var lastTargetIp: String? = null
    private var lastTargetPort: Int = 0
    private var lastLocalIp: String? = null
    private var lastUsb: Boolean = false

    @Synchronized
    fun setUdpTarget(ip: String, port: Int, localIp: String, usb: Boolean = false) {
        lastTargetIp = ip
        lastTargetPort = port
        lastLocalIp = localIp
        lastUsb = usb
        try {
            targetAddress = InetAddress.getByName(ip)
            targetPort = port
            if (udpSocket == null || udpSocket?.isClosed == true) {
                udpSocket = UsbTransport.datagram(localIp, RTP_PORT, usb).apply {
                    connect(requireNotNull(targetAddress), port)
                }
            }
            Log.i(TAG, "🎙️ VirMic UDP route: ${udpSocket?.localSocketAddress} -> $ip:$port")
            onDiagnosticLog?.invoke("[MIC] UDP route ${udpSocket?.localSocketAddress} -> $ip:$port (usb=$usb)")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to set UDP target destination: ${e.message}")
            onDiagnosticLog?.invoke("[MIC] setUdpTarget err: ${e.message}")
        }
    }

    private fun sendUdpPacket(data: ByteArray) {
        val addr = targetAddress ?: return
        val port = targetPort
        if (port <= 0) return
        try {
            val sock = udpSocket ?: throw IllegalStateException("Microphone RTP socket is not configured")
            // DMSDP consumes a transport header before RTP: 0xAB for encrypted
            // data, then BE16 length of the IV + AES-CTR ciphertext.
            val payload = requireNotNull(encryptPayload)(data)
            val datagram = ByteArray(3 + payload.size)
            datagram[0] = 0xAB.toByte()
            datagram[1] = (payload.size ushr 8).toByte()
            datagram[2] = payload.size.toByte()
            System.arraycopy(payload, 0, datagram, 3, payload.size)
            val packet = DatagramPacket(datagram, datagram.size, addr, port)
            sock.send(packet)
        } catch (e: Exception) {
            Log.e(TAG, "Error sending Mic UDP datagram frame: ${e.message}")
            onDiagnosticLog?.invoke("[MIC] sendUdp err: ${e.message}")
        }
    }

    /**
     * Start microphone recording for a given DMSDP DataSessionID.
     *
     * @param dataSessionId The session identifier from the phone's SET_PARAMETER
     * @param sampleRate Requested sample rate (typically 48000 or 16000)
     * @param channelCount 2 for stereo, 1 for mono
     * @param codec 0 for AAC-LC (Huawei HiCar standard), 1 for raw PCM
     */
    @Synchronized
    fun startRecording(
        dataSessionId: Int,
        sampleRate: Int = DEFAULT_SAMPLE_RATE,
        channelCount: Int = 1,
        codec: Int = 0
    ) {
        if (isRecording.get()) {
            if (currentSessionId == dataSessionId) {
                Log.d(TAG, "Already recording for session $dataSessionId")
                return
            }
            stopRecording()
        }

        // Check RECORD_AUDIO permission
        if (ContextCompat.checkSelfPermission(context, android.Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED) {
            Log.e(TAG, "Cannot start recording: RECORD_AUDIO permission not granted!")
            callback?.onRecordingStateChanged(false, "Microphone permission not granted")
            return
        }

        currentSessionId = dataSessionId

        if (codec != 0) {
            callback?.onRecordingStateChanged(false, "Unsupported microphone codec: $codec; AAC-LC required")
            return
        }

        val channelConfig = if (channelCount == 1) {
            AudioFormat.CHANNEL_IN_MONO
        } else {
            AudioFormat.CHANNEL_IN_STEREO
        }
        val audioFormat = AudioFormat.ENCODING_PCM_16BIT
        val bytesPerSample = 2 // 16-bit PCM = 2 bytes

        // For AAC input: 20ms chunks are ideal
        val chunkDurationMs = 20
        val chunkSize = (sampleRate * channelCount * bytesPerSample * chunkDurationMs) / 1000

        val minBufSize = AudioRecord.getMinBufferSize(sampleRate, channelConfig, audioFormat)
        if (minBufSize <= 0) {
            Log.e(TAG, "AudioRecord minBufferSize invalid ($minBufSize) for $sampleRate Hz, channels=$channelCount")
            callback?.onRecordingStateChanged(false, "AudioRecord config unsupported")
            return
        }

        val internalBufferSize = maxOf(minBufSize * 2, chunkSize * 4)

        // Try MIC first when falling back to 16kHz mono; otherwise VOICE_RECOGNITION first
        var record: AudioRecord? = null
        val sources = if (sampleRate == 16000 && channelCount == 1) {
            intArrayOf(MediaRecorder.AudioSource.MIC, MediaRecorder.AudioSource.VOICE_RECOGNITION)
        } else {
            intArrayOf(MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.MIC)
        }

        for (source in sources) {
            try {
                val candidate = AudioRecord(source, sampleRate, channelConfig, audioFormat, internalBufferSize)
                if (candidate.state == AudioRecord.STATE_INITIALIZED) {
                    record = candidate
                    Log.i(TAG, "AudioRecord initialized successfully with source=$source, rate=$sampleRate, channels=$channelCount, chunk=$chunkSize B")
                    break
                } else {
                    candidate.release()
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to initialize AudioRecord with source=$source: ${e.message}")
            }
        }

        if (record == null) {
            Log.e(TAG, "Failed to initialize any AudioRecord candidate")
            onDiagnosticLog?.invoke("[MIC] AudioRecord init failed ($sampleRate Hz, ch=$channelCount)")
            callback?.onRecordingStateChanged(false, "AudioRecord initialization failed")
            return
        }

        // This transport negotiates AAC-LC; do not claim a silent PCM fallback.
        var encoder: MediaCodec? = null
        if (codec == 0) {
            try {
                val aacBitrate = if (channelCount == 1) 64000 else 128000
                val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channelCount).apply {
                    setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                    setInteger(MediaFormat.KEY_BIT_RATE, aacBitrate)
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
                }
                val candidate = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
                encoder = candidate // Retain it for cleanup if configure/start fails.
                candidate.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                candidate.start()
                Log.i(TAG, "AAC Encoder initialized: $sampleRate Hz, channels=$channelCount, bitrate=$aacBitrate")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to initialize AAC encoder: ${e.message}", e)
                try { encoder?.release() } catch (_: Exception) {}
                record.release()
                callback?.onRecordingStateChanged(false, "AAC encoder unavailable for $sampleRate Hz / $channelCount channels")
                return
            }
        }
        val activeEncoder = requireNotNull(encoder)
        aacEncoder = activeEncoder

        try {
            record.startRecording()
        } catch (e: Exception) {
            Log.e(TAG, "startRecording failed: ${e.message}")
            record.release()
            try { encoder?.release() } catch (_: Exception) {}
            aacEncoder = null
            callback?.onRecordingStateChanged(false, "startRecording exception")
            return
        }

        audioRecord = record
        isRecording.set(true)
        val modeStr = "AAC-LC"
        callback?.onRecordingStateChanged(true, "Recording: $sampleRate Hz ${if (channelCount == 2) "Stereo" else "Mono"} ($modeStr)")

        // Background capture loop
        recordThread = Thread({
            Log.i(TAG, "🎙️ Mic capture loop started (session=$dataSessionId, chunkSize=$chunkSize, mode=$modeStr)")
            val buffer = ByteArray(chunkSize)
            var totalBytesRead = 0L
            var totalBytesSent = 0L
            var frameCount = 0
            val bufferInfo = MediaCodec.BufferInfo()

            while (isRecording.get()) {
                val read = record.read(buffer, 0, chunkSize)
                if (read > 0) {
                    totalBytesRead += read

                    // Compute max amplitude for monitoring without distorting raw speech acoustics
                    var maxAmp = 0
                    for (i in 0 until read - 1 step 2) {
                        val low = buffer[i].toInt() and 0xFF
                        val high = buffer[i + 1].toInt()
                        val originalSample = ((high shl 8) or low).toShort().toInt()
                        val abs = Math.abs(originalSample)
                        if (abs > maxAmp) maxAmp = abs
                    }

                    run {
                        // Feed clean raw PCM into MediaCodec AAC Encoder
                        try {
                            val inIndex = activeEncoder.dequeueInputBuffer(10000L)
                            if (inIndex >= 0) {
                                @Suppress("DEPRECATION")
                                val inBuffer = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                                    activeEncoder.getInputBuffer(inIndex)
                                } else {
                                    activeEncoder.inputBuffers[inIndex]
                                }
                                inBuffer?.clear()
                                inBuffer?.put(buffer, 0, read)
                                val ptsUs = (totalBytesRead - read) * 1_000_000L / (sampleRate * channelCount * bytesPerSample)
                                activeEncoder.queueInputBuffer(inIndex, 0, read, ptsUs, 0)
                            }

                            // Drain encoded AAC frames
                            while (isRecording.get()) {
                                val outIndex = activeEncoder.dequeueOutputBuffer(bufferInfo, 0L)
                                if (outIndex >= 0) {
                                    // Skip CSD codec-config headers
                                    if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                                        activeEncoder.releaseOutputBuffer(outIndex, false)
                                        continue
                                    }
                                    @Suppress("DEPRECATION")
                                    val outBuffer = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                                        activeEncoder.getOutputBuffer(outIndex)
                                    } else {
                                        activeEncoder.outputBuffers[outIndex]
                                    }
                                    if (outBuffer != null && bufferInfo.size > 0) {
                                        val aacData = ByteArray(bufferInfo.size)
                                        outBuffer.position(bufferInfo.offset)
                                        outBuffer.get(aacData, 0, bufferInfo.size)

                                        // RTP inside the encrypted DMSDP transport envelope:
                                        // [0..11]: 12-byte standard RTP Header
                                        //   byte 0: 0x80 (V=2, P=0, X=0, CC=0)
                                        //   byte 1: 0x60 (PT=96, M=0)
                                        //   bytes 2..3: 16-bit sequence number (BE)
                                        //   bytes 4..7: 32-bit 90kHz RTP timestamp (BE) = (ptsUs * 9) / 100
                                        //   bytes 8..11: DMSDP audio stream ID (1100 = virtual microphone)
                                        // [12..18]: 7-byte MPEG-4 AAC-LC ADTS Header (required by Huawei FDK AAC TT_MP4_ADTS decoder)
                                        // [19..]: Raw AAC bitstream
                                        val adtsLen = 7 + aacData.size
                                        val totalPacketLen = 12 + adtsLen
                                        val rtpPacket = ByteArray(totalPacketLen)

                                        // 1. RTP Header (12 bytes)
                                        rtpPacket[0] = 0x80.toByte()
                                        rtpPacket[1] = 0x60.toByte() // Payload Type 96
                                        val seq = frameCount and 0xFFFF
                                        rtpPacket[2] = ((seq shr 8) and 0xFF).toByte()
                                        rtpPacket[3] = (seq and 0xFF).toByte()
                                        val rtpTs = ((bufferInfo.presentationTimeUs.coerceAtLeast(0L) * 9) / 100).toInt()
                                        rtpPacket[4] = ((rtpTs shr 24) and 0xFF).toByte()
                                        rtpPacket[5] = ((rtpTs shr 16) and 0xFF).toByte()
                                        rtpPacket[6] = ((rtpTs shr 8) and 0xFF).toByte()
                                        rtpPacket[7] = (rtpTs and 0xFF).toByte()
                                        // HiCar's libmsdpmedia AudioDecode accepts SSRC 1100
                                        // (1000 + microphone stream 100), not a random SSRC.
                                        val ssrc = 1100
                                        rtpPacket[8] = ((ssrc shr 24) and 0xFF).toByte()
                                        rtpPacket[9] = ((ssrc shr 16) and 0xFF).toByte()
                                        rtpPacket[10] = ((ssrc shr 8) and 0xFF).toByte()
                                        rtpPacket[11] = (ssrc and 0xFF).toByte()

                                        // 2. Standard ADTS Header (7 bytes at offset 12)
                                        addAdtsHeader(rtpPacket, 12, adtsLen, sampleRate, channelCount)

                                        // 3. Raw AAC frame data at offset 19
                                        System.arraycopy(aacData, 0, rtpPacket, 19, aacData.size)

                                        frameCount++
                                        totalBytesSent += rtpPacket.size

                                        // Transmit directly via UDP to Huawei phone's RTP audio receiver
                                        sendUdpPacket(rtpPacket)

                                        callback?.onAudioFrame(dataSessionId, rtpPacket, 0, rtpPacket.size)

                                        if (frameCount == 1 || frameCount % 50 == 0) {
                                            Log.d(TAG, "🎙️ TX Mic RTP AAC frame #$frameCount (${rtpPacket.size} B, aac=${aacData.size} B, maxAmp=$maxAmp, target=$targetAddress:$targetPort, total=$totalBytesSent B)")
                                            onDiagnosticLog?.invoke("[MIC] TX #$frameCount (${rtpPacket.size}B, maxAmp=$maxAmp, target=$targetAddress:$targetPort)")
                                        }
                                    }
                                    activeEncoder.releaseOutputBuffer(outIndex, false)
                                } else {
                                    break
                                }
                            }
                        } catch (e: Exception) {
                            Log.w(TAG, "Error encoding AAC: ${e.message}")
                            onDiagnosticLog?.invoke("[MIC] encode err: ${e.message}")
                        }
                    }
                } else {
                    Log.w(TAG, "AudioRecord read returned code: $read")
                    if (totalBytesRead == 0L) onDiagnosticLog?.invoke("[MIC] AudioRecord.read=$read (mic busy/blocked)")
                    if (!isRecording.get()) break
                    if (totalBytesRead == 0L && (sampleRate != 16000 || channelCount != 1)) {
                        onDiagnosticLog?.invoke("[MIC] Retrying with 16000Hz Mono MIC fallback...")
                        val savedIp = lastTargetIp
                        val savedPort = lastTargetPort
                        val savedLocalIp = lastLocalIp
                        val savedUsb = lastUsb
                        Thread({
                            stopRecording()
                            if (savedIp != null && savedLocalIp != null && savedPort > 0) {
                                setUdpTarget(savedIp, savedPort, savedLocalIp, savedUsb)
                            }
                            startRecording(dataSessionId, 16000, 1, codec)
                        }, "HiCar-MicFallback").start()
                        break
                    }
                    try { Thread.sleep(50) } catch (_: InterruptedException) { break }
                }
            }
            Log.i(TAG, "🎙️ Mic capture loop stopped (total $frameCount frames, sent $totalBytesSent B, read $totalBytesRead B)")
        }, "HiCar-MicRecordThread").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    /**
     * Prepend standard 7-byte ADTS header to an AAC packet at specified offset.
     */
    private fun addAdtsHeader(packet: ByteArray, offset: Int = 0, packetLen: Int, sampleRate: Int, channels: Int) {
        val profile = 2 // AAC-LC (MPEG-4 Audio Object Type 2)
        val freqIdx = when (sampleRate) {
            96000 -> 0
            88200 -> 1
            64000 -> 2
            48000 -> 3
            44100 -> 4
            32000 -> 5
            24000 -> 6
            22050 -> 7
            16000 -> 8
            12000 -> 9
            11025 -> 10
            8000 -> 11
            7350 -> 12
            else -> 3
        }
        val chanCfg = channels // 1 or 2

        packet[offset + 0] = 0xFF.toByte()
        packet[offset + 1] = 0xF1.toByte() // MPEG-4, Layer 0, No protection (1)
        packet[offset + 2] = (((profile - 1) shl 6) or (freqIdx shl 2) or ((chanCfg shr 2) and 1)).toByte()
        packet[offset + 3] = (((chanCfg and 3) shl 6) or ((packetLen shr 11) and 3)).toByte()
        packet[offset + 4] = ((packetLen shr 3) and 0xFF).toByte()
        packet[offset + 5] = (((packetLen and 7) shl 5) or 0x1F).toByte()
        packet[offset + 6] = 0xFC.toByte()
    }

    /**
     * Stop microphone recording and release resources.
     */
    @Synchronized
    fun stopRecording() {
        if (!isRecording.getAndSet(false)) return

        Log.i(TAG, "Stopping Mic recording...")
        try {
            recordThread?.interrupt()
            recordThread = null
        } catch (_: Exception) {}

        try {
            audioRecord?.stop()
            audioRecord?.release()
        } catch (e: Exception) {
            Log.w(TAG, "Error stopping AudioRecord: ${e.message}")
        }
        audioRecord = null

        try {
            aacEncoder?.stop()
            aacEncoder?.release()
        } catch (e: Exception) {
            Log.w(TAG, "Error stopping AAC encoder: ${e.message}")
        }
        aacEncoder = null

        try {
            udpSocket?.close()
        } catch (_: Exception) {}
        udpSocket = null
        targetAddress = null
        targetPort = 0

        callback?.onRecordingStateChanged(false, "Stopped")
    }

    fun isRecording(): Boolean = isRecording.get()
}
