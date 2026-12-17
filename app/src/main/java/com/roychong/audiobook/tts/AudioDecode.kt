package com.roychong.audiobook.tts

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.SystemClock
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 把 TTS 返回的压缩音频块（Ogg Opus / FLAC / MP3 / AAC）解码成单声道 PCM16。
 *
 * 服务端用 ffmpeg 编码成 Opus 32k 后，单块体积约为裸 PCM 的 1/12；播放前在这里
 * 解码回 PCM，再交给原有的连续 AudioTrack 通道，因此变速、进度、续播逻辑不变。
 */
object AudioDecode {

    data class Decoded(val pcm: ByteArray, val sampleRate: Int)

    private const val TAG = "AudioDecode"
    private const val MAX_DECODE_MS = 60_000L
    private const val TARGET_RATE = 24_000

    /**
     * @param bytes 压缩音频完整字节（如 Ogg Opus 文件）
     * @param cacheDir 临时文件目录（MediaExtractor 只能从文件/描述符读，不能直接读内存）
     */
    fun decodeToPcm(bytes: ByteArray, cacheDir: File, contentType: String = ""): Decoded {
        cacheDir.mkdirs()
        val suffix = when {
            contentType.contains("ogg") || contentType.contains("opus") -> ".ogg"
            contentType.contains("flac") -> ".flac"
            contentType.contains("mpeg") || contentType.contains("mp3") -> ".mp3"
            contentType.contains("aac") || contentType.contains("mp4") -> ".aac"
            else -> ".bin"
        }
        val t0 = SystemClock.elapsedRealtime()
        val tmp = File.createTempFile("tts-decode-", suffix, cacheDir)
        try {
            tmp.writeBytes(bytes)
            val (pcm, rate) = decodeFile(tmp.absolutePath)
            if (pcm.isEmpty()) throw IllegalStateException("音频解码结果为空")
            // 统一到 24 kHz：Opus 解码固定输出 48 kHz，而服务端 PCM/FLAC/MP3/AAC 都是
            // 24 kHz。统一采样率后，新旧缓存块相邻播放时不用重建 AudioTrack；
            // 2:1 平均抽样同时起到简单低通的作用，听感足够。
            val result = if (rate == 48_000) {
                Decoded(downsample2x(pcm), TARGET_RATE)
            } else {
                Decoded(pcm, rate)
            }
            Log.i(
                TAG,
                "decoded ${bytes.size}B $suffix -> ${result.pcm.size}B @${result.sampleRate}Hz " +
                    "in ${SystemClock.elapsedRealtime() - t0}ms",
            )
            return result
        } finally {
            runCatching { tmp.delete() }
        }
    }

    private fun decodeFile(path: String): Pair<ByteArray, Int> {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(path)
            var track = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    track = i
                    format = f
                    break
                }
            }
            if (track < 0 || format == null) throw IllegalStateException("找不到音频轨")
            extractor.selectTrack(track)
            val mime = format.getString(MediaFormat.KEY_MIME)
                ?: throw IllegalStateException("音频轨缺少 MIME")
            var rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
            var encoding = AudioFormat.ENCODING_PCM_16BIT

            val dec = MediaCodec.createDecoderByType(mime)
            codec = dec
            dec.configure(format, null, null, 0)
            dec.start()

            val info = MediaCodec.BufferInfo()
            val out = ByteArrayOutputStream()
            var inputEos = false
            var outputEos = false
            var frames = 0
            val deadline = System.currentTimeMillis() + MAX_DECODE_MS

            while (!outputEos) {
                if (System.currentTimeMillis() > deadline) throw IllegalStateException("音频解码超时")
                var didWork = false
                if (!inputEos) {
                    // 只用 0 超时：用 10ms 超时会在每个包上空等，整块解码会拖到十几秒。
                    val inIdx = dec.dequeueInputBuffer(0)
                    if (inIdx >= 0) {
                        val buf = dec.getInputBuffer(inIdx)
                            ?: throw IllegalStateException("解码器输入缓冲为空")
                        val size = extractor.readSampleData(buf, 0)
                        if (size < 0) {
                            dec.queueInputBuffer(
                                inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                            )
                            inputEos = true
                        } else {
                            dec.queueInputBuffer(inIdx, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                        didWork = true
                    }
                }

                while (true) {
                    val outIdx = dec.dequeueOutputBuffer(info, 0)
                    if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) break
                    if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val of = dec.outputFormat
                        rate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE, rate)
                        channels = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT, channels)
                            .coerceAtLeast(1)
                        encoding = of.getInteger(
                            MediaFormat.KEY_PCM_ENCODING,
                            AudioFormat.ENCODING_PCM_16BIT,
                        )
                        didWork = true
                        continue
                    }
                    if (outIdx < 0) continue
                    didWork = true
                    if (info.size > 0) {
                        val ob = dec.getOutputBuffer(outIdx)
                        if (ob != null) {
                            ob.position(info.offset)
                            ob.limit(info.offset + info.size)
                            appendPcm(out, ob, encoding, channels)
                            frames++
                        }
                    }
                    dec.releaseOutputBuffer(outIdx, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                        outputEos = true
                        break
                    }
                }
                // 让出时间片等解码器产出下一块；sleep(1) 在手机上常被放大到 10ms，
                // 400 个包会拖到 1 秒多，yield 能显著缩短整块解码时间。
                if (!didWork) Thread.yield()
            }
            if (frames == 0) throw IllegalStateException("解码器没有输出音频")
            return out.toByteArray() to rate
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }

    /** 把解码器输出转成小端 PCM16 单声道（多声道时按帧求平均）。 */
    private fun appendPcm(
        out: ByteArrayOutputStream,
        buf: ByteBuffer,
        encoding: Int,
        channels: Int,
    ) {
        val bb = buf.order(ByteOrder.LITTLE_ENDIAN)
        val ch = channels.coerceAtLeast(1)
        when (encoding) {
            AudioFormat.ENCODING_PCM_16BIT -> {
                val frameBytes = 2 * ch
                val nFrames = bb.remaining() / frameBytes
                if (nFrames <= 0) return
                val res = ByteBuffer.allocate(nFrames * 2).order(ByteOrder.LITTLE_ENDIAN)
                for (i in 0 until nFrames) {
                    var acc = 0
                    for (c in 0 until ch) acc += bb.short.toInt()
                    res.putShort((acc / ch).toShort())
                }
                out.write(res.array())
            }
            AudioFormat.ENCODING_PCM_FLOAT -> {
                val frameBytes = 4 * ch
                val nFrames = bb.remaining() / frameBytes
                if (nFrames <= 0) return
                val res = ByteBuffer.allocate(nFrames * 2).order(ByteOrder.LITTLE_ENDIAN)
                for (i in 0 until nFrames) {
                    var acc = 0f
                    for (c in 0 until ch) acc += bb.float
                    val v = (acc / ch).coerceIn(-1f, 1f)
                    res.putShort((v * 32767f).toInt().toShort())
                }
                out.write(res.array())
            }
            AudioFormat.ENCODING_PCM_8BIT -> {
                val nFrames = bb.remaining() / ch
                if (nFrames <= 0) return
                val res = ByteBuffer.allocate(nFrames * 2).order(ByteOrder.LITTLE_ENDIAN)
                for (i in 0 until nFrames) {
                    var acc = 0
                    for (c in 0 until ch) acc += (bb.get().toInt() and 0xff) - 128
                    val v = (acc / ch) shl 8
                    res.putShort(v.coerceIn(-32768, 32767).toShort())
                }
                out.write(res.array())
            }
            else -> throw IllegalStateException("不支持的 PCM 编码: $encoding")
        }
    }

    /** 48 kHz → 24 kHz：相邻两个采样取平均。 */
    private fun downsample2x(pcm: ByteArray): ByteArray {
        val nIn = pcm.size / 2
        val nOut = nIn / 2
        val src = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN)
        val dst = ByteBuffer.allocate(nOut * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until nOut) {
            val a = src.short.toInt()
            val b = src.short.toInt()
            dst.putShort(((a + b) / 2).toShort())
        }
        return dst.array()
    }
}
