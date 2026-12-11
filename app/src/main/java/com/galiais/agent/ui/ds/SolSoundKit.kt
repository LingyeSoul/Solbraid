package com.galiais.agent.ui.ds

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Solbraid 扩展包 C（Part 2）：超轻量合成语义微音效系统（吸收 beUI `Sound Kit`）。
 * - 零外部音频资源体积膨胀：全部微音通过正弦频率扫描 + 平滑淡入淡出包络实时合成（18–65ms）；
 * - 严格尊重用户静音偏好：[LocalSolSoundEnabled] 默认 `false`（opt-in 开关），开启后配合 `SolbraidHaptics` 异步短播。
 */

enum class SolSoundCue(
    val baseFreqHz: Float,
    val endFreqHz: Float,
    val durationMs: Int,
    val gain: Float,
) {
    Tap(baseFreqHz = 520f, endFreqHz = 440f, durationMs = 18, gain = 0.14f),
    Toggle(baseFreqHz = 460f, endFreqHz = 620f, durationMs = 24, gain = 0.16f),
    Confirm(baseFreqHz = 540f, endFreqHz = 810f, durationMs = 42, gain = 0.20f),
    Reject(baseFreqHz = 360f, endFreqHz = 210f, durationMs = 55, gain = 0.22f),
    Notify(baseFreqHz = 660f, endFreqHz = 880f, durationMs = 60, gain = 0.18f),
    Send(baseFreqHz = 480f, endFreqHz = 760f, durationMs = 36, gain = 0.18f),
    Receive(baseFreqHz = 720f, endFreqHz = 580f, durationMs = 38, gain = 0.16f),
    Copy(baseFreqHz = 680f, endFreqHz = 920f, durationMs = 28, gain = 0.15f),
    Expand(baseFreqHz = 420f, endFreqHz = 540f, durationMs = 26, gain = 0.14f),
    Complete(baseFreqHz = 587f, endFreqHz = 1046f, durationMs = 65, gain = 0.20f),
}

/** 纯函数合成 16-bit PCM 微音效采样序列，带平滑防爆音包络（可在 JVM 单测直接校验）。 */
fun synthesizeSolTonePcm(
    cue: SolSoundCue,
    sampleRate: Int = 22_050,
): ShortArray {
    val safeRate = sampleRate.coerceIn(8_000, 48_000)
    val count = ((safeRate * cue.durationMs.coerceAtLeast(10)) / 1_000).coerceAtLeast(64)
    val samples = ShortArray(count)
    val fadeLen = (count / 4).coerceAtLeast(1)
    var phase = 0.0
    for (i in 0 until count) {
        val progress = i.toFloat() / (count - 1).coerceAtLeast(1)
        val freq = cue.baseFreqHz + (cue.endFreqHz - cue.baseFreqHz) * progress
        val envIn = if (i < fadeLen) i.toFloat() / fadeLen else 1f
        val envOut = if (i > count - 1 - fadeLen) (count - 1 - i).toFloat() / fadeLen else 1f
        val envelope = minOf(envIn, envOut).coerceIn(0f, 1f)
        phase += (2.0 * PI * freq) / safeRate
        val raw = sin(phase) * cue.gain * envelope * Short.MAX_VALUE
        samples[i] = raw.roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
    }
    return samples
}

/** 全局 UI 微音效开关（默认关闭，尊重静音场景与高频工作流，需显式开启）。 */
val LocalSolSoundEnabled = compositionLocalOf { false }

/** 进程级单实例音频调度器（避免每个 Composable 实例泄漏 CoroutineScope 并限制并发音轨上限）。 */
private object SolSoundPlaybackEngine {
    private const val MAX_CONCURRENT_TRACKS = 2
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val activeTracks = AtomicInteger(0)

    fun enqueue(cue: SolSoundCue) {
        while (true) {
            val current = activeTracks.get()
            if (current >= MAX_CONCURRENT_TRACKS) return
            if (activeTracks.compareAndSet(current, current + 1)) break
        }
        scope.launch {
            try {
                val sampleRate = 22_050
                val pcm = synthesizeSolTonePcm(cue, sampleRate)
                val byteCount = pcm.size * 2
                if (byteCount < 2) return@launch
                runCatching {
                    val track = AudioTrack.Builder()
                        .setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                                .build(),
                        )
                        .setAudioFormat(
                            AudioFormat.Builder()
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .setSampleRate(sampleRate)
                                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                                .build(),
                        )
                        .setBufferSizeInBytes(byteCount)
                        .setTransferMode(AudioTrack.MODE_STATIC)
                        .build()
                    try {
                        track.write(pcm, 0, pcm.size)
                        track.play()
                        kotlinx.coroutines.delay(cue.durationMs.toLong() + 25L)
                    } finally {
                        runCatching { track.stop() }
                        runCatching { track.release() }
                    }
                }
            } finally {
                activeTracks.decrementAndGet()
            }
        }
    }
}

@Stable
class SolSoundKit(private val enabledProvider: () -> Boolean) {
    fun play(cue: SolSoundCue) {
        if (!enabledProvider()) return
        SolSoundPlaybackEngine.enqueue(cue)
    }
}

@Composable
fun rememberSolSoundKit(): SolSoundKit {
    val enabled = LocalSolSoundEnabled.current
    return remember(enabled) { SolSoundKit { enabled } }
}
