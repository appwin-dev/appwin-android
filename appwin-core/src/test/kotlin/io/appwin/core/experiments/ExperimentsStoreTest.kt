@file:OptIn(AppwinInternalApi::class)

package io.appwin.core.experiments

import io.appwin.core.AppwinInternalApi
import io.appwin.core.analytics.AnalyticsConfig
import io.appwin.core.analytics.ConsentStore
import io.appwin.core.analytics.EventPipeline
import io.appwin.core.analytics.EventSender
import io.appwin.core.analytics.EventStore
import io.appwin.core.analytics.InMemoryAnalyticsPrefs
import io.appwin.core.analytics.SendOutcome
import io.appwin.core.analytics.SessionManager
import io.appwin.core.consent.ConsentState
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private class MemoryCache(var entry: ExperimentsCacheEntry? = null) : ExperimentsCache {
  override fun load(): ExperimentsCacheEntry? = entry
  override fun save(entry: ExperimentsCacheEntry) {
    this.entry = entry
  }
}

private class Recorder {
  val events = mutableListOf<Pair<String, Map<String, Any?>>>()
  val etags = mutableListOf<String?>()
  fun emit(name: String, props: Map<String, Any?>) {
    events += name to props
  }
}

@Serializable
private data class Paywall(val title: String, val trial: Boolean)

@OptIn(ExperimentalCoroutinesApi::class)
class ExperimentsStoreTest {
  private val control = """{"flags":{"paywall_q4":"control","beta":true,"off":false}}"""
  private val test =
    """{"flags":{"paywall_q4":"test"},"payloads":{"paywall_q4":{"title":"Essai gratuit","trial":true}}}"""

  private fun store(cache: MemoryCache, recorder: Recorder = Recorder(), waitMs: Long = 1_500) =
    ExperimentsStore(cache, waitMs, recorder::emit)

  // Cache

  @Test
  fun `un lancement avec cache se fige dessus et rafraichit pour le suivant`() = runTest {
    val cache = MemoryCache(ExperimentsCacheEntry("W/\"1\"", control))
    val recorder = Recorder()
    val store = store(cache, recorder)
    store.start(this) { etag ->
      recorder.etags += etag
      ExperimentsFetchOutcome.Fresh(test, "W/\"2\"")
    }
    assertEquals("control", store.variant("paywall_q4"))
    advanceUntilIdle()
    assertEquals("control", store.variant("paywall_q4"))
    assertEquals(listOf<String?>("W/\"1\""), recorder.etags)
    assertEquals(ExperimentsCacheEntry("W/\"2\"", test), cache.entry)

    // Next launch: the new answer.
    assertEquals("test", store(cache).variant("paywall_q4"))
  }

  @Test
  fun `un 304 garde le cache`() = runTest {
    val entry = ExperimentsCacheEntry("W/\"1\"", control)
    val cache = MemoryCache(entry)
    val store = store(cache)
    store.start(this) { ExperimentsFetchOutcome.NotModified }
    advanceUntilIdle()
    assertEquals("control", store.variant("paywall_q4"))
    assertEquals(entry, cache.entry)
  }

  @Test
  fun `premier lancement, la lecture attend la reponse`() = runTest {
    val store = store(MemoryCache())
    store.start(this) { etag ->
      assertNull(etag)
      delay(100)
      ExperimentsFetchOutcome.Fresh(test, null)
    }
    assertEquals("test", store.variant("paywall_q4"))
  }

  @Test
  fun `premier lancement lent, le defaut apres l'attente et pour toute la session`() = runTest {
    val cache = MemoryCache()
    val store = store(cache, waitMs = 50)
    store.start(this) {
      delay(300)
      ExperimentsFetchOutcome.Fresh(test, "W/\"9\"")
    }
    assertNull(store.variant("paywall_q4"))
    advanceUntilIdle()
    assertNull(store.variant("paywall_q4"))
    assertEquals("W/\"9\"", cache.entry?.etag)
  }

  // Offline and errors

  @Test
  fun `hors ligne au premier lancement, null`() = runTest {
    val store = store(MemoryCache())
    store.start(this) { ExperimentsFetchOutcome.Failed }
    assertNull(store.variant("paywall_q4"))
    assertNull(store.config<Paywall>("paywall_q4", Paywall.serializer()))
  }

  @Test
  fun `une exception du fetch ne remonte jamais`() = runTest {
    val store = store(MemoryCache())
    store.start(this) { error("boom") }
    assertNull(store.variant("paywall_q4"))
  }

  @Test
  fun `hors ligne avec cache, la variante du cache`() = runTest {
    val store = store(MemoryCache(ExperimentsCacheEntry(null, control)))
    store.start(this) { ExperimentsFetchOutcome.Failed }
    assertEquals("control", store.variant("paywall_q4"))
  }

  @Test
  fun `cle inconnue, flag eteint et corps invalide donnent null`() = runTest {
    val store = store(MemoryCache(ExperimentsCacheEntry(null, control)))
    assertNull(store.variant("nope"))
    assertNull(store.variant("off"))
    assertEquals("true", store.variant("beta"))

    val empty = MemoryCache()
    val broken = store(empty)
    broken.start(this) { ExperimentsFetchOutcome.Fresh("<html>", null) }
    assertNull(broken.variant("paywall_q4"))
    assertNull(empty.entry)
  }

  // Payloads

  @Test
  fun `config decode le payload et tolere son absence`() = runTest {
    val store = store(MemoryCache(ExperimentsCacheEntry(null, test)))
    assertEquals(Paywall("Essai gratuit", true), store.config("paywall_q4", Paywall.serializer()))
    assertNull(store.config("paywall_q4", ListSerializer(Int.serializer())))

    val bare = store(MemoryCache(ExperimentsCacheEntry(null, control)))
    assertNull(bare.config("paywall_q4", Paywall.serializer()))
    assertEquals("control", bare.variant("paywall_q4"))
  }

  // Exposure and $feature

  @Test
  fun `une exposition par cle et par session`() = runTest {
    val recorder = Recorder()
    val store = store(MemoryCache(ExperimentsCacheEntry(null, test)), recorder)
    store.variant("paywall_q4")
    store.variant("paywall_q4")
    store.config("paywall_q4", Paywall.serializer())
    store.variant("unknown")
    assertEquals(
      listOf("experiment_exposure" to mapOf<String, Any?>("key" to "paywall_q4", "variant" to "test")),
      recorder.events,
    )
  }

  @Test
  fun `le nom de l'exposition est reserve, un track de l'app le refuse`() {
    assertTrue(ExperimentsStore.EXPOSURE_EVENT in io.appwin.core.analytics.AnalyticsValidation.RESERVED_NAMES)
  }

  @Test
  fun `les props feature listent les flags ou l'appareil est`() {
    val store = store(MemoryCache(ExperimentsCacheEntry(null, control)))
    assertEquals(mapOf("\$feature/paywall_q4" to "control", "\$feature/beta" to true), store.featureProps())
    assertEquals(emptyMap<String, Any?>(), store(MemoryCache()).featureProps())
  }

  @Test
  fun `le pipeline marque chaque evenement des props feature`() = runTest {
    val directory = File.createTempFile("appwin-experiments-tests", "").apply {
      delete()
      mkdirs()
    }
    val sender = object : EventSender {
      val lines = mutableListOf<String>()
      override suspend fun send(lines: List<String>): SendOutcome {
        this.lines += lines
        return SendOutcome.OK
      }
    }
    val prefs = InMemoryAnalyticsPrefs()
    val keyPrefix = "appwin.analytics.test."
    val consent = ConsentStore(prefs, keyPrefix).apply { set(ConsentState.GRANTED, null) }
    val config = AnalyticsConfig()
    val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
    val pipeline = EventPipeline(
      store = EventStore(directory, config.maxBatch, config.maxQueueEvents),
      sessions = SessionManager(
        prefs, keyPrefix, appVersion = "1.0.0",
        timeoutMs = config.sessionTimeoutMs, maxAgeMs = config.maxSessionAgeMs,
      ),
      consentStore = consent,
      sender = sender,
      config = config,
      prefs = prefs,
      keyPrefix = keyPrefix,
      reauthorize = { true },
      scope = scope,
      featureProps = { mapOf("\$feature/paywall_q4" to "test") },
    )
    pipeline.start()
    pipeline.submit(EventPipeline.Command.Track("purchase", null, mapOf("plan" to "pro"), 1_788_500_000_000L))
    pipeline.submit(
      EventPipeline.Command.Automatic("experiment_exposure", mapOf("key" to "paywall_q4"), 1_788_500_000_000L),
    )
    pipeline.submit(EventPipeline.Command.Flush)
    advanceUntilIdle()
    scope.cancel()
    directory.deleteRecursively()

    val events = sender.lines.map { Json.parseToJsonElement(it).jsonObject }
    assertTrue(events.isNotEmpty())
    for (event in events) {
      assertEquals("test", event["props"]!!.jsonObject["\$feature/paywall_q4"]!!.jsonPrimitive.content)
    }
    val purchase = events.first { it["name"]!!.jsonPrimitive.content == "purchase" }
    assertEquals("pro", purchase["props"]!!.jsonObject["plan"]!!.jsonPrimitive.content)
  }
}
