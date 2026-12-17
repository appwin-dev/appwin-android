package io.appwin.support.ui

import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Support labels follow the language the host gave, then the customer record's. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SupportLabelLanguageTest {
  @Test
  fun `the member language wins over the customer record`() {
    assertEquals("fr", supportLanguage(memberLanguage = "fr", recordLanguage = "en"))
    assertEquals("en", supportLanguage(memberLanguage = "en", recordLanguage = "fr"))
  }

  @Test
  fun `an unshipped member language leaves the customer record`() {
    assertEquals("fr", supportLanguage(memberLanguage = "de", recordLanguage = "fr"))
    assertEquals("fr", supportLanguage(memberLanguage = null, recordLanguage = "fr"))
    assertNull(supportLanguage(memberLanguage = "de", recordLanguage = null))
  }

  @Test
  fun `the labels come out in the resolved language`() {
    val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    assertEquals("Aide", supportStrings(context, supportLanguage("fr", "en")).title)
    assertEquals("Help", supportStrings(context, supportLanguage("en", "fr")).title)
  }
}
