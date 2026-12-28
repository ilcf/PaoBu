package com.ilcf.paobu

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.sin

/**
 * 节拍器：用 AudioTrack 连续写入 PCM，节拍间隔精确到采样点。
 * 节拍音来自语音包里的 4 种音效（sfx_tick1–4）；语音包缺失时用合成的 tick。
 * 不申请音频焦点，所以可以和 QQ音乐 / 网易云 等其他 App 的音乐同时播放。
 */
class Metronome(ctx: Context, private val cadence: Int, volume: Int, sound: Int) {
    private val sr: Int
    private val click: ShortArray
    @Volatile private var alive = true
    @Volatile private var paused = false
    private val track: AudioTrack
    private val thread: Thread

    init {
        val sample = if (VoicePack.load(ctx)) VoicePack.clip("sfx_tick${sound.coerceIn(0, 3) + 1}") else null
        if (sample != null && sample.isNotEmpty()) {
            sr = VoicePack.sampleRate
            val maxLen = (sr * 60.0 / cadence * 0.8).toInt()   // 不超过一拍
            click = if (sample.size > maxLen) sample.copyOf(maxLen) else sample
        } else {
            sr = 44100
            click = synthClick(sr)
        }
        val minBuf = AudioTrack.getMinBufferSize(sr, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sr)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(max(minBuf, sr / 5 * 2))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        track.setVolume(volume / 100f)
        thread = Thread({ loop() }, "metronome")
    }

    private fun synthClick(rate: Int): ShortArray {
        val n = (rate * 0.06).toInt()
        return ShortArray(n) { i ->
            val t = i / rate.toDouble()
            val att = if (i < 130) i / 130.0 else 1.0
            val env = exp(-t / 0.012) * att * (if (i > n - 64) (n - i) / 64.0 else 1.0)
            val v = (sin(2 * PI * 1900 * t) + 0.25 * sin(2 * PI * 3800 * t)) * env * 0.75
            (v.coerceIn(-1.0, 1.0) * 32767).toInt().toShort()
        }
    }

    private fun loop() {
        try {
            val period = sr * 60.0 / cadence
            var next = 0.0
            var pos = 0L
            var ci = -1
            val n = sr / 20
            val buf = ShortArray(n)
            while (alive) {
                if (paused) { Thread.sleep(20); continue }
                for (i in 0 until n) {
                    val frame = pos + i
                    if (frame >= next) { ci = 0; next += period }
                    if (ci in click.indices) { buf[i] = click[ci]; ci++ } else buf[i] = 0
                }
                track.write(buf, 0, n)
                pos += n
            }
        } catch (_: Throwable) {
        }
    }

    fun start() { track.play(); thread.start() }
    fun pause() { paused = true; runCatching { track.pause() } }
    fun resume() { runCatching { track.play() }; paused = false }
    fun stop() {
        alive = false
        paused = false
        runCatching { thread.join(600) }
        runCatching { track.stop() }
        runCatching { track.release() }
    }
}
