// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.lyrics

import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import btm.m.auraplayer.data.Song
import btm.m.auraplayer.data.workshopPluginId
import btm.m.auraplayer.playback.LyricTranslationSource
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import java.io.File

data class ResolvedLyrics(
    val primaryLines: List<LyricLine>,
    val llmLines: List<LyricLine>? = null,
    val networkLines: List<LyricLine>? = null,
) {
    val hasDualTranslationSources: Boolean
        get() = llmLines != null &&
            networkLines != null &&
            llmLines.any { !it.translation.isNullOrBlank() } &&
            networkLines.any { !it.translation.isNullOrBlank() }

    fun select(preferred: LyricTranslationSource): List<LyricLine> = when {
        hasDualTranslationSources && preferred == LyricTranslationSource.NETWORK -> networkLines!!
        llmLines != null -> llmLines
        networkLines != null -> networkLines
        else -> primaryLines
    }
}

/** Aura's lifecycle adapter around HyperChanger/HyperMusicCover's original providers and parser. */
class LyricsRepository(
    private val context: Context,
    private val llmConfigProvider: () -> LlmTranslationConfig = { LlmTranslationConfig() },
    private val llmApiKeyProvider: () -> String = { "" },
    private val preferEmbeddedLyricsProvider: () -> Boolean = { true },
    private val lyricLibraryProvider: () -> LyricLibraryStore? = { null },
    private val preferLyricLibraryProvider: () -> Boolean = { true },
    private val workshopLyricsProvider: (Song) -> String? = { null },
) {
    private val cache = object : LinkedHashMap<String, ResolvedLyrics>(24, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ResolvedLyrics>) = size > 24
    }
    private val diskCacheDir by lazy { context.cacheDir.resolve("cloud-lyrics") }
    private data class Answer(val rank: Int, val lines: List<LyricLine>)
    private data class UpgradeSettings(val enabled: Boolean, val priority: List<LyricFormat>)

    /** 每次重建；用户改了开关/顺序立刻生效，读不到时按默认（开启、默认顺序）处理。 */
    private fun upgradeSettings(): UpgradeSettings = runCatching {
        val config = btm.m.auraplayer.playback.NowPlayingSettings(context).state.value
        UpgradeSettings(config.lyricAutoUpgrade, LyricFormat.sanitizePriority(config.lyricFormatPriority))
    }.getOrDefault(UpgradeSettings(true, LyricFormat.DEFAULT_PRIORITY))

    private fun inferLyricFormat(lines: List<LyricLine>): LyricFormat =
        if (lines.any { it.hasWords() }) LyricFormat.KRC else LyricFormat.LRC

    /** 当前歌词质量快照。来源名次固定 0，避免本地歌词因没有在线来源名次而被误判成需要升级。 */
    private fun qualityCandidate(lines: List<LyricLine>, format: LyricFormat, durationMs: Long): LyricCandidate {
        val lyricDuration = lines.maxOfOrNull { it.end } ?: 0
        return LyricCandidate(
            format = format,
            hasWordByWord = lines.any { it.hasWords() },
            hasTranslation = lines.any { !it.translation.isNullOrBlank() },
            hasRoma = lines.any { !it.roma.isNullOrBlank() },
            durationMatch = DurationMatch.of(lyricDuration, durationMs.toInt()),
            sourcePriority = 0,
        )
    }

    /** 自动升级只在缺逐字或翻译时触发；齐了两样的歌词不再重复联网。 */
    private fun needsUpgrade(lines: List<LyricLine>): Boolean =
        lines.none { it.hasWords() } || lines.none { !it.translation.isNullOrBlank() }

    /** 主源名与 Hub 裁决分数：跨源借译文时用来判断「其他源是否更好」；未经过 Hub 时为 unknown/-1。 */
    @Volatile
    internal var primarySource: String = "unknown"
        private set
    @Volatile
    internal var primaryScore: Int = -1
    /** 主歌词的文件格式标签（KRC/QRC/TTML/LRC），摘要里显示「在线 · KRC」。 */
    internal var primaryFormat: String = ""
        private set

    /** 跨源译文合并开关；每次读设置，用户改了立刻生效，读不到时按默认（开启）处理。 */
    internal fun autoMergeTranslationEnabled(): Boolean = runCatching {
        btm.m.auraplayer.playback.NowPlayingSettings(context).state.value.lyricAutoMergeTranslation
    }.getOrDefault(true)

    internal fun primaryLyricSource(): String = primarySource
    internal fun primaryLyricScore(): Int = primaryScore
    internal fun primaryLyricFormat(): String = primaryFormat
    /**
     * 导出为可内嵌的 LRC 文本（下载时写进音频标签）。
     * 放在本类是因为 LyricLine 的时间/文本字段是包内可见，外部包读不到。
     */
    suspend fun embeddedLrc(song: Song): String = runCatching {
        val sep = System.lineSeparator()
        resolveLyrics(song).firstOrNull()?.primaryLines.orEmpty().joinToString(sep) { line ->
            val ms = line.start.toLong()
            val stamp = String.format("[%02d:%02d.%02d]", ms / 60000, ms / 1000 % 60, ms % 1000 / 10)
            val translated = line.translation
            // 原文与翻译各占一行且共用同一时间戳（网易云/QRC 的通行写法），
            // 不用「原文 / 翻译」合并成一行
            if (translated.isNullOrBlank()) stamp + line.text
            else stamp + line.text + sep + stamp + translated
        }
    }.getOrDefault("")

    internal fun updateResolvedLyrics(songKey: String, resolved: ResolvedLyrics) {
        synchronized(cache) { cache[songKey] = resolved }
    }

    fun invalidate(songKey: String) {
        synchronized(cache) { cache.remove(songKey) }
        runCatching { diskCacheFile(songKey).delete() }
    }
    fun clear() {
        synchronized(cache) { cache.clear() }
        runCatching { diskCacheDir.listFiles().orEmpty().filter(File::isFile).forEach { it.delete() } }
    }

    fun lyrics(song: Song): Flow<List<LyricLine>> = resolveLyrics(song).map { it.select(LyricTranslationSource.LLM) }

    fun resolveLyrics(song: Song): Flow<ResolvedLyrics> = flow {
        synchronized(cache) { cache[song.key] }?.let { emit(it); return@flow }
        // 手动匹配过的那首：覆盖表里指定的来源与 ID 优先，取不到才落回下面的自动竞速。
        val manual = withContext(Dispatchers.IO) { ManualLyricOverrideStore.of(context).get(song.key) }
        if (manual != null) {
            val manualLines = ManualLyricMatch.linesOf(manual)
            if (manualLines.isNotEmpty()) {
                primarySource = "manual"
                primaryScore = -1
                primaryFormat = ""
                val resolved = ResolvedLyrics(primaryLines = manualLines)
                updateResolvedLyrics(song.key, resolved)
                if (song.cloud) withContext(Dispatchers.IO) { writeDiskLyrics(song.key, manualLines) }
                emit(resolved)
                return@flow
            }
        }
        val preferLibrary = preferLyricLibraryProvider()
        val libraryLines = if (preferLibrary) {
            withContext(Dispatchers.IO) { lyricLibraryProvider()?.lookup(song.title, song.artist).orEmpty() }
        } else {
            emptyList()
        }
        val isWorkshop = song.workshopPluginId != null
        val sourceLyrics = if (isWorkshop && libraryLines.isEmpty()) {
            withContext(Dispatchers.IO) {
                runCatching { workshopLyricsProvider(song)?.let(LyricParse::parse).orEmpty() }
                    .getOrDefault(emptyList())
            }
        } else emptyList()
        var own = if (libraryLines.isNotEmpty()) {
            libraryLines
        } else if (isWorkshop) {
            sourceLyrics
        } else {
            withContext(Dispatchers.IO) {
                if (song.cloud) readDiskLyrics(song.key) else local(song)
            }
        }
        val fromLibrary = libraryLines.isNotEmpty()
        val preferEmbedded = !song.cloud && preferEmbeddedLyricsProvider()
        val fromCloudDiskCache = !fromLibrary && song.cloud && own.isNotEmpty()
        val upgrade = upgradeSettings()
        val wantsUpgrade = upgrade.enabled && own.isNotEmpty() && needsUpgrade(own)
        // 来源标签跟着实际取到的那份走：歌词库 / 云端磁盘缓存 / 本地内嵌。
        primarySource = when {
            fromLibrary -> "library"
            song.cloud -> "cache"
            else -> "local"
        }
        primaryScore = -1
        primaryFormat = ""
        var llmVersion: List<LyricLine>? = null
        var networkVersion: List<LyricLine>? = own.takeIf { lines -> lines.any { !it.translation.isNullOrBlank() } }

        var mergeTried = false
        fun snapshot() = ResolvedLyrics(
            primaryLines = own,
            llmLines = llmVersion,
            networkLines = networkVersion ?: own.takeIf { lines -> lines.any { !it.translation.isNullOrBlank() } },
        )
        suspend fun publish(persistCloud: Boolean = false) {
            val resolved = snapshot()
            if (own.isNotEmpty()) {
                updateResolvedLyrics(song.key, resolved)
                if (persistCloud && song.cloud && !fromLibrary) {
                    withContext(Dispatchers.IO) { writeDiskLyrics(song.key, own) }
                }
            }
            emit(resolved)
        }
        // 主歌词定型后才补译文：缺译文才去其他平台借一份按时间轴对齐搬过来（默认开启，失败静默）。
        // 一次播放只借一次；结果写回 cache，下一次直接命中有译文的版本。
        suspend fun mergeTranslation() {
            if (mergeTried) return
            if (own.isEmpty() || !CrossTranslation.needsTranslation(own)) return
            mergeTried = true
            val merged = CrossTranslation.merge(song, own, this@LyricsRepository)
            if (merged === own) return
            own = merged
            networkVersion = own.takeIf { lines -> lines.any { !it.translation.isNullOrBlank() } }
            // 借到的译文跟着写盘，下次启动不必再问一遍；云端曲目才写（本地曲目没有磁盘缓存）。
            publish(persistCloud = song.cloud)
        }
        if (own.isNotEmpty()) publish()
        if ((fromLibrary || fromCloudDiskCache || sourceLyrics.isNotEmpty() || (preferEmbedded && own.isNotEmpty())) && !wantsUpgrade) {
            val llmConfig = llmConfigProvider()
            val llmApiKey = llmApiKeyProvider()
            if (llmConfig.enabled && !LlmLyricLanguageSupport.isSameLanguage(llmConfig, own)) {
                val translated = LlmTranslator.translate(
                    songKey = song.key,
                    songTitle = song.title,
                    artist = song.artist,
                    albumTitle = song.album,
                    lines = own,
                    config = llmConfig,
                    apiKey = llmApiKey,
                    cacheRoot = context.cacheDir,
                )
                if (translated != null) {
                    llmVersion = translated
                    publish()
                }
            }
            mergeTranslation()
            return@flow
        }
        // Same race and 400ms database grace as LyricSource.race; rich ID sources do not
        // delay the catalogue fallback. The original five-provider matching stays intact.
        // Hub 竞速拿到的源名与格式先存这里：内嵌逐行被在线逐字顶掉时要一起写回，
        // 否则摘要只能显示笼统的「在线」。
        var hubSource = ""
        var hubFormat = ""
        var hubScore = -1
        supervisorScope {
            val answers = Channel<Answer>(Channel.UNLIMITED)
            val jobs = mutableListOf<Job>()
            // 四平台统一入口（LyricSourceHub）：自带每源日志与打分，rank 1 先跑；
            // 下面的原有链路整体后移一位，只在 Hub 没结果时兜底。
            fun requestSuspend(rank: Int, block: suspend () -> List<LyricLine>) {
                jobs += launch(Dispatchers.IO) {
                    val rows = try { block() } catch (e: CancellationException) { throw e }
                        catch (_: Exception) { emptyList() }
                    answers.trySend(Answer(rank, rows))
                }
            }
            fun request(rank: Int, block: () -> List<LyricLine>) {
                jobs += launch(Dispatchers.IO) {
                    val rows = try { runInterruptible { block() } } catch (e: CancellationException) { throw e }
                        catch (_: Exception) { emptyList() }
                    answers.trySend(Answer(rank, rows))
                }
            }
            val neteaseSong = song.cloud && song.provider != "qq"
            val pkg = if (neteaseSong) "com.netease.cloudmusic" else "btm.m.auraplayer"
            val query = NcmLyrics.build(song.title, song.artist, song.album, song.duration)
            val order = OnlineLyrics.order(pkg)
            requestSuspend(1) {
                LyricSourceHub.race(
                    title = song.title,
                    artist = song.artist,
                    album = song.album,
                    durationMs = song.duration,
                    neteaseId = if (neteaseSong) song.id.toString() else null,
                    qqId = if (!neteaseSong && song.provider == "qq") song.id.toString() else null,
                    formatPriority = upgrade.priority,
                )?.let { pick ->
                    // 只有主歌词还没定型（首次在线取词）才认 Hub 的源名；磁盘缓存命中时保持 cache/local。
                    hubSource = pick.result.source
                    hubFormat = pick.format.label
                    hubScore = pick.score.total
                    if (own.isEmpty()) {
                        primarySource = pick.result.source
                        primaryScore = pick.score.total
                        primaryFormat = hubFormat
                    }
                    LyricParse.parse(pick.result.text, pick.payload.translation, pick.payload.roma)
                }.orEmpty()
            }
            if (neteaseSong) {
                request(2) { NcmLyrics.lyricsOf(song.id.toString(), android.os.SystemClock.uptimeMillis())?.let {
                    LyricParse.parse(it.body, it.translation, it.roma)
                }.orEmpty() }
                listOf(
                    "https://raw.githubusercontent.com/amll-dev/amll-ttml-db/main/ncm-lyrics/${song.id}.ttml",
                    "https://cdn.jsdelivr.net/gh/amll-dev/amll-ttml-db@main/ncm-lyrics/${song.id}.ttml",
                ).forEach { url -> request(0) { Http.get(url, "AuraTtml").body?.let(LyricParse::parse).orEmpty() } }
                request(0) { TtmlHub.lookup(context, "ncm-lyrics", song.id.toString())?.let(LyricParse::parse).orEmpty() }
                request(3) { OnlineLyrics.ask(OnlineLyrics.Src.QQ, query)?.let { LyricParse.parse(it.body, it.translation, it.roma) }.orEmpty() }
            } else {
                order.take(2).forEachIndexed { index, source -> request(index + 2) {
                    OnlineLyrics.ask(source, query)?.let { LyricParse.parse(it.body, it.translation, it.roma) }.orEmpty()
                } }
            }
            // 已有歌词只允许按质量升级（richer/upgraded），不按在线来源名次硬覆盖：
            // 歌词库 / 云端磁盘缓存 / 优先内嵌这三条早退来源原本就应保护主歌词。
            val keepExisting = own.isNotEmpty() && (fromLibrary || fromCloudDiskCache || preferEmbedded)
            var rank = if (own.isEmpty() || !keepExisting) Int.MAX_VALUE else -1
            var grace: Answer? = null
            val overallDeadline = android.os.SystemClock.uptimeMillis() + 8000L
            var deadline = overallDeadline
            var pending = jobs.size
            try {
                while (pending > 0) {
                    val left = deadline - android.os.SystemClock.uptimeMillis()
                    if (left <= 0) break
                    val answer = withTimeoutOrNull(left) { answers.receive() }
                    if (answer == null) {
                        val ready = grace ?: break
                        val rows = LyricParse.splitInlineTranslations(ready.lines)
                        own = if (own.isEmpty()) rows else LyricParse.borrow(own, rows, true, true).lines
                        rank = minOf(rank, ready.rank); grace = null
                        networkVersion = own.takeIf { lines -> lines.any { !it.translation.isNullOrBlank() } }
                        publish()
                        deadline = overallDeadline
                        continue
                    }
                    pending--
                    if (answer.lines.isEmpty()) continue
                    if (own.isEmpty() && song.cloud && answer.rank > 0 && pending > 0) {
                        if (grace == null || answer.rank < grace.rank) grace = answer
                        deadline = minOf(deadline, android.os.SystemClock.uptimeMillis() + 400L)
                        continue
                    }
                    val rows = LyricParse.splitInlineTranslations(answer.lines)
                    // 本地/内嵌歌词让 rank 停在 -1，会把所有在线结果挡在外面：内嵌只有逐行时，
                    // 在线的逐字版本永远上不来（生活革命 PEDRO. 默认走内嵌逐行）。
                    // 手头没有逐字轴、而这份在线结果有逐字轴，就让在线这份当主歌词。
                    // 同理，自动升级开启时，当前歌词缺逐字或翻译、新候选分数明显更高也换主歌词。
                    val nextFormat = if (answer.rank == 1) {
                        LyricFormat.fromName(hubFormat) ?: inferLyricFormat(rows)
                    } else inferLyricFormat(rows)
                    val richer = upgrade.enabled && rows.any { it.hasWords() } && own.none { it.hasWords() }
                    val upgraded = upgrade.enabled && own.isNotEmpty() &&
                        shouldUpgrade(qualityCandidate(own, inferLyricFormat(own), song.duration), qualityCandidate(rows, nextFormat, song.duration))
                    if ((richer || upgraded) && own.isNotEmpty()) {
                        primarySource = if (answer.rank == 1) hubSource.ifEmpty { "online" } else "online"
                        primaryScore = if (answer.rank == 1) hubScore else -1
                        primaryFormat = nextFormat.label
                    }
                    own = if (answer.rank < rank || richer || upgraded) {
                        val merged = LyricParse.borrow(rows, own, true, true).lines
                        rank = answer.rank
                        merged
                    } else LyricParse.borrow(own, rows, true, true).lines
                    networkVersion = own.takeIf { lines -> lines.any { !it.translation.isNullOrBlank() } }
                    publish()
                }
                grace?.let { answer ->
                    val rows = LyricParse.splitInlineTranslations(answer.lines)
                    own = if (own.isEmpty()) rows else LyricParse.borrow(own, rows, true, true).lines
                    networkVersion = own.takeIf { lines -> lines.any { !it.translation.isNullOrBlank() } }
                    publish()
                }
                val missedPrimary = own.isEmpty()
                if (missedPrimary) {
                    // Same lower-priority sources, sequentially, only after the fast pair misses.
                    for (source in order.drop(2)) {
                        currentCoroutineContext().ensureActive()
                        val found = withContext(Dispatchers.IO) { runInterruptible { OnlineLyrics.ask(source, query) } } ?: continue
                        own = LyricParse.splitInlineTranslations(LyricParse.parse(found.body, found.translation, found.roma))
                        if (own.isNotEmpty()) {
                            networkVersion = own.takeIf { lines -> lines.any { !it.translation.isNullOrBlank() } }
                            publish()
                            break
                        }
                    }
                }
                if (own.isEmpty() && !preferLibrary) {
                    val fallbackLibrary = withContext(Dispatchers.IO) {
                        lyricLibraryProvider()?.lookup(song.title, song.artist).orEmpty()
                    }
                    if (fallbackLibrary.isNotEmpty()) {
                        own = fallbackLibrary
                        networkVersion = own.takeIf { lines -> lines.any { !it.translation.isNullOrBlank() } }
                        publish()
                    }
                }
                if (own.isNotEmpty()) {
                    if (!missedPrimary) {
                        for (source in order.drop(2)) {
                            val translations = own.none { !it.translation.isNullOrBlank() } && LyricParse.foreign(own)
                            val romas = own.none { !it.roma.isNullOrBlank() } && LyricParse.romanisable(own)
                            if (!translations && !romas) break
                            currentCoroutineContext().ensureActive()
                            val found = withContext(Dispatchers.IO) { runInterruptible { OnlineLyrics.ask(source, query) } } ?: continue
                            val other = LyricParse.parse(found.body, found.translation, found.roma)
                            val loan = LyricParse.borrow(own, other, translations, romas)
                            if (loan.translations > 0 || loan.romas > 0) {
                                own = loan.lines
                                if (own.any { !it.translation.isNullOrBlank() }) {
                                    networkVersion = own
                                }
                                publish()
                            }
                        }
                    }
                    val llmConfig = llmConfigProvider()
                    val llmApiKey = llmApiKeyProvider()
                    val canRunLlm = llmConfig.enabled &&
                        !LlmLyricLanguageSupport.isSameLanguage(llmConfig, own)
                    if (canRunLlm) {
                        val translated = LlmTranslator.translate(
                            songKey = song.key,
                            songTitle = song.title,
                            artist = song.artist,
                            albumTitle = song.album,
                            lines = own,
                            config = llmConfig,
                            apiKey = llmApiKey,
                            cacheRoot = context.cacheDir,
                        )
                        if (translated != null) {
                            llmVersion = translated
                            publish()
                        }
                    }
                }
            } finally { jobs.forEach { it.cancel() }; answers.close() }
        }
        mergeTranslation()
        publish(persistCloud = own.isNotEmpty())
    }

    private fun diskCacheFile(songKey: String): File {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(songKey.toByteArray())
            .joinToString("") { "%02x".format(it) }
        return File(diskCacheDir, "$digest.json")
    }

    private fun encodeLine(line: LyricLine): org.json.JSONObject = org.json.JSONObject().apply {
        put("t", line.text)
        line.translation?.let { put("tr", it) }
        line.roma?.let { put("r", it) }
        put("s", line.start)
        put("e", line.end)
        if (line.opposite) put("o", true)
        line.sylStart?.let { arr -> put("ss", org.json.JSONArray().apply { arr.forEach(::put) }) }
        line.sylEnd?.let { arr -> put("se", org.json.JSONArray().apply { arr.forEach(::put) }) }
        line.charEnd?.let { arr -> put("ce", org.json.JSONArray().apply { arr.forEach(::put) }) }
        line.bg?.let { put("bg", encodeLine(it)) }
    }

    private fun decodeLine(obj: org.json.JSONObject): LyricLine {
        fun intArray(key: String): IntArray? {
            val arr = obj.optJSONArray(key) ?: return null
            return IntArray(arr.length()) { arr.getInt(it) }
        }
        return LyricLine(
            obj.getString("t"),
            if (obj.has("tr")) obj.optString("tr").takeIf { it.isNotEmpty() } else null,
            if (obj.has("r")) obj.optString("r").takeIf { it.isNotEmpty() } else null,
            obj.getInt("s"),
            obj.getInt("e"),
            obj.optBoolean("o", false),
            intArray("ss"),
            intArray("se"),
            intArray("ce"),
        ).apply {
            obj.optJSONObject("bg")?.let { bg = decodeLine(it) }
        }
    }

    private fun readDiskLyrics(songKey: String): List<LyricLine> = runCatching {
        val file = diskCacheFile(songKey)
        if (!file.isFile) return@runCatching emptyList()
        val obj = org.json.JSONObject(file.readText())
        val age = System.currentTimeMillis() - obj.optLong("savedAt", 0L)
        if (age < 0L || age > 14L * 24 * 60 * 60 * 1000) {
            file.delete()
            return@runCatching emptyList()
        }
        val arr = obj.getJSONArray("lines")
        List(arr.length()) { decodeLine(arr.getJSONObject(it)) }
    }.getOrDefault(emptyList())

    private fun writeDiskLyrics(songKey: String, lines: List<LyricLine>) {
        if (lines.isEmpty()) return
        runCatching {
            diskCacheDir.mkdirs()
            val target = diskCacheFile(songKey)
            val tmp = File(diskCacheDir, "${target.name}.tmp")
            val arr = org.json.JSONArray().apply { lines.forEach { put(encodeLine(it)) } }
            tmp.writeText(org.json.JSONObject().put("savedAt", System.currentTimeMillis()).put("lines", arr).toString())
            java.nio.file.Files.move(tmp.toPath(), target.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            val files = diskCacheDir.listFiles { f -> f.extension == "json" }.orEmpty().sortedBy { it.lastModified() }
            var totalBytes = files.sumOf { it.length() }
            val maxBytes = 8L * 1024 * 1024
            for (old in files) {
                if (totalBytes <= maxBytes) break
                val len = old.length()
                if (old.delete()) totalBytes -= len
            }
        }
    }

    internal fun matchLocalLyrics(song: Song, matches: (String) -> Boolean): String? {
        if (song.cloud) return null
        fun snippet(lines: List<LyricLine>): String? = lines.firstNotNullOfOrNull { line ->
            listOfNotNull(line.text, line.translation, line.roma, line.bg?.text).firstOrNull(matches)
        }

        return snippet(embeddedLocalLyrics(song, copyWhenMissingLyrics = false))
            ?: snippet(sidecarLyrics(song))
            ?: snippet(lyricLibraryProvider()?.lookup(song.title, song.artist).orEmpty())
    }

    private fun local(song: Song): List<LyricLine> {
        if (song.cloud) return emptyList()
        return embeddedLocalLyrics(song).ifEmpty { sidecarLyrics(song) }
    }

    private fun embeddedLocalLyrics(song: Song, copyWhenMissingLyrics: Boolean = true): List<LyricLine> {
        val embedded = runCatching {
            btm.m.auraplayer.tags.LocalAudioTags.embeddedLyrics(context, song, copyWhenMissingLyrics)
        }.getOrDefault("")
        return if (embedded.isBlank()) emptyList() else LyricParse.splitInlineTranslations(LyricParse.parse(embedded))
    }

    private fun sidecarLyrics(song: Song): List<LyricLine> {
        return runCatching {
            val uri = Uri.parse(song.uri)
            val path = if (uri.scheme == "file") uri.path else context.contentResolver
                .query(uri, arrayOf(MediaStore.Audio.Media.DATA), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                }
            if (path.isNullOrBlank()) return@runCatching emptyList()
            for (extension in listOf("ttml", "yrc", "lrc")) {
                val file = File(path.substringBeforeLast('.') + ".$extension")
                if (file.isFile && file.canRead() && file.length() <= 1024 * 1024) {
                    val parsed = LyricParse.splitInlineTranslations(LyricParse.parse(file.readText()))
                    if (parsed.isNotEmpty()) return@runCatching parsed
                }
            }
            emptyList()
        }.getOrDefault(emptyList())
    }
}
