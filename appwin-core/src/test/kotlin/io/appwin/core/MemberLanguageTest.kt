@file:OptIn(AppwinInternalApi::class)

package io.appwin.core

import androidx.test.core.app.ApplicationProvider
import io.appwin.core.session.isoLanguageCode
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The language the host gives drives the products' own labels. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class MemberLanguageTest {
  private lateinit var server: MockWebServer

  @Before
  fun setUp() {
    AppwinCore.resetForTesting()
    server = MockWebServer()
    server.start()
  }

  @After
  fun tearDown() {
    server.shutdown()
    AppwinCore.resetForTesting()
  }

  private fun configure() {
    AppwinCore.configure(
      context = ApplicationProvider.getApplicationContext(),
      projectAppId = "app-123",
      baseUrl = server.url("/").toString().trimEnd('/'),
    )
  }

  private fun session(token: String) =
    MockResponse().setResponseCode(200).setBody("""{"token":"$token","customerSessionId":"sess-1"}""")

  private fun ok() = MockResponse().setResponseCode(204)

  @Test
  fun `language tags reduce to their ISO 639-1 code`() {
    assertEquals("fr", isoLanguageCode("fr"))
    assertEquals("en", isoLanguageCode(" EN-us "))
    assertEquals("pt", isoLanguageCode("pt_BR"))
    assertNull(isoLanguageCode(null))
    assertNull(isoLanguageCode(""))
    assertNull(isoLanguageCode("fra"))
    assertNull(isoLanguageCode("12"))
  }

  @Test
  fun `identify keeps the language and a relaunch finds it`() = runTest {
    server.enqueue(session("tok-1"))
    server.enqueue(ok())
    configure()

    AppwinCore.identify("user-42", AppwinUserAttributes(language = "fr-FR"))
    assertEquals("fr", AppwinCore.memberLanguage.value)

    AppwinCore.resetForTesting()
    assertNull(AppwinCore.memberLanguage.value)
    configure()
    assertEquals("fr", AppwinCore.memberLanguage.value)
  }

  @Test
  fun `updateUser changes the language and an omitted one keeps it`() = runTest {
    server.enqueue(session("tok-1"))
    repeat(3) { server.enqueue(ok()) }
    configure()

    AppwinCore.updateUser(AppwinUserAttributes(language = "fr"))
    assertEquals("fr", AppwinCore.memberLanguage.value)

    AppwinCore.updateUser(AppwinUserAttributes(language = "en"))
    assertEquals("en", AppwinCore.memberLanguage.value)

    AppwinCore.updateUser(AppwinUserAttributes(plan = "pro"))
    assertEquals("en", AppwinCore.memberLanguage.value)
  }

  @Test
  fun `logout forgets the language, on relaunch too`() = runTest {
    server.enqueue(session("tok-1"))
    server.enqueue(ok())
    configure()
    AppwinCore.identify("user-42", AppwinUserAttributes(language = "fr"))

    server.enqueue(ok())
    server.enqueue(session("tok-2"))
    AppwinCore.logout()
    assertNull(AppwinCore.memberLanguage.value)

    AppwinCore.resetForTesting()
    configure()
    assertNull(AppwinCore.memberLanguage.value)
  }

  @Test
  fun `another member signing in does not inherit the previous language`() = runTest {
    server.enqueue(session("tok-1"))
    server.enqueue(ok())
    server.enqueue(session("tok-2"))
    configure()
    AppwinCore.identify("user-42", AppwinUserAttributes(language = "fr"))

    AppwinCore.identify("user-43")

    assertNull(AppwinCore.memberLanguage.value)
  }

  @Test
  fun `identifying the same member again keeps the language`() = runTest {
    server.enqueue(session("tok-1"))
    server.enqueue(ok())
    server.enqueue(session("tok-2"))
    configure()
    AppwinCore.identify("user-42", AppwinUserAttributes(language = "fr"))

    AppwinCore.identify("user-42")

    assertEquals("fr", AppwinCore.memberLanguage.value)
  }
}
