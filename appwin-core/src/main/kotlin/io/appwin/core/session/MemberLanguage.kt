package io.appwin.core.session

/**
 * Reduces a language tag (`"fr"`, `"en-US"`, `"pt_BR"`) to its ISO 639-1
 * code, or `null` when it does not start with one. Mirror of iOS
 * `AppwinDisplayLocale.isoLanguageCode`.
 */
internal fun isoLanguageCode(raw: String?): String? {
  val normalized = raw?.trim()?.replace('_', '-')?.lowercase().orEmpty()
  if (normalized.isEmpty()) return null
  val primary = normalized.substringBefore('-')
  return primary.takeIf { it.length == 2 && it.all { c -> c in 'a'..'z' } }
}
