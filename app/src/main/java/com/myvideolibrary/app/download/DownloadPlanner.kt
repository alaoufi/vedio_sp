package com.myvideolibrary.app.download

import com.myvideolibrary.app.data.model.DownloadKind
import com.myvideolibrary.app.provider.model.ResolvedVideo

/**
 * One concrete download job derived from a resolved post and the user's choice.
 * [kind] is what the worker will actually produce, [directUrl] is the URL it
 * fetches for that kind.
 */
data class PlannedDownload(
    val title: String,
    val directUrl: String,
    val audioUrl: String?,
    val thumbnailUrl: String?,
    val kind: DownloadKind,
    val imageUrls: List<String> = emptyList()
)

/** The chosen option can't be produced from this post (e.g. "audio only" on a silent photo). */
class UnsatisfiableDownloadException(message: String) : IllegalStateException(message)

/**
 * Pure mapping from (resolved post, chosen option) to download jobs, so the user's
 * choice is honoured **exactly** on every platform. Previously a TikTok photo post
 * ignored the choice entirely (always built a video), and "image only" relied on
 * the worker picking the thumbnail at run time.
 *
 * Kept free of Android types so it is unit-tested on the JVM.
 */
object DownloadPlanner {

    fun plan(resolved: ResolvedVideo, kind: DownloadKind): List<PlannedDownload> {
        val title = resolved.title
        val pictures = resolved.imageUrls.filter { it.isNotBlank() }
        val audio = resolved.audioUrl?.takeIf { it.isNotBlank() }

        // ---- Photo / slideshow post (TikTok): pictures + optional music ----
        if (resolved.isSlideshow && pictures.isNotEmpty()) {
            return when (kind) {
                DownloadKind.IMAGE_ONLY -> images(title, pictures)
                DownloadKind.AUDIO_ONLY -> listOf(
                    PlannedDownload(
                        title = title,
                        directUrl = audio ?: throw UnsatisfiableDownloadException(
                            "This photo post has no sound to save"
                        ),
                        audioUrl = audio,
                        thumbnailUrl = resolved.thumbnailUrl ?: pictures.first(),
                        kind = DownloadKind.AUDIO_ONLY
                    )
                )
                DownloadKind.VIDEO_ONLY, DownloadKind.FULL, DownloadKind.SLIDESHOW -> {
                    // Even a single picture is rebuilt into a video with its music (as
                    // TikTok plays it); the worker falls back to the picture if this
                    // device can't encode. "Video without sound" builds it silently.
                    listOf(
                        PlannedDownload(
                            title = title,
                            directUrl = pictures.first(),
                            audioUrl = if (kind == DownloadKind.VIDEO_ONLY) null else audio,
                            thumbnailUrl = resolved.thumbnailUrl,
                            kind = DownloadKind.SLIDESHOW,
                            imageUrls = pictures
                        )
                    )
                }
            }
        }

        // ---- Plain picture post ----
        if (resolved.isImage) {
            val all = pictures.ifEmpty { listOf(resolved.directUrl) }.filter { it.isNotBlank() }
            return when (kind) {
                DownloadKind.IMAGE_ONLY -> images(title, all)
                DownloadKind.AUDIO_ONLY -> {
                    if (audio == null) throw UnsatisfiableDownloadException("This post is a picture — it has no sound")
                    listOf(PlannedDownload(title, audio, audio, resolved.thumbnailUrl ?: all.firstOrNull(), DownloadKind.AUDIO_ONLY))
                }
                // A video was asked for: never hand back a still picture. Build a video
                // from the picture(s), with the post's sound when it has one.
                DownloadKind.FULL, DownloadKind.VIDEO_ONLY, DownloadKind.SLIDESHOW -> {
                    if (all.isEmpty()) throw UnsatisfiableDownloadException("This post has no picture or video")
                    listOf(
                        PlannedDownload(
                            title = title,
                            directUrl = all.first(),
                            audioUrl = if (kind == DownloadKind.VIDEO_ONLY) null else audio,
                            thumbnailUrl = resolved.thumbnailUrl ?: all.first(),
                            kind = DownloadKind.SLIDESHOW,
                            imageUrls = all
                        )
                    )
                }
            }
        }

        // ---- Regular video ----
        return listOf(
            when (kind) {
                DownloadKind.IMAGE_ONLY -> PlannedDownload(
                    title = title,
                    // The cover image. When the platform gave none, the worker grabs a
                    // frame from the video instead — it never saves the video itself.
                    directUrl = resolved.thumbnailUrl?.takeIf { it.isNotBlank() } ?: resolved.directUrl,
                    audioUrl = null,
                    thumbnailUrl = resolved.thumbnailUrl?.takeIf { it.isNotBlank() },
                    kind = DownloadKind.IMAGE_ONLY
                )
                // SLIDESHOW is never a user choice for a real video: treat as full.
                DownloadKind.SLIDESHOW -> PlannedDownload(
                    title, resolved.directUrl, audio, resolved.thumbnailUrl, DownloadKind.FULL
                )
                else -> PlannedDownload(title, resolved.directUrl, audio, resolved.thumbnailUrl, kind)
            }
        )
    }

    private fun images(title: String, urls: List<String>): List<PlannedDownload> =
        urls.mapIndexed { i, u ->
            PlannedDownload(
                title = if (urls.size > 1) "$title (${i + 1})" else title,
                directUrl = u,
                audioUrl = null,
                thumbnailUrl = u,
                kind = DownloadKind.IMAGE_ONLY
            )
        }

    /** Initial file extension for a kind; the worker corrects it after sniffing the bytes. */
    fun initialExtension(kind: DownloadKind): String = when (kind) {
        DownloadKind.AUDIO_ONLY -> "m4a"
        DownloadKind.IMAGE_ONLY -> "jpg"
        else -> "mp4"
    }
}
