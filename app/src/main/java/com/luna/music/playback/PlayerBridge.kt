package com.luna.music.playback

import android.content.ComponentName
import android.content.Context
import android.media.AudioManager
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.luna.music.data.MediaRepository
import com.luna.music.data.Song
import com.luna.music.widget.PlaybackWidgetProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

fun Song.toMediaItem(context: Context): MediaItem {
    val md = MediaMetadata.Builder()
    md.setTitle(title)
    md.setArtist(artist)
    md.setAlbumTitle(album)
    md.setArtworkUri(artworkUri)
    md.setDurationMs(durationMs)
    val builder = MediaItem.Builder()
    builder.setMediaId(id.toString())
    builder.setUri(TranscodeManager.playableUri(context, this))
    builder.setMediaMetadata(md.build())
    return builder.build()
}

object PlayerBridge {

    private const val TAG = "PlayerBridge"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private var appContext: Context? = null
    private var stateStore: PlaybackStateStore? = null
    private var autoSaveJob: Job? = null

    private val _controller = MutableStateFlow<MediaController?>(null)
    val controller: StateFlow<MediaController?> = _controller.asStateFlow()

    private val _isPlaying = MutableStateFlow(false)
    val isPlaying: StateFlow<Boolean> = _isPlaying.asStateFlow()

    private val _currentSong = MutableStateFlow<Song?>(null)
    val currentSong: StateFlow<Song?> = _currentSong.asStateFlow()

    private val _currentIndex = MutableStateFlow(0)
    val currentIndex: StateFlow<Int> = _currentIndex.asStateFlow()

    private val _queue = MutableStateFlow<List<Song>>(emptyList())
    val queue: StateFlow<List<Song>> = _queue.asStateFlow()

    private val _shuffleEnabled = MutableStateFlow(false)
    val shuffleEnabled: StateFlow<Boolean> = _shuffleEnabled.asStateFlow()

    private val _repeatMode = MutableStateFlow(Player.REPEAT_MODE_OFF)
    val repeatMode: StateFlow<Int> = _repeatMode.asStateFlow()

    private val _sleepRemainingMs = MutableStateFlow<Long?>(null)
    val sleepRemainingMs: StateFlow<Long?> = _sleepRemainingMs.asStateFlow()

    private val _stopAfterCurrent = MutableStateFlow(false)
    val stopAfterCurrent: StateFlow<Boolean> = _stopAfterCurrent.asStateFlow()

    private val _speed = MutableStateFlow(1f)
    val speed: StateFlow<Float> = _speed.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    private val _toast = MutableStateFlow<String?>(null)
    val toast: StateFlow<String?> = _toast.asStateFlow()

    private var pendingQueue: Pair<List<Song>, Int>? = null
    private var sleepJob: Job? = null

    /** 正在“报错→转码→重试”中的歌曲，防止同一首重复触发多条恢复流程 */
    private val pendingRetries = mutableSetOf<Long>()

    // ---- 队列预热 / 请求代数 / 错误恢复 ----
    /** 后台预热 worker（串行，一次只转一首） */
    private var warmJob: Job? = null
    private var warmGeneration = 0L
    /** 最近一次触发预热的 (队列, 当前队列索引)，相同则不再重排 */
    private var warmKey: Pair<List<Song>, Int>? = null
    /** 本进程内预转码失败过的歌曲，避免反复重试 */
    private val warmAttempted = ConcurrentHashMap.newKeySet<Long>()
    /** 播放请求代数：用户每次点歌/切歌/清队列都会递增，过期的异步转码结果直接丢弃 */
    private var playRequestGen = 0L
    /** 每首歌的转码重试次数（损坏缓存最多重转 2 次） */
    private val errorRetryCounts = HashMap<Long, Int>()
    /** 已自动恢复过 IDLE 的歌曲（每首每进程只恢复一次，防止死循环） */
    private val idleRecovered = ConcurrentHashMap.newKeySet<Long>()
    private var connecting = false
    private var restoreInFlight = false
    private var restoreDone = false
    /** 用户是否已经开始主动播放（用于防止恢复队列覆盖用户操作） */
    private var userStartedPlayback = false

    // ---- 音频焦点丢失后的自动续播 ----
    /** 可由设置页开关（MainViewModel 同步），默认开启 */
    @Volatile
    var autoResumeAfterFocusLoss = true

    private var pausedByFocusLoss = false
    private var focusResumeJob: Job? = null

    private fun audioManager(): AudioManager? =
        appContext?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    /**
     * 焦点被抢占导致暂停后，周期性探测焦点是否已释放：
     * 抢占方（来电、其他播放器）释放焦点后自动续播，不必手动按播放。
     * 上限 10 分钟，防止长时间无意义的轮询。
     */
    private fun scheduleFocusAutoResume() {
        if (!autoResumeAfterFocusLoss) return
        val am = audioManager() ?: return
        focusResumeJob?.cancel()
        focusResumeJob = scope.launch {
            val startAt = System.currentTimeMillis()
            while (kotlinx.coroutines.currentCoroutineContext().isActive &&
                pausedByFocusLoss && autoResumeAfterFocusLoss
            ) {
                if (System.currentTimeMillis() - startAt > 600_000) {
                    PlaybackEventLog.log("⏸ 焦点丢失超过 10 分钟，停止自动续播尝试")
                    break
                }
                val listener = AudioManager.OnAudioFocusChangeListener { }
                val granted = runCatching {
                    am.requestAudioFocus(listener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN)
                }.getOrDefault(AudioManager.AUDIOFOCUS_REQUEST_FAILED) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
                if (granted) {
                    runCatching { am.abandonAudioFocus(listener) }
                    if (pausedByFocusLoss) {
                        pausedByFocusLoss = false
                        PlaybackEventLog.log("↻ 音频焦点恢复，自动续播")
                        _controller.value?.play()
                    }
                    break
                }
                delay(3_000)
            }
        }
    }

    private fun cancelFocusAutoResume() {
        pausedByFocusLoss = false
        focusResumeJob?.cancel()
        focusResumeJob = null
    }

    fun clearError() {
        _error.value = null
    }

    fun clearToast() {
        _toast.value = null
    }

    fun currentPosition(): Long = _controller.value?.currentPosition ?: 0L

    fun currentDuration(): Long {
        val c = _controller.value ?: return 0L
        val d = c.duration
        if (d > 0) return d
        return _currentSong.value?.durationMs ?: 0L
    }

    fun connect(context: Context) {
        if (appContext == null) {
            appContext = context.applicationContext
            stateStore = PlaybackStateStore(context.applicationContext)
        }
        if (_controller.value != null || connecting) return
        connecting = true
        val token = SessionToken(context, ComponentName(context, PlaybackService::class.java))
        val future = MediaController.Builder(context, token).buildAsync()
        future.addListener(
            {
                try {
                    val c = future.get()
                    connecting = false
                    c.addListener(listener)
                    _controller.value = c
                    _isPlaying.value = c.isPlaying
                    _shuffleEnabled.value = c.shuffleModeEnabled
                    _repeatMode.value = c.repeatMode
                    _speed.value = c.playbackParameters.speed
                    refreshCurrent()
                    startAutoSave()
                    restoreSavedSpeed()
                    pendingQueue?.let { (songs, index) ->
                        pendingQueue = null
                        playQueue(songs, index)
                    }
                    // controller 就绪后尝试恢复上次队列（若扫描已完成；否则待扫描完成后再调一次）
                    restoreSavedQueue()
                } catch (e: Exception) {
                    connecting = false
                    Log.e(TAG, "Failed to connect MediaController", e)
                }
            },
            ContextCompat.getMainExecutor(context),
        )
    }

    private val listener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            _isPlaying.value = isPlaying
            if (!isPlaying) persistState()
            appContext?.let { PlaybackWidgetProvider.updateAll(it) }
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            // 记录"为什么暂停/恢复"，是排查播放异常的关键线索
            val song = _currentSong.value?.title ?: "无曲目"
            when {
                playWhenReady && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST ->
                    PlaybackEventLog.log("▶ 恢复播放（手动）[$song]")
                playWhenReady -> PlaybackEventLog.log("▶ 恢复播放 [$song]")
                reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS ->
                    PlaybackEventLog.log("⏸ 暂停：音频焦点被其他应用抢占 [$song]")
                reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY ->
                    PlaybackEventLog.log("⏸ 暂停：耳机拔出或蓝牙断开 [$song]")
                reason == Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST ->
                    PlaybackEventLog.log("⏸ 暂停（手动）[$song]")
                else -> PlaybackEventLog.log("⏸ 暂停：reason=$reason [$song]")
            }
            if (!playWhenReady && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS) {
                pausedByFocusLoss = true
                scheduleFocusAutoResume()
            } else if (playWhenReady) {
                cancelFocusAutoResume()
            } else {
                // 手动暂停 / 耳机断开等暂停：取消焦点续播探测，避免违背用户意图自动续播
                cancelFocusAutoResume()
            }
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            refreshCurrent()
            persistState()
            appContext?.let { PlaybackWidgetProvider.updateAll(it) }
            _currentSong.value?.let {
                PlaybackEventLog.log("→ 切歌：${it.title}")
            }
            // 「播完本曲停止」只在自然播完（自动切歌）时生效；
            // 错误跳过/手动切歌触发的 transition 不算，避免刚切歌就被暂停
            if (_stopAfterCurrent.value && reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) {
                _stopAfterCurrent.value = false
                _controller.value?.pause()
            }
        }

        override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
            _shuffleEnabled.value = shuffleModeEnabled
        }

        override fun onRepeatModeChanged(repeatMode: Int) {
            _repeatMode.value = repeatMode
        }

        override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) {
            _speed.value = playbackParameters.speed
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            // 意外进入 IDLE（如错误处理后的状态抖动）时，若当前特殊格式曲目已有完整缓存则恢复播放一次，
            // 每首歌最多恢复一次，防止损坏缓存导致 seekTo→报错→IDLE 死循环；
            // 仅在 playWhenReady 为 true 时恢复（不覆盖用户手动暂停/停止）。
            if (playbackState == Player.STATE_IDLE) {
                val c = _controller.value ?: return
                val idx = c.currentMediaItemIndex
                val song = currentSongOf(c)
                val ctx = appContext
                if (song != null && ctx != null &&
                    c.playWhenReady &&
                    TranscodeManager.isUnsupported(song) &&
                    TranscodeManager.hasCache(ctx, song) &&
                    song.id !in pendingRetries &&
                    idleRecovered.add(song.id)
                ) {
                    PlaybackEventLog.log("↺ 意外空闲，自动恢复播放 [${song.title}]")
                    scope.launch {
                        runCatching {
                            c.seekTo(idx, 0L)
                            c.prepare()
                            c.play()
                        }
                    }
                }
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            val c = _controller.value ?: return
            val idx = c.currentMediaItemIndex
            val song = currentSongOf(c)
            PlaybackEventLog.log("✖ 播放错误：${error.errorCodeName} ${error.message ?: ""} [${song?.title ?: "未知"}]")
            val ctx = appContext
            // 未转码 / 缓存损坏的 WMA/APE/WV：先转换（或重转）再重试本曲，而不是直接跳过。
            // 每首歌最多重试 2 次（首次转换 + 一次缓存修复），超过后走通用的跳过逻辑。
            if (song != null && ctx != null && TranscodeManager.isUnsupported(song)) {
                val attempts = errorRetryCounts[song.id] ?: 0
                if (attempts < 2 && pendingRetries.add(song.id)) {
                    errorRetryCounts[song.id] = attempts + 1
                    val hadCache = TranscodeManager.hasCache(ctx, song)
                    _toast.value = if (hadCache) {
                        "缓存可能已损坏，正在重新转换 ${song.title}…"
                    } else {
                        "正在转换 ${song.title}（WMA/APE → AAC），完成后自动播放…"
                    }
                    scope.launch {
                        try {
                            val ok = withContext(Dispatchers.IO) {
                                if (hadCache) TranscodeManager.invalidate(ctx, song)
                                TranscodeManager.transcode(ctx, song)
                            } != null
                            if (ok) {
                                errorRetryCounts.remove(song.id)
                                idleRecovered.remove(song.id)
                                _controller.value?.let { p ->
                                    if (p.currentMediaItemIndex == idx) {
                                        val wasPlaying = p.playWhenReady
                                        p.seekTo(idx, 0L)
                                        p.prepare()
                                        if (wasPlaying) p.play()
                                    }
                                }
                            } else {
                                _toast.value = "转码失败，已跳过 ${song.title}"
                                skipNext(c, idx)
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } finally {
                            pendingRetries.remove(song.id)
                        }
                    }
                    return
                }
            }
            val hasNext = idx < c.mediaItemCount - 1
            _error.value = when {
                hasNext -> "该曲目无法播放，已自动切换下一首"
                else -> "该曲目无法播放，建议检查文件是否损坏"
            }
            scope.launch {
                delay(600)
                skipNext(_controller.value ?: return@launch, idx)
            }
        }

        override fun onEvents(player: Player, events: Player.Events) {
            if (events.contains(Player.EVENT_MEDIA_ITEM_TRANSITION) ||
                events.contains(Player.EVENT_TIMELINE_CHANGED) ||
                events.contains(Player.EVENT_PLAYBACK_STATE_CHANGED)
            ) {
                refreshCurrent()
            }
        }
    }

    /** 当前媒体项对应的队列歌曲：按 mediaId 查找，避免 shuffle 模式下时间线索引与原队列不一致导致错歌。 */
    private fun currentSongOf(c: Player): Song? {
        val id = c.currentMediaItem?.mediaId?.toLongOrNull()
        if (id != null) {
            return _queue.value.firstOrNull { it.id == id }
        }
        return _queue.value.getOrNull(c.currentMediaItemIndex)
    }

    /** 给定歌曲 id 在播放器时间线中的索引（shuffle 下与队列顺序不同）；找不到返回 -1。 */
    private fun timelineIndexOf(c: Player, songId: Long): Int {
        for (i in 0 until c.mediaItemCount) {
            if (c.getMediaItemAt(i).mediaId == songId.toString()) return i
        }
        return -1
    }

    private fun refreshCurrent() {
        val c = _controller.value ?: return
        val song = currentSongOf(c)
        val idx = if (song != null) {
            _queue.value.indexOfFirst { it.id == song.id }.coerceAtLeast(0)
        } else {
            c.currentMediaItemIndex
        }
        _currentIndex.value = idx
        _currentSong.value = song
        scheduleQueueWarm(idx)
    }

    /**
     * 后台预热队列中尚未缓存的特殊格式歌曲：单个协程串行执行（一次只转一首，避免挤占 CPU），
     * 从当前曲目之后按队列顺序循环遍历；队列或当前曲目变化时取消旧任务重启。
     * 这样切到队列中任意一首 WMA/APE 时通常已完成转换，不会"停止且不恢复"。
     */
    private fun scheduleQueueWarm(fromIndex: Int) {
        val queue = _queue.value
        if (queue.isEmpty()) return
        val key = queue to fromIndex
        if (key == warmKey) return
        warmKey = key
        warmJob?.cancel()
        val gen = ++warmGeneration
        val ctx = appContext ?: return
        warmJob = scope.launch(Dispatchers.IO) {
            val ordered = (1 until queue.size).map { offset -> queue[(fromIndex + offset) % queue.size] }
            for (song in ordered) {
                if (gen != warmGeneration) return@launch
                if (!TranscodeManager.isUnsupported(song)) continue
                if (TranscodeManager.hasCache(ctx, song)) continue
                if (song.id in warmAttempted) continue
                if (song.id in TranscodeManager.activeIds.value) continue
                val startAt = System.currentTimeMillis()
                val file = try {
                    TranscodeManager.transcode(ctx, song)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    null
                }
                if (file == null) {
                    warmAttempted.add(song.id)
                    PlaybackEventLog.log("✖ 预转码失败：${song.title}（${System.currentTimeMillis() - startAt}ms）")
                } else {
                    PlaybackEventLog.log("⟳ 预转码完成：${song.title}（${System.currentTimeMillis() - startAt}ms）")
                }
            }
        }
    }

    /** 跳到下一首（仅当队列没被换掉、还在原位置时才执行） */
    private fun skipNext(c: Player, fromIndex: Int) {
        if (_controller.value !== c) return
        if (c.currentMediaItemIndex != fromIndex) return
        if (fromIndex < c.mediaItemCount - 1) {
            c.seekToNextMediaItem()
            c.play()
        }
    }

    fun playQueue(songs: List<Song>, startIndex: Int = 0) {
        val c = _controller.value
        if (c == null) {
            pendingQueue = songs to startIndex
            return
        }
        if (songs.isEmpty()) return
        tryPlayFrom(songs, startIndex.coerceIn(0, songs.lastIndex))
    }

    /**
     * 从 [from] 开始播放：
     * 普通格式 / 已有缓存 → 直接播；
     * 未转码的特殊格式 → 先转码再播（失败才自动推进到下一首，绝不静默）。
     */
    private fun tryPlayFrom(songs: List<Song>, from: Int) {
        val ctx = appContext
        if (ctx == null) {
            playQueueNow(songs, from)
            return
        }
        val song = songs.getOrNull(from)
        if (song == null) {
            _toast.value = "没有可播放的曲目"
            return
        }
        if (!TranscodeManager.isUnsupported(song) || TranscodeManager.hasCache(ctx, song)) {
            playQueueNow(songs, from)
            return
        }
        convertThenPlay(songs, from)
    }

    /** 转码 songs[from]，成功后播放；失败则继续尝试下一首，整条队列都失败才提示。 */
    private fun convertThenPlay(songs: List<Song>, from: Int) {
        val ctx = appContext ?: return
        val song = songs.getOrNull(from) ?: run {
            _toast.value = "没有可播放的曲目"
            return
        }
        if (!TranscodeManager.isUnsupported(song) || TranscodeManager.hasCache(ctx, song)) {
            playQueueNow(songs, from)
            return
        }
        val gen = ++playRequestGen
        _toast.value = "正在转换 ${song.title}（WMA/APE → AAC），完成后自动播放…"
        val startAt = System.currentTimeMillis()
        scope.launch {
            val ok = try {
                withContext(Dispatchers.IO) { TranscodeManager.transcode(ctx, song) } != null
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                false
            }
            PlaybackEventLog.log(
                if (ok) "⟳ 转码完成：${song.title}（${System.currentTimeMillis() - startAt}ms）"
                else "✖ 转码失败：${song.title}（${System.currentTimeMillis() - startAt}ms）",
            )
            // 转码期间用户已选择了别的歌曲/队列/清空了队列：丢弃这次过期结果
            if (gen != playRequestGen) return@launch
            if (ok) {
                errorRetryCounts.remove(song.id)
                idleRecovered.remove(song.id)
                playQueueNow(songs, from)
            } else if (from + 1 <= songs.lastIndex) {
                // 这首转换失败：自动跳到下一首可播放的曲目，避免"点了一首却没声音"
                _toast.value = "${song.title} 无法播放，已切换下一首"
                tryPlayFrom(songs, from + 1)
            } else {
                _toast.value = "转码失败，无法播放 ${song.title}"
            }
        }
    }

    private fun playQueueNow(songs: List<Song>, startIndex: Int) {
        val c = _controller.value ?: return
        val ctx = appContext ?: return
        userStartedPlayback = true
        playRequestGen++
        warmAttempted.clear()
        _queue.value = songs
        c.setMediaItems(songs.map { it.toMediaItem(ctx) }, startIndex, 0L)
        c.prepare()
        c.play()
        refreshCurrent()
        persistState()
    }

    fun playNext(song: Song) {
        val c = _controller.value
        if (c == null || _queue.value.isEmpty()) {
            playQueue(listOf(song), 0)
            return
        }
        val ctx = appContext ?: return
        if (TranscodeManager.isUnsupported(song) && !TranscodeManager.hasCache(ctx, song)) {
            val queueRef = _queue.value
            _toast.value = "正在转换 ${song.title}…完成后插入队列"
            scope.launch {
                val ok = try {
                    withContext(Dispatchers.IO) { TranscodeManager.transcode(ctx, song) } != null
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    false
                }
                if (!ok) {
                    _toast.value = "转码失败，无法加入 ${song.title}"
                } else if (_queue.value === queueRef) {
                    // 队列没被换掉才插入；期间用户换队列/清空则放弃，避免插错位置
                    insertNext(song)
                }
            }
            return
        }
        insertNext(song)
    }

    private fun insertNext(song: Song) {
        val c = _controller.value ?: return
        val ctx = appContext ?: return
        val insertIndex = c.currentMediaItemIndex + 1
        c.addMediaItems(insertIndex, listOf(song.toMediaItem(ctx)))
        _queue.value = _queue.value.toMutableList().also {
            it.add(insertIndex.coerceAtMost(it.size), song)
        }
    }

    fun toggle() {
        val c = _controller.value ?: return
        if (c.isPlaying) {
            // 用户主动暂停：取消焦点自动续播，避免稍后被系统自动续上
            cancelFocusAutoResume()
            c.pause()
        } else {
            c.play()
        }
    }

    fun next() {
        _controller.value?.seekToNextMediaItem()
    }

    fun previous() {
        _controller.value?.seekToPreviousMediaItem()
    }

    fun seekTo(positionMs: Long) {
        _controller.value?.seekTo(positionMs)
    }

    fun seekToIndex(index: Int) {
        val c = _controller.value ?: return
        val ctx = appContext
        val song = _queue.value.getOrNull(index)
        // 手动切歌（队列点击 / 封面滑动）到未转码的特殊格式：先转码再切，避免报错闪断
        if (ctx != null && song != null &&
            TranscodeManager.isUnsupported(song) &&
            !TranscodeManager.hasCache(ctx, song)
        ) {
            if (pendingRetries.add(song.id)) {
                val gen = ++playRequestGen
                _toast.value = "正在转换 ${song.title}（WMA/APE → AAC）…"
                scope.launch {
                    try {
                        val ok = try {
                            withContext(Dispatchers.IO) { TranscodeManager.transcode(ctx, song) } != null
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Throwable) {
                            false
                        }
                        // 转码期间用户已切换其它歌曲/队列：丢弃过期结果
                        if (gen != playRequestGen) return@launch
                        if (ok) {
                            errorRetryCounts.remove(song.id)
                            idleRecovered.remove(song.id)
                            _controller.value?.let { p ->
                                val target = timelineIndexOf(p, song.id).let { if (it >= 0) it else index }
                                if (p.currentMediaItemIndex != target) p.seekTo(target, 0L)
                                if (p.playbackState == Player.STATE_IDLE) p.prepare()
                                p.play()
                            }
                        } else {
                            _toast.value = "转码失败，无法播放 ${song.title}"
                        }
                    } finally {
                        pendingRetries.remove(song.id)
                    }
                }
            }
            return
        }
        userStartedPlayback = true
        playRequestGen++
        val target = song?.let { timelineIndexOf(c, it.id) }?.takeIf { it >= 0 } ?: index
        c.seekTo(target, 0L)
        if (c.playbackState == Player.STATE_IDLE) c.prepare()
        c.play()
    }

    fun setShuffleEnabled(enabled: Boolean) {
        _controller.value?.shuffleModeEnabled = enabled
    }

    fun cycleRepeatMode() {
        val c = _controller.value ?: return
        c.repeatMode = when (c.repeatMode) {
            Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
            Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
            else -> Player.REPEAT_MODE_OFF
        }
    }

    fun setSpeed(speed: Float) {
        _controller.value?.playbackParameters = PlaybackParameters(speed)
        scope.launch { stateStore?.saveSpeed(speed) }
    }

    fun setStopAfterCurrent(enabled: Boolean) {
        _stopAfterCurrent.value = enabled
    }

    fun clearQueue() {
        val c = _controller.value ?: return
        userStartedPlayback = true
        playRequestGen++
        warmJob?.cancel()
        warmJob = null
        warmKey = null
        warmAttempted.clear()
        pendingRetries.clear()
        errorRetryCounts.clear()
        idleRecovered.clear()
        _error.value = null
        _toast.value = null
        c.stop()
        c.clearMediaItems()
        _queue.value = emptyList()
        _currentSong.value = null
        _currentIndex.value = 0
        scope.launch { stateStore?.clear() }
    }

    /** 设置页清空转码缓存后调用：重置预热状态，下次播放会重新按需转换。 */
    fun onCacheCleared() {
        warmKey = null
        warmAttempted.clear()
    }

    fun startSleepTimer(durationMs: Long) {
        cancelSleepTimer()
        setStopAfterCurrent(false)
        sleepJob = scope.launch {
            var remaining = durationMs
            while (remaining > 0) {
                _sleepRemainingMs.value = remaining
                delay(minOf(1000L, remaining))
                remaining -= 1000L
            }
            _sleepRemainingMs.value = null
            _controller.value?.pause()
        }
    }

    fun cancelSleepTimer() {
        sleepJob?.cancel()
        sleepJob = null
        _sleepRemainingMs.value = null
    }

    fun formatSleepRemaining(ms: Long): String {
        val totalMin = ms / 60000
        val sec = (ms % 60000) / 1000
        return if (totalMin > 0) "${totalMin}分${sec}秒" else "${sec}秒"
    }

    // ---------- 断点续播 ----------

    private fun startAutoSave() {
        autoSaveJob?.cancel()
        autoSaveJob = scope.launch {
            while (true) {
                delay(5_000)
                if (_isPlaying.value) persistState()
            }
        }
    }

    private fun persistState() {
        val c = _controller.value ?: return
        val q = _queue.value
        if (q.isEmpty()) return
        val currentId = c.currentMediaItem?.mediaId?.toLongOrNull()
        val queueIndex = if (currentId != null) {
            q.indexOfFirst { it.id == currentId }.takeIf { it >= 0 } ?: c.currentMediaItemIndex
        } else {
            c.currentMediaItemIndex
        }
        scope.launch {
            stateStore?.save(
                queueIds = q.map { it.id },
                index = queueIndex,
                positionMs = c.currentPosition,
                speed = _speed.value,
                shuffle = c.shuffleModeEnabled,
                repeatMode = c.repeatMode,
            )
        }
    }

    private fun restoreSavedSpeed() {
        scope.launch {
            val saved = stateStore?.load() ?: return@launch
            if (saved.speed != 1f) {
                _controller.value?.playbackParameters = PlaybackParameters(saved.speed)
            }
        }
    }

    /**
     * 恢复上次播放队列（断点续播）。可在 controller 连接后 / 扫描完成后重复调用：
     * 只有 controller 就绪且曲库扫描出对应歌曲时才真正恢复，避免启动竞态导致续播静默失效。
     */
    fun restoreSavedQueue() {
        if (restoreDone || restoreInFlight) return
        val c = _controller.value ?: return
        val ctx = appContext ?: return
        if (_queue.value.isNotEmpty() || userStartedPlayback) {
            restoreDone = true
            return
        }
        restoreInFlight = true
        scope.launch {
            try {
                val saved = stateStore?.load() ?: return@launch
                if (_queue.value.isNotEmpty() || userStartedPlayback) {
                    restoreDone = true
                    return@launch
                }
                val songs = MediaRepository.songsByIds(saved.queueIds)
                if (songs.isEmpty()) return@launch  // 曲库未扫描完或歌曲已不存在，等下一次调用
                // 按歌曲 id 对齐索引：即使前面有歌被删除，也恢复到原来那首歌
                val currentId = saved.queueIds.getOrNull(saved.index)
                val idx = songs.indexOfFirst { it.id == currentId }.takeIf { it >= 0 }
                    ?: saved.index.coerceIn(0, songs.lastIndex)
                _queue.value = songs
                c.setMediaItems(songs.map { it.toMediaItem(ctx) }, idx, saved.positionMs)
                c.shuffleModeEnabled = saved.shuffle
                c.repeatMode = saved.repeatMode
                c.prepare()
                if (saved.speed != 1f) {
                    c.playbackParameters = PlaybackParameters(saved.speed)
                    _speed.value = saved.speed
                }
                restoreDone = true
                refreshCurrent()
            } finally {
                restoreInFlight = false
            }
        }
    }
}