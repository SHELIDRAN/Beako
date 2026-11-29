package org.nekomanga.desktop.state

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import org.nekomanga.shared.discovery.Discovery
import org.nekomanga.shared.download.DownloadManager
import org.nekomanga.shared.extensions.ReadingSources
import org.nekomanga.shared.extensions.SourceCheck
import org.nekomanga.shared.extensions.SourceMatch
import org.nekomanga.shared.library.LibraryEntry
import org.nekomanga.shared.library.LibraryStore
import org.nekomanga.shared.mangadex.MangaDexApi
import org.nekomanga.shared.model.Chapter
import org.nekomanga.shared.model.Sources
import org.nekomanga.shared.model.Title
import org.nekomanga.shared.net.ApiError

/**
 * State of a title page. The title can come from Comick or MangaDex; its chapters come from the
 * reading sources that carry it. MangaDex is the only reading source until extensions land.
 */
class DetailsModel(
    private val scope: CoroutineScope,
    private val discovery: Discovery,
    private val mangaDex: MangaDexApi,
    private val library: LibraryStore,
    val downloads: DownloadManager,
    val title: Title,
    /** Chapter languages to list, as MangaDex codes. */
    private val languages: () -> List<String> = { listOf("en") },
    /** Called when chapters are marked read here, to sync trackers. */
    private val onChaptersRead: (List<Chapter>) -> Unit = {},
    /** Installed extensions, searched for this title; null when there are none to search. */
    private val readingSources: ReadingSources? = null,
    /** The local manga folder, for titles from this PC. */
    private val local: org.nekomanga.shared.local.LocalSource? = null,
    /** "ANY": a chapter shared by several groups hides when any is hidden; "ALL": all of them. */
    private val groupFilter: () -> String = { "ANY" },
    /** Read one upload of each chapter number, preferring the group read before. */
    private val skipDuplicates: () -> Boolean = { false },
    /** Look up per-volume covers (MangaDex) to show the one being read. */
    private val dynamicCovers: () -> Boolean = { false },
    /** Category for new library titles: null asks, "" none, else that category. */
    private val defaultCategory: () -> String? = { null },
) {
    /** Chapters newest first, as the list shows them. */
    var chapters by mutableStateOf<Loadable<List<Chapter>>>(Loadable.Loading)
        private set

    /**
     * The synopsis: the title's own, the library's saved one, or one looked up when the title
     * arrived without (titles from charts, history or sources often do).
     */
    var synopsis by
        mutableStateOf(
            cleanOrEmpty(
                title.description.ifBlank { library.entry(title)?.title?.description.orEmpty() },
            ),
        )
        private set

    /** The MangaDex id the synopsis was last looked up with ("" before it's known). */
    private var synopsisAskedFor: String? = null

    private fun loadSynopsis() {
        val key = mangaDexId.orEmpty()
        if (synopsis.isNotBlank() || synopsisAskedFor == key || title.source == Sources.LOCAL)
            return
        synopsisAskedFor = key
        scope.launch { discovery.synopsis(title, mangaDexId)?.let(::useSynopsis) }
    }

    private fun useSynopsis(found: String) {
        if (found.isBlank()) return
        synopsis = found
        // Library titles keep it, for next time and offline.
        if (library.contains(title)) {
            library.refreshTitle(LibraryEntry.keyOf(title), title.copy(description = found))
        }
    }

    /** Where this title can be read: MangaDex first when it has it, then installed sources. */
    var availableOn by mutableStateOf<List<SourceMatch>>(emptyList())
        private set

    /** The source the chapters come from (a [SourceMatch.sourceId]); null before one is found. */
    var selectedSource by mutableStateOf<String?>(null)
        private set

    /** True while installed sources are being searched for this title. */
    var searchingSources by mutableStateOf(false)
        private set

    /** Each installed source's answer for this title (match, none, or error), for the picker. */
    var sourceChecks by mutableStateOf<List<SourceCheck>>(emptyList())
        private set

    /**
     * True once MangaDex has been looked up (its result is in [availableOn] or [mangaDexFailure]).
     */
    var mangaDexChecked by mutableStateOf(false)
        private set

    /** Why MangaDex couldn't be checked, if it failed. */
    val mangaDexFailure: String?
        get() = mangaDexError

    /** Installed sources as (source id, name). */
    val installedSources: List<Pair<String, String>>
        get() = readingSources?.usableSources.orEmpty()

    /** Results of a search by hand in the source picker; null when none has run. */
    var pickerResults by mutableStateOf<Loadable<List<PickerResult>>?>(null)
        private set

    private var pickerJob: kotlinx.coroutines.Job? = null

    /**
     * Searches [sourceId] (MangaDex or an installed source) for [query], for when automatic
     * matching missed or picked the wrong title (romaji vs English names, for example).
     */
    fun pickerSearch(sourceId: String, query: String) {
        pickerJob?.cancel()
        if (query.isBlank()) {
            pickerResults = null
            return
        }
        pickerResults = Loadable.Loading
        pickerJob = scope.launch {
            pickerResults =
                try {
                    Loadable.Ready(
                        if (sourceId == Sources.MANGADEX)
                            mangaDex.search(query, limit = 20).items.map {
                                PickerResult(it.title, it.id, it.coverUrl)
                            }
                        else
                            readingSources?.search(sourceId, query).orEmpty().map {
                                PickerResult(it.name, it.url, it.imageUrl)
                            },
                    )
                } catch (e: ApiError) {
                    Loadable.Failed(e.message.orEmpty())
                }
        }
    }

    /** Reads from [sourceId] using [result], picked by hand; remembered for library titles. */
    fun bind(sourceId: String, sourceName: String, result: PickerResult) {
        val match = SourceMatch(sourceId, sourceName, result.url)
        availableOn = availableOn.filterNot { it.sourceId == sourceId } + match
        if (sourceId == Sources.MANGADEX) {
            mangaDexId = result.url
            if (library.contains(title)) library.setMangaDexId(title, result.url)
        } else {
            readingSources?.bind(title, match)
            if (library.contains(title))
                library.setSourceLinks(title, mapOf(sourceId to result.url))
        }
        sourceChecks = sourceChecks.map {
            if (it.sourceId == sourceId) it.copy(match = match, error = null) else it
        }
        pickerResults = null
        selectedSource = sourceId
        loadChapters()
    }

    /** Reads chapters from [sourceId] instead; remembered for library titles. */
    fun selectSource(sourceId: String) {
        if (sourceId == selectedSource || availableOn.none { it.sourceId == sourceId }) return
        selectedSource = sourceId
        loadChapters()
    }

    private var mangaDexId: String? = library.entry(title)?.mangaDexId

    /** Scanlation groups hidden on this page and in the reader. Saved for library titles. */
    var excludedGroups by mutableStateOf(library.entry(title)?.excludedGroups.orEmpty())
        private set

    /** Popular titles sharing this one's genres; null until loaded. */
    var similar by mutableStateOf<Loadable<List<Title>>>(Loadable.Loading)
        private set

    /** Every group that has chapters here (each one on its own), most chapters first. */
    fun groups(): List<String> =
        allChapters()
            .flatMap { groupsOf(it) }
            .groupingBy { it }
            .eachCount()
            .entries
            .sortedByDescending { it.value }
            .map { it.key }

    fun setGroupHidden(group: String, hidden: Boolean) {
        excludedGroups = if (hidden) excludedGroups + group else excludedGroups - group
        if (library.contains(title)) library.setExcludedGroups(title, excludedGroups)
    }

    /**
     * Chapters from groups that aren't hidden, newest first. Chapters with no group always show.
     */
    fun visibleChapters(): List<Chapter> = visibleOf(allChapters())

    private fun visibleOf(list: List<Chapter>) = list.filter { isVisible(it) }

    /** A chapter shows unless its groups are hidden (any or all of them, by the setting). */
    private fun isVisible(chapter: Chapter): Boolean {
        val groups = groupsOf(chapter)
        if (groups.isEmpty() || excludedGroups.isEmpty()) return true
        // Saved filters from before groups were split still hide their exact chapters.
        if (chapter.group in excludedGroups) return false
        return if (groupFilter() == "ALL") !groups.all { it in excludedGroups }
        else groups.none { it in excludedGroups }
    }

    private fun allChapters(): List<Chapter> = (chapters as? Loadable.Ready)?.value.orEmpty()

    private var started = false

    fun start() {
        if (!started) {
            started = true
            load()
        }
    }

    fun retry() {
        fetchGeneration++
        chapterFetches.clear()
        synopsisAskedFor = null
        load()
    }

    /** The library's contents, for the page to follow changes as they happen. */
    val libraryData = library.data

    /** The library entry, read fresh so the page follows changes made elsewhere. */
    fun entry(): LibraryEntry? = library.entry(title)

    /** What has been read of this title, whether or not it's in the library. */
    fun readState(): org.nekomanga.shared.library.ReadState = library.readState(title)

    val categories: List<String>
        get() = library.data.value.categories

    fun addToLibrary(categories: List<String> = emptyList()) {
        library.add(title, categories, mangaDexId)
        if (excludedGroups.isNotEmpty()) library.setExcludedGroups(title, excludedGroups)
        // Record what exists now, so the first update check doesn't report every chapter as new.
        (chapters as? Loadable.Ready)?.value?.let {
            library.recordCheck(LibraryEntry.keyOf(title), visibleOf(it))
        }
    }

    fun removeFromLibrary() = library.remove(title)

    fun setCategories(categories: List<String>) = library.setCategories(title, categories)

    fun addCategory(name: String) = library.addCategory(name)

    fun setRead(chapters: Collection<Chapter>, read: Boolean) {
        if (!library.contains(title)) return
        library.setRead(title, chapters.map { it.id }, read)
        if (read) onChaptersRead(chapters.toList())
    }

    fun download(chapters: List<Chapter>) = downloads.enqueue(title, chapters)

    fun deleteDownload(chapter: Chapter) = downloads.delete(title, chapter)

    fun isDownloaded(chapter: Chapter) = downloads.isDownloaded(title, chapter)

    /** Unread chapters in reading order, for "Download unread". */
    fun unreadChapters(): List<Chapter> {
        val read = readState().readChapterIds
        return readingOrder().filter { it.id !in read && it.externalUrl == null }
    }

    /** Marks this chapter and every earlier one as read. */
    fun markReadUpTo(chapter: Chapter) {
        val order = readingOrder()
        val upTo = order.indexOfFirst { it.id == chapter.id }
        if (upTo >= 0) setRead(order.subList(0, upTo + 1), true)
    }

    /** The highest chapter number read, for a tracker's progress; null when none is numbered. */
    fun readProgress(): String? {
        val read = readState().readChapterIds
        return readingOrder().filter { it.id in read }.highestNumber()
    }

    /**
     * [chapters] oldest first, the order the reader moves through them. With "skip duplicate
     * chapters", one upload of each number is kept: the one by the group read just before, else the
     * first.
     */
    fun readingOrder(): List<Chapter> {
        val order = visibleChapters().reversed()
        return if (skipDuplicates()) withoutDuplicates(order) else order
    }

    /** Pages of the volume being read, by volume number; empty until looked up. */
    var volumeCovers by mutableStateOf<Map<String, String>>(emptyMap())
        private set

    private fun loadVolumeCovers(mangaId: String) {
        if (!dynamicCovers() || volumeCovers.isNotEmpty()) return
        scope.launch {
            runCatching { mangaDex.volumeCovers(mangaId) }.onSuccess { volumeCovers = it }
        }
    }

    /**
     * The cover to show: with dynamic covers, that of the volume you're reading (or about to); else
     * the title's own.
     */
    fun coverUrl(): String? {
        if (!dynamicCovers() || volumeCovers.isEmpty()) return title.coverUrl
        val order = readingOrder()
        val chapter = continueIndex()?.let { order.getOrNull(it) }
        val volume = chapter?.volume?.trimStart('0')?.ifEmpty { "0" }
        return volume?.let { volumeCovers[it] } ?: title.coverUrl
    }

    /**
     * Adds the title using the default category. True when the categories menu should open ("Always
     * ask").
     */
    fun addWithDefaultCategory(): Boolean {
        val default = defaultCategory()
        when {
            default == null -> addToLibrary()
            default.isEmpty() || default !in categories -> addToLibrary()
            else -> addToLibrary(listOf(default))
        }
        return default == null
    }

    /**
     * Set when the page was opened to carry on reading ("Resume" in Reading history): once the
     * chapters load, the screen opens the reader where reading stopped and clears it.
     */
    var resumeOnLoad by mutableStateOf(false)

    /**
     * Where to carry on: the chapter (index in [readingOrder]) and page, the saved position if it's
     * in the list, else the first unread chapter from its start, else the first chapter.
     */
    fun continueAt(): Pair<Int, Int> {
        val order = readingOrder()
        val index = continueIndex() ?: 0
        val saved = readState().progress
        val page =
            if (saved != null && order.getOrNull(index)?.id == saved.chapterId) saved.page else 0
        return index to page
    }

    /** Where "Continue" should open: the saved chapter, else the first unread one. */
    fun continueIndex(): Int? {
        val order =
            readingOrder().ifEmpty {
                return null
            }
        val state = readState()
        state.progress?.let { progress ->
            val saved = order.indexOfFirst { it.id == progress.chapterId }
            if (saved >= 0) return saved
        }
        // Nothing read yet: "Start reading" from the first chapter.
        if (state.readChapterIds.isEmpty()) return null
        val unread = order.indexOfFirst { it.id !in state.readChapterIds }
        return if (unread >= 0) unread else null
    }

    private fun loadSimilar() {
        similar = Loadable.Loading
        scope.launch {
            similar =
                try {
                    Loadable.Ready(discovery.similar(title))
                } catch (e: ApiError) {
                    Loadable.Failed(e.message.orEmpty())
                }
        }
    }

    private fun load() {
        if (title.source == Sources.LOCAL) {
            loadLocal()
            return
        }
        if (similar !is Loadable.Ready) loadSimilar()
        // Comick titles look theirs up straight away; others once their MangaDex link is known.
        if (title.source == Sources.COMICK) loadSynopsis()
        chapters = Loadable.Loading
        mangaDexError = null
        mangaDexChecked = false
        loadJob?.cancel()
        loadJob = scope.launch {
            try {
                loadSources()
            } finally {
                // Also when a retry cancels this load before the search is merged.
                searchingSources = false
            }
        }
    }

    /** MangaDex and the installed sources, searched side by side. */
    private suspend fun CoroutineScope.loadSources() {
        val entry = library.entry(title)
        val remembered =
            entry?.sourceLinks.orEmpty().mapNotNull { (sourceId, url) ->
                readingSources?.nameOf(sourceId)?.let { SourceMatch(sourceId, it, url) }
            }
        // Installed sources are searched while MangaDex is checked; results merge after it.
        val sources = readingSources?.takeIf { it.hasExtensions }
        val search = sources?.let {
            searchingSources = true
            async { it.check(title, skip = remembered.map { m -> m.sourceId }.toSet()) }
        }
        val mangaDexMatch =
            try {
                (mangaDexId
                        ?: discovery.findOnMangaDex(title)?.let { found ->
                            // Search results carry the description: no second request.
                            if (synopsis.isBlank()) useSynopsis(cleanOrEmpty(found.description))
                            found.id
                        })
                    ?.let { id ->
                        if (mangaDexId == null) {
                            mangaDexId = id
                            if (library.contains(title)) library.setMangaDexId(title, id)
                        }
                        SourceMatch(Sources.MANGADEX, MangaDexApi.SERVICE, id)
                    }
                    .also { loadSynopsis() }
            } catch (e: ApiError) {
                loadSynopsis()
                if (readingSources == null) {
                    chapters = Loadable.Failed(e.message.orEmpty())
                    return
                }
                mangaDexError = e.message.orEmpty()
                null
            }
        mangaDexChecked = true
        availableOn = listOfNotNull(mangaDexMatch) + remembered
        selectedSource = pick(entry?.readingSource)
        if (selectedSource != null) loadChapters()
        searchExtensions(entry?.readingSource, search)
    }

    private var loadJob: Job? = null

    /** The saved choice when it's available, else MangaDex, else the first installed source. */
    private fun pick(saved: String?): String? =
        availableOn.firstOrNull { it.sourceId == saved }?.sourceId
            ?: availableOn.firstOrNull()?.sourceId

    private suspend fun searchExtensions(saved: String?, search: Deferred<List<SourceCheck>>?) {
        if (search == null) {
            if (selectedSource == null) chapters = noSource()
            return
        }
        // Merged into the current list (which already has MangaDex), with the spinner kept on.
        val found =
            try {
                val checks = search.await()
                sourceChecks = checks
                val found = checks.mapNotNull { it.match }
                val known = availableOn.map { it.sourceId }.toSet()
                availableOn = availableOn + found.filter { it.sourceId !in known }
                found
            } finally {
                searchingSources = false
            }
        if (found.isNotEmpty() && library.contains(title)) {
            library.setSourceLinks(title, found.associate { it.sourceId to it.url })
        }
        val choice = pick(saved)
        when {
            choice != selectedSource -> {
                selectedSource = choice
                loadChapters()
            }
            choice == null -> chapters = noSource()
            found.isNotEmpty() -> fillGaps()
        }
    }

    /** A title from the local manga folder: its chapters come from the files, nothing else. */
    private fun loadLocal() {
        similar = Loadable.Ready(emptyList())
        mangaDexChecked = true
        val folder = local
        if (folder == null) {
            chapters = Loadable.Failed("Local manga is turned off in More → Library.")
            return
        }
        availableOn = listOf(SourceMatch(Sources.LOCAL, LOCAL_NAME, title.id))
        selectedSource = Sources.LOCAL
        loadChapters()
    }

    private fun loadChapters() {
        val match = availableOn.firstOrNull { it.sourceId == selectedSource } ?: return
        if (library.contains(title)) library.switchReadingSource(title, match.sourceId)
        filledFrom.clear()
        gapJob?.cancel()
        chaptersJob?.cancel()
        chapters = Loadable.Loading
        chaptersJob = scope.launch {
            val result =
                if (match.sourceId == Sources.LOCAL) {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        Result.success(local?.chapters(title).orEmpty())
                    }
                } else {
                    if (match.sourceId == Sources.MANGADEX) loadVolumeCovers(match.url)
                    chaptersOf(match).await()
                }
            chapters =
                result.fold(
                    { list ->
                        library.entry(title)?.let { library.recordCheck(it.key, visibleOf(list)) }
                        Loadable.Ready(list)
                    },
                    { Loadable.Failed(it.message.orEmpty()) },
                )
            fillGaps()
        }
    }

    private var chaptersJob: Job? = null

    /** Bumped by retry, so a request from before it can't forget one made after. */
    private var fetchGeneration = 0

    /**
     * One chapter-list request per source, shared by everyone asking while it runs, so switching
     * source or filling gaps never downloads a list twice. Failed and empty lists are forgotten, so
     * the next ask tries again.
     */
    private val chapterFetches =
        java.util.concurrent.ConcurrentHashMap<String, Deferred<Result<List<Chapter>>>>()

    private fun chaptersOf(match: SourceMatch): Deferred<Result<List<Chapter>>> {
        val mangaDexSource = match.sourceId == Sources.MANGADEX
        val languages = if (mangaDexSource) languages() else emptyList()
        val key = "${match.sourceId}|${match.url}|${languages.joinToString(",")}"
        chapterFetches[key]?.let {
            return it
        }
        val generation = fetchGeneration
        // Not a child of the caller's job: cancelling a gap pass mustn't stop a shared request.
        val fetch = scope.async {
            val result =
                try {
                    Result.success(
                        if (mangaDexSource) mangaDex.allChapters(match.url, languages)
                        else readingSources?.chapters(match.sourceId, match.url).orEmpty(),
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Result.failure(e)
                }
            if (result.getOrNull().isNullOrEmpty() && generation == fetchGeneration) {
                chapterFetches.remove(key)
            }
            result
        }
        chapterFetches[key] = fetch
        return fetch
    }

    /**
     * The unified chapter list: chapters the chosen source is missing (by number) are filled in
     * from the other sources that carry this title, so reading carries on across a gap. Sources
     * that fail are skipped quietly.
     */
    private fun fillGaps() {
        val chosen = selectedSource ?: return
        val others = availableOn.filter { it.sourceId != chosen }
        val base = (chapters as? Loadable.Ready)?.value ?: return
        if (others.isEmpty() || base.isEmpty()) return
        gapJob?.cancel()
        gapJob = scope.launch {
            val present = base.mapNotNull { it.number?.toDoubleOrNull() }.toMutableSet()
            val extra = mutableListOf<Chapter>()
            // Fetched together; merged in source order, so the first source still wins a number.
            val lists = others.map { chaptersOf(it) }.awaitAll()
            for ((other, result) in others.zip(lists)) {
                val list = result.getOrNull() ?: continue
                for (chapter in list) {
                    val number = chapter.number?.toDoubleOrNull() ?: continue
                    if (present.add(number)) {
                        extra += chapter
                        filledFrom[chapter.id] = other.name
                    }
                }
            }
            // Only when the chosen source hasn't changed meanwhile.
            if (
                extra.isEmpty() ||
                    selectedSource != chosen ||
                    (chapters as? Loadable.Ready)?.value !== base
            )
                return@launch
            chapters =
                Loadable.Ready(
                    (base + extra).sortedByDescending {
                        it.number?.toDoubleOrNull() ?: Double.NEGATIVE_INFINITY
                    },
                )
        }
    }

    private var gapJob: Job? = null

    /** Why MangaDex couldn't be checked, shown when no other source has the title either. */
    private var mangaDexError: String? = null

    private fun noSource(): Loadable<List<Chapter>> =
        mangaDexError?.let { Loadable.Failed(it) } ?: Loadable.Ready(emptyList())

    /** Chapters filled in from another source, by chapter id, with that source's name. */
    val filledFrom = androidx.compose.runtime.mutableStateMapOf<String, String>()
}

/** How the local manga folder is named in the source picker. */
const val LOCAL_NAME = "This PC"

/** The scanlation groups of a chapter: MangaDex joins several with " & ". */
fun groupsOf(chapter: Chapter): List<String> =
    chapter.group?.split(" & ")?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()

/**
 * One upload per chapter number, keeping the group read just before when it has one; unnumbered
 * chapters all stay. [order] is oldest first.
 */
fun withoutDuplicates(order: List<Chapter>): List<Chapter> {
    val result = mutableListOf<Chapter>()
    var lastGroup: String? = null
    var i = 0
    while (i < order.size) {
        val number = order[i].number?.toDoubleOrNull()
        if (number == null) {
            result += order[i]
            lastGroup = order[i].group ?: lastGroup
            i++
            continue
        }
        var j = i
        while (j < order.size && order[j].number?.toDoubleOrNull() == number) j++
        val same = order.subList(i, j)
        val pick = same.firstOrNull { it.group != null && it.group == lastGroup } ?: same.first()
        result += pick
        lastGroup = pick.group ?: lastGroup
        i = j
    }
    return result
}

/** A title found by a search in the source picker; [url] is its address (or MangaDex id). */
data class PickerResult(val name: String, val url: String, val imageUrl: String?)

private fun cleanOrEmpty(text: String): String =
    if (text.isBlank()) "" else org.nekomanga.shared.discovery.cleanSynopsis(text)
