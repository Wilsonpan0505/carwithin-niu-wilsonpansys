package com.example.carwithin

import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.util.Log
import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue

internal class BrowserAudioFeed {
    private val listeners = mutableSetOf<ArrayBlockingQueue<ByteArray>>()

    @Synchronized fun join() = ArrayBlockingQueue<ByteArray>(12).also { listeners.add(it) }
    @Synchronized fun leave(queue: ArrayBlockingQueue<ByteArray>) { listeners.remove(queue) }

    @Synchronized
    fun send(rate: Int, channels: Int, pcm: ByteArray) {
        if (listeners.isEmpty()) return
        val packet = ByteBuffer.allocate(12 + pcm.size).putInt(rate).putInt(channels)
            .putInt(pcm.size).put(pcm).array()
        listeners.forEach { queue ->
            if (!queue.offer(packet)) {
                queue.poll()
                queue.offer(packet)
            }
        }
    }
}

internal class CarLifeAudio(
    private val browser: BrowserAudioFeed?,
    private val navigation: Boolean,
    private val excludeFromCapture: Boolean = false,
    private val physicalOutput: (() -> AudioDeviceInfo?)? = null,
) {
    private var rate = 0
    private var channels = 0
    private var track: PhoneAudioOutput? = null
    private var codec: MediaCodec? = null
    private var closed = false
    @Volatile private var enabled = true
    private var reportedFailure = false

    fun setEnabled(value: Boolean) {
        enabled = value
        if (!value) pause()
    }

    @Synchronized
    fun configure(sampleRate: Int, channelConfig: Int, sampleFormat: Int) {
        if (closed) return
        reset()
        val count = when (channelConfig) {
            1, AudioFormat.CHANNEL_OUT_MONO -> 1
            2, AudioFormat.CHANNEL_OUT_STEREO -> 2
            else -> 0
        }
        if (sampleRate !in rates || count == 0 || sampleFormat !in listOf(16, AudioFormat.ENCODING_PCM_16BIT)) {
            Log.w("CarWithinAudio", "不支持的音频参数: ${sampleRate}/${channelConfig}/${sampleFormat}")
            return
        }
        channels = count
        rate = sampleRate
        reportedFailure = false
        Log.i("CarWithinAudio", "CarLife ${if (navigation) "导航" else "媒体"}音频已协商: ${rate} Hz / ${channels} 声道")
    }

    @Synchronized
    fun accept(bytes: ByteArray, aac: Boolean) {
        if (!enabled || closed || rate == 0 || bytes.isEmpty() || bytes.size > 65536) return
        try {
            if (aac) decode(bytes) else play(bytes)
        } catch (failure: Exception) {
            if (!reportedFailure) {
                Log.w("CarWithinAudio", "CarLife 音频播放失败", failure)
                reportedFailure = true
            }
        }
    }

    private fun decode(bytes: ByteArray) {
        val decoder = codec ?: MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).also { next ->
            try {
                val index = rates.indexOf(rate)
                val config = byteArrayOf((16 or (index shr 1)).toByte(),
                    (((index and 1) shl 7) or (channels shl 3)).toByte())
                val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, channels)
                format.setInteger(MediaFormat.KEY_IS_ADTS, 1)
                format.setByteBuffer("csd-0", ByteBuffer.wrap(config))
                next.configure(format, null, null, 0)
                next.start()
                codec = next
            } catch (failure: Exception) {
                next.release()
                throw failure
            }
        }
        val input = decoder.dequeueInputBuffer(5000)
        if (input >= 0) {
            val buffer = checkNotNull(decoder.getInputBuffer(input))
            buffer.clear()
            val size = if (bytes.size <= buffer.remaining()) bytes.size else 0
            if (size > 0) buffer.put(bytes)
            decoder.queueInputBuffer(input, 0, size, System.nanoTime() / 1000, 0)
        }
        val info = MediaCodec.BufferInfo()
        while (true) {
            val index = decoder.dequeueOutputBuffer(info, 0)
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val format = decoder.outputFormat
                val outputRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                val outputChannels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                if (outputRate !in rates || outputChannels !in 1..2) return
                if (rate != outputRate || channels != outputChannels) {
                    track?.close()
                    track = null
                    rate = outputRate
                    channels = outputChannels
                }
                continue
            }
            if (index < 0) return
            try {
                decoder.getOutputBuffer(index)?.let { data ->
                    if (info.size > 0) {
                        data.position(info.offset)
                        data.limit(info.offset + info.size)
                        play(ByteArray(info.size).also { data.get(it) })
                    }
                }
            } finally { decoder.releaseOutputBuffer(index, false) }
        }
    }

    private fun play(pcm: ByteArray) {
        if (pcm.size % (channels * 2) != 0) return
        if (browser != null) {
            browser.send(rate, channels, pcm)
            return
        }
        val player = track ?: PhoneAudioOutput(createTrack()).also { track = it }
        player.send(pcm)
    }

    private fun createTrack(): AudioTrack {
        val mask = if (channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val min = AudioTrack.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT)
        check(min > 0) { "不支持的输出格式" }
        val usage = if (navigation) AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE else AudioAttributes.USAGE_MEDIA
        val attributes = AudioAttributes.Builder().setUsage(usage)
        // CarWith captures the source mix. Keep our replay out of that same mix.
        if (excludeFromCapture && Build.VERSION.SDK_INT >= 29) {
            attributes.setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_NONE)
        }
        val bytesPerSecond = rate * channels * 2
        // Half-second buffer: CarWith sends ~80ms PCM packets, a 100ms buffer underruns.
        val targetBuffer = maxOf(min * 3, bytesPerSecond / 2)
        val output = AudioTrack.Builder()
            .setAudioAttributes(attributes.build())
            .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(rate).setChannelMask(mask).build())
            .setBufferSizeInBytes(targetBuffer)
            .setTransferMode(AudioTrack.MODE_STREAM).build()
        if (Build.VERSION.SDK_INT >= 31) {
            // We prime the stream ourselves; don't wait for a second half-buffer before starting.
            runCatching { output.setStartThresholdInFrames(1) }
        }
        physicalOutput?.invoke()?.let { device ->
            val accepted = output.setPreferredDevice(device)
            Log.i("CarWithinAudio", "本机音频输出偏好类型 ${device.type}，系统接受：$accepted")
        }
        return output
    }

    @Synchronized
    fun pause() {
        track?.close()
        track = null
    }

    @Synchronized
    fun reset() {
        pause()
        codec?.release()
        codec = null
        rate = 0
    }

    @Synchronized
    fun close() {
        closed = true
        reset()
    }

    private companion object {
        val rates = listOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350)
    }
}


/** AudioTrack backpressure stays off the CarLife socket thread. */
private class PhoneAudioOutput(private val track: AudioTrack) : AutoCloseable {
    private val queue = ArrayBlockingQueue<ByteArray>(32)
    private val bytesPerSecond = track.sampleRate * track.channelCount * 2
    private val bufferBytes = track.bufferCapacityInFrames.coerceAtLeast(1) * track.channelCount * 2
    private val prebufferTarget =
        minOf(maxOf(bytesPerSecond * 150 / 1000, bufferBytes / 2), bufferBytes * 3 / 4)
    @Volatile private var closed = false
    private val worker = Thread(::play, "CarWithin phone audio").apply { start() }

    fun send(pcm: ByteArray) {
        if (closed) return
        if (!queue.offer(pcm)) {
            queue.poll()
            queue.offer(pcm)
        }
    }

    private fun play() {
        runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO) }
        try {
            var playing = false
            var buffered = 0
            var lastRoute = -1
            while (!closed) {
                val frame = queue.take()
                val written = track.write(frame, 0, frame.size, AudioTrack.WRITE_BLOCKING)
                if (written < 0 && !closed) {
                    Log.w("CarWithinAudio", "手机 AudioTrack 写入失败: $written")
                    break
                }
                buffered += frame.size
                // Prebuffer before playing so 80ms packets don't underrun into silence.
                if (!playing && buffered >= prebufferTarget) {
                    track.play()
                    playing = true
                }
                val route = track.routedDevice?.type ?: -1
                if (route != lastRoute) {
                    lastRoute = route
                    Log.i("CarWithinAudio", "手机音频路由类型 $route，写入 $written / ${frame.size} 字节")
                }
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (failure: IllegalStateException) {
            if (!closed) Log.w("CarWithinAudio", "手机音频输出异常", failure)
        } finally {
            closed = true
            track.release()
        }
    }

    override fun close() {
        closed = true
        // Pausing unblocks a pending blocking write before the worker releases the track.
        runCatching { track.pause() }
        worker.interrupt()
    }
}
