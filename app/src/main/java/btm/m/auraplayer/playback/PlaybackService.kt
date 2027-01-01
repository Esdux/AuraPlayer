package btm.m.auraplayer.playback

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.Uri
import androidx.core.app.NotificationCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.BitmapLoader
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceBitmapLoader
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.ShuffleOrder
import androidx.media3.session.CacheBitmapLoader
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import btm.m.auraplayer.AuraApplication
import btm.m.auraplayer.MainActivity
import btm.m.auraplayer.R
import btm.m.auraplayer.audio.AudioEngineMode
import btm.m.auraplayer.audio.engine.AuraNativePlayer
import btm.m.auraplayer.auramix.AuraMixAudioEngine
import btm.m.auraplayer.auramix.AuraMixManager
import btm.m.auraplayer.data.CloudApiException
import btm.m.auraplayer.data.LocalAudioArtwork
import btm.m.auraplayer.data.PROVIDER_QQ
import btm.m.auraplayer.data.Song
import btm.m.auraplayer.data.decodeSongArtists
import btm.m.auraplayer.data.netease
import btm.m.auraplayer.data.workshopPluginId
import btm.m.auraplayer.ui.tr
import btm.m.auraplayer.widget.WidgetActionReceiver
import btm.m.auraplayer.widget.WidgetPlaybackSnapshot
import btm.m.auraplayer.widget.WidgetPlaybackState
import btm.m.auraplayer.widget.WidgetUpdateCoordinator
import coil3.SingletonImageLoader
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.toBitmap
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import okhttp3.OkHttpClient
import org.json.JSONObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect

@UnstableApi
class PlaybackService : MediaSessionService() {
    companion object {
        @Volatile
        internal var activeInstance: PlaybackService? = null
            private set
        private const val WIDGET_FALLBACK_CHANNEL_ID = "aura.widget.fallback"
        private const val WIDGET_FALLBACK_NOTIFICATION_ID = 9001
        private const val ACTION_TOGGLE_FAVORITE = "btm.m.auraplayer.ACTION_TOGGLE_FAVORITE"
        private val TOGGLE_FAVORITE_COMMAND = SessionCommand(ACTION_TOGGLE_FAVORITE, android.os.Bundle.EMPTY)
        private const val ACTION_TOGGLE_FLOATING_LYRICS = "btm.m.auraplayer.ACTION_TOGGLE_FLOATING_LYRICS"
        private val FLOATING_LYRICS_COMMAND = SessionCommand(ACTION_TOGGLE_FLOATING_LYRICS, android.os.Bundle.EMPTY)
    }

    private var session: MediaSession? = null
    private var sessionLyricsPlayer: SessionLyricsPlayer? = null
    private var sessionLyricsJob: kotlinx.coroutines.Job? = null
    private var sessionLyricsGeneration = 0L
    private var bluetoothLyrics: BluetoothLyrics? = null
    private var lastAppliedLyricsButtonActive: Boolean? = null
    private var lastAppliedFavoriteButtonActive: Boolean? = null
    private var favoritePrefetchJob: kotlinx.coroutines.Job? = null
    private val inFlightNeteaseLikes = mutableSetOf<Long>()
    private var engineInstance: AuraPlaybackEngine? = null
    private val playerInstance: Player? get() = engineInstance?.player
    private var transportInstance: btm.m.auraplayer.audio.FadingPlayer? = null
    private var sharedDataSourceFactory: DataSource.Factory? = null
    private var isSwitchingEngine = false
    private var usbReceiver: BroadcastReceiver? = null
    private var audioDeviceCallback: AudioDeviceCallback? = null
    private val serviceScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main.immediate)
    private val state by lazy { getSharedPreferences("aura.playback.queue", MODE_PRIVATE) }
    private val playbackPreferences by lazy { PlaybackPreferences(this) }
    private var sleepTimer: PlaybackSleepTimer? = null
    internal val sleepTimerEnd: SleepTimerEnd? get() = sleepTimer?.end

    internal fun shuffleOrderIndices(): IntArray? = (playerInstance as? ExoPlayer)?.let(::shuffleOrderIndices)

    private fun shuffleOrderIndices(player: ExoPlayer): IntArray? {
        val count = player.mediaItemCount
        if (count <= 0) return null
        if (!player.shuffleModeEnabled) return IntArray(count) { it }
        val order = player.shuffleOrder
        if (order.length != count) return null
        val result = IntArray(count)
        val seen = BooleanArray(count)
        var index = order.firstIndex
        var position = 0
        while (index in 0 until count && !seen[index] && position < count) {
            seen[index] = true
            result[position++] = index
            index = order.getNextIndex(index)
        }
        return if (position == count) result else null
    }

    /**
     * 播放或切换随机模式后，把 ExoPlayer 生成的默认随机顺序换成可增量插入的顺序。
     * 之后 addMediaItems 不再重建随机列表。
     */
    internal fun adoptInsertableShuffleOrder() {
        (playerInstance as? ExoPlayer)?.let(::adoptInsertableShuffleOrder)
    }

    private fun adoptInsertableShuffleOrder(player: Player) {
        (player as? ExoPlayer)?.let(::adoptInsertableShuffleOrder)
    }

    private fun adoptInsertableShuffleOrder(player: ExoPlayer) {
        if (!player.shuffleModeEnabled) return
        if (player.shuffleOrder is InsertableShuffleOrder) return
        val order = shuffleOrderIndices(player) ?: return
        player.setShuffleOrder(InsertableShuffleOrder(order))
    }

    /** 列表播放时直接在服务端设置队列并生成随机顺序，避免 MediaController 异步竞态。 */
    internal fun setMediaItemsWithShuffle(items: List<MediaItem>, startIndex: Int, shuffle: Boolean): Boolean {
        val player = playerInstance ?: return false
        if (items.isEmpty()) return false
        if (shuffle) {
            player.repeatMode = androidx.media3.common.Player.REPEAT_MODE_ALL
            player.shuffleModeEnabled = true
        }
        player.setMediaItems(items, startIndex.coerceIn(0, items.lastIndex), 0)
        if (shuffle) {
            (player as? ExoPlayer)?.setShuffleOrder(ShuffleOrder.DefaultShuffleOrder(items.size, System.nanoTime()))
            adoptInsertableShuffleOrder(player)
        }
        resetManualNextAnchor()
        return true
    }

    /** 切换到随机模式时直接生成新随机顺序。 */
    internal fun enableShuffleAndRebuild(): Boolean {
        val player = playerInstance ?: return false
        val count = player.mediaItemCount
        if (count <= 0) return false
        player.repeatMode = androidx.media3.common.Player.REPEAT_MODE_ALL
        player.shuffleModeEnabled = true
        (player as? ExoPlayer)?.setShuffleOrder(ShuffleOrder.DefaultShuffleOrder(count, System.nanoTime()))
        adoptInsertableShuffleOrder(player)
        resetManualNextAnchor()
        return true
    }

    /** 仅在列表播放或切换到随机模式时调用：生成全新的随机顺序并包装成可增量插入版本。 */
    internal fun rebuildShuffleOrder() {
        val player = playerInstance ?: return
        if (!player.shuffleModeEnabled) player.shuffleModeEnabled = true
        val count = player.mediaItemCount
        if (count <= 0) return
        (player as? ExoPlayer)?.setShuffleOrder(ShuffleOrder.DefaultShuffleOrder(count, System.nanoTime()))
        adoptInsertableShuffleOrder(player)
        resetManualNextAnchor()
    }

    private var manualNextAnchor = -1
    private var manualNextAnchorKey: String? = null

    internal fun resetManualNextAnchor() {
        manualNextAnchor = -1
        manualNextAnchorKey = null
    }

    /** 追加到队尾前清除“插到上一首之后”的提示，避免随机顺序把追加项当成下一首。 */
    internal fun prepareAppend() {
        ((playerInstance as? ExoPlayer)?.shuffleOrder as? InsertableShuffleOrder)?.insertAfter = -1
    }

    /** 把一组媒体插入到当前歌曲（或上一批“下一首播放”歌曲）之后，不重建随机顺序。 */
    internal fun addNext(items: List<MediaItem>): Boolean {
        val player = playerInstance ?: return false
        val count = player.mediaItemCount
        if (count <= 0 || items.isEmpty()) return false
        val current = player.currentMediaItemIndex
        if (current !in 0 until count) return false
        val anchorValid = manualNextAnchor in 0 until count && manualNextAnchorKey != null &&
            player.getMediaItemAt(manualNextAnchor).mediaId == manualNextAnchorKey
        val anchor = if (anchorValid) manualNextAnchor else current
        val insertAt = anchor + 1
        if (player.shuffleModeEnabled) {
            val exo = player as? ExoPlayer
            if (exo != null) {
                if (exo.shuffleOrder !is InsertableShuffleOrder) adoptInsertableShuffleOrder(exo)
                val order = exo.shuffleOrder as? InsertableShuffleOrder ?: return false
                order.insertAfter = anchor
            }
        }
        player.addMediaItems(insertAt, items)
        manualNextAnchor = insertAt + items.size - 1
        manualNextAnchorKey = items.last().mediaId
        return true
    }

    /** 在随机播放顺序中移动一项（from/to 都是界面上的随机顺序位置）。 */
    internal fun moveShuffleItem(from: Int, to: Int): Boolean {
        val player = playerInstance ?: return false
        if (!player.shuffleModeEnabled) return false
        val exo = player as? ExoPlayer ?: return false
        val order = shuffleOrderIndices(exo) ?: return false
        if (from !in order.indices || to !in order.indices || from == to) return false
        val desired = order.toMutableList()
        val moved = desired.removeAt(from)
        desired.add(to, moved)
        exo.setShuffleOrder(InsertableShuffleOrder(desired.toIntArray()))
        resetManualNextAnchor()
        return true
    }

    /**
     * 随机顺序的可增量插入版本。cloneAndInsert 默认把新项放在插入位置原有项之前，
     * 以保持 replace/一般插入的顺序；addNext 会先把 insertAfter 指到上一批末尾。
     */
    private class InsertableShuffleOrder(
        private val order: IntArray,
        var insertAfter: Int = -1,
    ) : ShuffleOrder {
        override fun getLength(): Int = order.size
        override fun getFirstIndex(): Int = order.firstOrNull() ?: C.INDEX_UNSET
        override fun getLastIndex(): Int = order.lastOrNull() ?: C.INDEX_UNSET
        override fun getNextIndex(index: Int): Int {
            val position = order.indexOf(index)
            return if (position >= 0 && position + 1 < order.size) order[position + 1] else C.INDEX_UNSET
        }
        override fun getPreviousIndex(index: Int): Int {
            val position = order.indexOf(index)
            return if (position > 0) order[position - 1] else C.INDEX_UNSET
        }
        override fun cloneAndInsert(insertIndex: Int, count: Int): ShuffleOrder {
            if (count <= 0) return this
            val shifted = IntArray(order.size) { i ->
                val value = order[i]
                if (value >= insertIndex) value + count else value
            }
            val added = IntArray(count) { insertIndex + it }
            val result = ArrayList<Int>(order.size + count)
            if (insertAfter >= 0) {
                val mapped = if (insertAfter >= insertIndex) insertAfter + count else insertAfter
                var inserted = false
                for (value in shifted) {
                    result += value
                    if (!inserted && value == mapped) {
                        for (index in added) result += index
                        inserted = true
                    }
                }
                if (!inserted) for (index in added) result += index
            } else if (insertIndex in order.indices) {
                val anchor = insertIndex + count
                var inserted = false
                for (value in shifted) {
                    if (!inserted && value == anchor) {
                        for (index in added) result += index
                        inserted = true
                    }
                    result += value
                }
                if (!inserted) for (index in added) result += index
            } else {
                for (value in shifted) result += value
                for (index in added) result += index
            }
            return InsertableShuffleOrder(result.toIntArray())
        }
        override fun cloneAndRemove(indexFrom: Int, indexToExclusive: Int): ShuffleOrder {
            val removed = indexToExclusive - indexFrom
            if (removed <= 0) return this
            val result = ArrayList<Int>(order.size - removed)
            for (value in order) {
                if (value < indexFrom || value >= indexToExclusive) {
                    result += if (value >= indexToExclusive) value - removed else value
                }
            }
            return InsertableShuffleOrder(result.toIntArray())
        }
        override fun cloneAndClear(): ShuffleOrder = InsertableShuffleOrder(IntArray(0))
    }

    private var auraMix: AuraMixManager? = null
    private var auraMixEngine: AuraMixAudioEngine? = null
    private var neteaseScrobble: NeteaseScrobbleTracker? = null
    private var listeningProfile: ListeningProfileTracker? = null
    private var listenBrainz: ListenBrainzTracker? = null
    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        val app = application as AuraApplication
        val http = OkHttpDataSource.Factory(btm.m.auraplayer.data.CloudHttpClient.media)
            .setDefaultRequestProperties(mapOf("Referer" to "https://music.163.com/"))
        val audioCache = PlaybackAudioCache.get(this)
        val resolving = ResolvingDataSource.Factory(http) { spec ->
            if (spec.uri.scheme == "aura" && spec.uri.host == "netease") {
                val id = spec.uri.lastPathSegment?.toLongOrNull() ?: throw java.io.IOException("INVALID_SONG")
                val level = spec.uri.getQueryParameter("quality") ?: PlaybackPreferences(this).defaultQualityFor(isQq = false).level
                val resolvedUrl = app.api.resolveBlocking(id, level)
                val cacheKey = playbackAudioCacheKey("netease", "$id", level, app.neteaseAudioCacheScope())
                val resolvedInfo = PlaybackStreams.records[id]
                if (cacheKey != null) {
                    if (resolvedInfo?.isTrial == true) {
                        PlaybackAudioCache.markTrialKey(cacheKey)
                        PlaybackAudioCache.removeStreamInfo(this, cacheKey)
                    } else {
                        PlaybackAudioCache.clearTrialKey(cacheKey)
                        if (resolvedInfo != null) {
                            PlaybackAudioCache.saveStreamInfo(this, cacheKey, resolvedInfo)
                        }
                    }
                }
                spec.withUri(Uri.parse(resolvedUrl))
            } else if (spec.uri.scheme == "aura" && spec.uri.host == "qqmusic") {
                val mid = spec.uri.lastPathSegment ?: throw java.io.IOException("INVALID_SONG")
                val level = spec.uri.getQueryParameter("quality") ?: PlaybackPreferences(this).defaultQualityFor(isQq = true).level
                val resolvedUrl = app.qq.resolveBlocking(mid, level)
                val cacheKey = playbackAudioCacheKey("qqmusic", mid, level, app.qqAudioCacheScope())
                val resolvedInfo = PlaybackStreams.qqRecords[mid]
                if (cacheKey != null && resolvedInfo != null) {
                    PlaybackAudioCache.saveStreamInfo(this, cacheKey, resolvedInfo)
                }
                spec.withUri(Uri.parse(resolvedUrl))
            } else if (spec.uri.scheme == "aura" && spec.uri.host == "workshop") {
                val pluginId = spec.uri.pathSegments.firstOrNull()?.takeIf { it.isNotBlank() }
                    ?: throw java.io.IOException("INVALID_WORKSHOP_STREAM")
                val creds = app.workshop.getSourceCredentials(pluginId)
                val kugouSession = app.workshop.getKugouSession(pluginId, creds.baseUrl)
                val (resolvedUrl, headers) = btm.m.auraplayer.data.WorkshopClient.resolveWorkshopStreamBlocking(
                    pluginId = pluginId,
                    uri = spec.uri,
                    source = app.workshop.getSourcePayload(pluginId),
                    creds = creds,
                    kugouSession = kugouSession,
                    kugouApi = kugouSession?.let { app.workshop.kugouAccountApi(creds) },
                )
                spec.buildUpon()
                    .setUri(Uri.parse(resolvedUrl))
                    .setHttpRequestHeaders(headers)
                    .build()
            } else spec
        }
        val cacheSource = androidx.media3.datasource.cache.CacheDataSource.Factory()
            .setCache(audioCache)
            .setUpstreamDataSourceFactory(resolving)
            .setFlags(androidx.media3.datasource.cache.CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
        val cloudSource = ResolvingDataSource.Factory(cacheSource) { spec ->
            val uri = spec.uri
            if (uri.scheme == "aura") {
                val host = uri.host.orEmpty()
                val trackId = uri.lastPathSegment
                if (trackId != null && (host == "netease" || host == "qqmusic")) {
                    val prefs = PlaybackPreferences(this)
                    val requestedLevel = uri.getQueryParameter("quality") ?: prefs.defaultQualityFor(host == "qqmusic").level
                    val manualOverride = uri.getQueryParameter("manual") == "1"
                    val requestedQuality = StreamQuality.entries.firstOrNull { it.level == requestedLevel } ?: StreamQuality.STANDARD
                    val metered = !manualOverride && btm.m.auraplayer.data.NetworkTrafficPolicy.isMetered(this)
                    val targetQuality = prefs.effectiveQuality(requestedQuality, metered)
                    val scope = if (host == "netease") app.neteaseAudioCacheScope() else app.qqAudioCacheScope()
                    val effectiveLevel = if (metered && targetQuality != requestedQuality) {
                        val cached = if (host == "netease") {
                            trackId.toLongOrNull()?.let { songId ->
                                PlaybackAudioCache.findCachedQuality(this, songId, requestedQuality, targetQuality)
                            }
                        } else {
                            PlaybackAudioCache.findCachedQqQuality(this, trackId, requestedQuality, targetQuality)
                        }
                        (cached ?: targetQuality).level
                    } else {
                        targetQuality.level
                    }
                    val key = playbackAudioCacheKey(host, trackId, effectiveLevel, scope)
                    if (key != null && PlaybackAudioCache.isTrialKey(key)) {
                        runCatching { audioCache.removeResource(key) }
                    }
                    if (key != null && PlaybackAudioCache.isFullyCached(this, key)) {
                        val restored = PlaybackAudioCache.readStreamInfo(this, key)
                            ?: StreamInfo(level = effectiveLevel, codec = "", bitrate = 0, sampleRate = 0)
                        if (host == "netease") {
                            trackId.toLongOrNull()?.let { songId -> PlaybackStreams.records[songId] = restored }
                        } else {
                            PlaybackStreams.qqRecords[trackId] = restored
                        }
                    }
                    val effectiveUri = if (effectiveLevel != uri.getQueryParameter("quality") || manualOverride) {
                        uri.buildUpon().clearQuery().appendQueryParameter("quality", effectiveLevel).build()
                    } else {
                        uri
                    }
                    if (key != null) {
                        spec.buildUpon().setUri(effectiveUri).setKey(key).setFlags(playbackAudioCacheFlags(spec.flags)).build()
                    } else {
                        spec.withUri(effectiveUri)
                    }
                } else if (host == "workshop" && trackId != null) {
                    val scope = app.workshop.sourceCacheScope(trackId)
                    val effectiveUri = if (uri.getQueryParameter("mode") == "kugou") {
                        val creds = app.workshop.getSourceCredentials(trackId)
                        if (creds.baseUrl.isBlank() && app.workshop.getKugouSession(trackId, creds.baseUrl) == null) uri else {
                            val requested = when (creds.kugouQuality) {
                                "flac" -> StreamQuality.LOSSLESS
                                "320" -> StreamQuality.HIGH
                                else -> StreamQuality.STANDARD
                            }
                            val capped = PlaybackPreferences(this).effectiveQuality(
                                requested, btm.m.auraplayer.data.NetworkTrafficPolicy.isMetered(this),
                            )
                            val level = when (capped) {
                                StreamQuality.LOSSLESS -> "flac"
                                StreamQuality.HIGH -> "320"
                                else -> "128"
                            }
                            uri.buildUpon().appendQueryParameter("quality", level).build()
                        }
                    } else uri
                    val mediaKey = btm.m.auraplayer.data.CloudMetadataCache.digest(effectiveUri.toString())
                    spec.buildUpon().setUri(effectiveUri).setKey("workshop:$trackId:$scope:$mediaKey")
                        .setFlags(playbackAudioCacheFlags(spec.flags)).build()
                } else {
                    spec
                }
            } else {
                spec
            }
        }
        val source = DefaultDataSource.Factory(this, cloudSource)
        sharedDataSourceFactory = source
        val mixEngine = AuraMixAudioEngine().also { auraMixEngine = it }
        val initialMode = app.effects.state.value.audioEngineMode
        val engine = createEngineWithFallback(initialMode, app, source, mixEngine)
        attachEngine(engine, app, source, mixEngine, initialSetup = true)
        val audioManager = getSystemService(AudioManager::class.java)
        app.floatingLyricsController.notifyPlaybackChanged()
        app.hyperIslandLyricsController.notifyPlaybackChanged()
        WidgetUpdateCoordinator.requestUpdate(this)
        serviceScope.launch {
            while (true) {
                kotlinx.coroutines.delay(15_000L)
                val p = playerInstance ?: continue
                val playing = p.isPlaying || (transportInstance?.isPlayRequested == true && p.playbackState == androidx.media3.common.Player.STATE_BUFFERING)
                if (playing &&
                    app.desktopWidget.current.showProgress &&
                    app.desktopWidget.current.periodicProgressRefresh &&
                    WidgetUpdateCoordinator.hasActiveWidgets(this@PlaybackService)
                ) {
                    WidgetUpdateCoordinator.requestUpdate(this@PlaybackService)
                }
            }
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                        if (app.effects.usbExclusiveEnabled) {
                            val usbDev = btm.m.auraplayer.audio.usb.UsbAudioDevice.getInstance(this@PlaybackService)
                            val audioDev = usbDev.findUsbAudioDevice(app.effects.usbPreferredDeviceKey)
                            if (audioDev != null && !usbDev.hasPermission(audioDev)) {
                                usbDev.requestPermission(audioDev) {
                                    engineInstance?.onUsbAttached() ?: app.effects.refreshUsbStatus()
                                }
                            } else {
                                engineInstance?.onUsbAttached() ?: app.effects.refreshUsbStatus()
                            }
                        }
                    }
                    UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                        val detached = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                        if (app.effects.isUsbExclusiveActive && app.effects.usbPauseOnDetachEnabled && engineInstance?.player?.isPlaying == true) {
                            engineInstance?.player?.pause()
                        }
                        engineInstance?.onUsbDetached(detached) ?: app.effects.refreshUsbStatus()
                    }
                }
            }
        }
        usbReceiver = receiver
        registerReceiver(
            receiver,
            IntentFilter().apply {
                addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
                addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            },
            Context.RECEIVER_EXPORTED,
        )
        val deviceCb = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
                if (addedDevices.any { BluetoothLyrics.isBluetoothDevice(it) }) {
                    refreshBluetoothLyrics()
                }
                val hasUsb = addedDevices.any {
                    it.type == AudioDeviceInfo.TYPE_USB_DEVICE || it.type == AudioDeviceInfo.TYPE_USB_HEADSET
                }
                if (hasUsb && app.effects.usbExclusiveEnabled) {
                    val usbDev = btm.m.auraplayer.audio.usb.UsbAudioDevice.getInstance(this@PlaybackService)
                    val audioDev = usbDev.findUsbAudioDevice(app.effects.usbPreferredDeviceKey)
                    if (audioDev != null && !usbDev.hasPermission(audioDev)) {
                        usbDev.requestPermission(audioDev) {
                            engineInstance?.onUsbAttached() ?: app.effects.refreshUsbStatus()
                        }
                    } else {
                        engineInstance?.onUsbAttached() ?: app.effects.refreshUsbStatus()
                    }
                }
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
                if (removedDevices.any { BluetoothLyrics.isBluetoothDevice(it) }) {
                    refreshBluetoothLyrics()
                }
                val hasUsb = removedDevices.any {
                    it.type == AudioDeviceInfo.TYPE_USB_DEVICE || it.type == AudioDeviceInfo.TYPE_USB_HEADSET
                }
                if (hasUsb && btm.m.auraplayer.audio.usb.UsbAudioDevice.getInstance(this@PlaybackService).findUsbAudioDevice(app.effects.usbPreferredDeviceKey) == null) {
                    // Only treat as physical removal when UsbManager also reports no USB audio device.
                    if (app.effects.isUsbExclusiveActive && app.effects.usbPauseOnDetachEnabled && engineInstance?.player?.isPlaying == true) {
                        engineInstance?.player?.pause()
                    }
                    engineInstance?.onUsbDetached(null) ?: app.effects.refreshUsbStatus()
                }
            }
        }
        audioDeviceCallback = deviceCb
        audioManager?.registerAudioDeviceCallback(deviceCb, android.os.Handler(android.os.Looper.getMainLooper()))
        serviceScope.launch {
            var previousAlways = app.effects.state.value.alwaysPlay
            var previousUsbExclusive = app.effects.state.value.usbExclusive
            var previousUsbTuningSig = usbTuningSignature(app.effects.state.value)
            var previousUsbVolume = app.effects.state.value.usbVolume
            var previousEngineMode = app.effects.state.value.audioEngineMode
            var previousNativeSig = nativeConfigSignature(app.effects.state.value)
            app.effects.state.collect { settings ->
                if (settings.audioEngineMode != previousEngineMode) {
                    previousEngineMode = settings.audioEngineMode
                    switchAudioEngine(settings.audioEngineMode)
                }
                val newNativeSig = nativeConfigSignature(settings)
                if (newNativeSig != previousNativeSig) {
                    previousNativeSig = newNativeSig
                    engineInstance?.onNativeSettingsChanged()
                }
                if (settings.alwaysPlay != previousAlways) {
                    previousAlways = settings.alwaysPlay
                    engineInstance?.let { eng ->
                        eng.updateAudioAttributes(eng.player.audioAttributes, !settings.alwaysPlay)
                    }
                }
                if (settings.usbExclusive != previousUsbExclusive) {
                    previousUsbExclusive = settings.usbExclusive
                    engineInstance?.onUsbExclusiveToggled(settings.usbExclusive)
                }
                val newUsbTuningSig = usbTuningSignature(settings)
                if (newUsbTuningSig != previousUsbTuningSig) {
                    previousUsbTuningSig = newUsbTuningSig
                    engineInstance?.onUsbTuningChanged()
                }
                if (settings.usbVolume != previousUsbVolume) {
                    previousUsbVolume = settings.usbVolume
                    engineInstance?.onUsbVolumeChanged(settings.usbVolume)
                }
            }
        }
        serviceScope.launch {
            var lastSavedPosition = -1L
            var elapsedTicks = 0
            while (true) {
                val deadline = playbackPreferences.sleepDeadline
                if (deadline > 0 && android.os.SystemClock.elapsedRealtime() >= deadline) {
                    playbackPreferences.sleepDeadline = 0L
                    transportInstance?.pause()
                }
                val currentPlayer = playerInstance
                if (currentPlayer != null) {
                    neteaseScrobble?.onTick(currentPlayer)
                    listeningProfile?.onTick(currentPlayer)
                    listenBrainz?.onTick(currentPlayer)
                    elapsedTicks++
                    if (elapsedTicks >= 4 && currentPlayer.isPlaying) {
                        elapsedTicks = 0
                        val pos = currentPlayer.currentPosition.coerceAtLeast(0L)
                        if (kotlin.math.abs(pos - lastSavedPosition) >= 1500L) {
                            lastSavedPosition = pos
                            state.edit().putLong("position", pos).apply()
                        }
                    }
                }
                kotlinx.coroutines.delay(500)
            }
        }
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val result = super.onStartCommand(intent, flags, startId)
        val action = intent?.action
        if (action in WidgetActionReceiver.SUPPORTED_ACTIONS) {
            if ((playerInstance?.mediaItemCount ?: 0) <= 0) {
                ensureFallbackForegroundAndStop()
            } else {
                handleWidgetAction(intent, forcePlayOnColdStart = true)
            }
        }
        return result
    }

    internal fun currentWidgetSnapshot(): WidgetPlaybackSnapshot? {
        val player = playerInstance ?: return null
        val playRequested = transportInstance?.isPlayRequested ?: player.playWhenReady
        return WidgetPlaybackState.fromLivePlayer(this, player, playRequested)
    }

    internal fun currentCutoutRingPlayback(): btm.m.auraplayer.ui.CutoutRingPlaybackSnapshot? {
        val player = playerInstance ?: return null
        val item = player.currentMediaItem ?: return null
        val playRequested = transportInstance?.isPlayRequested ?: player.playWhenReady
        return btm.m.auraplayer.ui.CutoutRingPlaybackSnapshot(
            positionMs = player.currentPosition.coerceAtLeast(0L),
            durationMs = player.duration.takeIf { it > 0L } ?: 0L,
            isPlaying = player.isPlaying || (playRequested && player.playbackState == androidx.media3.common.Player.STATE_BUFFERING),
            playbackSpeed = player.playbackParameters.speed,
            artworkUri = item.mediaMetadata.artworkUri?.toString(),
        )
    }

    internal fun currentFloatingLyricsPlayback(): btm.m.auraplayer.ui.FloatingLyricsPlaybackSnapshot? {
        val player = playerInstance ?: return null
        val item = player.currentMediaItem ?: return null
        val playRequested = transportInstance?.isPlayRequested ?: player.playWhenReady
        return btm.m.auraplayer.ui.FloatingLyricsPlaybackSnapshot(
            song = mediaItemToSong(item),
            positionMs = player.currentPosition.coerceAtLeast(0L),
            durationMs = player.duration.takeIf { it > 0L } ?: 0L,
            isPlaying = player.isPlaying || (playRequested && player.playbackState == androidx.media3.common.Player.STATE_BUFFERING),
            playbackSpeed = player.playbackParameters.speed,
        )
    }

    internal fun syncMediaButtonPreferences(force: Boolean = false) {
        serviceScope.launch {
            val activeSession = session ?: return@launch
            val app = application as? AuraApplication ?: return@launch
            val lyricsActive = app.floatingLyricsController.isEffectivelyActive()
            val favoriteActive = isCurrentSongFavorite(app, playerInstance)
            if (!force &&
                lastAppliedLyricsButtonActive == lyricsActive &&
                lastAppliedFavoriteButtonActive == favoriteActive
            ) return@launch
            lastAppliedLyricsButtonActive = lyricsActive
            lastAppliedFavoriteButtonActive = favoriteActive
            runCatching {
                activeSession.setMediaButtonPreferences(buildMediaButtonPreferences(lyricsActive, favoriteActive))
            }
        }
    }

    private fun buildMediaButtonPreferences(lyricsActive: Boolean, favoriteActive: Boolean): List<CommandButton> {
        val favoriteIconRes = if (favoriteActive) R.drawable.ic_media_favorite_on else R.drawable.ic_media_favorite_off
        val favoriteLabel = if (favoriteActive) {
            tr("unfavorite", "取消收藏")
        } else {
            tr("favorite", "收藏")
        }
        val lyricsIconRes = if (lyricsActive) R.drawable.ic_media_lyrics_on else R.drawable.ic_media_lyrics_off
        val lyricsLabel = if (lyricsActive) {
            tr("floating_lyrics_action_turn_off", "关闭悬浮歌词")
        } else {
            tr("floating_lyrics_action_turn_on", "开启悬浮歌词")
        }
        return listOf(
            CommandButton.Builder(CommandButton.ICON_UNDEFINED)
                .setCustomIconResId(favoriteIconRes)
                .setDisplayName(favoriteLabel)
                .setSessionCommand(TOGGLE_FAVORITE_COMMAND)
                .setSlots(CommandButton.SLOT_BACK_SECONDARY, CommandButton.SLOT_OVERFLOW)
                .build(),
            CommandButton.Builder(CommandButton.ICON_UNDEFINED)
                .setCustomIconResId(lyricsIconRes)
                .setDisplayName(lyricsLabel)
                .setSessionCommand(FLOATING_LYRICS_COMMAND)
                .setSlots(CommandButton.SLOT_FORWARD_SECONDARY, CommandButton.SLOT_OVERFLOW)
                .build(),
        )
    }

    private fun isCurrentSongFavorite(app: AuraApplication, player: androidx.media3.common.Player? = playerInstance): Boolean {
        val item = player?.currentMediaItem ?: return false
        val song = mediaItemToSong(item)
        if (song.netease) {
            val userId = app.activeStoredAccount()?.userId ?: 0L
            return app.neteaseFavorites.isLiked(userId, song.id)
        }
        return app.workshop.kugouFavorite(song.uri) ?: (song.key in app.history.favorites())
    }

    private fun prefetchCurrentSongFavoriteState(player: androidx.media3.common.Player) {
        val item = player.currentMediaItem ?: return
        val app = application as? AuraApplication ?: return
        val song = mediaItemToSong(item)
        if (song.netease) {
            if (app.settings.value.cloudDisabled) return
            val userId = app.activeStoredAccount()?.userId ?: 0L
            if (userId <= 0L || app.neteaseFavorites.isReadyFor(userId)) return
            favoritePrefetchJob?.cancel()
            favoritePrefetchJob = serviceScope.launch {
                runCatching {
                    val ids = app.api.likedSongIds(userId)
                    if (app.activeStoredAccount()?.userId == userId) {
                        app.neteaseFavorites.update(userId, ids)
                    }
                }
            }
        } else if (app.workshop.supportsKugouFavorites(song) && app.workshop.kugouFavorite(song.uri) == null) {
            val pluginId = song.workshopPluginId ?: return
            favoritePrefetchJob?.cancel()
            favoritePrefetchJob = serviceScope.launch {
                runCatching {
                    app.workshop.refreshKugouFavorites(pluginId)
                }
            }
        }
    }

    private fun toggleCurrentSongFavorite() {
        val item = playerInstance?.currentMediaItem ?: return
        val app = application as? AuraApplication ?: return
        val song = mediaItemToSong(item)
        if (app.workshop.supportsKugouFavorites(song)) {
            serviceScope.launch {
                try {
                    app.workshop.toggleKugouFavorite(song)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Exception) {
                    android.widget.Toast.makeText(
                        this@PlaybackService,
                        tr("kugou_favorite_failed", "酷狗云端收藏更新失败，请刷新歌单后重试"),
                        android.widget.Toast.LENGTH_SHORT,
                    ).show()
                }
            }
            return
        }
        if (song.netease) {
            val userId = app.activeStoredAccount()?.userId ?: 0L
            if (userId <= 0L) {
                android.widget.Toast.makeText(
                    this,
                    tr("login_required", "请先登录网易云音乐"),
                    android.widget.Toast.LENGTH_SHORT,
                ).show()
                return
            }
            if (!inFlightNeteaseLikes.add(song.id)) return
            serviceScope.launch {
                try {
                    if (!app.neteaseFavorites.isReadyFor(userId)) {
                        val ids = app.api.likedSongIds(userId)
                        if (app.activeStoredAccount()?.userId != userId) return@launch
                        app.neteaseFavorites.update(userId, ids)
                    }
                    val like = !app.neteaseFavorites.isLiked(userId, song.id)
                    app.api.likeSong(song.id, like)
                    if (app.activeStoredAccount()?.userId != userId) return@launch
                    app.neteaseFavorites.setLiked(userId, song.id, like)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val message = when {
                        e is CloudApiException && e.status == 301 -> tr("session_expired", "登录已过期，请重新登录")
                        e is CloudApiException -> tr("cloud_request_failed", "网易云请求失败") + " (${e.status})"
                        else -> tr("cloud_network_error", "连接失败，请检查网络后重试")
                    }
                    android.widget.Toast.makeText(this@PlaybackService, message, android.widget.Toast.LENGTH_SHORT).show()
                } finally {
                    inFlightNeteaseLikes.remove(song.id)
                }
            }
            return
        }
        app.history.toggle(song)
    }

    private fun mediaItemToSong(item: MediaItem): Song {
        val md = item.mediaMetadata
        val cloud = item.mediaId.startsWith("cloud:")
        val isQq = item.mediaId.startsWith("cloud:qq:")
        val itemUri = item.localConfiguration?.uri
        val cleanUri = when {
            !cloud -> item.mediaId.removePrefix("local:")
            itemUri != null && itemUri.scheme == "aura" -> itemUri.buildUpon().clearQuery().build().toString()
            isQq -> "aura://qqmusic/${item.mediaId.removePrefix("cloud:qq:")}"
            else -> "aura://netease/${item.mediaId.removePrefix("cloud:")}"
        }
        val numericId = item.mediaId.removePrefix("cloud:qq:").removePrefix("cloud:").toLongOrNull()
            ?: item.mediaId.hashCode().toLong()
        return Song(
            id = numericId,
            title = md.title?.toString().orEmpty(),
            artist = md.artist?.toString().orEmpty(),
            album = md.albumTitle?.toString().orEmpty(),
            albumId = md.extras?.getLong("albumId") ?: 0L,
            artistId = md.extras?.getLong("artistId") ?: 0L,
            duration = md.durationMs ?: 0L,
            uri = cleanUri,
            artwork = md.artworkUri?.toString().orEmpty(),
            cloud = cloud,
            artists = decodeSongArtists(md.extras?.getString("artists")),
            provider = if (isQq) PROVIDER_QQ else md.extras?.getString("provider").orEmpty(),
            vip = md.extras?.getBoolean("vip") == true,
            albumRemoteId = md.extras?.getString("albumRemoteId").orEmpty(),
        )
    }

    internal fun handleWidgetAction(intent: Intent?, forcePlayOnColdStart: Boolean = false) {
        val player = playerInstance ?: return
        val transport = transportInstance ?: return
        when (intent?.action) {
            WidgetActionReceiver.ACTION_PLAY_PAUSE -> {
                if (!forcePlayOnColdStart && transport.isPlayRequested) {
                    transport.pause()
                } else {
                    if (player.playbackState == androidx.media3.common.Player.STATE_IDLE) {
                        player.prepare()
                    }
                    transport.play()
                }
            }
            WidgetActionReceiver.ACTION_NEXT -> {
                if (player.playbackState == androidx.media3.common.Player.STATE_IDLE) {
                    player.prepare()
                }
                transport.seekToNextMediaItem()
                transport.play()
            }
            WidgetActionReceiver.ACTION_PREV -> {
                if (player.playbackState == androidx.media3.common.Player.STATE_IDLE) {
                    player.prepare()
                }
                transport.seekToPrevious()
                transport.play()
            }
            WidgetActionReceiver.ACTION_PLAY_QUEUE_INDEX -> {
                val index = intent.getIntExtra(WidgetActionReceiver.EXTRA_QUEUE_INDEX, -1)
                if (index in 0 until player.mediaItemCount) {
                    player.seekToDefaultPosition(index)
                    player.prepare()
                    transport.play()
                }
            }
            WidgetActionReceiver.ACTION_TOGGLE_FAVORITE -> {
                toggleCurrentSongFavorite()
            }
            WidgetActionReceiver.ACTION_CYCLE_PLAYBACK_MODE -> {
                when {
                    player.shuffleModeEnabled -> {
                        player.shuffleModeEnabled = false
                        player.repeatMode = androidx.media3.common.Player.REPEAT_MODE_ALL
                    }
                    player.repeatMode == androidx.media3.common.Player.REPEAT_MODE_ONE -> {
                        player.shuffleModeEnabled = true
                        player.repeatMode = androidx.media3.common.Player.REPEAT_MODE_ALL
                    }
                    else -> {
                        player.shuffleModeEnabled = false
                        player.repeatMode = androidx.media3.common.Player.REPEAT_MODE_ONE
                    }
                }
                if (player.shuffleModeEnabled) rebuildShuffleOrder()
                saveState(player)
            }
        }
        WidgetUpdateCoordinator.requestUpdate(this)
    }

    private fun ensureFallbackForegroundAndStop() {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm != null && nm.getNotificationChannel(WIDGET_FALLBACK_CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(
                    WIDGET_FALLBACK_CHANNEL_ID,
                    "Aura Player Playback",
                    NotificationManager.IMPORTANCE_LOW,
                ),
            )
        }
        val notification: Notification = NotificationCompat.Builder(this, WIDGET_FALLBACK_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_aura)
            .setContentTitle("Aura Player")
            .setSilent(true)
            .build()
        startForeground(WIDGET_FALLBACK_NOTIFICATION_ID, notification)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    internal fun setSleepTimerEnd(target: SleepTimerEnd?) {
        if (target == null) {
            sleepTimer?.cancel()
        } else if (sleepTimer?.start(target) == true) {
            playbackPreferences.sleepDeadline = 0L
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        session?.player?.let(::saveState)
        if (session?.player?.playWhenReady != true) {
            neteaseScrobble?.flushOnStop()
            listeningProfile?.flushOnStop()
            listenBrainz?.flushOnStop()
            stopSelf()
        }
    }
    override fun onDestroy() {
        sessionLyricsJob?.cancel()
        sessionLyricsJob = null
        favoritePrefetchJob?.cancel()
        favoritePrefetchJob = null
        inFlightNeteaseLikes.clear()
        sessionLyricsPlayer = null
        bluetoothLyrics = null
        neteaseScrobble?.flushOnStop()
        neteaseScrobble = null
        listeningProfile?.flushOnStop()
        listeningProfile = null
        listenBrainz?.flushOnStop()
        listenBrainz = null
        if (activeInstance === this) activeInstance = null
        usbReceiver?.let { runCatching { unregisterReceiver(it) } }
        usbReceiver = null
        audioDeviceCallback?.let { cb ->
            runCatching { getSystemService(AudioManager::class.java)?.unregisterAudioDeviceCallback(cb) }
        }
        audioDeviceCallback = null
        serviceScope.cancel()
        auraMix?.close(); auraMix = null
        auraMixEngine?.cancel(); auraMixEngine = null
        (application as AuraApplication).effects.audioSessionId = 0
        playerInstance?.let(::saveState)
        session?.release()
        session = null
        engineInstance?.releaseEngine()
        engineInstance = null
        transportInstance = null
        sharedDataSourceFactory = null
        sleepTimer = null
        lastAppliedLyricsButtonActive = null
        lastAppliedFavoriteButtonActive = null
        (application as AuraApplication).cutoutRingController.notifyPlaybackChanged()
        (application as AuraApplication).floatingLyricsController.notifyPlaybackChanged()
        (application as AuraApplication).hyperIslandLyricsController.notifyPlaybackChanged()
        WidgetUpdateCoordinator.requestUpdate(this)
        super.onDestroy()
    }

    private fun trackKey(item: MediaItem?): String =
        item?.let { it.mediaId.ifBlank { it.localConfiguration?.uri?.toString().orEmpty() } }.orEmpty()

    /** Resolves the active song's timed lyrics and publishes them through the platform session. */
    private fun updateSessionLyrics(player: androidx.media3.common.Player) {
        val item = player.currentMediaItem
        val mediaId = item?.mediaId?.takeIf(String::isNotBlank)
        sessionLyricsJob?.cancel()
        val generation = ++sessionLyricsGeneration
        bluetoothLyrics?.setLines(emptyList())
        sessionLyricsPlayer?.publishColorOsLyrics(mediaId, null)
        if (item == null || mediaId == null) return
        val song = mediaItemToSong(item)
        val app = application as? AuraApplication ?: return
        sessionLyricsJob = serviceScope.launch {
            runCatching {
                app.lyricsRepository.resolveLyrics(song).collect { resolved ->
                    if (generation != sessionLyricsGeneration) return@collect
                    val lines = resolved.select(playbackPreferences.translationSource)
                    sessionLyricsPlayer?.publishColorOsLyrics(mediaId, ColorOsLyrics.payload(song, lines))
                    bluetoothLyrics?.setLines(resolved.primaryLines)
                }
            }.onFailure {
                if (generation == sessionLyricsGeneration) sessionLyricsPlayer?.publishColorOsLyrics(mediaId, null)
            }
        }
    }

    internal fun refreshBluetoothLyrics() {
        bluetoothLyrics?.refresh()
    }

    internal fun refreshSessionLyrics() {
        playerInstance?.let(::updateSessionLyrics)
    }

    private fun notifyAuraSingTrack(app: AuraApplication, player: androidx.media3.common.Player) {
        val item = player.currentMediaItem
        val key = trackKey(item)
        val uri = item?.localConfiguration?.uri?.toString().orEmpty()
        val md = item?.mediaMetadata
        app.auraSing.notifyTrackChanged(
            songKey = key,
            uriString = uri,
            title = md?.title?.toString().orEmpty(),
            artist = md?.artist?.toString().orEmpty(),
            album = md?.albumTitle?.toString().orEmpty(),
            positionMs = player.currentPosition.coerceAtLeast(0L),
        )
    }

    private fun nativeConfigSignature(s: btm.m.auraplayer.audio.EffectsState): String =
        "${s.nativeOutputMode.name}|${s.nativeResamplerQuality.name}|${s.nativeTargetSampleRate}|" +
            "${s.nativeReplayGainMode.name}|${s.nativeStereoBalance}|${s.nativeMonoDownmix}|${s.nativeDitherEnabled}|${s.nativeOutputGainDb}"

    private fun usbTuningSignature(s: btm.m.auraplayer.audio.EffectsState): String =
        "${s.usbBufferMs}|${s.usbLockFixedFormat}|${s.usbBitPerfect}|${s.usbSampleRateMode.name}|" +
            "${s.usbBitDepthMode.name}|${s.usbVolumeMode.name}|${s.usbAsyncFeedback}|${s.usbAntiPop}|${s.usbPreferredDeviceKey}"

    private fun createEngineWithFallback(
        requestedMode: AudioEngineMode,
        app: AuraApplication,
        source: DataSource.Factory,
        mixEngine: AuraMixAudioEngine,
    ): AuraPlaybackEngine {
        val speed = PlaybackPreferences(this).speed
        if (requestedMode == AudioEngineMode.AURA_NATIVE) {
            try {
                return AuraNativePlayer(
                    context = this,
                    dataSourceFactory = source,
                    effects = app.effects,
                    auraSing = app.auraSing,
                    auraMix = mixEngine,
                    initialSpeed = speed,
                )
            } catch (t: Throwable) {
                android.util.Log.e("PlaybackService", "Aura Native init failed, falling back to Media3", t)
                // Keep the saved Aura native preference so a transient startup failure does not
                // rewrite the engine choice back to Media3 after process death.
                android.widget.Toast.makeText(
                    this,
                    tr("audio_engine_native_fallback", "Aura 原生引擎初始化失败，已自动回退至 Media3 引擎"),
                    android.widget.Toast.LENGTH_LONG,
                ).show()
            }
        }
        return Media3PlaybackEngine(
            context = this,
            dataSourceFactory = source,
            effects = app.effects,
            auraSing = app.auraSing,
            auraMix = mixEngine,
            initialSpeed = speed,
        )
    }

    private fun attachEngine(
        engine: AuraPlaybackEngine,
        app: AuraApplication,
        source: DataSource.Factory,
        mixEngine: AuraMixAudioEngine,
        initialSetup: Boolean,
        restoredItems: List<MediaItem>? = null,
        restoredIndex: Int = 0,
        restoredPosMs: Long = 0L,
        restoredRepeatMode: Int? = null,
        restoredShuffle: Boolean? = null,
        restoredSpeed: Float? = null,
        restoredPitch: Float? = null,
        resumePlaying: Boolean = false,
        restoredSleepEnd: SleepTimerEnd? = null,
    ) {
        val player = engine.player
        engineInstance = engine
        app.effects.audioSessionId = engine.engineAudioSessionId

        if (restoredItems != null && restoredItems.isNotEmpty()) {
            player.setMediaItems(restoredItems, restoredIndex.coerceIn(restoredItems.indices), restoredPosMs.coerceAtLeast(0L))
            player.repeatMode = (restoredRepeatMode ?: androidx.media3.common.Player.REPEAT_MODE_ALL)
                .coerceIn(androidx.media3.common.Player.REPEAT_MODE_OFF, androidx.media3.common.Player.REPEAT_MODE_ALL)
            player.shuffleModeEnabled = restoredShuffle ?: false
            if (restoredSpeed != null && restoredPitch != null) {
                player.playbackParameters = androidx.media3.common.PlaybackParameters(restoredSpeed, restoredPitch)
            }
            val scheme = restoredItems[restoredIndex.coerceIn(restoredItems.indices)].localConfiguration?.uri?.scheme
            if (resumePlaying || !scheme.equals("aura", ignoreCase = true)) {
                player.prepare()
            }
            player.playWhenReady = resumePlaying
        } else {
            restoreState(player)
            player.repeatMode = state.getInt("repeatMode", androidx.media3.common.Player.REPEAT_MODE_ALL)
                .coerceIn(androidx.media3.common.Player.REPEAT_MODE_OFF, androidx.media3.common.Player.REPEAT_MODE_ALL)
            player.shuffleModeEnabled = state.getBoolean("shuffle", false)
        }
        adoptInsertableShuffleOrder(player)

        app.effects.notifyTrackChanged(trackKey(player.currentMediaItem))
        notifyAuraSingTrack(app, player)
        sleepTimer = PlaybackSleepTimer(engine).also {
            if (restoredSleepEnd != null) it.start(restoredSleepEnd)
        }
        val scrobbleTracker = NeteaseScrobbleTracker(app).also {
            neteaseScrobble = it
            it.syncInitial(player)
        }
        val profileTracker = ListeningProfileTracker(app).also {
            listeningProfile = it
            it.syncInitial(player)
        }
        val listenBrainzTracker = ListenBrainzTracker(app).also {
            listenBrainz = it
            it.syncInitial(player)
        }
        auraMix = AuraMixManager(
            context = this,
            engine = engine,
            dataSourceFactory = source,
            effects = app.effects,
            settings = app.auraMix,
            audioEngine = mixEngine,
            scope = serviceScope,
            onAutoMixTransition = {
                scrobbleTracker.onAutoTransition(player)
                profileTracker.onAutoTransition(player)
                listenBrainzTracker.onAutoTransition(player)
            },
        )
        player.addListener(object : androidx.media3.common.Player.Listener {
            override fun onPositionDiscontinuity(
                oldPosition: androidx.media3.common.Player.PositionInfo,
                newPosition: androidx.media3.common.Player.PositionInfo,
                reason: Int,
            ) {
                if (engineInstance !== engine) return
                if (reason == androidx.media3.common.Player.DISCONTINUITY_REASON_AUTO_TRANSITION) {
                    scrobbleTracker.onAutoTransition(player)
                    profileTracker.onAutoTransition(player)
                    listenBrainzTracker.onAutoTransition(player)
                    mixEngine.notifyTrackPosition(newPosition.positionMs.coerceAtLeast(0L))
                } else {
                    app.auraSing.notifyPositionDiscontinuity(newPosition.positionMs.coerceAtLeast(0L))
                    mixEngine.notifyTrackPosition(newPosition.positionMs.coerceAtLeast(0L))
                }
            }

            override fun onEvents(player: androidx.media3.common.Player, events: androidx.media3.common.Player.Events) {
                if (engineInstance !== engine) return
                if (events.contains(androidx.media3.common.Player.EVENT_MEDIA_ITEM_TRANSITION)) {
                    resetManualNextAnchor()
                    app.effects.notifyTrackChanged(trackKey(player.currentMediaItem))
                    notifyAuraSingTrack(app, player)
                    mixEngine.notifyTrackPosition(player.currentPosition.coerceAtLeast(0L))
                    scrobbleTracker.onMediaItemTransition(player)
                    profileTracker.onMediaItemTransition(player)
                    listenBrainzTracker.onMediaItemTransition(player)
                    updateSessionLyrics(player)
                    prefetchCurrentSongFavoriteState(player)
                    syncMediaButtonPreferences()
                } else if (events.containsAny(
                        androidx.media3.common.Player.EVENT_IS_PLAYING_CHANGED,
                        androidx.media3.common.Player.EVENT_POSITION_DISCONTINUITY,
                        androidx.media3.common.Player.EVENT_PLAYBACK_PARAMETERS_CHANGED,
                    )) {
                    refreshBluetoothLyrics()
                }
                if (events.containsAny(
                        androidx.media3.common.Player.EVENT_PLAYBACK_STATE_CHANGED,
                        androidx.media3.common.Player.EVENT_IS_PLAYING_CHANGED,
                    )) {
                    scrobbleTracker.onPlaybackStateChanged(player)
                    profileTracker.onPlaybackStateChanged(player)
                    listenBrainzTracker.onPlaybackStateChanged(player)
                }
                if (events.containsAny(
                        androidx.media3.common.Player.EVENT_TIMELINE_CHANGED,
                        androidx.media3.common.Player.EVENT_MEDIA_ITEM_TRANSITION,
                        androidx.media3.common.Player.EVENT_POSITION_DISCONTINUITY,
                        androidx.media3.common.Player.EVENT_PLAYBACK_STATE_CHANGED,
                        androidx.media3.common.Player.EVENT_PLAY_WHEN_READY_CHANGED,
                        androidx.media3.common.Player.EVENT_MEDIA_METADATA_CHANGED,
                        androidx.media3.common.Player.EVENT_REPEAT_MODE_CHANGED,
                        androidx.media3.common.Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED,
                    )) {
                    saveState(player)
                    if (events.contains(androidx.media3.common.Player.EVENT_TIMELINE_CHANGED)) {
                        syncMediaButtonPreferences()
                    }
                    WidgetUpdateCoordinator.requestUpdate(this@PlaybackService)
                    app.cutoutRingController.notifyPlaybackChanged()
                    app.floatingLyricsController.notifyPlaybackChanged()
                    app.hyperIslandLyricsController.notifyPlaybackChanged()
                }
            }
        })

        val transport = btm.m.auraplayer.audio.FadingPlayer(player, app.effects, serviceScope)
        transportInstance = transport
        val sessionPlayer = SessionLyricsPlayer(transport)
        sessionLyricsPlayer = sessionPlayer

        if (initialSetup || session == null) {
            val activity = PendingIntent.getActivity(
                this,
                1,
                Intent(this, MainActivity::class.java)
                    .setAction(MainActivity.ACTION_MEDIA_PLAYER)
                    .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val bitmapLoader = CacheBitmapLoader(AuraMediaBitmapLoader(this, DataSourceBitmapLoader(this)))
            val initialLyricsActive = app.floatingLyricsController.isEffectivelyActive()
            val initialFavoriteActive = isCurrentSongFavorite(app, player)
            lastAppliedLyricsButtonActive = initialLyricsActive
            lastAppliedFavoriteButtonActive = initialFavoriteActive
            val sessionCallback = object : MediaSession.Callback {
                override fun onConnect(
                    session: MediaSession,
                    controller: MediaSession.ControllerInfo,
                ): MediaSession.ConnectionResult {
                    val active = app.floatingLyricsController.isEffectivelyActive()
                    val favorite = isCurrentSongFavorite(app, playerInstance)
                    val sessionCommands = MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS
                        .buildUpon()
                        .add(TOGGLE_FAVORITE_COMMAND)
                        .add(FLOATING_LYRICS_COMMAND)
                        .build()
                    return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                        .setAvailableSessionCommands(sessionCommands)
                        .setMediaButtonPreferences(buildMediaButtonPreferences(active, favorite))
                        .build()
                }

                override fun onCustomCommand(
                    session: MediaSession,
                    controller: MediaSession.ControllerInfo,
                    customCommand: SessionCommand,
                    args: android.os.Bundle,
                ): ListenableFuture<SessionResult> {
                    when (customCommand.customAction) {
                        ACTION_TOGGLE_FAVORITE -> {
                            toggleCurrentSongFavorite()
                            return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                        }
                        ACTION_TOGGLE_FLOATING_LYRICS -> {
                            app.floatingLyricsController.toggleFromMediaControl()
                            return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                        }
                    }
                    return super.onCustomCommand(session, controller, customCommand, args)
                }
            }
            session = MediaSession.Builder(this, sessionPlayer)
                .setSessionActivity(activity)
                .setBitmapLoader(bitmapLoader)
                .setCallback(sessionCallback)
                .setMediaButtonPreferences(buildMediaButtonPreferences(initialLyricsActive, initialFavoriteActive))
                .build()
        } else {
            session?.setPlayer(sessionPlayer)
        }

        val audioManager = getSystemService(AudioManager::class.java)
        bluetoothLyrics = BluetoothLyrics(
            player,
            sessionPlayer,
            audioManager,
            serviceScope,
            isEnabled = { playbackPreferences.bluetoothLyricsEnabled },
            onlyWhenBluetoothConnected = { playbackPreferences.bluetoothLyricsOnlyWhenConnected },
            isUsbExclusiveActive = { app.effects.isUsbExclusiveActive },
            lyricOffsetMs = {
                val key = player.currentMediaItem?.mediaId
                app.lyricOffsets.offsetMs(key)
            },
        )
        updateSessionLyrics(player)
        prefetchCurrentSongFavoriteState(player)
        syncMediaButtonPreferences(force = true)
        WidgetUpdateCoordinator.requestUpdate(this)
        app.cutoutRingController.notifyPlaybackChanged()
        app.floatingLyricsController.notifyPlaybackChanged()
        app.hyperIslandLyricsController.notifyPlaybackChanged()
    }

    private fun switchAudioEngine(targetMode: AudioEngineMode) {
        if (isSwitchingEngine) return
        val oldEngine = engineInstance ?: return
        if (oldEngine.mode == targetMode) return
        val app = application as? AuraApplication ?: return
        val source = sharedDataSourceFactory ?: return
        val mixEngine = auraMixEngine ?: return

        isSwitchingEngine = true
        try {
            val oldPlayer = oldEngine.player
            val items = List(oldPlayer.mediaItemCount) { idx -> oldPlayer.getMediaItemAt(idx) }
            val curIdx = oldPlayer.currentMediaItemIndex.takeIf { it in items.indices } ?: 0
            val curPos = oldPlayer.currentPosition.coerceAtLeast(0L)
            val repMode = sleepTimer?.repeatModeToSave ?: oldPlayer.repeatMode
            val shuffle = oldPlayer.shuffleModeEnabled
            val speed = oldPlayer.playbackParameters.speed
            val pitch = oldPlayer.playbackParameters.pitch
            val wasPlaying = transportInstance?.isPlayRequested ?: oldPlayer.playWhenReady
            val activeSleepEnd = sleepTimer?.end

            // Tear down old observers & fully release old engine BEFORE opening new engine
            // so ExoPlayer releases its AudioTrack & AudioFocus prior to AAudio acquiring them.
            auraMix?.close(); auraMix = null
            sleepTimer?.cancel(); sleepTimer = null
            bluetoothLyrics = null
            neteaseScrobble?.flushOnStop()
            listeningProfile?.flushOnStop()
            listenBrainz?.flushOnStop()
            runCatching { oldPlayer.pause() }
            saveState(oldPlayer)
            engineInstance = null
            runCatching { oldEngine.releaseEngine() }

            val newEngine = createEngineWithFallback(targetMode, app, source, mixEngine)
            attachEngine(
                engine = newEngine,
                app = app,
                source = source,
                mixEngine = mixEngine,
                initialSetup = false,
                restoredItems = items,
                restoredIndex = curIdx,
                restoredPosMs = curPos,
                restoredRepeatMode = repMode,
                restoredShuffle = shuffle,
                restoredSpeed = speed,
                restoredPitch = pitch,
                resumePlaying = wasPlaying,
                restoredSleepEnd = activeSleepEnd,
            )
        } finally {
            isSwitchingEngine = false
        }
    }

    private fun restoreState(player: androidx.media3.common.Player) {
        val count = state.getInt("count", 0)
        if (count <= 0) return
        val items = buildList<MediaItem> {
            repeat(count) { index ->
                val raw = state.getString("item.$index", null) ?: return@repeat
                runCatching {
                    val item = JSONObject(raw)
                    val uri = item.optString("uri").takeIf(String::isNotBlank) ?: return@runCatching
                    add(MediaItem.Builder().setMediaId(item.optString("id"))
                        .setUri(uri)
                        .setMediaMetadata(androidx.media3.common.MediaMetadata.Builder()
                            .setTitle(item.optString("title"))
                            .setArtist(item.optString("artist"))
                            .setAlbumTitle(item.optString("album"))
                            .setExtras(android.os.Bundle().apply {
                                putLong("albumId", item.optLong("albumId")); putLong("artistId", item.optLong("artistId"))
                                putLong("sourceId", item.optLong("sourceId"))
                                putString("artists", item.optString("artists", "[]"))
                                item.optString("provider").takeIf(String::isNotEmpty)?.let { putString("provider", it) }
                                putBoolean("vip", item.optBoolean("vip"))
                                item.optString("albumRemoteId").takeIf(String::isNotEmpty)?.let { putString("albumRemoteId", it) }
                                item.optLong("neteaseSongId", 0L).takeIf { it > 0L }?.let { putLong("neteaseSongId", it) }
                            })
                            .setDurationMs(item.optLong("duration", 0L))
                            .setArtworkUri(item.optString("artwork").takeIf(String::isNotBlank)?.let(Uri::parse))
                            .build())
                        .build())
                }
            }
        }
        if (items.isEmpty()) return
        val index = state.getInt("index", 0).coerceIn(items.indices)
        val position = state.getLong("position", 0L).coerceAtLeast(0L)
        player.setMediaItems(items, index, position)
        // Avoid eagerly buffering cloud streams on cold start until the user explicitly resumes playback.
        val restoredScheme = items[index].localConfiguration?.uri?.scheme
        if (!restoredScheme.equals("aura", ignoreCase = true)) {
            player.prepare()
        }
        // Never resume auto-play on cold relaunch after exiting while playing; keep restored track and progress.
        player.playWhenReady = false
    }

    private fun saveState(player: androidx.media3.common.Player) {
        val editor = state.edit().clear().putInt("count", player.mediaItemCount)
            .putInt("index", player.currentMediaItemIndex)
            .putLong("position", player.currentPosition.coerceAtLeast(0L))
            .putBoolean("playing", player.playWhenReady && player.playbackState != androidx.media3.common.Player.STATE_ENDED)
            .putInt("repeatMode", sleepTimer?.repeatModeToSave ?: player.repeatMode)
            .putBoolean("shuffle", player.shuffleModeEnabled)
        repeat(player.mediaItemCount) { index ->
            val item = player.getMediaItemAt(index)
            val md = item.mediaMetadata
            val rawUri = item.localConfiguration?.uri
            val savedUri = if (rawUri != null && rawUri.scheme == "aura" &&
                (rawUri.host == "netease" || rawUri.host == "qqmusic") && rawUri.getQueryParameter("manual") != null
            ) {
                val q = rawUri.getQueryParameter("quality")
                rawUri.buildUpon().clearQuery().apply {
                    if (!q.isNullOrBlank()) appendQueryParameter("quality", q)
                }.build().toString()
            } else {
                rawUri?.toString().orEmpty()
            }
            editor.putString("item.$index", JSONObject().apply {
                put("id", item.mediaId)
                put("uri", savedUri)
                put("title", md.title?.toString().orEmpty())
                put("artist", md.artist?.toString().orEmpty())
                put("album", md.albumTitle?.toString().orEmpty())
                put("albumId", md.extras?.getLong("albumId") ?: 0L)
                put("artistId", md.extras?.getLong("artistId") ?: 0L)
                put("sourceId", md.extras?.getLong("sourceId") ?: 0L)
                put("artists", md.extras?.getString("artists") ?: "[]")
                md.extras?.getString("provider")?.let { put("provider", it) }
                if (md.extras?.getBoolean("vip") == true) put("vip", true)
                md.extras?.getString("albumRemoteId")?.let { put("albumRemoteId", it) }
                md.extras?.getLong("neteaseSongId")?.takeIf { it > 0L }?.let { put("neteaseSongId", it) }
                put("duration", md.durationMs ?: 0L)
                put("artwork", md.artworkUri?.toString().orEmpty())
            }.toString())
        }
        editor.apply()
    }

    private inner class AuraMediaBitmapLoader(
        private val context: android.content.Context,
        private val fallback: DataSourceBitmapLoader,
    ) : BitmapLoader {
        override fun supportsMimeType(mimeType: String): Boolean = fallback.supportsMimeType(mimeType)

        override fun decodeBitmap(data: ByteArray): ListenableFuture<android.graphics.Bitmap> =
            fallback.decodeBitmap(data)

        override fun loadBitmap(uri: Uri): ListenableFuture<android.graphics.Bitmap> {
            val scheme = uri.scheme?.lowercase()
            if (scheme == LocalAudioArtwork.SCHEME || scheme == "http" || scheme == "https") {
                val future = SettableFuture.create<android.graphics.Bitmap>()
                serviceScope.launch(Dispatchers.IO) {
                    val targetSize = if (scheme == LocalAudioArtwork.SCHEME) 1024 else 640
                    val bitmap = runCatching {
                        val result = SingletonImageLoader.get(context).execute(
                            ImageRequest.Builder(context)
                                .data(uri.toString())
                                .size(targetSize)
                                .allowHardware(false)
                                .build(),
                        ) as? SuccessResult
                        result?.image?.toBitmap()
                    }.getOrNull()
                    if (bitmap != null) {
                        future.set(bitmap)
                    } else {
                        val fallbackUri = if (scheme == LocalAudioArtwork.SCHEME) {
                            LocalAudioArtwork.parse(uri.toString())?.albumArtUri
                                ?.takeIf { it.isNotBlank() }
                                ?.let(Uri::parse)
                        } else {
                            uri
                        }
                        if (fallbackUri != null) {
                            runCatching { fallback.loadBitmap(fallbackUri).get() }
                                .onSuccess(future::set)
                                .onFailure(future::setException)
                        } else {
                            future.setException(java.io.IOException("ARTWORK_UNAVAILABLE"))
                        }
                    }
                }
                return future
            }
            return fallback.loadBitmap(uri)
        }
    }
}
