package org.nekomanga.desktop

import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.nekomanga.desktop.state.DetailsModel
import org.nekomanga.desktop.state.Loadable
import org.nekomanga.shared.comick.ComickApi
import org.nekomanga.shared.discovery.Discovery
import org.nekomanga.shared.download.DownloadManager
import org.nekomanga.shared.download.ImageFetcher
import org.nekomanga.shared.extensions.ExtensionManager
import org.nekomanga.shared.extensions.ExtensionResponse
import org.nekomanga.shared.extensions.ExtensionTransport
import org.nekomanga.shared.extensions.ReadingSources
import org.nekomanga.shared.library.LibraryStore
import org.nekomanga.shared.mangadex.MangaDexApi
import org.nekomanga.shared.model.Sources
import org.nekomanga.shared.model.Title
import org.nekomanga.shared.net.HttpFetcher
import org.nekomanga.shared.net.HttpResponse

/** The title page's loading order: what runs side by side and what is fetched only once. */
class DetailsFlowTest {

    private val feed = javaClass.getResource("/fixtures/feed.json")!!.readText()
    private val code = javaClass.getResource("/fixtures/sample-extension.js")!!.readText()

    /** A real MangaDex search: one title, Eleceed, with an English description. */
    private val search =
        File("../shared/src/test/resources/fixtures/mangadex/search.json").readText()
    private val eleceed = "7e544761-7d3d-4fce-8137-719814d7d138"

    private val index =
        """[{"name":"Sample","id":1,"lang":"en","sourceCodeUrl":"https://repo.test/s.js","sourceCodeLanguage":1}]"""

    private suspend fun until(check: () -> Boolean) =
        withTimeout(15_000) { while (!check()) delay(20) }

    private fun model(
        scope: CoroutineScope,
        dir: File,
        http: HttpFetcher,
        title: Title,
        site: ExtensionTransport? = null,
    ): Pair<DetailsModel, ExtensionManager?> {
        val mangaDex = MangaDexApi(http)
        val manager = site?.let {
            ExtensionManager(File(dir, "ext"), http, it).apply {
                runBlocking {
                    install(
                        addRepository("https://repo.test/index.json").single(),
                        "https://repo.test/index.json",
                    )
                }
            }
        }
        val model =
            DetailsModel(
                scope,
                Discovery(ComickApi(http), mangaDex),
                mangaDex,
                LibraryStore(File(dir, "library.json")),
                DownloadManager(dir, scope, { error("unused") }, ImageFetcher { error("unused") }),
                title,
                readingSources = manager?.let { ReadingSources(mangaDex, it) },
            )
        return model to manager
    }

    private fun repo(url: String): HttpResponse? =
        when {
            url.endsWith("index.json") -> HttpResponse(200, "application/json", index)
            url.endsWith("s.js") -> HttpResponse(200, "text/javascript", code)
            else -> null
        }

    private val noMangaDex =
        HttpResponse(
            200,
            "application/json",
            """{"result":"ok","data":[],"total":0,"limit":10,"offset":0}""",
        )

    @Test
    fun installedSourcesAreSearchedWhileMangaDexIsStillChecked() {
        runBlocking {
            val scope = CoroutineScope(Dispatchers.Default)
            val dir = Files.createTempDirectory("beako").toFile()
            val mangaDexGate = CompletableDeferred<Unit>()
            val sourceSearched = CompletableDeferred<Unit>()
            val http = HttpFetcher { url ->
                repo(url)
                    ?: if (url.contains("mangadex")) {
                        mangaDexGate.await()
                        noMangaDex
                    } else HttpResponse(200, "application/json", "[]")
            }
            val site = ExtensionTransport { request ->
                val html =
                    when {
                        request.url.contains("/search") -> {
                            sourceSearched.complete(Unit)
                            """<div class="item"><a href="/title/1"><h3>Solo Tower</h3></a></div>"""
                        }
                        request.url.endsWith("/title/1") ->
                            """<h1>Solo Tower</h1><ul><li class="chapter"><a href="/c/1">Chapter 1</a></li></ul>"""
                        else -> ""
                    }
                ExtensionResponse(200, html, emptyMap(), request.url)
            }
            val (model, manager) =
                model(scope, dir, http, Title(Sources.COMICK, "hid", "Solo Tower"), site)
            model.start()

            // The source search ran although MangaDex hasn't answered yet.
            withTimeout(15_000) { sourceSearched.await() }
            assertTrue(model.searchingSources)
            mangaDexGate.complete(Unit)

            // The spinner turns off only once the found source is in the list.
            until { !model.searchingSources }
            assertEquals(listOf("Sample"), model.availableOn.map { it.name })
            until { model.readingOrder().isNotEmpty() }
            assertEquals("ext:1", model.selectedSource)
            manager?.closeAll()
            scope.coroutineContext[Job]?.cancel()
        }
    }

    @Test
    fun switchingToASourceGapFillingLoadedFetchesNothingAgain() {
        runBlocking {
            val scope = CoroutineScope(Dispatchers.Default)
            val dir = Files.createTempDirectory("beako").toFile()
            val detailRequests = CopyOnWriteArrayList<String>()
            val feedRequests = CopyOnWriteArrayList<String>()
            val http = HttpFetcher { url ->
                repo(url)
                    ?: if (url.contains("/feed")) {
                        feedRequests += url
                        HttpResponse(200, "application/json", feed)
                    } else HttpResponse(200, "application/json", "[]")
            }
            val site = ExtensionTransport { request ->
                val html =
                    when {
                        request.url.contains("/search") ->
                            """<div class="item"><a href="/title/1"><h3>Solo Tower</h3></a></div>"""
                        request.url.endsWith("/title/1") -> {
                            detailRequests += request.url
                            // The first answer is empty (a hiccup): it mustn't stick.
                            if (detailRequests.size == 1) "<h1>Solo Tower</h1><ul></ul>"
                            else
                                """<h1>Solo Tower</h1><ul><li class="chapter"><a href="/c/999">Chapter 999</a></li></ul>"""
                        }
                        else -> ""
                    }
                ExtensionResponse(200, html, emptyMap(), request.url)
            }
            val (model, manager) =
                model(scope, dir, http, Title(Sources.MANGADEX, "m", "Solo Tower"), site)
            model.start()
            until { model.availableOn.size == 2 && detailRequests.size == 1 }
            // Let the gap pass finish with its empty answer.
            delay(500)

            // The empty list was forgotten, so switching asks the source again.
            model.selectSource("ext:1")
            until { model.visibleChapters().any { it.number == "999" } }
            assertEquals(2, detailRequests.size)

            // Switching back reuses MangaDex's list; gap-filling reuses the source's.
            val feeds = feedRequests.size
            model.selectSource(Sources.MANGADEX)
            until {
                model.selectedSource == Sources.MANGADEX &&
                    model.visibleChapters().any { it.number == "999" }
            }
            assertEquals(feeds, feedRequests.size)
            assertEquals(2, detailRequests.size)
            assertTrue(model.chapters is Loadable.Ready)
            manager?.closeAll()
            scope.coroutineContext[Job]?.cancel()
        }
    }

    @Test
    fun aMangaDexMatchWithADescriptionNeedsNoSecondRequest() {
        runBlocking {
            val scope = CoroutineScope(Dispatchers.Default)
            val dir = Files.createTempDirectory("beako").toFile()
            val titleRequests = CopyOnWriteArrayList<String>()
            val http = HttpFetcher { url ->
                when {
                    url.contains("/manga/$eleceed/feed") ->
                        HttpResponse(200, "application/json", feed)
                    url.contains("/manga/$eleceed") -> {
                        titleRequests += url
                        HttpResponse(500, "application/json", "{}")
                    }
                    url.contains("mangadex") && url.contains("/manga?") ->
                        HttpResponse(200, "application/json", search)
                    else -> HttpResponse(200, "application/json", "[]")
                }
            }
            val (model, _) = model(scope, dir, http, Title(Sources.COMICK, "hid", "Eleceed"))
            model.start()
            until { model.synopsis.isNotBlank() }
            until { model.readingOrder().isNotEmpty() }

            assertTrue(model.synopsis.startsWith("Jiwoo"), model.synopsis)
            assertEquals(emptyList(), titleRequests)
            scope.coroutineContext[Job]?.cancel()
        }
    }

    @Test
    fun aComickTitleWithoutASynopsisAsksMangaDexOnceItsLinkIsKnown() {
        runBlocking {
            val scope = CoroutineScope(Dispatchers.Default)
            val dir = Files.createTempDirectory("beako").toFile()
            val titleRequests = CopyOnWriteArrayList<String>()
            // The search result has no description; the full entry does.
            val bare = search.replace(Regex(""""description":\{[^}]*\}"""), """"description":{}""")
            val entry =
                kotlinx.serialization.json.Json.parseToJsonElement(search)
                    .let { it as kotlinx.serialization.json.JsonObject }
                    .let {
                        """{"result":"ok","response":"entity","data":${(it["data"] as kotlinx.serialization.json.JsonArray)[0]}}"""
                    }
            val http = HttpFetcher { url ->
                when {
                    url.contains("/manga/$eleceed/feed") ->
                        HttpResponse(200, "application/json", feed)
                    url.contains("/manga/$eleceed") -> {
                        titleRequests += url
                        HttpResponse(200, "application/json", entry)
                    }
                    url.contains("mangadex") && url.contains("/manga?") ->
                        HttpResponse(200, "application/json", bare)
                    else -> HttpResponse(200, "application/json", "[]")
                }
            }
            val (model, _) = model(scope, dir, http, Title(Sources.COMICK, "hid", "Eleceed"))
            model.start()
            until { model.synopsis.isNotBlank() }
            until { model.readingOrder().isNotEmpty() }
            delay(200)

            assertTrue(model.synopsis.startsWith("Jiwoo"), model.synopsis)
            assertEquals(1, titleRequests.size)
            scope.coroutineContext[Job]?.cancel()
        }
    }
}
