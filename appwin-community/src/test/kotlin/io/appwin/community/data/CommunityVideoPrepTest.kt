package io.appwin.community.data

import org.junit.Assert.assertEquals
import org.junit.Test

/** The re-encoded video fits 1280 px on its longest side, as on iOS. */
class CommunityVideoPrepTest {
  @Test
  fun `landscape 4K becomes 720p`() {
    assertEquals(720, CommunityVideoPrep.outputHeight(3840, 2160, 1280))
  }

  @Test
  fun `portrait 1080p becomes 1280 high`() {
    assertEquals(1280, CommunityVideoPrep.outputHeight(1080, 1920, 1280))
  }

  @Test
  fun `small video is never upscaled and stays even`() {
    assertEquals(360, CommunityVideoPrep.outputHeight(640, 360, 1280))
    assertEquals(360, CommunityVideoPrep.outputHeight(641, 359, 1280))
  }
}
