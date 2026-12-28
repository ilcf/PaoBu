package com.ilcf.paobu

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.ToneGenerator
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt

/**
 * 一句播报：同时记下语音包片段（keys）和对应文字（text）。
 * 有语音包时按 keys 拼接播放；没有时把 text 交给系统 TTS。
 * 片段清单见 tools/build_pack.py。
 */
class Utter {
    val keys = mutableListOf<String>()
    val text = StringBuilder()

    /** 固定短语，key 就是文字本身，如 "开始跑步" */
    fun w(phrase: String) = apply { keys += phrase; text.append(phrase) }
    fun comma() = apply { keys += ","; text.append('，') }
    fun stop() = apply { keys += "."; text.append('。') }
    fun sfx(name: String) = apply { keys += "sfx_$name"; keys += "," }

    /** 整数 0–999：一百七十八 / 一百零五 / 二百 */
    fun num(n: Int) = apply {
        text.append(n)
        val v = n.coerceIn(0, 999)
        if (v < 100) {
            keys += "n$v"
            return@apply
        }
        val h = v / 100
        val r = v % 100
        if (h == 1) {
            keys += "n100"
        } else {
            keys += "n$h"; keys += "百"
        }
        if (r in 1..9) {
            keys += "n0"; keys += "n$r"
        } else if (r in 10..19) {
            keys += "n1"; keys += "n$r"
        } else if (r >= 20) {
            keys += "n$r"
        }
    }

    /** 数量里的 2 读“两” */
    private fun qty(n: Int) {
        if (n == 2) {
            keys += "两"; text.append(2)
        } else {
            num(n)
        }
    }

    /** 时长：4分37秒 / 1小时2分 */
    fun dur(sec: Double) = apply {
        val s = sec.roundToInt().coerceAtLeast(0)
        val h = s / 3600
        val m = (s % 3600) / 60
        val ss = s % 60
        if (h > 0) { qty(h); keys += "小时"; text.append("小时") }
        if (m > 0) { qty(m); keys += "分"; text.append("分") }
        if (ss > 0 || (h == 0 && m == 0)) { qty(ss); keys += "秒"; text.append("秒") }
    }

    /** 秒数差：小于 60 秒读“8秒”，否则读时长 */
    fun secs(n: Int) = dur(n.toDouble())

    /** 距离：5公里 / 5公里120米（按 10 米取整） */
    fun km(d: Double) = apply {
        val m = ((d * 1000) / 10).roundToInt() * 10
        val k = m / 1000
        val rest = m % 1000
        if (k > 0) { qty(k); keys += "公里"; text.append("公里") }
        if (rest > 0 || k == 0) { num(rest); keys += "米"; text.append("米") }
    }

    /** 米数（按 10 米取整） */
    fun meters(m: Int) = apply { num(((m + 5) / 10 * 10).coerceIn(0, 999)); keys += "米"; text.append("米") }
}

/** 语音包：assets/voice.pcm（16 位单声道 PCM）+ voice.idx（key → 偏移、长度） */
object VoicePack {
    @Volatile var loaded = false
        private set
    var sampleRate = 24000
        private set
    private var pcm = ShortArray(0)
    private val index = HashMap<String, IntArray>()

    @Synchronized
    fun load(ctx: Context): Boolean {
        if (loaded) return true
        return try {
            ctx.assets.open("voice.idx").bufferedReader(Charsets.UTF_8).useLines { lines ->
                lines.forEach { l ->
                    val p = l.split('\t')
                    if (p[0] == "#sr") sampleRate = p[1].toInt()
                    else if (p.size >= 3) index[p[0]] = intArrayOf(p[1].toInt(), p[2].toInt())
                }
            }
            val bytes = ctx.assets.open("voice.pcm").use { it.readBytes() }
            val arr = ShortArray(bytes.size / 2)
            ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(arr)
            pcm = arr
            loaded = index.isNotEmpty()
            loaded
        } catch (_: Throwable) {
            false
        }
    }

    fun clip(key: String): ShortArray? {
        val e = index[key] ?: return null
        return pcm.copyOfRange(e[0], e[0] + e[1])
    }

    fun render(keys: List<String>): ShortArray {
        val gapWord = sampleRate * 30 / 1000
        val gapComma = sampleRate * 150 / 1000
        val gapStop = sampleRate * 280 / 1000
        var total = 0
        for (k in keys) total += when (k) {
            "," -> gapComma
            "." -> gapStop
            else -> (index[k]?.get(1) ?: 0) + gapWord
        }
        val out = ShortArray(total + sampleRate / 10)
        var pos = 0
        for (k in keys) {
            when (k) {
                "," -> pos += gapComma
                "." -> pos += gapStop
                else -> {
                    val e = index[k] ?: continue
                    System.arraycopy(pcm, e[0], out, pos, e[1])
                    pos += e[1] + gapWord
                }
            }
        }
        return out
    }
}

enum class VoiceMode { LOADING, PACK, TTS, NONE }

/**
 * 语音播报。优先用语音包，没有时退回系统 TTS，再不行用提示音。
 * 播报时以“可压低”方式申请音频焦点，其他 App 的音乐会自动变小声。
 */
class Voice(ctx: Context, private val onReady: (VoiceMode) -> Unit = {}) {
    private val app = ctx.applicationContext
    private val am = app.getSystemService(AudioManager::class.java)
    private val attrs = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
        .setAudioAttributes(attrs)
        .build()
    private val main = Handler(Looper.getMainLooper())
    private val exec = Executors.newSingleThreadExecutor()
    private val pending = AtomicInteger(0)
    @Volatile private var gen = 0
    @Volatile private var current: AudioTrack? = null
    @Volatile private var closed = false
    private var tts: TextToSpeech? = null
    private var tone: ToneGenerator? = null
    private var seq = 0

    @Volatile var mode = VoiceMode.LOADING
        private set
    val ok: Boolean get() = mode == VoiceMode.PACK || mode == VoiceMode.TTS

    init {
        exec.execute {
            if (VoicePack.load(app)) {
                mode = VoiceMode.PACK
                main.post { onReady(mode) }
            } else main.post { initTts() }
        }
    }

    private fun initTts() {
        if (closed) return
        var t: TextToSpeech? = null
        t = TextToSpeech(app) { status ->
            var good = false
            if (status == TextToSpeech.SUCCESS) {
                val r = t?.setLanguage(Locale.SIMPLIFIED_CHINESE) ?: TextToSpeech.LANG_NOT_SUPPORTED
                good = r != TextToSpeech.LANG_MISSING_DATA && r != TextToSpeech.LANG_NOT_SUPPORTED
                t?.setAudioAttributes(attrs)
                t?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {}
                    override fun onDone(utteranceId: String?) { releaseFocus() }
                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) { releaseFocus() }
                })
            }
            mode = if (good) VoiceMode.TTS else VoiceMode.NONE
            onReady(mode)
        }
        tts = t
    }

    private fun releaseFocus() {
        if (pending.decrementAndGet() <= 0) {
            pending.set(0)
            am.abandonAudioFocusRequest(focus)
        }
    }

    fun say(u: Utter, flush: Boolean = false) {
        if (closed) return
        when (mode) {
            VoiceMode.PACK -> {
                if (flush) {
                    gen++
                    current?.let { runCatching { it.pause() } }
                }
                val g = gen
                pending.incrementAndGet()
                exec.execute {
                    try {
                        if (g == gen && !closed) play(VoicePack.render(u.keys), g)
                    } finally {
                        releaseFocus()
                    }
                }
            }
            VoiceMode.TTS -> {
                val t = tts ?: return
                pending.incrementAndGet()
                am.requestAudioFocus(focus)
                val r = t.speak(u.text.toString(), if (flush) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD, null, "u${seq++}")
                if (r != TextToSpeech.SUCCESS) releaseFocus()
            }
            else -> beep()
        }
    }

    private fun play(data: ShortArray, g: Int) {
        val sr = VoicePack.sampleRate
        val track = AudioTrack.Builder()
            .setAudioAttributes(attrs)
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sr)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(data.size * 2)
            .setTransferMode(AudioTrack.MODE_STATIC)
            .build()
        try {
            track.write(data, 0, data.size)
            am.requestAudioFocus(focus)
            Thread.sleep(120) // 给音乐 App 一点时间压低音量
            current = track
            track.play()
            val deadline = SystemClock.elapsedRealtime() + data.size * 1000L / sr + 1500
            while (g == gen && !closed && track.playbackHeadPosition < data.size && SystemClock.elapsedRealtime() < deadline) {
                Thread.sleep(30)
            }
        } catch (_: Throwable) {
        } finally {
            current = null
            runCatching { track.stop() }
            runCatching { track.release() }
        }
    }

    fun beep() {
        if (mode == VoiceMode.PACK) { say(Utter().sfx("ding")); return }
        runCatching {
            val t = tone ?: ToneGenerator(AudioManager.STREAM_MUSIC, 90).also { tone = it }
            t.startTone(ToneGenerator.TONE_PROP_BEEP2, 400)
        }
    }

    fun shutdown() {
        closed = true
        gen++
        current?.let { runCatching { it.pause() } }
        exec.shutdown()
        runCatching { tts?.stop(); tts?.shutdown() }
        runCatching { tone?.release() }
        runCatching { am.abandonAudioFocusRequest(focus) }
    }
}
