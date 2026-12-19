package io.appwin.community.ui

import android.content.Context
import android.os.LocaleList
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale

/** Community labels follow the language the host gave, not only the phone's. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class CommunityLabelLanguageTest {
  private val context: Context get() = ApplicationProvider.getApplicationContext()
  private lateinit var deviceLocales: LocaleList

  @Before
  fun setUp() {
    deviceLocales = LocaleList.getDefault()
    // A phone in Spanish: no labels shipped for it.
    LocaleList.setDefault(LocaleList(Locale.forLanguageTag("es")))
  }

  @After
  fun tearDown() {
    LocaleList.setDefault(deviceLocales)
  }

  @Test
  fun `the member language wins over the device`() {
    assertEquals("Créer un post", communityStrings(context, "fr").newPost)
    assertEquals("Create a post", communityStrings(context, "en").newPost)
  }

  @Test
  fun `an unshipped or missing member language falls back to the device`() {
    LocaleList.setDefault(LocaleList(Locale.FRENCH))
    assertEquals("Créer un post", communityStrings(context, "de").newPost)
    assertEquals("Créer un post", communityStrings(context, null).newPost)
  }

  @Test
  fun `every language declared as shipped has its own labels`() {
    val english = communityStrings(context, "en").newPost
    for (language in COMMUNITY_LABEL_LANGUAGES - "en") {
      assertNotEquals("no labels for $language", english, communityStrings(context, language).newPost)
    }
  }
}
