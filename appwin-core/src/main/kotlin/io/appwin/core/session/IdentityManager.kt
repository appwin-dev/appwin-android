package io.appwin.core.session

import io.appwin.core.AppwinUserAttributes
import io.appwin.core.identity.IdentityStore
import io.appwin.core.identity.SecureStore
import io.appwin.core.network.ApiClient
import io.appwin.core.network.AppwinApiException
import io.appwin.core.network.HttpMethod
import io.appwin.core.network.RealtimeHub
import io.appwin.core.push.PushTokenBody
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Who the device's session belongs to: `identify`, `updateUser`, `logout`
 * and the push token they must carry over. `AppwinCore` only forwards to it.
 *
 * Dependencies are providers because `configure` can run (again) after this
 * object exists.
 */
internal class IdentityManager(
  scope: CoroutineScope,
  private val store: () -> SecureStore?,
  private val client: () -> ApiClient?,
  private val baseUrl: () -> String,
  private val realtimeHub: () -> RealtimeHub?,
  openSession: suspend (externalId: String?) -> String,
) {
  private val sessions = SessionCoordinator(scope, openSession)

  /** Replayed after [logout]: the server drops the device's push tokens on revoke. */
  @Volatile
  private var lastPushToken: PushTokenBody? = null

  @Volatile
  var hasRegisteredPushToken: Boolean = false
    private set

  private val changesFlow = MutableSharedFlow<Unit>(
    extraBufferCapacity = 1,
    onBufferOverflow = BufferOverflow.DROP_OLDEST,
  )
  val changes: SharedFlow<Unit> = changesFlow.asSharedFlow()

  private val memberLanguageFlow = MutableStateFlow<String?>(null)

  /**
   * The member's language as the host last gave it through [identify] or
   * [updateUser] (ISO 639-1), `null` until it gives one: the products' own
   * labels then follow the device.
   */
  val memberLanguage: StateFlow<String?> = memberLanguageFlow.asStateFlow()

  fun storedExternalId(store: SecureStore): String? = store.get(EXTERNAL_ID_KEY)

  /** Called by `configure`: the language kept by a previous launch. */
  fun loadMemberLanguage(store: SecureStore) {
    memberLanguageFlow.value = isoLanguageCode(store.get(MEMBER_LANGUAGE_KEY))
  }

  suspend fun bootstrap(): String = sessions.bootstrap(IdentityStore.snapshot().externalId)

  suspend fun identify(externalId: String, attributes: AppwinUserAttributes?) {
    require(externalId.isNotBlank()) { "externalId must not be blank" }
    val store = store() ?: throw AppwinApiException.NotConfigured()
    // Another member signs in without signing the previous one out: the
    // previous member's language is not theirs.
    val previousExternalId = IdentityStore.snapshot().externalId
    if (previousExternalId != null && previousExternalId != externalId) {
      storeMemberLanguage(store, null)
    }
    rememberMemberLanguage(store, attributes)
    store.set(EXTERNAL_ID_KEY, externalId)
    IdentityStore.mutate { it.copy(externalId = externalId) }
    sessions.bootstrap(externalId)
    realtimeHub()?.reconnect()
    try {
      // Restore the push binding after identity changes, including retries.
      lastPushToken?.let { postPushToken(it) }
      attributes?.let { patchUser(it) }
    } finally {
      changesFlow.tryEmit(Unit)
    }
  }

  suspend fun updateUser(attributes: AppwinUserAttributes) {
    store()?.let { rememberMemberLanguage(it, attributes) }
    if (AuthSession.currentToken(store()) == null) bootstrap()
    patchUser(attributes)
    changesFlow.tryEmit(Unit)
  }

  suspend fun logout() {
    AuthSession.signOut(baseUrl(), store())
    store()?.delete(EXTERNAL_ID_KEY)
    IdentityStore.mutate { it.copy(externalId = null) }
    memberLanguageFlow.value = null
    store()?.delete(MEMBER_LANGUAGE_KEY)
    runCatching { sessions.bootstrap(null) }
      .onSuccess {
        lastPushToken?.let { token -> runCatching { postPushToken(token) } }
      }
    realtimeHub()?.reconnect()
    changesFlow.tryEmit(Unit)
  }

  suspend fun registerPushToken(body: PushTokenBody) {
    // Bearer-only route, and `configure` returns before the bearer exists: an
    // app registering its token right after it (FCM answers fast) would 401.
    // Wait for the session, shared with the boot in flight, rather than
    // rotating it: a rotation would revoke the bearer the products hold.
    if (IdentityStore.snapshot().bearerToken == null) runCatching { bootstrap() }
    try {
      postPushToken(body)
    } catch (error: AppwinApiException.Http) {
      when {
        error.status == 401 -> {
          // Revoked meanwhile by a concurrent rotation (an `identify`, another
          // init): mint the current bearer and retry once.
          bootstrap()
          postPushToken(body)
        }
        // Push registration is best-effort: a down notifications / push
        // gateway (503) must not kill the host on Main (Flutter/RN await).
        error.status in 500..599 || error.status == 429 -> return
        else -> throw error
      }
    }
    lastPushToken = body
  }

  fun reset() {
    sessions.reset()
    lastPushToken = null
    hasRegisteredPushToken = false
    memberLanguageFlow.value = null
  }

  /** An omitted (or unreadable) language leaves the one already kept. */
  private fun rememberMemberLanguage(store: SecureStore, attributes: AppwinUserAttributes?) {
    val code = isoLanguageCode(attributes?.language) ?: return
    storeMemberLanguage(store, code)
  }

  /** Persisted beside the externalId, for the first screen of the next launch. */
  private fun storeMemberLanguage(store: SecureStore, value: String?) {
    memberLanguageFlow.value = value
    if (value != null) store.set(MEMBER_LANGUAGE_KEY, value) else store.delete(MEMBER_LANGUAGE_KEY)
  }

  private suspend fun patchUser(attributes: AppwinUserAttributes) {
    val api = client() ?: throw AppwinApiException.NotConfigured()
    api.requestVoid(
      path = "/api/sdk/v1/me",
      method = HttpMethod.PATCH,
      body = ApiClient.json.encodeToString(AppwinUserAttributes.serializer(), attributes),
    )
  }

  private suspend fun postPushToken(body: PushTokenBody) {
    val api = client() ?: throw AppwinApiException.NotConfigured()
    api.requestVoid(
      path = "/api/sdk/support/v1/push-token",
      method = HttpMethod.POST,
      body = ApiClient.json.encodeToString(PushTokenBody.serializer(), body),
    )
    hasRegisteredPushToken = true
  }

  private companion object {
    const val EXTERNAL_ID_KEY = "appwin.core.externalId"
    const val MEMBER_LANGUAGE_KEY = "appwin.core.memberLanguage"
  }
}
