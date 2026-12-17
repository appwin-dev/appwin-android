package io.appwin.support.ui

import android.content.Context
import android.content.res.Configuration
import java.util.Locale

/**
 * Locale for messenger date stamps and day labels.
 *
 * Prefer the customer's recognised language (identify / content detection) so
 * an EN speaker on a FR phone still sees "Today" and English clock formats.
 */
internal fun displayLocale(language: String?, context: Context): Locale {
  val raw =
    language
      ?.trim()
      ?.replace('_', '-')
      ?.takeIf { it.isNotEmpty() }
  if (raw != null) return Locale.forLanguageTag(raw)
  return appLocale(context)
}

/** Languages the AAR ships labels for (`values`, `values-fr`). */
internal val SUPPORT_LABEL_LANGUAGES = setOf("en", "fr")

/**
 * The messenger's language: the member's, given by the host through
 * `AppwinCore.identify` / `updateUser`, when Support ships labels for it (an
 * app with its own language picker, on a phone set to another one); otherwise
 * the customer record's; otherwise null, which falls back to the device.
 */
internal fun supportLanguage(memberLanguage: String?, recordLanguage: String?): String? =
  memberLanguage?.takeIf { it in SUPPORT_LABEL_LANGUAGES } ?: recordLanguage

internal fun supportStrings(context: Context, language: String?): SupportStrings {
  val locale = displayLocale(language, context)
  val config = Configuration(context.resources.configuration)
  config.setLocale(locale)
  return SupportStrings(context.createConfigurationContext(config))
}
