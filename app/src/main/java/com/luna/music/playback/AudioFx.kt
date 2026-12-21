package com.luna.music.playback

import android.media.audiofx.BassBoost
import android.media.audiofx.Equalizer
import android.media.audiofx.Virtualizer
import android.util.Log
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 音效（均衡器 / 低音增强 / 环绕声）。
 *
 * 内部维护一份"期望状态"（desired*），音频会话重建（createEffects）时会自动重新应用，
 * 并由 MainViewModel 持久化到设置，重启应用后恢复。
 */
object AudioFx {

    private const val TAG = "AudioFx"

    data class State(
        val enabled: Boolean = false,
        val preset: Int = -1,
        val bandLevels: List<Int> = emptyList(),
        val bass: Int = 0,
        val virtualizer: Int = 0,
    )

    private var equalizer: Equalizer? = null
    private var bassBoost: BassBoost? = null
    private var virtualizer: Virtualizer? = null
    private var analyticsListener: AnalyticsListener? = null

    private val _ready = MutableStateFlow(false)
    val ready: StateFlow<Boolean> = _ready.asStateFlow()

    /** 期望状态（用户在界面上的设置）；在效果实例创建/重建时应用 */
    private var desired = State()
    /** 用户修改时回调（由 MainViewModel 持久化）；恢复设置时不回调，避免回环 */
    var stateListener: ((State) -> Unit)? = null

    val isReady: Boolean
        get() = equalizer != null

    fun snapshot(): State = desired

    /** 启动时从设置恢复（只记录期望状态，效果就绪时自动应用）。 */
    fun restore(state: State) {
        desired = state
        applyDesired()
    }

    private fun notifyChanged() {
        stateListener?.invoke(desired)
    }

    var enabled: Boolean
        get() = desired.enabled
        set(value) {
            desired = desired.copy(enabled = value)
            runCatching {
                equalizer?.enabled = value
                bassBoost?.enabled = value
                virtualizer?.enabled = value
            }
            notifyChanged()
        }

    fun attach(player: Player) {
        val exo = player as? ExoPlayer ?: return
        val l = object : AnalyticsListener {
            override fun onAudioSessionIdChanged(eventTime: AnalyticsListener.EventTime, audioSessionId: Int) {
                if (audioSessionId > 0) createEffects(audioSessionId)
            }
        }
        analyticsListener = l
        exo.addAnalyticsListener(l)
        val existing = exo.audioSessionId
        if (existing > 0) createEffects(existing)
    }

    private fun createEffects(audioSessionId: Int) {
        // 先清空引用再释放，构造失败时不会留下已释放对象的悬挂引用
        val oldEq = equalizer
        val oldBass = bassBoost
        val oldVirtual = virtualizer
        equalizer = null
        bassBoost = null
        virtualizer = null
        _ready.value = false
        runCatching {
            oldEq?.release()
            oldBass?.release()
            oldVirtual?.release()
        }
        runCatching {
            val eq = Equalizer(0, audioSessionId)
            val bb = BassBoost(0, audioSessionId)
            val vv = Virtualizer(0, audioSessionId)
            equalizer = eq
            bassBoost = bb
            virtualizer = vv
            // 首次获得有效的频段列表时记录下来，避免设置里保存空列表
            if (desired.bandLevels.isEmpty()) {
                desired = desired.copy(bandLevels = bandLevels())
            }
            _ready.value = true
            applyDesired()
        }.onFailure {
            Log.e(TAG, "Failed to create audio effects", it)
            equalizer = null
            bassBoost = null
            virtualizer = null
            _ready.value = false
        }
    }

    private fun applyDesired() {
        val eq = equalizer ?: return
        runCatching {
            val range = levelRange()
            val bands = desired.bandLevels
            if (desired.preset >= 0 && desired.preset < eq.numberOfPresets) {
                eq.usePreset(desired.preset.toShort())
            } else if (bands.isNotEmpty()) {
                val n = minOf(eq.numberOfBands.toInt(), bands.size)
                for (b in 0 until n) {
                    eq.setBandLevel(
                        b.toShort(),
                        bands[b].coerceIn(range[0], range[1]).toShort(),
                    )
                }
            }
            bassBoost?.setStrength((desired.bass.coerceIn(0, 100) * 10).toShort())
            virtualizer?.setStrength((desired.virtualizer.coerceIn(0, 100) * 10).toShort())
            eq.enabled = desired.enabled
            bassBoost?.enabled = desired.enabled
            virtualizer?.enabled = desired.enabled
        }
    }

    fun detach() {
        runCatching {
            equalizer?.release()
            bassBoost?.release()
            virtualizer?.release()
        }
        equalizer = null
        bassBoost = null
        virtualizer = null
        analyticsListener = null
        _ready.value = false
    }

    fun bandCount(): Int = runCatching { equalizer?.numberOfBands?.toInt() }.getOrNull() ?: 0

    fun bandLevels(): List<Int> =
        (0 until bandCount()).map { band ->
            runCatching { equalizer?.getBandLevel(band.toShort())?.toInt() }.getOrNull() ?: 0
        }

    fun setBandLevel(band: Int, levelMilliBel: Int) {
        val range = levelRange()
        val v = levelMilliBel.coerceIn(range[0], range[1])
        if (desired.bandLevels.size > band) {
            desired = desired.copy(
                preset = -1,
                bandLevels = desired.bandLevels.toMutableList().also { it[band] = v },
            )
        } else {
            desired = desired.copy(preset = -1, bandLevels = bandLevels().let { list ->
                if (band in list.indices) list.toMutableList().also { it[band] = v } else list
            })
        }
        runCatching { equalizer?.setBandLevel(band.toShort(), v.toShort()) }
        notifyChanged()
    }

    fun bandCenterFreqLabel(band: Int): String {
        val milliHz = runCatching { equalizer?.getCenterFreq(band.toShort()) }.getOrNull() ?: (60 * 1000)
        val hz = milliHz / 1000
        return if (hz >= 1000) "%.1fkHz".format(hz / 1000f) else "${hz}Hz"
    }

    fun levelRange(): IntArray = runCatching {
        val r = equalizer?.bandLevelRange ?: shortArrayOf(-1500, 1500)
        intArrayOf(r[0].toInt(), r[1].toInt())
    }.getOrDefault(intArrayOf(-1500, 1500))

    fun presetNames(): List<String> {
        val eq = equalizer ?: return emptyList()
        return runCatching {
            (0 until eq.numberOfPresets).map { eq.getPresetName(it.toShort()) }
        }.getOrDefault(emptyList())
    }

    fun applyPreset(index: Int) {
        desired = desired.copy(preset = index)
        runCatching { equalizer?.usePreset(index.toShort()) }
        // 应用预设后读回实际频段值，供界面展示与后续保存
        val levels = bandLevels()
        if (levels.isNotEmpty()) desired = desired.copy(bandLevels = levels)
        notifyChanged()
    }

    fun bassStrength(): Int = desired.bass

    fun setBassStrength(percent: Int) {
        val v = percent.coerceIn(0, 100)
        desired = desired.copy(bass = v)
        runCatching { bassBoost?.setStrength((v * 10).toShort()) }
        notifyChanged()
    }

    fun virtualizerStrength(): Int = desired.virtualizer

    fun setVirtualizerStrength(percent: Int) {
        val v = percent.coerceIn(0, 100)
        desired = desired.copy(virtualizer = v)
        runCatching { virtualizer?.setStrength((v * 10).toShort()) }
        notifyChanged()
    }
}
