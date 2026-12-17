package com.roychong.audiobook.player

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.roychong.audiobook.AppSettings
import com.roychong.audiobook.book.Book
import com.roychong.audiobook.book.BookStore
import com.roychong.audiobook.book.Position
import com.roychong.audiobook.book.SpeechChunk
import com.roychong.audiobook.book.SpeechChunker
import com.roychong.audiobook.tts.AudioDecode
import com.roychong.audiobook.tts.AudioMeta
import com.roychong.audiobook.tts.BookAudioStore
import com.roychong.audiobook.tts.TtsClient
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 朗读控制器：分块合成、磁盘预取、连续播放、KTV 进度和归档。
 *
 * 关键变化（v0.2）：
 *  - 不再一句一请求，而是按用户选择的块长（120 / 300 / 2000 字…）请求 TTS；
 *  - 首块永远压到 80 字以内，先快速开口；
 *  - 合成线程只看“预取目标”往前跑，播放在后面消费，云端不会无限调用；
 *  - 每块音频落盘缓存，并 append 到“本模型 + 本次播放”的归档文件；
 *  - 大块也能从块中间恢复：保存字符偏移，恢复时按权重 seek 到对应音频位置。
 */
class ReadingController(context: Context) {

    data class PlayerState(
        val bookId: String? = null,
        val bookTitle: String = "",
        val chapterIndex: Int = 0,
        val chapterTitle: String = "",
        val chapterCount: Int = 0,
        val sentenceIndex: Int = 0,
        val sentenceCount: Int = 0,
        val playing: Boolean = false,
        val preparing: Boolean = false,
        val speaking: Boolean = false,
        val preloading: Boolean = false,
        val buffering: Boolean = false,
        /** 后台正在预读（未播放时也会运行）。 */
        val prefetching: Boolean = false,
        /** 最近的预读请求失败过，正在自动重试。 */
        val retrying: Boolean = false,
        val preloadBufferedMs: Long = 0L,
        val preloadTargetMs: Long = 0L,
        val bufferedAheadMs: Long = 0L,
        val resumeTargetMs: Long = 0L,
        val chunkIndex: Int = 0,
        val chunkCount: Int = 0,
        val error: String? = null,
        val sleepAt: Long = 0L,
        val loading: Boolean = false,
    )

    interface Listener {
        fun onState(state: PlayerState)
        fun onHighlight(chapter: Int, sentence: Int, fraction: Float)
        fun onFinished() {}
    }

    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<Listener>()
    private val store = BookStore(app)
    private val settings = AppSettings(app)
    private val player = AudioPlayer(app)
    private val audio = BookAudioStore(app)
    private val loader = Executors.newSingleThreadExecutor()

    /**
     * 最近解码好的 PCM 块。预取线程解码一次拿到时长，播放线程取块时直接复用，
     * 避免同一块解两遍（Opus 解码每块约 1~2 秒，主要是旧手机 MediaCodec 的包开销）。
     */
    private val decodedCache = java.util.Collections.synchronizedMap(
        object : LinkedHashMap<String, BookAudioStore.Entry>(8, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<String, BookAudioStore.Entry>?,
            ): Boolean = size > 16
        }
    )

    @Volatile private var book: Book? = null
    @Volatile private var chunks: List<SpeechChunk> = emptyList()
    private var chunkCharsBuilt = -1
    private val weightCache = HashMap<Int, FloatArray>()

    @Volatile private var chapterIndex = 0
    @Volatile private var sentenceIndex = 0
    @Volatile private var sentenceFraction = 0f
    @Volatile private var currentChunkIndex = 0
    @Volatile private var currentChunkFraction = 0f

    @Volatile private var session = 0
    @Volatile private var openToken = 0
    @Volatile private var lastSaved = 0L
    @Volatile private var state = PlayerState()
    private var currentSession: Session? = null
    private var sleepRunnable: Runnable? = null

    private val audioManager = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var focusRequest: AudioFocusRequest? = null
    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        if (change == AudioManager.AUDIOFOCUS_LOSS ||
            change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT ||
            change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK
        ) {
            main.post { pause() }
        }
    }

    // ---------------- 对外 ----------------

    fun addListener(l: Listener) {
        if (!listeners.contains(l)) listeners.add(l)
        main.post { l.onState(state) }
    }

    fun removeListener(l: Listener) {
        listeners.remove(l)
    }

    fun state(): PlayerState = state

    fun currentBook(): Book? = book

    fun currentChapterIndex(): Int = chapterIndex

    fun currentSentenceIndex(): Int = sentenceIndex

    fun currentSentenceText(): String {
        val b = book ?: return ""
        return b.chapters.getOrNull(chapterIndex)?.sentences?.getOrNull(sentenceIndex)?.text.orEmpty()
    }

    fun currentChapter(): com.roychong.audiobook.book.Chapter? =
        book?.chapters?.getOrNull(chapterIndex)

    fun openBook(bookId: String, chapter: Int = -1, sentence: Int = -1, autoPlay: Boolean = false) {
        val b = book
        if (b != null && b.id == bookId) {
            if (chapter >= 0) {
                val c = chapter.coerceIn(0, (b.chapters.size - 1).coerceAtLeast(0))
                val s = sentence.coerceIn(0, (b.chapters.getOrNull(c)?.sentences?.size?.minus(1) ?: 0).coerceAtLeast(0))
                if (state.playing && (c != chapterIndex || s != sentenceIndex)) {
                    moveTo(c, s, play = true)
                } else if (!state.playing) {
                    moveTo(c, s, play = false)
                }
            }
            if (autoPlay) play() else ensurePrefetchSession()
            return
        }
        val token = ++openToken
        stopPlayback(clearBook = true)
        state = PlayerState(loading = true, bookId = bookId)
        publish()
        loader.execute {
            val loaded = runCatching { store.load(bookId) }.getOrNull()
            val pos = store.progress(bookId)
            main.post {
                if (token != openToken) return@post
                if (loaded == null) {
                    state = state.copy(loading = false, error = "书籍文件不存在")
                    publish()
                    return@post
                }
                book = loaded
                rebuildChunks(loaded)
                val c = (if (chapter >= 0) chapter else pos.chapter)
                    .coerceIn(0, (loaded.chapters.size - 1).coerceAtLeast(0))
                val maxS = (loaded.chapters.getOrNull(c)?.sentences?.size?.minus(1) ?: 0).coerceAtLeast(0)
                val s = (if (sentence >= 0) sentence else pos.sentence).coerceIn(0, maxS)
                chapterIndex = c
                sentenceIndex = s
                sentenceFraction = if (chapter < 0 && sentence < 0) pos.fraction else 0f
                val start = resolveStart(loaded, c, s, pos)
                currentChunkIndex = start.first
                currentChunkFraction = start.second
                settings.saveLastBookId(bookId)
                state = PlayerState(
                    bookId = loaded.id,
                    bookTitle = loaded.title,
                    chapterIndex = c,
                    chapterTitle = loaded.chapters[c].title,
                    chapterCount = loaded.chapters.size,
                    sentenceIndex = s,
                    sentenceCount = loaded.chapters[c].sentences.size,
                    chunkIndex = currentChunkIndex,
                    chunkCount = chunks.size,
                    sleepAt = state.sleepAt,
                )
                publish()
                notifyHighlight()
                if (autoPlay) startSession(currentChunkIndex, currentChunkFraction)
                else ensurePrefetchSession()
            }
        }
    }

    fun play() {
        if (book == null) {
            settings.lastBookId()?.let { openBook(it, autoPlay = true) }
            return
        }
        if (state.playing || state.preloading) return
        val oldSize = chunkCharsBuilt
        ensureChunksFresh()
        if (oldSize != chunkCharsBuilt) {
            // 分块大小变了，旧会话的索引/缓存对应关系已失效，重建预读会话。
            createSession(currentChunkIndex, currentChunkFraction)
        }
        val s = currentSession?.takeIf { it.token == session && !it.cancelled }
            ?: createSession(currentChunkIndex, currentChunkFraction)
            ?: return
        if (state.buffering) {
            // 用户主动点了播放：取消「等缓冲自动恢复」，按当前缓冲直接继续尝试。
            s.waitingBuffer = false
            s.bufferWaiter?.interrupt()
            s.bufferWaiter = null
            state = state.copy(buffering = false)
            publish()
        }
        startPlayback(s)
    }

    fun pause() {
        if (!state.playing && !state.preloading && !state.buffering) return
        val s = currentSession
        stopFeed(s, cancelWait = true)
        saveProgress(force = true)
        abandonFocus()
        state = state.copy(
            playing = false, preparing = false, speaking = false,
            preloading = false, buffering = false,
            preloadBufferedMs = s?.bufferAheadMs ?: state.preloadBufferedMs,
            bufferedAheadMs = s?.bufferAheadMs ?: state.bufferedAheadMs,
            preloadTargetMs = targetPreloadMs(),
            prefetching = s != null && isCurrent(s) && s.synthIndex < chunks.size &&
                s.bufferAheadMs < targetPreloadMs(),
        )
        publish()
        notifyHighlight()
        onActiveChanged?.invoke(false)
    }

    fun toggle() {
        if (state.playing || state.preloading || state.buffering) pause() else play()
    }

    fun stop() {
        stopFeed(currentSession, cancelWait = true)
        saveProgress(force = true)
        cancelCurrentSession()
        abandonFocus()
        state = state.copy(
            playing = false, preparing = false, speaking = false,
            preloading = false, buffering = false, prefetching = false,
            retrying = false, preloadBufferedMs = 0L, bufferedAheadMs = 0L,
        )
        publish()
        onActiveChanged?.invoke(false)
    }

    fun nextSentence() {
        val b = book ?: return
        var c = chapterIndex
        var s = sentenceIndex + 1
        val ch = b.chapters.getOrNull(c) ?: return
        if (s >= ch.sentences.size) {
            c++
            s = 0
        }
        if (c >= b.chapters.size) return
        moveTo(c, s, play = state.playing || state.preloading)
    }

    fun prevSentence() {
        val b = book ?: return
        var c = chapterIndex
        var s = sentenceIndex - 1
        if (s < 0) {
            c--
            if (c < 0) return
            s = (b.chapters[c].sentences.size - 1).coerceAtLeast(0)
        }
        moveTo(c, s, play = state.playing || state.preloading)
    }

    fun nextChapter() {
        val b = book ?: return
        if (chapterIndex + 1 >= b.chapters.size) return
        moveTo(chapterIndex + 1, 0, play = state.playing || state.preloading)
    }

    fun prevChapter() {
        book ?: return
        if (chapterIndex <= 0) return
        moveTo(chapterIndex - 1, 0, play = state.playing || state.preloading)
    }

    fun goToChapter(chapter: Int) =
        moveTo(chapter, 0, play = state.playing || state.preloading)

    fun playFrom(chapter: Int, sentence: Int) = moveTo(chapter, sentence, play = true)

    fun seekTo(chapter: Int, sentence: Int, play: Boolean) = moveTo(chapter, sentence, play)

    fun setSleepTimer(minutes: Int) {
        sleepRunnable?.let { main.removeCallbacks(it) }
        sleepRunnable = null
        if (minutes <= 0) {
            state = state.copy(sleepAt = 0L)
            publish()
            return
        }
        val at = System.currentTimeMillis() + minutes * 60_000L
        state = state.copy(sleepAt = at)
        publish()
        val r = Runnable {
            sleepRunnable = null
            state = state.copy(sleepAt = 0L)
            pause()
            publish()
        }
        sleepRunnable = r
        main.postDelayed(r, minutes * 60_000L)
    }

    fun sleepAt(): Long = state.sleepAt

    fun cacheBytes(): Long = audio.totalBytes()

    fun clearCache() = audio.clearAll()

    fun cachePath(): String = audio.root.absolutePath

    fun release() {
        stopFeed(currentSession, cancelWait = true)
        ++session
        cancelCurrentSession()
        abandonFocus()
        loader.shutdownNow()
        sleepRunnable?.let { main.removeCallbacks(it) }
    }

    var onActiveChanged: ((Boolean) -> Unit)? = null

    // ---------------- 位置/会话 ----------------

    private fun rebuildChunks(book: Book) {
        val size = settings.chunkChars()
        chunks = SpeechChunker.build(book, size)
        chunkCharsBuilt = size
        weightCache.clear()
    }

    /** 设置页改过块长后，下一次播放/跳转时重新切块并把当前位置映射回去。 */
    private fun ensureChunksFresh() {
        val b = book ?: return
        val size = settings.chunkChars()
        if (size == chunkCharsBuilt && chunks.isNotEmpty()) return
        val oldChar = currentCharOffset()
        rebuildChunks(b)
        val ci = chunks.indexOfFirst {
            it.chapterIndex == chapterIndex && oldChar >= it.startChar && oldChar < it.endChar
        }.let { if (it >= 0) it else chunks.indexOfFirst { it.chapterIndex == chapterIndex } }
        if (ci >= 0) {
            currentChunkIndex = ci
            currentChunkFraction = fractionForChar(b, chunks[ci], oldChar)
        }
    }

    private fun currentCharOffset(): Int {
        val b = book ?: return 0
        val chunk = chunks.getOrNull(currentChunkIndex)
        if (chunk != null) return charForChunkFraction(chunk, currentChunkFraction)
        return b.chapters.getOrNull(chapterIndex)?.sentences?.getOrNull(sentenceIndex)?.start ?: 0
    }

    /** 从旧进度/字符偏移定位到 chunk 与块内比例。 */
    private fun resolveStart(book: Book, chapter: Int, sentence: Int, pos: Position): Pair<Int, Float> {
        if (chunks.isEmpty()) return 0 to 0f
        val ch = book.chapters.getOrNull(chapter)
        val targetChar = when {
            pos.charOffset >= 0 -> pos.charOffset.coerceIn(0, ch?.text?.length ?: 0)
            ch != null -> ch.sentences.getOrNull(sentence)?.start ?: 0
            else -> 0
        }
        val ci = chunks.indexOfFirst {
            it.chapterIndex == chapter && targetChar >= it.startChar && targetChar < it.endChar
        }.let { if (it >= 0) it else chunks.indexOfFirst { it.chapterIndex == chapter } }
        if (ci < 0) return 0 to 0f
        val chunk = chunks[ci]
        val frac = fractionForChar(book, chunk, targetChar)
        return ci to frac.coerceIn(0f, 0.999f)
    }

    private fun chunkForSentence(chapter: Int, sentence: Int): SpeechChunk? =
        chunks.firstOrNull {
            it.chapterIndex == chapter && sentence >= it.startSentence && sentence <= it.endSentence
        }

    private fun fractionForSentence(book: Book, chunk: SpeechChunk, sentence: Int): Float {
        val ch = book.chapters.getOrNull(chunk.chapterIndex) ?: return 0f
        val s = ch.sentences.getOrNull(sentence) ?: return 0f
        return fractionForChar(book, chunk, s.start)
    }

    private fun charForChunkFraction(chunk: SpeechChunk, fraction: Float): Int {
        val w = weightsFor(chunk.chapterIndex)
        val lo = w.getOrElse(chunk.startChar) { 0f }
        val hi = w.getOrElse(chunk.endChar) { lo }
        return weightIndex(w, lo + (hi - lo) * fraction.coerceIn(0f, 1f))
    }

    private fun fractionForChar(book: Book, chunk: SpeechChunk, char: Int): Float {
        val ch = book.chapters.getOrNull(chunk.chapterIndex) ?: return 0f
        val w = weightsFor(chunk.chapterIndex)
        val lo = w.getOrElse(chunk.startChar) { 0f }
        val hi = w.getOrElse(chunk.endChar) { lo }
        if (hi <= lo) return 0f
        val target = w.getOrElse(char.coerceIn(chunk.startChar, chunk.endChar)) { lo }
        return ((target - lo) / (hi - lo)).coerceIn(0f, 1f)
    }

    private fun moveTo(chapter: Int, sentence: Int, play: Boolean) {
        val b = book ?: return
        ensureChunksFresh()
        val c = chapter.coerceIn(0, (b.chapters.size - 1).coerceAtLeast(0))
        val ch = b.chapters.getOrNull(c) ?: return
        val s = sentence.coerceIn(0, (ch.sentences.size - 1).coerceAtLeast(0))
        stopFeed(currentSession, cancelWait = true)
        cancelCurrentSession()
        saveProgress(force = true)
        chapterIndex = c
        sentenceIndex = s
        sentenceFraction = 0f
        val chunk = chunkForSentence(c, s)
        currentChunkIndex = chunk?.let { chunks.indexOf(it) } ?: 0
        currentChunkFraction = chunk?.let { fractionForSentence(b, it, s) } ?: 0f
        state = state.copy(
            chapterIndex = c,
            chapterTitle = ch.title,
            sentenceIndex = s,
            sentenceCount = ch.sentences.size,
            playing = false,
            preparing = false,
            speaking = false,
            preloading = false,
            buffering = false,
            prefetching = false,
            retrying = false,
            preloadBufferedMs = 0L,
            bufferedAheadMs = 0L,
            resumeTargetMs = 0L,
            chunkIndex = currentChunkIndex,
            chunkCount = chunks.size,
            error = null,
        )
        publish()
        notifyHighlight()
        saveProgress(force = true)
        if (play) startSession(currentChunkIndex, currentChunkFraction)
        else {
            ensurePrefetchSession()
            onActiveChanged?.invoke(false)
        }
    }

    /** 保证当前书籍/位置有一个预读会话；打开书籍但还没按播放时也会调用。 */
    private fun ensurePrefetchSession() {
        val s = currentSession
        if (s != null && !s.cancelled && s.token == session) return
        createSession(currentChunkIndex, currentChunkFraction)
    }

    /**
     * 建立预读会话：立刻启动两个预取线程按 [targetPreloadMs] 填缓存，
     * 即使还没按播放也会在后台默默运行。
     */
    private fun createSession(startChunk: Int, startFraction: Float): Session? {
        val b = book ?: return null
        if (chunks.isEmpty() || startChunk >= chunks.size) return null
        var idx = startChunk
        var frac = startFraction.coerceIn(0f, 1f)
        if (frac >= 0.985f && idx + 1 < chunks.size) {
            idx++
            frac = 0f
        }
        cancelCurrentSession()
        val token = ++session
        val s = Session(token, b.id, idx, frac)
        currentSession = s
        currentChunkIndex = idx
        currentChunkFraction = frac
        val chunk = chunks[idx]
        val ch = b.chapters[chunk.chapterIndex]
        val startChar = charForChunkFraction(chunk, frac)
        val startSentence = ch.sentenceAt(startChar)
        val startSent = ch.sentences.getOrNull(startSentence)
        val startSentFraction = if (startSent != null) {
            val w = weightsFor(chunk.chapterIndex)
            val ws = w.getOrElse(startSent.start) { 0f }
            val we = w.getOrElse(startSent.end) { ws }
            val tw = w.getOrElse(startChar) { ws }
            if (we > ws) ((tw - ws) / (we - ws)).coerceIn(0f, 1f) else 0f
        } else 0f
        chapterIndex = chunk.chapterIndex
        sentenceIndex = startSentence
        sentenceFraction = startSentFraction
        state = state.copy(
            bookId = b.id,
            bookTitle = b.title,
            chapterIndex = chunk.chapterIndex,
            chapterTitle = ch.title,
            chapterCount = b.chapters.size,
            sentenceIndex = startSentence,
            sentenceCount = ch.sentences.size,
            playing = false,
            preparing = false,
            speaking = false,
            preloading = false,
            buffering = false,
            prefetching = true,
            retrying = false,
            preloadBufferedMs = 0L,
            preloadTargetMs = targetPreloadMs(),
            bufferedAheadMs = 0L,
            resumeTargetMs = 0L,
            chunkIndex = idx,
            chunkCount = chunks.size,
            error = null,
        )
        publish()
        notifyHighlight()
        s.prefetchThreads = (0 until PREFETCH_THREADS).map { i ->
            Thread({ prefetchWorker(s) }, "chunk-prefetch-$i")
        }
        s.prefetchThreads.forEach { it.start() }
        return s
    }

    private fun startSession(startChunk: Int, startFraction: Float) {
        if (chunks.isEmpty() || startChunk >= chunks.size) {
            finishBook()
            return
        }
        val s = createSession(startChunk, startFraction) ?: return
        startPlayback(s)
    }

    private fun startPlayback(s: Session) {
        if (!isCurrent(s)) return
        if (!requestFocus()) {
            state = state.copy(error = "无法获取音频焦点")
            publish()
            onActiveChanged?.invoke(false)
            return
        }
        // 从当前播放位置开始；若上一段几乎播完，直接跳到下一块。
        var idx = s.curChunk
        var frac = s.curFraction.coerceIn(0f, 1f)
        if (frac >= 0.985f && idx + 1 < chunks.size) {
            idx++
            frac = 0f
        }
        synchronized(s.lock) {
            s.curChunk = idx
            s.curFraction = frac
            s.feedIndex = idx
            s.feedStartChunk = idx
            s.feedStartFraction = frac
            s.bufferAheadMs = computeBuffer(s)
            s.lock.notifyAll()
        }
        currentChunkIndex = idx
        currentChunkFraction = frac
        s.waitingBuffer = false
        s.underrun = false
        s.playing = true
        s.feedToken += 1
        val ft = s.feedToken
        state = state.copy(
            playing = true,
            preparing = true,
            speaking = false,
            preloading = true,
            buffering = false,
            prefetching = s.synthIndex < chunks.size && s.bufferAheadMs < targetPreloadMs(),
            retrying = s.trouble,
            preloadBufferedMs = s.bufferAheadMs,
            bufferedAheadMs = s.bufferAheadMs,
            preloadTargetMs = targetPreloadMs(),
            resumeTargetMs = 0L,
            chunkIndex = idx,
            chunkCount = chunks.size,
            error = null,
        )
        publish()
        notifyHighlight()
        onActiveChanged?.invoke(true)
        s.feedThread = Thread({ feedLoop(s, ft) }, "chunk-feeder").also { it.start() }
    }

    /** 停止播放线程/扬声器，但保留会话与预取线程（缓冲不足等待时会继续拉数据）。 */
    private fun stopFeed(s: Session?, cancelWait: Boolean) {
        val ss = s ?: return
        ss.playing = false
        ss.feedToken += 1
        ss.underrun = false
        if (cancelWait) {
            ss.waitingBuffer = false
            ss.bufferWaiter?.interrupt()
            ss.bufferWaiter = null
        }
        ss.speaker?.cancel()
        ss.speaker = null
        ss.speakerRate = 0
        ss.feedThread?.interrupt()
        ss.feedThread = null
        ss.archive?.close()
        ss.archive = null
        player.stop()
        synchronized(ss.lock) { ss.lock.notifyAll() }
    }

    private fun cancelCurrentSession() {
        val s = currentSession ?: return
        currentSession = null
        s.cancelled = true
        s.playing = false
        s.waitingBuffer = false
        val pending = synchronized(s.cancellers) { s.cancellers.toList() }
        pending.forEach { it.cancel() }
        synchronized(s.cancellers) { s.cancellers.clear() }
        synchronized(s.lock) { s.lock.notifyAll() }
        s.prefetchThreads.forEach { it.interrupt() }
        s.feedThread?.interrupt()
        s.feedThread = null
        s.bufferWaiter?.interrupt()
        s.bufferWaiter = null
        s.speaker?.cancel()
        s.speaker = null
        s.speakerRate = 0
        player.stop()
        s.archive?.close()
        s.archive = null
    }

    private fun stopPlayback(clearBook: Boolean) {
        stopFeed(currentSession, cancelWait = true)
        ++session
        cancelCurrentSession()
        saveProgress(force = true)
        abandonFocus()
        if (clearBook) {
            book = null
            chunks = emptyList()
            chunkCharsBuilt = -1
            chapterIndex = 0
            sentenceIndex = 0
            currentChunkIndex = 0
            currentChunkFraction = 0f
            state = PlayerState()
            publish()
        }
    }

    // ---------------- 合成线程 ----------------

    private inner class Session(
        val token: Int,
        val bookId: String,
        val startChunk: Int,
        val startFraction: Float,
    ) {
        val lock = Object()
        @Volatile var synthIndex = startChunk
        @Volatile var feedIndex = startChunk
        @Volatile var feedStartChunk = startChunk
        @Volatile var feedStartFraction = startFraction
        @Volatile var curChunk = startChunk
        @Volatile var curFraction = startFraction
        @Volatile var nextFetch = startChunk
        @Volatile var bufferAheadMs = 0L
        @Volatile var error: String? = null
        @Volatile var cancelled = false
        @Volatile var playing = false
        @Volatile var feedToken = 0
        @Volatile var waitingBuffer = false
        @Volatile var underrun = false
        /** 最近的请求是否失败过（正在自动重试）；UI 用它显示“可能算力不足或网络问题”。 */
        @Volatile var trouble = false
        val completed = HashSet<Int>()
        val durations = HashMap<Int, Long>()
        val baseFractions = HashMap<Int, Float>()
        val cancellers = java.util.Collections.synchronizedSet(HashSet<TtsClient.Canceller>())
        @Volatile var speaker: AudioPlayer.Speaker? = null
        @Volatile var speakerRate = 0
        @Volatile var archive: BookAudioStore.SessionArchive? = null
        @Volatile var archiveModel = ""
        @Volatile var prefetchThreads: List<Thread> = emptyList()
        @Volatile var feedThread: Thread? = null
        @Volatile var bufferWaiter: Thread? = null
    }

    private fun isCurrent(s: Session): Boolean =
        !s.cancelled && s.token == session

    private fun isFeed(s: Session, token: Int): Boolean =
        isCurrent(s) && s.playing && s.feedToken == token

    private fun targetPreloadMs(): Long =
        settings.preloadMinutes().coerceIn(1, 60) * 60_000L

    /** 自动暂停后至少要有这么多「前方缓冲」才自动续播，避免刚播几秒又断。 */
    private fun resumeThresholdMs(): Long =
        min(RESUME_BUFFER_MS, targetPreloadMs()).coerceAtLeast(30_000L)

    private fun prefetchWorker(s: Session) {
        try {
            while (isCurrent(s)) {
                val idx = nextFetchIndex(s)
                if (idx < 0) return
                val chunk = chunks.getOrNull(idx) ?: return
                val entry = fetchChunkWithRetry(s, idx, chunk) ?: return
                synchronized(s.lock) {
                    if (!isCurrent(s)) return
                    s.durations[idx] = entryDurationMs(entry, chunk)
                    s.completed.add(idx)
                    while (s.completed.remove(s.synthIndex)) {
                        s.synthIndex += 1
                    }
                    s.bufferAheadMs = computeBuffer(s)
                    s.lock.notifyAll()
                }
                publishPreload(s)
            }
        } catch (e: Exception) {
            if (isCurrent(s)) fail(s, e.message ?: e.javaClass.simpleName)
        }
    }

    /** 领下一个要合成的块；-1 表示已经领完或会话结束。 */
    private fun nextFetchIndex(s: Session): Int {
        synchronized(s.lock) {
            while (isCurrent(s) && s.error == null) {
                if (s.nextFetch >= chunks.size) return -1
                // 已连续就绪的缓冲 + 领出去还没回来的块，合起来不超过预读目标。
                if (s.nextFetch > s.startChunk && plannedBufferMs(s) >= targetPreloadMs()) {
                    s.lock.wait(400)
                    continue
                }
                val next = s.nextFetch
                s.nextFetch = next + 1
                return next
            }
            return -1
        }
    }

    private fun plannedBufferMs(s: Session): Long {
        var ms = s.bufferAheadMs
        for (i in s.synthIndex until s.nextFetch) {
            ms += s.durations[i] ?: chunks.getOrNull(i)?.let { estimateChunkMs(it) } ?: 0L
        }
        return ms
    }

    /**
     * 持续重试直到成功或会话被取消：不再用固定超时去掐慢请求。
     * 只有明显的配置错误（未配置 / HTTP 4xx 鉴权或参数错误）才直接报错；
     * 超时、Socket closed、HTTP 5xx、429 等都自动退避重试。
     */
    private fun fetchChunkWithRetry(s: Session, idx: Int, chunk: SpeechChunk): BookAudioStore.Entry? {
        var attempt = 0
        while (isCurrent(s)) {
            val canceller = TtsClient.Canceller()
            synchronized(s.cancellers) { s.cancellers.add(canceller) }
            try {
                val entry = fetchChunk(s, chunk, canceller)
                if (!isCurrent(s)) return null
                if (attempt > 0 && s.trouble) {
                    s.trouble = false
                    publishPreload(s)
                }
                return entry
            } catch (e: Exception) {
                if (!isCurrent(s)) return null
                if (e is InterruptedException) return null
                if (isFatalError(e)) throw e
                attempt++
                s.trouble = true
                Log.w(
                    TAG,
                    "chunk ${chunk.chapterIndex}/${chunk.indexInChapter} idx=$idx attempt $attempt failed: " +
                        (e.message ?: e.javaClass.simpleName) + "; auto retry",
                )
                publishPreload(s)
                val backoff = (RETRY_BACKOFF_BASE_MS * attempt)
                    .coerceAtMost(RETRY_BACKOFF_MAX_MS)
                try {
                    Thread.sleep(backoff)
                } catch (_: InterruptedException) {
                    return null
                }
            } finally {
                synchronized(s.cancellers) { s.cancellers.remove(canceller) }
            }
        }
        return null
    }

    private fun isFatalError(e: Exception): Boolean {
        val msg = e.message ?: ""
        if (msg.contains("请先在设置里配置 TTS 服务") ||
            msg.contains("TTS Base URL 为空") ||
            msg.contains("TTS Model 为空")
        ) return true
        val m = Regex("TTS HTTP (\\d{3})").find(msg) ?: return false
        val code = m.groupValues[1].toIntOrNull() ?: return false
        // 408/429 等可重试；其余 4xx 视为配置/请求错误，重试也不会好。
        return code in 400..499 && code != 408 && code != 409 && code != 429
    }

    private fun feedLoop(s: Session, feedToken: Int) {
        try {
            val startChunk = s.feedStartChunk
            // 先等一小段音频，避免一开口就 underrun；之后预取会在后台继续跑。
            var ready = false
            while (isFeed(s, feedToken) && !ready) {
                val enough = synchronized(s.lock) {
                    s.bufferAheadMs >= INITIAL_PRELOAD_MS ||
                        s.synthIndex >= chunks.size ||
                        (s.synthIndex > startChunk && s.bufferAheadMs > 0 &&
                            s.bufferAheadMs >= min(INITIAL_PRELOAD_MS, 6_000L))
                }
                if (enough || s.error != null) {
                    ready = true
                    break
                }
                synchronized(s.lock) { s.lock.wait(200) }
            }
            if (!isFeed(s, feedToken)) return
            main.post {
                if (!isFeed(s, feedToken)) return@post
                state = state.copy(
                    playing = true,
                    preparing = false,
                    preloading = false,
                    buffering = false,
                    prefetching = s.synthIndex < chunks.size && s.bufferAheadMs < targetPreloadMs(),
                    preloadBufferedMs = s.bufferAheadMs,
                    bufferedAheadMs = s.bufferAheadMs,
                )
                publish()
            }

            while (isFeed(s, feedToken)) {
                // 播放通道最多提前垫几块（同时限制总时长），既吸收抖动又不把大块撑爆内存。
                synchronized(s.lock) {
                    while (isFeed(s, feedToken) && fedAheadFull(s)) {
                        s.lock.wait(300)
                    }
                }
                if (!isFeed(s, feedToken)) return
                val idx = s.feedIndex
                if (idx >= chunks.size) break
                synchronized(s.lock) {
                    while (isFeed(s, feedToken) && idx >= s.synthIndex && s.error == null) {
                        s.lock.wait(250)
                    }
                }
                if (!isFeed(s, feedToken)) return
                s.error?.let { throw IllegalStateException(it) }
                val chunk = chunks[idx]
                val entry = getCached(s, idx, chunk)
                    ?: throw IllegalStateException("音频块未就绪")
                synchronized(s.lock) {
                    if (entry.info.durationMs > 0) s.durations[idx] = entry.info.durationMs
                    s.bufferAheadMs = computeBuffer(s)
                    s.lock.notifyAll()
                }
                appendArchive(s, entry)
                if (AudioMeta.isPcm(entry.contentType)) {
                    ensureSpeaker(s, entry)
                    val speaker = s.speaker ?: throw IllegalStateException("播放通道未就绪")
                    var data = AudioMeta.pcmBytes(entry.contentType, entry.bytes)
                    var base = 0f
                    if (idx == s.feedStartChunk && s.feedStartFraction > 0.001f) {
                        val frame = (entry.info.channels * (entry.info.bits / 8)).coerceAtLeast(2)
                        var off = (data.size.toLong() * s.feedStartFraction).toInt()
                        off = (off / frame) * frame
                        off = off.coerceIn(0, (data.size / frame) * frame)
                        data = data.copyOfRange(off, data.size)
                        base = s.feedStartFraction
                    }
                    s.baseFractions[idx] = base
                    if (!speaker.push(idx, data, true, data.size)) return
                } else {
                    playCompressedChunk(s, idx, entry)
                    if (!isFeed(s, feedToken)) return
                }
                s.feedIndex = idx + 1
                synchronized(s.lock) {
                    s.bufferAheadMs = computeBuffer(s)
                    s.lock.notifyAll()
                }
                publishPreload(s)
            }
            if (!isFeed(s, feedToken)) return
            s.speaker?.finish()
            if (isFeed(s, feedToken)) finishBook()
        } catch (e: Exception) {
            if (isFeed(s, feedToken)) fail(s, e.message ?: e.javaClass.simpleName)
        }
    }

    /**
     * 播放中扬声器缓冲见底（合成跟不上播放）：
     * 自动暂停播放，继续后台预取，等前方缓冲达到 [resumeThresholdMs]（默认 5 分钟）
     * 后自动续播；等待期间不报错、不超时掐请求。
     */
    private fun enterBufferWait(s: Session) {
        if (!isCurrent(s) || s.waitingBuffer) return
        var idx = s.curChunk
        var frac = s.curFraction.coerceIn(0f, 1f)
        if (frac >= 0.985f && idx + 1 < chunks.size) {
            idx++
            frac = 0f
        }
        synchronized(s.lock) {
            s.curChunk = idx
            s.curFraction = frac
            s.bufferAheadMs = computeBuffer(s)
            s.lock.notifyAll()
        }
        currentChunkIndex = idx
        currentChunkFraction = frac
        s.waitingBuffer = true
        s.underrun = false
        stopFeed(s, cancelWait = false)
        saveProgress(force = true)
        val target = resumeThresholdMs()
        state = state.copy(
            playing = false,
            preparing = false,
            speaking = false,
            preloading = false,
            buffering = true,
            prefetching = s.synthIndex < chunks.size && s.bufferAheadMs < targetPreloadMs(),
            retrying = s.trouble,
            preloadBufferedMs = s.bufferAheadMs,
            bufferedAheadMs = s.bufferAheadMs,
            preloadTargetMs = target,
            resumeTargetMs = target,
            chunkIndex = idx,
            chunkCount = chunks.size,
        )
        publish()
        val waiter = Thread({ waitForBufferAndResume(s) }, "buffer-waiter")
        s.bufferWaiter = waiter
        waiter.start()
    }

    private fun waitForBufferAndResume(s: Session) {
        try {
            while (isCurrent(s) && s.waitingBuffer) {
                val ok = synchronized(s.lock) {
                    val done = s.synthIndex >= chunks.size
                    val target = resumeThresholdMs()
                    if (done || s.bufferAheadMs >= target) {
                        true
                    } else {
                        s.lock.wait(300)
                        false
                    }
                }
                if (ok) break
            }
            if (!isCurrent(s) || !s.waitingBuffer) return
            main.post {
                if (!isCurrent(s) || !s.waitingBuffer) return@post
                s.waitingBuffer = false
                s.bufferWaiter = null
                if (!requestFocus()) {
                    state = state.copy(
                        buffering = false,
                        error = "无法获取音频焦点",
                        prefetching = s.synthIndex < chunks.size && s.bufferAheadMs < targetPreloadMs(),
                    )
                    publish()
                    onActiveChanged?.invoke(false)
                    return@post
                }
                var idx = s.curChunk
                var frac = s.curFraction.coerceIn(0f, 1f)
                if (frac >= 0.985f && idx + 1 < chunks.size) {
                    idx++
                    frac = 0f
                }
                synchronized(s.lock) {
                    s.curChunk = idx
                    s.curFraction = frac
                    s.feedIndex = idx
                    s.feedStartChunk = idx
                    s.feedStartFraction = frac
                    s.bufferAheadMs = computeBuffer(s)
                    s.lock.notifyAll()
                }
                currentChunkIndex = idx
                currentChunkFraction = frac
                s.underrun = false
                s.playing = true
                s.feedToken += 1
                val ft = s.feedToken
                state = state.copy(
                    playing = true,
                    preparing = false,
                    speaking = false,
                    preloading = false,
                    buffering = false,
                    prefetching = s.synthIndex < chunks.size && s.bufferAheadMs < targetPreloadMs(),
                    retrying = s.trouble,
                    error = null,
                    preloadBufferedMs = s.bufferAheadMs,
                    bufferedAheadMs = s.bufferAheadMs,
                    preloadTargetMs = targetPreloadMs(),
                    resumeTargetMs = 0L,
                    chunkIndex = idx,
                    chunkCount = chunks.size,
                )
                publish()
                onActiveChanged?.invoke(true)
                s.feedThread = Thread({ feedLoop(s, ft) }, "chunk-feeder").also { it.start() }
            }
        } catch (_: InterruptedException) {
        }
    }

    /** 当前块之后已经推进播放通道的块是否已经够深（需持有 s.lock）。 */
    private fun fedAheadFull(s: Session): Boolean {
        if (s.feedIndex - s.curChunk >= MAX_FEED_AHEAD_CHUNKS) return true
        var ms = 0L
        for (i in (s.curChunk + 1) until s.feedIndex) {
            ms += s.durations[i] ?: chunks.getOrNull(i)?.let { estimateChunkMs(it) } ?: 0L
        }
        return ms >= MAX_FEED_AHEAD_MS
    }

    private fun fetchChunk(
        s: Session,
        chunk: SpeechChunk,
        canceller: TtsClient.Canceller,
    ): BookAudioStore.Entry? {
        val b = book ?: return null
        val text = chunk.text(b).trim()
        if (text.isEmpty()) return BookAudioStore.Entry(
            "audio/pcm;rate=24000;channels=1", ByteArray(0),
            AudioMeta.inspect("audio/pcm;rate=24000;channels=1", ByteArray(0))
        )
        val cfg = settings.tts()
        if (!cfg.configured) throw IllegalStateException("请先在设置里配置 TTS 服务")
        val key = audio.chunkKey(cfg.baseUrl, cfg.model, cfg.voice, text)
        // 预取阶段只检查和落盘原始字节，不做解码（压缩块解码很贵，等真正播放前再解）。
        audio.get(s.bookId, key)?.let { return it }
        if (!isCurrent(s)) return null
        val out = TtsClient.synthesize(
            base = cfg.baseUrl,
            key = cfg.apiKey,
            model = cfg.model,
            voice = cfg.voice,
            text = text,
            speed = cfg.speed,
            readTimeoutMs = timeoutFor(cfg.timeoutSec, text.length),
            canceller = canceller,
            responseFormat = cfg.format.requestValue,
        )
        if (!isCurrent(s)) return null
        val rawInfo = AudioMeta.inspect(out.contentType, out.bytes)
        val raw = BookAudioStore.Entry(out.contentType, out.bytes, rawInfo)
        audio.put(
            s.bookId, key, out.contentType, out.bytes,
            BookAudioStore.ChunkMeta(
                contentType = out.contentType,
                durationMs = entryDurationMs(raw, chunk),
                sampleRate = rawInfo.sampleRate,
                channels = rawInfo.channels,
                bits = rawInfo.bits,
                pcm = rawInfo.pcm,
                chapterIndex = chunk.chapterIndex,
                indexInChapter = chunk.indexInChapter,
                startChar = chunk.startChar,
                endChar = chunk.endChar,
            ),
        )
        return raw
    }

    /** 不依赖解码的时长估算：Opus 32k 按码率换算（误差约 ±10%），其余按字数估。 */
    private fun entryDurationMs(entry: BookAudioStore.Entry, chunk: SpeechChunk): Long {
        if (entry.info.durationMs > 0) return entry.info.durationMs
        val t = entry.contentType.lowercase()
        if ((t.contains("ogg") || t.contains("opus")) && entry.bytes.isNotEmpty()) {
            // 32 kbps = 4000 B/s → ms = bytes / 4
            return (entry.bytes.size.toLong() / 4L).coerceAtLeast(400L)
        }
        return estimateChunkMs(chunk)
    }

    private fun getCached(s: Session, idx: Int, chunk: SpeechChunk): BookAudioStore.Entry? {
        val b = book ?: return null
        val cfg = settings.tts()
        val key = audio.chunkKey(cfg.baseUrl, cfg.model, cfg.voice, chunk.text(b).trim())
        val entry = audio.get(s.bookId, key) ?: return null
        return playableEntry(key, entry)
    }

    /**
     * 非 PCM 块（Opus / FLAC / MP3 / AAC）在播放前解码成 PCM16 单声道。
     * 缓存仍保存服务端返回的压缩字节；这样既能省网络流量，也能省磁盘缓存。
     */
    private fun playableEntry(key: String, entry: BookAudioStore.Entry): BookAudioStore.Entry {
        if (entry.info.pcm) return entry
        decodedCache[key]?.let { return it }
        val d = AudioDecode.decodeToPcm(entry.bytes, app.cacheDir, entry.contentType)
        val ct = "audio/pcm;rate=${d.sampleRate};channels=1"
        val decoded = BookAudioStore.Entry(ct, d.pcm, AudioMeta.inspect(ct, d.pcm))
        decodedCache[key] = decoded
        return decoded
    }

    private fun ensureSpeaker(s: Session, entry: BookAudioStore.Entry) {
        val rate = entry.info.sampleRate.takeIf { it in 8000..192000 } ?: 24000
        if (s.speaker != null && s.speakerRate == rate) return
        s.speaker?.cancel()
        s.speakerRate = rate
        s.speaker = player.speaker(
            sampleRate = rate,
            onLevel = {},
            onStarted = {
                main.post {
                    if (!isCurrent(s)) return@post
                    state = state.copy(playing = true, preparing = false, preloading = false)
                    publish()
                }
            },
            onProgress = { seg, frac -> onChunkProgress(s, seg, frac) },
            onDone = {},
            speed = settings.tts().speed,
            onBuffering = { buf ->
                if (buf) {
                    // 扬声器真的垫空（合成追不上播放）：自动暂停并等待前方缓冲攒够。
                    s.underrun = true
                    main.post {
                        if (isCurrent(s) && s.playing && s.underrun) {
                            s.underrun = false
                            enterBufferWait(s)
                        }
                    }
                }
            },
        )
    }

    private fun playCompressedChunk(s: Session, idx: Int, entry: BookAudioStore.Entry) {
        var base = 0f
        if (idx == s.feedStartChunk) base = s.feedStartFraction
        s.baseFractions[idx] = base
        player.play(
            contentType = entry.contentType,
            bytes = entry.bytes,
            onLevel = {},
            onProgress = { played, total ->
                if (total > 0) {
                    onChunkProgress(s, idx, (played.toFloat() / total).coerceIn(0f, 1f))
                }
            },
            onDone = {},
            speed = settings.tts().speed,
        )
    }

    private fun onChunkProgress(s: Session, seg: Int, frac: Float) {
        if (!isCurrent(s)) return
        val b = book ?: return
        val chunk = chunks.getOrNull(seg) ?: return
        val base = s.baseFractions[seg] ?: 0f
        val effective = (base + frac.coerceIn(0f, 1f) * (1f - base)).coerceIn(0f, 1f)
        val ch = b.chapters.getOrNull(chunk.chapterIndex) ?: return
        val w = weightsFor(chunk.chapterIndex)
        val lo = w.getOrElse(chunk.startChar) { 0f }
        val hi = w.getOrElse(chunk.endChar) { lo }
        val targetWeight = lo + (hi - lo) * effective
        val targetChar = weightIndex(w, targetWeight).coerceIn(0, ch.text.length)
        val si = ch.sentenceAt(targetChar)
        val sent = ch.sentences.getOrNull(si)
        val sf = if (sent != null) {
            val ws = w.getOrElse(sent.start) { targetWeight }
            val we = w.getOrElse(sent.end) { ws }
            if (we > ws) ((targetWeight - ws) / (we - ws)).coerceIn(0f, 1f) else 0f
        } else 0f

        chapterIndex = chunk.chapterIndex
        sentenceIndex = si
        sentenceFraction = sf
        currentChunkIndex = seg
        currentChunkFraction = effective
        s.curChunk = seg
        s.curFraction = effective
        synchronized(s.lock) {
            s.bufferAheadMs = computeBuffer(s)
            s.lock.notifyAll()
        }
        main.post {
            if (!isCurrent(s)) return@post
            val changed = state.chapterIndex != chunk.chapterIndex ||
                state.sentenceIndex != si || state.chunkIndex != seg
            if (changed) {
                state = state.copy(
                    chapterIndex = chunk.chapterIndex,
                    chapterTitle = ch.title,
                    sentenceIndex = si,
                    sentenceCount = ch.sentences.size,
                    chunkIndex = seg,
                    chunkCount = chunks.size,
                )
                publish()
            }
            listeners.forEach { it.onHighlight(chunk.chapterIndex, si, sf) }
            val now = System.currentTimeMillis()
            if (now - lastSaved > 4000L) {
                lastSaved = now
                saveProgress(force = false)
            }
        }
    }

    private fun computeBuffer(s: Session): Long {
        var ms = 0L
        val cur = s.curChunk
        if (cur < s.synthIndex) {
            val dur = durationOf(s, cur)
            ms += ((1f - s.curFraction.coerceIn(0f, 1f)) * dur).toLong()
        }
        for (i in (cur + 1) until s.synthIndex) ms += durationOf(s, i)
        return ms.coerceAtLeast(0L)
    }

    private fun durationOf(s: Session, idx: Int): Long =
        s.durations[idx] ?: chunks.getOrNull(idx)?.let { estimateChunkMs(it) } ?: 0L

    private fun estimateChunkMs(chunk: SpeechChunk): Long {
        val len = (chunk.endChar - chunk.startChar).coerceAtLeast(0)
        return max(800L, len * 90L)
    }

    private fun publishPreload(s: Session) {
        main.post {
            if (!isCurrent(s)) return@post
            val ahead = s.bufferAheadMs
            val target = if (state.buffering) resumeThresholdMs() else targetPreloadMs()
            val active = s.synthIndex < chunks.size && ahead < targetPreloadMs()
            state = state.copy(
                preloadBufferedMs = ahead,
                bufferedAheadMs = ahead,
                preloadTargetMs = target,
                resumeTargetMs = if (state.buffering) resumeThresholdMs() else 0L,
                prefetching = active,
                retrying = s.trouble,
                chunkIndex = if (state.buffering || s.playing) state.chunkIndex else s.curChunk,
                chunkCount = chunks.size,
            )
            publish()
        }
    }

    private fun appendArchive(s: Session, entry: BookAudioStore.Entry) {
        val cfg = settings.tts()
        val model = cfg.model.ifBlank { "unknown" }
        var ar = s.archive
        if (ar == null || s.archiveModel != model || !ar.compatible(entry)) {
            ar?.close()
            ar = audio.newArchive(s.bookId, model, book?.title.orEmpty(), entry)
            s.archive = ar
            s.archiveModel = model
        }
        ar.append(entry)
    }

    /**
     * read timeout 只用于发现「连接真的死了」，不用于掐慢请求：
     * 超时后会走自动重试（换 channel），而不是让播放失败。下限 10 分钟，
     * 给慢设备 / 排队留足时间；one-api 自身有 300s RELAY_TIMEOUT。
     */
    private fun timeoutFor(configSec: Int, chars: Int): Int {
        val byChars = 30_000L + chars.toLong() * 150L
        return max(max(configSec * 1000L, byChars), 600_000L)
            .coerceAtMost(1_800_000L)
            .toInt()
    }

    private fun fail(s: Session, message: String) {
        main.post {
            if (s.token != session) return@post
            stopFeed(s, cancelWait = true)
            ++session
            cancelCurrentSession()
            state = state.copy(
                playing = false, preparing = false, speaking = false,
                preloading = false, buffering = false, prefetching = false,
                retrying = false, resumeTargetMs = 0L, error = message,
            )
            publish()
            saveProgress(force = true)
            onActiveChanged?.invoke(false)
        }
    }

    private fun finishBook() {
        stopFeed(currentSession, cancelWait = true)
        ++session
        cancelCurrentSession()
        chapterIndex = (book?.chapters?.size ?: 1).coerceAtLeast(1) - 1
        sentenceIndex = book?.chapters?.getOrNull(chapterIndex)?.sentences?.lastIndex?.coerceAtLeast(0) ?: 0
        val b = book
        if (b != null) {
            store.saveProgress(
                b.id,
                Position(
                    chapterIndex, sentenceIndex, 1f, System.currentTimeMillis(), 100,
                    charOffset = b.chapters.getOrNull(chapterIndex)?.text?.length ?: 0,
                ),
            )
        }
        abandonFocus()
        state = state.copy(
            playing = false, preparing = false, speaking = false,
            preloading = false, buffering = false, prefetching = false,
            retrying = false, preloadBufferedMs = 0L, bufferedAheadMs = 0L,
            preloadTargetMs = 0L, resumeTargetMs = 0L,
        )
        publish()
        listeners.forEach { it.onFinished() }
        onActiveChanged?.invoke(false)
    }

    // ---------------- 进度/权重 ----------------

    private fun weightsFor(chapter: Int): FloatArray =
        weightCache.getOrPut(chapter) {
            val text = book?.chapters?.getOrNull(chapter)?.text.orEmpty()
            val cum = FloatArray(text.length + 1)
            var acc = 0f
            for (i in text.indices) {
                acc += 1f
                acc += when (text[i]) {
                    '。', '！', '？', '!', '?', '\n' -> 3.5f
                    '，', '、', '；', '：', ',', ';', ':', '…' -> 1.5f
                    else -> 0f
                }
                cum[i + 1] = acc
            }
            cum
        }

    private fun weightIndex(cum: FloatArray, target: Float): Int {
        val n = cum.size - 1
        if (n <= 0) return 0
        var lo = 0
        var hi = n
        while (lo < hi) {
            val mid = (lo + hi) / 2
            if (cum[mid] < target) lo = mid + 1 else hi = mid
        }
        return lo
    }

    private fun saveProgress(force: Boolean) {
        val b = book ?: return
        val now = System.currentTimeMillis()
        if (!force && now - lastSaved < 3500L) return
        lastSaved = now
        val chunk = chunks.getOrNull(currentChunkIndex)
        val ch = b.chapters.getOrNull(chapterIndex)
        val charOffset = if (chunk != null && ch != null) {
            val w = weightsFor(chunk.chapterIndex)
            val lo = w.getOrElse(chunk.startChar) { 0f }
            val hi = w.getOrElse(chunk.endChar) { lo }
            val target = lo + (hi - lo) * currentChunkFraction
            weightIndex(w, target)
        } else ch?.sentences?.getOrNull(sentenceIndex)?.start ?: 0
        store.saveProgress(
            b.id,
            Position(
                chapter = chapterIndex,
                sentence = sentenceIndex,
                fraction = sentenceFraction,
                updatedAt = now,
                percent = b.percent(chapterIndex, sentenceIndex),
                charOffset = charOffset,
            ),
        )
    }

    private fun notifyHighlight() {
        val c = chapterIndex
        val s = sentenceIndex
        val f = sentenceFraction
        listeners.forEach { it.onHighlight(c, s, f) }
    }

    private fun publish() {
        val snap = state
        listeners.forEach { it.onState(snap) }
    }

    // ---------------- 音频焦点 ----------------

    private fun requestFocus(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setOnAudioFocusChangeListener(focusListener, main)
                .build()
            focusRequest = req
            audioManager.requestAudioFocus(req) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        } else {
            @Suppress("DEPRECATION")
            audioManager.requestAudioFocus(
                focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN,
            ) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }
    }

    private fun abandonFocus() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
            focusRequest = null
        } else {
            @Suppress("DEPRECATION")
            audioManager.abandonAudioFocus(focusListener)
        }
    }

    companion object {
        private const val TAG = "ReadingController"

        /** 开口前至少缓冲这么多；预取目标在后台继续跑。 */
        private const val INITIAL_PRELOAD_MS = 20_000L

        /** 并行预取线程数：同时占用多台设备（含慢设备池），提升慢通道吞吐。 */
        private const val PREFETCH_THREADS = 3

        /** 缓冲不足自动暂停后，至少攒到多少前方缓冲才自动续播。 */
        private const val RESUME_BUFFER_MS = 5 * 60_000L

        /** 请求失败后的退避：1s 起线性增加，最多 10s，无限重试直到会话被取消。 */
        private const val RETRY_BACKOFF_BASE_MS = 1_000L
        private const val RETRY_BACKOFF_MAX_MS = 10_000L

        /** 播放通道最多提前垫几块 / 多少毫秒音频（当前块之外）。 */
        private const val MAX_FEED_AHEAD_CHUNKS = 4
        private const val MAX_FEED_AHEAD_MS = 45_000L
    }
}
