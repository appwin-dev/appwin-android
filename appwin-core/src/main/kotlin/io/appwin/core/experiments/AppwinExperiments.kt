package io.appwin.core.experiments

import io.appwin.core.AppwinCore
import kotlinx.serialization.KSerializer
import kotlinx.serialization.serializer

/**
 * The A/B tests the dashboard runs on this app, read where the app decides
 * what to show (an onboarding, a paywall). Reached as `AppwinCore.experiments`.
 *
 * Values come from the server at `AppwinCore.configure` and are frozen for the
 * session: a screen never switches variant under the user's eyes, and a change
 * made in the dashboard applies at the next launch. The very first launch waits
 * about 1.5 s for the answer, then falls back to your default. Offline, on an
 * error or for an unknown key, every read returns `null`: keep your own default
 * (the control) for that case.
 *
 * The first read of a key in a session records an exposure, and every event
 * sent while the device is in a test carries `$feature/<key> = <variant>`, so
 * read the variant only where the user actually reaches the tested screen.
 *
 * ```kotlin
 * when (AppwinCore.experiments.variant("paywall_q4")) {
 *   "test" -> showNewPaywall()
 *   else -> showCurrentPaywall()
 * }
 * ```
 */
public class AppwinExperiments internal constructor() {
  /**
   * The variant of [key] for this device: the variant key of a multivariate
   * flag, `"true"` for a boolean flag that is on, `null` otherwise (not in the
   * test, unknown key, offline, `configure` not called).
   */
  public suspend fun variant(key: String): String? = AppwinCore.experimentsStore?.variant(key)

  /**
   * The JSON payload of the variant this device is in, decoded with
   * [deserializer]. `null` when the device is not in the test, when its
   * variant has no payload, or when the payload does not decode.
   */
  public suspend fun <T> config(key: String, deserializer: KSerializer<T>): T? =
    AppwinCore.experimentsStore?.config(key, deserializer)

  /**
   * [config] for a `@Serializable` type:
   *
   * ```kotlin
   * @Serializable data class PaywallConfig(val title: String, val trial: Boolean)
   * val config = AppwinCore.experiments.config<PaywallConfig>("paywall_q4")
   * ```
   */
  public suspend inline fun <reified T> config(key: String): T? = config(key, serializer<T>())
}
