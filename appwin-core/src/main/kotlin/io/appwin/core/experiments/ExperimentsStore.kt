package io.appwin.core.experiments

import android.content.Context
import io.appwin.core.network.ApiClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

/**
 * One flag's value for this device, as `/api/sdk/v1/flags` evaluates it:
 * `false` (off or out of the rollout), `true` (a boolean flag that matches)
 * or the key of the variant a multivariate flag picked.
 */
internal sealed interface ExperimentFlagValue {
  data class Bool(val value: Boolean) : ExperimentFlagValue
  data class Variant(val key: String) : ExperimentFlagValue

  /** What the app reads: the variant key, `"true"`, or null when not in the flag. */
  val variant: String?
    get() = when (this) {
      is Variant -> key
      is Bool -> if (value) "true" else null
    }

  /** The `$feature/<key>` value stamped on events, null when not in the flag. */
  val featureValue: Any?
    get() = when (this) {
      is Variant -> key
      is Bool -> if (value) true else null
    }
}

/** The flags of one session: what the app reads until it is relaunched. */
internal data class ExperimentsSnapshot(
  val flags: Map<String, ExperimentFlagValue> = emptyMap(),
  val payloads: Map<String, JsonElement> = emptyMap(),
) {
  companion object {
    val EMPTY = ExperimentsSnapshot()

    /**
     * Parses a `/api/sdk/v1/flags` body. Null when it has no `flags` object:
     * such a body is never cached. `payloads` is optional (servers older than
     * the A/B tests do not send it) and a malformed entry is skipped.
     */
    fun parse(body: String): ExperimentsSnapshot? {
      val root = runCatching { Json.parseToJsonElement(body) }.getOrNull() as? JsonObject
        ?: return null
      val rawFlags = root["flags"] as? JsonObject ?: return null
      val flags = buildMap {
        for ((key, raw) in rawFlags) {
          val primitive = raw as? JsonPrimitive ?: continue
          when {
            primitive.isString -> put(key, ExperimentFlagValue.Variant(primitive.content))
            primitive.booleanOrNull != null -> put(key, ExperimentFlagValue.Bool(primitive.booleanOrNull!!))
          }
        }
      }
      val payloads = (root["payloads"] as? JsonObject)
        ?.filterValues { it !is JsonNull }
        .orEmpty()
      return ExperimentsSnapshot(flags, payloads)
    }
  }
}

/** What the last good `/api/sdk/v1/flags` answer left on disk. */
@Serializable
internal data class ExperimentsCacheEntry(
  /** The `ETag` the server sent with it, replayed as `If-None-Match`. */
  val etag: String? = null,
  /** The body as received, parsed again at each launch. */
  val body: String,
)

internal interface ExperimentsCache {
  fun load(): ExperimentsCacheEntry?
  fun save(entry: ExperimentsCacheEntry)
}

/** SharedPreferences, keyed by app id: two apps never read each other's variants. */
internal class SharedPreferencesExperimentsCache(context: Context, appId: String) : ExperimentsCache {
  private val prefs =
    context.applicationContext.getSharedPreferences("appwin.core.experiments", Context.MODE_PRIVATE)
  val key = "flags.$appId"

  override fun load(): ExperimentsCacheEntry? {
    val raw = prefs.getString(key, null) ?: return null
    return runCatching { Json.decodeFromString(ExperimentsCacheEntry.serializer(), raw) }.getOrNull()
  }

  override fun save(entry: ExperimentsCacheEntry) {
    runCatching {
      prefs.edit().putString(key, Json.encodeToString(ExperimentsCacheEntry.serializer(), entry)).apply()
    }
  }
}

/** The outcome of one conditional request to `/api/sdk/v1/flags`. */
internal sealed interface ExperimentsFetchOutcome {
  data class Fresh(val body: String, val etag: String?) : ExperimentsFetchOutcome
  data object NotModified : ExperimentsFetchOutcome
  data object Failed : ExperimentsFetchOutcome
}

/**
 * The A/B tests of this launch (AB-2): fetched once at `configure`, cached on
 * disk with the server's ETag, and frozen for the session so a screen never
 * switches variant under the user's eyes.
 *
 * - A launch with a cache freezes on it at once and refreshes it in the
 *   background: the new answer applies at the next launch.
 * - The very first launch (no cache) lets a reader wait up to
 *   [firstLaunchWaitMs] for the answer, then freezes on nothing: the app shows
 *   its own default.
 * - Offline, an error, an unknown key: null, never a crash.
 */
internal class ExperimentsStore(
  private val cache: ExperimentsCache,
  private val firstLaunchWaitMs: Long = 1_500,
  private val emit: (String, Map<String, Any?>) -> Unit,
) {
  private val lock = Any()
  private var session: ExperimentsSnapshot? =
    cache.load()?.let { ExperimentsSnapshot.parse(it.body) }
  private val exposed = mutableSetOf<String>()

  @Volatile
  private var refresh: Deferred<Unit>? = null

  /** Starts the background refresh; [fetch] gets the cached ETag. Called once. */
  fun start(scope: CoroutineScope, fetch: suspend (etag: String?) -> ExperimentsFetchOutcome) {
    val etag = cache.load()?.etag
    refresh = scope.async { apply(runCatching { fetch(etag) }.getOrDefault(ExperimentsFetchOutcome.Failed)) }
  }

  private fun apply(outcome: ExperimentsFetchOutcome) {
    when (outcome) {
      is ExperimentsFetchOutcome.Fresh -> {
        val snapshot = ExperimentsSnapshot.parse(outcome.body) ?: return run { freeze(ExperimentsSnapshot.EMPTY) }
        cache.save(ExperimentsCacheEntry(outcome.etag, outcome.body))
        freeze(snapshot)
      }
      // Only sent with a cache, which the session already froze on.
      ExperimentsFetchOutcome.NotModified -> Unit
      ExperimentsFetchOutcome.Failed -> freeze(ExperimentsSnapshot.EMPTY)
    }
  }

  /** The first answer wins; later ones wait for the next launch. */
  private fun freeze(candidate: ExperimentsSnapshot): ExperimentsSnapshot = synchronized(lock) {
    session ?: candidate.also { session = it }
  }

  /** The session's snapshot, waiting for the first answer when there is none yet. */
  suspend fun session(): ExperimentsSnapshot {
    synchronized(lock) { session }?.let { return it }
    withTimeoutOrNull(firstLaunchWaitMs) { refresh?.await() }
    return freeze(ExperimentsSnapshot.EMPTY)
  }

  suspend fun variant(key: String): String? {
    val variant = session().flags[key]?.variant ?: return null
    exposeOnce(key, variant)
    return variant
  }

  /**
   * The payload of [key] decoded with [deserializer]; null when the device is
   * not in the flag, when the flag has no payload, or when it does not decode.
   */
  suspend fun <T> config(key: String, deserializer: KSerializer<T>): T? {
    val snapshot = session()
    val variant = snapshot.flags[key]?.variant ?: return null
    exposeOnce(key, variant)
    val payload = snapshot.payloads[key] ?: return null
    return runCatching { ApiClient.json.decodeFromJsonElement(deserializer, payload) }.getOrNull()
  }

  /**
   * `experiment_exposure` at the first read of a key in this session: the
   * denominator of the test. The name is frozen once published.
   */
  private fun exposeOnce(key: String, variant: String) {
    val first = synchronized(lock) { exposed.add(key) }
    if (first) emit(EXPOSURE_EVENT, mapOf("key" to key, "variant" to variant))
  }

  /** `$feature/<key> = <variant>` for each flag this device is in; empty until frozen. */
  fun featureProps(): Map<String, Any?> {
    val snapshot = synchronized(lock) { session } ?: return emptyMap()
    return buildMap {
      for ((key, value) in snapshot.flags) {
        value.featureValue?.let { put("\$feature/$key", it) }
      }
    }
  }

  internal companion object {
    const val EXPOSURE_EVENT = "experiment_exposure"
  }
}
