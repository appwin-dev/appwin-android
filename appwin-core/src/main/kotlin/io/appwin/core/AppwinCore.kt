@file:OptIn(AppwinInternalApi::class)

package io.appwin.core

import android.app.Application
import android.app.NotificationManager
import android.content.Context
import io.appwin.core.consent.ConsentState
import io.appwin.core.analytics.AnalyticsRuntime
import io.appwin.core.analytics.SharedPrefsAnalyticsPrefs
import io.appwin.core.attribution.AdvertisingConsent
import io.appwin.core.availability.AppwinInitResult
import io.appwin.core.availability.AppwinPause
import io.appwin.core.availability.AppwinProduct
import io.appwin.core.availability.AppwinProductState
import io.appwin.core.availability.AvailabilityHub
import io.appwin.core.availability.AvailabilityStore
import io.appwin.core.availability.isHostDebuggable
import io.appwin.core.consent.ConsentPurpose
import io.appwin.core.experiments.AppwinExperiments
import io.appwin.core.experiments.ExperimentsFetchOutcome
import io.appwin.core.experiments.ExperimentsStore
import io.appwin.core.experiments.SharedPreferencesExperimentsCache
import io.appwin.core.identity.DeviceInfo
import io.appwin.core.identity.IdentityStore
import io.appwin.core.identity.SecureStore
import io.appwin.core.inapp.AppwinInAppBanner
import io.appwin.core.network.ApiClient
import io.appwin.core.network.AppwinApiException
import io.appwin.core.network.RealtimeHub
import io.appwin.core.push.AppwinPush
import io.appwin.core.push.PushOptInFlag
import io.appwin.core.push.PushTokenBody
import io.appwin.core.session.AuthSession
import io.appwin.core.session.IdentityManager
import io.appwin.core.session.StoreCountry
import io.appwin.core.storage.BucketUploader
import io.appwin.core.storage.MediaUploads
import io.appwin.core.storage.UploadedMediaRef
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.util.UUID

/**
 * Shared foundation for every Appwin product module on Android.
 *
 * Firebase-style: the host app calls [configure] once at launch, then the
 * product modules read [client] and [deviceId].
 *
 * The contract deliberately mirrors the iOS Core - same names, same
 * guarantees, same headers. A behavioural difference between the two is a bug,
 * not a platform variant.
 *
 * ```kotlin
 * class MyApp : Application() {
 *   override fun onCreate() {
 *     super.onCreate()
 *     AppwinCore.configure(this, projectAppId = "your-app-id")
 *   }
 * }
 * ```
 */
public object AppwinCore {
  /** Reported to the server for diagnostics. */
  public const val VERSION: String = "1.5.1"

  private const val DEVICE_ID_KEY = "appwin.core.deviceId"

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

  private var secureStore: SecureStore? = null
  internal var availabilityStore: AvailabilityStore? = null
    private set
  private var realtimeHub: RealtimeHub? = null
  private val availabilityHub = AvailabilityHub()

  private var foregroundJob: Job? = null

  /**
   * The device id was in the SecureStore before the first [configure] of this
   * process: an app that ran an older SDK. Set once; a second `configure`
   * finds the id the first one wrote and must not turn a new install into a
   * known device.
   */
  @Volatile
  private var deviceKnownBeforeConfigure = false
  private var deviceKnownResolved = false

  /**
   * Set when the user granted the notification permission in this process
   * (see [notePushAuthorizationGranted]).
   */
  @Volatile
  private var pushGrantedThisProcess = false

  /** A token was registered with `pushOptIn = true` in this process. */
  @Volatile
  private var pushTokenOptedIn = false

  private val pushOptInLock = Any()

  /** Where `push_opt_in` goes; a seam so a test counts it without a pipeline. */
  internal var pushOptInEmitter: () -> Unit = { emitAutomaticEvent("push_opt_in") }

  @Volatile
  private var hostDebuggable = false

  private val identity = IdentityManager(
    scope = scope,
    store = { secureStore },
    client = { client },
    baseUrl = { baseUrl },
    realtimeHub = { realtimeHub },
    openSession = ::openSession,
  )

  internal val analytics = AnalyticsRuntime(
    scope = scope,
    client = { client },
    reauthorize = ::reauthorize,
    featureProps = { experimentsStore?.featureProps().orEmpty() },
  )

  /** The A/B tests of this launch (AB-2), built by [configure]. */
  @Volatile
  internal var experimentsStore: ExperimentsStore? = null
    private set
  private var experimentsCacheKey: String? = null

  /**
   * Whether [configure] fetches the A/B tests. Turned off by [resetForTesting]: the tests
   * script their server request by request, and a background GET would take their answers.
   */
  @Volatile
  internal var fetchExperimentsOnConfigure: Boolean = true

  /**
   * The A/B tests the dashboard runs on this app. See [AppwinExperiments].
   */
  @JvmStatic
  public val experiments: AppwinExperiments = AppwinExperiments()

  /** Application context, retained for products that start after [configure]. */
  @Volatile
  private var appContext: Context? = null

  public var baseUrl: String = "https://api.appwin.io"
    private set

  /** Realtime service base URL. A **separate** service from the API. */
  public var realtimeBaseUrl: String = "https://ws.appwin.io"
    private set

  public var deviceInfo: DeviceInfo? = null
    private set

  /**
   * The application context [configure] was given.
   *
   * A product reacting to a realtime event has no screen to take a context
   * from, and waiting for one defeats the purpose: an in-app banner has to
   * fire on a screen that knows nothing about the product.
   */
  public var applicationContext: Context? = null
    private set

  /** Canonical HTTP client, `null` until [configure] has run. */
  public var client: ApiClient? = null
    private set

  /** Public project app id, shared across every product. */
  public val projectAppId: String?
    get() = IdentityStore.snapshot().projectAppId

  /** Stable device id, persisted across launches. */
  public val deviceId: String?
    get() = IdentityStore.snapshot().deviceId

  /**
   * User id passed to [identify], persisted across launches. `null` means
   * anonymous.
   */
  public val externalId: String?
    get() = IdentityStore.snapshot().externalId

  /**
   * Emits after [identify], [updateUser] and [logout] have completed, so the
   * product modules can reload what they show for the current user (Support's
   * customer, Community's profile).
   */
  @AppwinInternalApi
  public val identityChanges: SharedFlow<Unit>
    get() = identity.changes

  /**
   * The language the host gave for the member through [identify] or
   * [updateUser] (ISO 639-1), `null` when it never gave one. The products'
   * own labels follow it, then the device language.
   */
  @AppwinInternalApi
  public val memberLanguage: StateFlow<String?>
    get() = identity.memberLanguage

  /** Emits each time the app returns to the foreground (not at launch). */
  @AppwinInternalApi
  public val foregroundReturns: SharedFlow<Unit>
    get() = AppForeground.returns

  /** Whether [registerPushToken] has succeeded at least once this process. */
  public val hasRegisteredPushToken: Boolean
    get() = identity.hasRegisteredPushToken

  /**
   * Call once at launch, before using any product module. Idempotent.
   *
   * Synchronous: it prepares the device identity and network client right
   * away. The server session is opened lazily by the first call that needs
   * it.
   *
   * @param context only the application context is retained, never an
   *   activity - the SDK outlives them.
   * @param projectAppId public project id, found in the studio.
   * @param baseUrl API URL override, for development.
   * @param realtimeBaseUrl realtime service URL override.
   */
  @JvmStatic
  @JvmOverloads
  public fun configure(
    context: Context,
    projectAppId: String,
    baseUrl: String? = null,
    realtimeBaseUrl: String? = null,
  ) {
    require(projectAppId.isNotBlank()) { "projectAppId must not be blank" }

    baseUrl?.let { this.baseUrl = it.trimEnd('/') }
    realtimeBaseUrl?.let { this.realtimeBaseUrl = it.trimEnd('/') }

    val store = SecureStore(context)
    secureStore = store
    // Keyed by appId: two apps on the same device must not read each
    // other's verdict.
    availabilityStore = AvailabilityStore(context, projectAppId)
    hostDebuggable = isHostDebuggable(context)

    val savedDeviceId = store.get(DEVICE_ID_KEY)
    if (!deviceKnownResolved) {
      deviceKnownBeforeConfigure = savedDeviceId != null
      deviceKnownResolved = true
    }
    val deviceId = savedDeviceId ?: UUID.randomUUID().toString().also {
      store.set(DEVICE_ID_KEY, it)
    }

    val storedExternalId = identity.storedExternalId(store)
    identity.loadMemberLanguage(store)
    IdentityStore.mutate {
      it.copy(projectAppId = projectAppId, deviceId = deviceId, externalId = storedExternalId)
    }
    deviceInfo = DeviceInfo.current(context)

    client = ApiClient(baseUrl = this.baseUrl, headersProvider = ::canonicalHeaders)
    appContext = context.applicationContext

    applicationContext = context.applicationContext

    // The shared in-app surface, so a product that wants to show a banner has
    // one to show it on. Nothing is drawn until a product asks.
    (context.applicationContext as? Application)?.let(AppwinInAppBanner::install)
    // Before any product initializes: a cold start from a notification tap
    // carries the push on the launch intent, and it must be read now.
    (context.applicationContext as? Application)?.let(AppwinPush::install)
    observeForegroundReturns()

    // The event pipeline starts here, whichever products are installed: the
    // studio's `AppwinCore.track` must work without any product's
    // `initialize()`. Still local: the I/O runs on the pipeline's first turn,
    // and the session is minted lazily by the first call that needs a bearer.
    startAnalytics()
    // The A/B tests: the cached variants are frozen for this launch now, and
    // the refresh runs in the background (AB-2).
    startExperiments(context, projectAppId)
    // Last: the pipeline has subscribed, so the launch foreground (ON_START
    // is delivered right away to an already started process) reaches it.
    AppForeground.install()
  }

  /** Once per app id: a second `configure` of the same app keeps the session's values. */
  private fun startExperiments(context: Context, projectAppId: String) {
    val cache = SharedPreferencesExperimentsCache(context, projectAppId)
    if (experimentsCacheKey == cache.key) return
    val api = client ?: return
    if (!fetchExperimentsOnConfigure) return
    val store = ExperimentsStore(cache) { name, props -> analytics.emitInternal(name, props) }
    experimentsStore = store
    experimentsCacheKey = cache.key
    store.start(scope) { etag -> fetchFlags(api, etag) }
  }

  /**
   * `GET /api/sdk/v1/flags`, conditional on the cached ETag. Bearer-only: it
   * waits for the session first, and mints it again once after a 401.
   */
  private suspend fun fetchFlags(api: ApiClient, etag: String?): ExperimentsFetchOutcome {
    runCatching { bootstrapSession() }
    val headers = etag?.let { mapOf("If-None-Match" to it) }.orEmpty()
    repeat(2) { attempt ->
      try {
        val response = api.requestConditional("/api/sdk/v1/flags", headers)
        return if (response.status == 304) {
          ExperimentsFetchOutcome.NotModified
        } else {
          ExperimentsFetchOutcome.Fresh(response.body, response.etag)
        }
      } catch (error: AppwinApiException.Http) {
        if (error.status != 401 || attempt > 0) return ExperimentsFetchOutcome.Failed
        runCatching { bootstrapSession() }
      } catch (error: CancellationException) {
        throw error
      } catch (_: Exception) {
        return ExperimentsFetchOutcome.Failed
      }
    }
    return ExperimentsFetchOutcome.Failed
  }

  /**
   * Builds the event pipeline; [configure] calls it, whichever products are
   * installed (ADR-0061). Everything heavier than object creation runs in the
   * consumer's first turn, off the main thread. Idempotent.
   */
  @AppwinInternalApi
  public fun startAnalytics() {
    analyticsHost()?.let(analytics::ensurePipeline)
  }

  /**
   * Wired by `AppwinAnalytics.initialize()` after [startAnalytics] unless the
   * studio opted out (ADR-0056). Chains the uncaught exception handler
   * already in place, collects the previous runs' ANRs and native crashes
   * (API 30+) and uploads the backlog. Idempotent.
   *
   * @param inAppPackages package prefixes of the studio's own code, on top
   *   of the application id; only those frames feed issue grouping.
   */
  @AppwinInternalApi
  public fun startCrashReporting(inAppPackages: List<String> = emptyList()) {
    analyticsHost()?.let { analytics.startCrashReporting(it, VERSION, inAppPackages) }
  }

  /**
   * Wired by `AppwinAttribution.initialize()` once availability said yes.
   * Starts the acquisition signals (Play Install Referrer, advertising
   * identity, ad-network adapters). Rides on the same event pipeline as
   * analytics, never on the Analytics product. Idempotent.
   */
  @AppwinInternalApi
  public fun startAttribution() {
    analyticsHost()?.let(analytics::startAttribution)
  }

  private fun analyticsHost(): AnalyticsRuntime.Host? {
    val context = appContext ?: return null
    val projectAppId = projectAppId ?: return null
    return AnalyticsRuntime.Host(
      context, projectAppId, deviceInfo?.appVersion, deviceKnownBeforeConfigure,
    )
  }

  /**
   * Whether this app may open [product], as the server sees it.
   *
   * Called by each product's `initialize()`; a host app has no reason to call
   * it directly. One shared request answers for every product, and the
   * verdict is cached on disk so a launch without network falls back to the
   * last known answer rather than locking a paying studio out.
   */
  @JvmStatic
  public suspend fun availability(product: AppwinProduct): AppwinInitResult {
    val api = client
    val store = availabilityStore
    if (api == null || store == null) {
      return AppwinInitResult.NotConfigured.also { availabilityHub.publish(product, it) }
    }

    // Wait for the session first. `configure` returns before the bearer exists
    // - deliberately, so an offline app still starts fast - and this endpoint
    // is bearer-only. Called straight after `configure`, which is exactly what
    // the documented sequence tells a studio to do, the request would 401 and
    // report `Unknown`: "offline on a first launch" for an app that is online.
    //
    // Idempotent and shared between concurrent callers, so the three products
    // initialising at once still cost one round trip.
    runCatching { bootstrapSession() }

    val result = store.status(product, api)
    availabilityHub.publish(product, result, store.cachedPause(product))
    // One request answers for every product, so the others' streams move too.
    (availabilityHub.known - product).forEach {
      availabilityHub.publish(it, store.cachedStatus(it), store.cachedPause(it))
    }
    if (result.isReady && hostDebuggable && store.isDebugOnly(product)) {
      availabilityHub.reportDebugUnlock(product)
    }
    return result
  }

  /**
   * The verdict for [product], followed live.
   *
   * Emits the current verdict on collection (the cached one when there is one,
   * otherwise after a first request), then each time it changes. It is
   * re-evaluated whenever any product's `initialize()` runs and when the app
   * returns to the foreground; release builds keep honouring the cache
   * lifetime, debug builds always ask the server.
   *
   * Lets an embedded view swap between the product and its placeholder when
   * the studio flips a switch or a plan lapses, without the host remounting it.
   */
  @JvmStatic
  public fun availabilityFlow(product: AppwinProduct): Flow<AppwinInitResult> =
    availabilityHub.updates(product) { availability(product) }

  /**
   * The pause [product] is held on, or null when it is not paused.
   *
   * A paused product answers [AppwinInitResult.Ready] from `initialize()` so a
   * host app keeps its entry point; this is where the pause shows. Read from
   * the last known verdict, without touching the network.
   */
  @JvmStatic
  public fun pause(product: AppwinProduct): AppwinPause? = availabilityStore?.cachedPause(product)

  /** [pause] followed live: the current pause on collection, then each change. */
  @AppwinInternalApi
  public fun pauseFlow(product: AppwinProduct): Flow<AppwinPause?> =
    availabilityHub.pauseUpdates(product) { availability(product) }

  /** Verdict and pause of [product] as one value, followed live: never one of them from before a change. */
  @AppwinInternalApi
  public fun productStateFlow(product: AppwinProduct): Flow<AppwinProductState> =
    availabilityHub.states(product) { availability(product) }

  /**
   * Whether [product] is open only because the host app is debuggable: the
   * organisation's plan lacks it, so a release build gets `unavailable(plan)`.
   * Lets a product warn the integrator on screen, not only in Logcat.
   */
  @AppwinInternalApi
  public fun isDebugUnlocked(product: AppwinProduct): Boolean =
    hostDebuggable && availabilityStore?.isDebugOnly(product) == true

  private fun observeForegroundReturns() {
    if (foregroundJob?.isActive == true) return
    foregroundJob = scope.launch {
      AppForeground.returns.collect {
        availabilityHub.known.firstOrNull()?.let { availability(it) }
      }
    }
  }

  /**
   * Opens (or rotates) the server session for the current identity and
   * returns the token. Concurrent callers share one network call.
   *
   * Always sends the persisted [externalId]: a re-bootstrap without it would
   * detach the session from the identified user server-side.
   */
  @AppwinInternalApi
  public suspend fun bootstrapSession(): String = identity.bootstrap()

  /** After a 401: mints a fresh bearer, false when it could not. */
  internal suspend fun reauthorize(): Boolean = runCatching { bootstrapSession() }.isSuccess

  private suspend fun openSession(externalId: String?): String {
    val appId = projectAppId ?: throw AppwinApiException.NotConfigured()
    val deviceId = deviceId ?: throw AppwinApiException.NotConfigured()
    return AuthSession.bootstrap(
      baseUrl = baseUrl,
      appId = appId,
      deviceId = deviceId,
      externalId = externalId,
      deviceInfo = deviceInfo,
      sdkVersion = VERSION,
      store = secureStore,
      storeCountry = StoreCountry.current(appContext),
    )
  }

  // MARK: analytics entry points (`track` and `setConsent` are Core's public
  // surface, ADR-0061; `screen` and `flush` stay internal, reached through
  // AppwinAnalytics)

  /**
   * Records an event of your app (a purchase, a finished onboarding...).
   * Every product installed in the app picks it up from this one call. Never
   * blocks and never throws.
   *
   * [name] must match `^[a-z][a-z0-9_]{0,63}$` and not shadow a reserved
   * name (`session_start`, `session_end`, `screen_view`, `app_install`,
   * `app_update`); invalid events, and calls before [configure], are dropped
   * with a log. [props] values must be String, Boolean or numbers (anything
   * else is dropped); props are capped at 20 keys and string values
   * truncated to 256 characters.
   */
  @JvmStatic
  @JvmOverloads
  public fun track(name: String, props: Map<String, Any?>? = null) {
    analytics.track(name, props)
  }

  /**
   * Sets the consent state, for one [purpose] or, without one, for the three
   * (`ANALYTICS`, `MARKETING`, `ADVERTISING`). The default is
   * [ConsentState.GRANTED] (opt-out). Call `setConsent(ConsentState.UNKNOWN)`
   * at launch (before [configure] works too) if your app has a consent
   * screen: events are then kept on the device and never sent until you relay
   * the answer. Each event leaves stamped with the purposes granted at that
   * moment; when none is granted nothing is sent and the queue is purged
   * ([ConsentState.DENIED] on the three also mutes capture).
   *
   * The answer is persisted before this returns. `setAdvertisingConsent` of
   * Attribution stays the only switch of the advertising identifier and the
   * ad networks: the `ADVERTISING` purpose only sorts the events of the stream.
   */
  @JvmStatic
  @JvmOverloads
  public fun setConsent(state: ConsentState, purpose: ConsentPurpose? = null) {
    analytics.setConsent(state, purpose)
  }

  @AppwinInternalApi
  public fun analyticsTrack(name: String, props: Map<String, Any?>?) {
    track(name, props)
  }

  @AppwinInternalApi
  public fun analyticsScreen(name: String) {
    analytics.screen(name)
  }

  @AppwinInternalApi
  public fun analyticsRecordError(throwable: Throwable) {
    analytics.recordError(throwable)
  }

  @AppwinInternalApi
  public fun analyticsRecordBridgedError(
    runtime: String,
    fatal: Boolean,
    type: String,
    message: String?,
    frames: List<Map<String, Any?>>,
  ) {
    analytics.recordBridgedError(runtime, fatal, type, message, frames)
  }

  @AppwinInternalApi
  public fun analyticsFlush() {
    analytics.flush()
  }

  /** Forwarded to the embedded ad-network adapters (TikTok test events). */
  @AppwinInternalApi
  public fun setAdSignalsDebugMode(enabled: Boolean) {
    analytics.setAdSignalsDebugMode(enabled)
  }

  /**
   * Advertising destination consent (ADR-0038). Callable before
   * [startAttribution]: buffered, applied when attribution starts.
   */
  @AppwinInternalApi
  public fun setAdvertisingConsent(consent: AdvertisingConsent) {
    analytics.setAdvertisingConsent(consent)
  }

  /** Callable before [configure]: buffered, applied when the pipeline is built. */
  @AppwinInternalApi
  public fun analyticsSetConsent(consent: ConsentState) {
    setConsent(consent)
  }

  /**
   * Attaches this device to your app's user, for every Appwin product.
   *
   * Call it when the user signs in, and again on each launch if you like: the
   * id is persisted, so it is not required. The anonymous history on this
   * device (conversations, events) is merged into the user server-side.
   *
   * ```kotlin
   * AppwinCore.identify("user-42", AppwinUserAttributes(email = "ada@example.com"))
   * ```
   *
   * @param externalId your stable user id. Must not be blank.
   * @param attributes optional profile fields, applied like [updateUser].
   * @throws IllegalArgumentException if [externalId] is blank.
   * @throws AppwinApiException if the session cannot be opened.
   */
  @JvmStatic
  @JvmOverloads
  public suspend fun identify(externalId: String, attributes: AppwinUserAttributes? = null) {
    identity.identify(externalId, attributes)
  }

  /**
   * Updates the current user's profile without changing who they are. Works
   * for an anonymous user too.
   *
   * Every field of [attributes] is optional; an omitted one is left untouched.
   *
   * @throws AppwinApiException on a network or server error.
   */
  @JvmStatic
  public suspend fun updateUser(attributes: AppwinUserAttributes) {
    identity.updateUser(attributes)
  }

  /**
   * Signs the user out of Appwin: revokes the session, forgets the
   * [externalId] and opens a fresh anonymous session. Call it when the user
   * signs out of **your** app, otherwise the next person on the device
   * inherits their conversations.
   *
   * Never throws: offline, the local state is cleared anyway and the
   * anonymous session opens on the next call that needs one.
   */
  @JvmStatic
  public suspend fun logout() {
    identity.logout()
  }

  /**
   * Registers this device's push token with Appwin. Call again on every token
   * rotation.
   *
   * Uses the Support route so the same table is updated without requiring the
   * Notifications product to be enabled. Shared by Support, Community and
   * Notifications.
   *
   * Set [pushOptIn] to `false` rather than stopping registration: that
   * distinguishes "declined" from "never asked".
   */
  @JvmStatic
  @JvmOverloads
  public suspend fun registerPushToken(
    token: String,
    platform: String = "android",
    pushOptIn: Boolean = true,
  ) {
    require(token.isNotBlank()) { "token must not be blank" }
    identity.registerPushToken(PushTokenBody(token = token, platform = platform, pushOptIn = pushOptIn))
    if (pushOptIn) pushTokenOptedIn = true
    if (pushOptIn && notificationsEnabled()) reportPushOptIn()
  }

  /**
   * Tells Core the user just granted the notification permission, which it
   * had not been: the one case where a known device's opt-in is real news
   * (`push_opt_in`). Called by Notifications' permission request. With a
   * token already registered the event is decided now; otherwise
   * [registerPushToken] decides it as soon as there is one. (0.15.0 already
   * registered its token with `pushOptIn = true` whatever the permission, so
   * the server needs nothing resent.)
   *
   * Only a grant the SDK sees counts: a permission granted through the
   * host's own prompt is not reported, and a known device that grants that
   * way after an update never produces `push_opt_in`.
   */
  @AppwinInternalApi
  public fun notePushAuthorizationGranted() {
    pushGrantedThisProcess = true
    if (pushTokenOptedIn) reportPushOptIn()
  }

  /**
   * `push_opt_in`, once per installation. The flag is claimed here either
   * way, but the event leaves only for an opt-in the SDK witnessed (a fresh
   * install, or a grant seen in this process): an app updating with users
   * already opted in must not announce them all as new (a journey on
   * `push_opt_in` would fire for the whole user base). Nothing is claimed
   * while the pipeline does not exist.
   */
  private fun reportPushOptIn() {
    val context = appContext ?: return
    val projectAppId = projectAppId ?: return
    synchronized(pushOptInLock) {
      PushOptInFlag.report(
        prefs = SharedPrefsAnalyticsPrefs(context),
        keyPrefix = "appwin.analytics.$projectAppId.",
        pipelineReady = analytics.isPipelineStarted,
        freshInstall = analytics.installIsFresh,
        grantedThisProcess = pushGrantedThisProcess,
        emit = pushOptInEmitter,
      )
    }
  }

  private fun notificationsEnabled(): Boolean {
    val context = appContext ?: return false
    return runCatching {
      (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
        .areNotificationsEnabled()
    }.getOrDefault(false)
  }

  /**
   * Emits an event the SDK itself raises (`push_opened`, `push_opt_in`):
   * [track] refuses these reserved names. Dropped before [configure].
   */
  internal fun emitAutomaticEvent(name: String, props: Map<String, Any?>? = null) {
    analytics.emitAutomatic(name, props)
  }

  /**
   * Reminds integrators to register the push token through [registerPushToken].
   *
   * Optional for Support and Community, required for Notifications. A missing
   * token does not block initialization: we log so the omission shows up during
   * integration, not in production silence.
   *
   * Deferred a few seconds: Flutter/Firebase apps typically call
   * [registerPushToken] after the products' `initialize()` (once FCM/APNs is
   * ready). Warn only
   * if the token is still missing after that window.
   */
  @JvmStatic
  public fun reportMissingPushToken(product: AppwinProduct) {
    scope.launch {
      kotlinx.coroutines.delay(3_000)
      if (identity.hasRegisteredPushToken) return@launch
      val requirement =
        when (product) {
          AppwinProduct.NOTIFICATIONS -> "required"
          else -> "strongly recommended"
        }
      android.util.Log.w(
        "Appwin",
        "Push token not registered yet ($requirement for ${product.key}). " +
          "Call AppwinCore.registerPushToken(...) after configure, and again on " +
          "every FCM/APNs token rotation.",
      )
    }
  }

  /**
   * Headers added to every outgoing request.
   *
   * The legacy `X-Appwin-*` headers are sent alongside the bearer: the server
   * accepts both, and they are what lets the earliest calls succeed while the
   * bootstrap is still in flight.
   */
  @JvmStatic
  public fun canonicalHeaders(): Map<String, String> {
    val identity = IdentityStore.snapshot()
    val headers = LinkedHashMap<String, String>(7)
    headers["Content-Type"] = "application/json"
    headers["X-Appwin-Platform"] = "android"
    identity.projectAppId?.let { headers["X-Appwin-App-Id"] = it }
    identity.deviceId?.let { headers["X-Appwin-Device-Id"] = it }
    identity.externalId?.let { headers["X-Appwin-User-Id"] = it }
    AuthSession.currentToken(secureStore)?.let { headers["Authorization"] = "Bearer $it" }
    // Lets the server open a product the plan lacks, for integration only (the
    // verdict comes back `debugOnly`).
    if (hostDebuggable) headers["X-Appwin-Build"] = "debug"
    return headers
  }

  /**
   * Shared realtime hub (ADR-0028 §9): one multiplexed WebSocket for the whole
   * app. Created on first access, `null` until [configure] has run.
   */
  @JvmStatic
  public fun realtimeHub(): RealtimeHub? {
    realtimeHub?.let { return it }
    val api = client ?: return null
    var ws = realtimeBaseUrl
      .replace("https://", "wss://")
      .replace("http://", "ws://")
    if (!ws.endsWith("/ws")) ws += "/ws"
    return RealtimeHub.make(gatewayUrl = ws, api = api).also { realtimeHub = it }
  }

  /**
   * Uploads media to S3 through the Core sign-upload flow (ADR-0022).
   *
   * Returns a [UploadedMediaRef] the product passes to its own attach endpoint
   * (Support message, Community post, …). Image compression is skipped for now;
   * bytes go through as-is, matching a `compression: nil` iOS call.
   */
  @AppwinInternalApi
  public suspend fun uploadMedia(
    data: ByteArray,
    mimeType: String,
    filename: String,
    onProgress: (Double) -> Unit = {},
  ): UploadedMediaRef {
    val api = client ?: throw AppwinApiException.NotConfigured()

    // sign-upload needs a bearer. configure() bootstraps in the background, but
    // a first attach right after launch can race it - force it here (idempotent).
    if (AuthSession.currentToken(secureStore) == null) bootstrapSession()

    return MediaUploads.upload(api, data, mimeType, filename, onProgress)
  }

  /**
   * Multipart POST to an already-signed S3 policy. Products that sign via their
   * own endpoints (Community uploads) call this after obtaining postUrl/fields.
   */
  @AppwinInternalApi
  public suspend fun uploadPresigned(
    data: ByteArray,
    mimeType: String,
    filename: String,
    postUrl: String,
    fields: Map<String, String>,
    onProgress: (Double) -> Unit = {},
  ) {
    BucketUploader.upload(
      data = data,
      mimeType = mimeType,
      filename = filename,
      postUrl = postUrl,
      fields = fields,
      onProgress = onProgress,
    )
  }

  /**
   * Test-only: the object is a singleton, so one test would leak into the next.
   * Public (and internal-API) only so the product modules' tests can call it.
   */
  @AppwinInternalApi
  public fun resetForTesting() {
    IdentityStore.reset()
    analytics.reset()
    StoreCountry.resetForTesting()
    appContext = null
    secureStore = null
    client = null
    deviceInfo = null
    identity.reset()
    realtimeHub = null
    availabilityHub.reset()
    hostDebuggable = false
    deviceKnownBeforeConfigure = false
    deviceKnownResolved = false
    pushGrantedThisProcess = false
    pushTokenOptedIn = false
    pushOptInEmitter = { emitAutomaticEvent("push_opt_in") }
    baseUrl = "https://api.appwin.io"
    realtimeBaseUrl = "https://ws.appwin.io"
    AppwinPush.resetForTesting()
    experimentsStore = null
    experimentsCacheKey = null
    fetchExperimentsOnConfigure = false
  }
}
