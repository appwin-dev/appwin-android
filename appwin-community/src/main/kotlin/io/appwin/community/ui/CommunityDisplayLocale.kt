@file:OptIn(AppwinInternalApi::class)

package io.appwin.community.ui

import android.content.Context
import android.content.res.Configuration
import android.os.LocaleList
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.appwin.core.AppwinCore
import io.appwin.core.AppwinInternalApi
import java.util.Locale

/** Languages the AAR ships labels for (`values`, `values-fr`). */
internal val COMMUNITY_LABEL_LANGUAGES = setOf("en", "fr")

/**
 * Locale used for Community UI strings.
 *
 * The member's language comes first: the one the host gave through
 * `AppwinCore.identify` / `updateUser` (an app with its own language picker,
 * on a phone set to another one), when the AAR ships it. Otherwise the
 * **device** preferred language (not the host app's configuration locale):
 * Flutter / RN hosts often ship English-only `res/values`, so
 * `context.getString` would otherwise stay on English even when the phone is
 * French - same idea as iOS [AppwinDisplayLocale].
 */
internal fun communityLabelLocale(memberLanguage: String?): Locale {
  if (memberLanguage != null && memberLanguage in COMMUNITY_LABEL_LANGUAGES) {
    return Locale.forLanguageTag(memberLanguage)
  }
  return LocaleList.getDefault().get(0) ?: Locale.getDefault()
}

internal fun communityStrings(
  context: Context,
  memberLanguage: String? = AppwinCore.memberLanguage.value,
): CommunityStrings {
  val config = Configuration(context.resources.configuration)
  config.setLocale(communityLabelLocale(memberLanguage))
  return CommunityStrings(context.createConfigurationContext(config))
}

/** [communityStrings] for a screen: rebuilt when the member's language changes. */
@Composable
internal fun rememberCommunityStrings(): CommunityStrings {
  val context = LocalContext.current
  val memberLanguage by AppwinCore.memberLanguage.collectAsStateWithLifecycle()
  return remember(context, memberLanguage) { communityStrings(context, memberLanguage) }
}
