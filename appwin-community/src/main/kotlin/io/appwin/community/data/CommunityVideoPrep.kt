package io.appwin.community.data

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.FrameDropEffect
import androidx.media3.effect.Presentation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import java.io.File
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/** Upload-ready video: [file] is a re-encoded copy the caller deletes, or null for the original. */
internal class CommunityPreparedVideo(
  val file: File?,
  val mimeType: String,
)

/**
 * Re-encodes a picked video before upload.
 *
 * A phone films in 4K at 40 to 400 MB a minute, over the 75 MB the API accepts
 * for community media, and every feed reader would download it again. H.264
 * at 720p and 30 fps (about 25 MB a minute) plays everywhere, the web
 * dashboard included, and stays sharp on a phone screen. Same targets as iOS
 * (`CommunityVideoPrep.swift`).
 */
internal object CommunityVideoPrep {
  const val MAX_SIDE: Int = 1280
  const val VIDEO_BITRATE: Int = 3_000_000
  const val MAX_FRAME_RATE: Float = 30f
  /** Below this size the original goes up untouched. */
  const val MIN_BYTES_TO_COMPRESS: Long = 15L * 1024 * 1024

  /**
   * Returns the original (`file == null`) when it is small enough, unreadable
   * by the encoder, or when the copy would not be smaller.
   */
  suspend fun prepare(context: Context, uri: Uri, mimeType: String): CommunityPreparedVideo {
    val original = CommunityPreparedVideo(file = null, mimeType = mimeType)
    val size = withContext(Dispatchers.IO) { sizeOf(context, uri) }
    if (size in 0 until MIN_BYTES_TO_COMPRESS) return original
    val shown = withContext(Dispatchers.IO) { displayedSize(context, uri) } ?: return original
    val output = File(context.cacheDir, "appwin-video-${UUID.randomUUID()}.mp4")
    return try {
      transcode(context, uri, output, outputHeight(shown.first, shown.second, MAX_SIDE))
      if (size >= 0 && output.length() >= size) {
        output.delete()
        original
      } else {
        CommunityPreparedVideo(file = output, mimeType = MimeTypes.VIDEO_MP4)
      }
    } catch (e: kotlinx.coroutines.CancellationException) {
      output.delete()
      throw e
    } catch (_: Exception) {
      output.delete()
      original
    }
  }

  /** Size in bytes, or -1 when the provider does not say. */
  fun sizeOf(context: Context, uri: Uri): Long =
    context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
      if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0) else -1L
    } ?: -1L

  /**
   * Output height for a frame shown at [width] x [height] (rotation applied):
   * the longest side fitted in [maxSide], even (H.264), never upscaled.
   */
  fun outputHeight(width: Int, height: Int, maxSide: Int): Int {
    val longest = max(width, height)
    val scale = if (longest > maxSide) maxSide.toDouble() / longest else 1.0
    return max(2, (height * scale / 2).roundToInt() * 2)
  }

  /** Width and height as shown, the rotation tag applied. */
  private fun displayedSize(context: Context, uri: Uri): Pair<Int, Int>? {
    val retriever = MediaMetadataRetriever()
    return try {
      retriever.setDataSource(context, uri)
      val w = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull()
      val h = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull()
      val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
        ?.toIntOrNull() ?: 0
      if (w == null || h == null || w <= 0 || h <= 0) null
      else if (rotation % 180 != 0) h to w
      else w to h
    } catch (_: Exception) {
      null
    } finally {
      retriever.release()
    }
  }

  /** Transformer runs on a looper thread: started and listened to on the main one. */
  @OptIn(UnstableApi::class)
  private suspend fun transcode(context: Context, uri: Uri, output: File, height: Int) =
    withContext(Dispatchers.Main) {
      suspendCancellableCoroutine { continuation ->
        val encoders = DefaultEncoderFactory.Builder(context.applicationContext)
          .setRequestedVideoEncoderSettings(
            VideoEncoderSettings.Builder().setBitrate(VIDEO_BITRATE).build(),
          )
          .setEnableFallback(true)
          .build()
        val transformer = Transformer.Builder(context.applicationContext)
          .setVideoMimeType(MimeTypes.VIDEO_H264)
          .setAudioMimeType(MimeTypes.AUDIO_AAC)
          .setEncoderFactory(encoders)
          .addListener(
            object : Transformer.Listener {
              override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                if (continuation.isActive) continuation.resume(Unit)
              }

              override fun onError(
                composition: Composition,
                exportResult: ExportResult,
                exportException: ExportException,
              ) {
                if (continuation.isActive) continuation.resumeWithException(exportException)
              }
            },
          )
          .build()
        val item = EditedMediaItem.Builder(MediaItem.fromUri(uri))
          .setEffects(
            Effects(
              /* audioProcessors = */ emptyList(),
              /* videoEffects = */
              listOf(
                Presentation.createForHeight(height),
                FrameDropEffect.createDefaultFrameDropEffect(MAX_FRAME_RATE),
              ),
            ),
          )
          .build()
        transformer.start(item, output.absolutePath)
        continuation.invokeOnCancellation {
          // Back on the main thread: Transformer is bound to the looper that built it.
          android.os.Handler(android.os.Looper.getMainLooper()).post { transformer.cancel() }
        }
      }
    }
}
