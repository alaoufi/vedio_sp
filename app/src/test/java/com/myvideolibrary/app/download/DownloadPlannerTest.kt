package com.myvideolibrary.app.download

import com.myvideolibrary.app.data.model.DownloadKind
import com.myvideolibrary.app.data.model.VideoSource
import com.myvideolibrary.app.provider.model.ResolvedVideo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadPlannerTest {

    private fun video(
        source: VideoSource,
        audio: String? = null,
        thumb: String? = "https://cdn/cover.jpg"
    ) = ResolvedVideo(
        source = source, sourceUrl = "https://example/post", title = "T",
        directUrl = "https://cdn/video.mp4", audioUrl = audio, thumbnailUrl = thumb
    )

    private val slideshow = ResolvedVideo(
        source = VideoSource.TIKTOK, sourceUrl = "https://tiktok/p", title = "S",
        directUrl = "https://cdn/1.jpg", audioUrl = "https://cdn/music.mp3",
        thumbnailUrl = "https://cdn/1.jpg",
        imageUrls = listOf("https://cdn/1.jpg", "https://cdn/2.jpg", "https://cdn/3.jpg"),
        isSlideshow = true
    )

    private val allSources = listOf(
        VideoSource.TIKTOK, VideoSource.YOUTUBE, VideoSource.INSTAGRAM, VideoSource.SNAPCHAT
    )

    @Test fun imageOnly_onVideo_downloadsTheCover_neverTheVideo_onEveryPlatform() {
        for (src in allSources) {
            val p = DownloadPlanner.plan(video(src), DownloadKind.IMAGE_ONLY).single()
            assertEquals(src.name, DownloadKind.IMAGE_ONLY, p.kind)
            assertEquals(src.name, "https://cdn/cover.jpg", p.directUrl)
            assertNull(p.audioUrl)
        }
    }

    @Test fun imageOnly_withoutCover_keepsImageKind_soWorkerExtractsAFrame() {
        val p = DownloadPlanner.plan(video(VideoSource.SNAPCHAT, thumb = null), DownloadKind.IMAGE_ONLY).single()
        assertEquals(DownloadKind.IMAGE_ONLY, p.kind)
        assertNull(p.thumbnailUrl)
    }

    @Test fun eachVideoKind_isPassedThroughExactly_onEveryPlatform() {
        for (src in allSources) for (kind in listOf(DownloadKind.FULL, DownloadKind.VIDEO_ONLY, DownloadKind.AUDIO_ONLY)) {
            val p = DownloadPlanner.plan(video(src), kind).single()
            assertEquals("$src/$kind", kind, p.kind)
            assertEquals("https://cdn/video.mp4", p.directUrl)
        }
    }

    @Test fun youtubeSplitStreams_keepAudioUrl_forFullAndAudio() {
        val yt = video(VideoSource.YOUTUBE, audio = "https://yt/audio.m4a")
        assertEquals("https://yt/audio.m4a", DownloadPlanner.plan(yt, DownloadKind.FULL).single().audioUrl)
        assertEquals("https://yt/audio.m4a", DownloadPlanner.plan(yt, DownloadKind.AUDIO_ONLY).single().audioUrl)
    }

    @Test fun slideshow_imageOnly_savesEveryPicture_asImages() {
        val plan = DownloadPlanner.plan(slideshow, DownloadKind.IMAGE_ONLY)
        assertEquals(3, plan.size)
        assertTrue(plan.all { it.kind == DownloadKind.IMAGE_ONLY && it.audioUrl == null })
        assertEquals(slideshow.imageUrls, plan.map { it.directUrl })
    }

    @Test fun slideshow_audioOnly_savesTheMusic() {
        val p = DownloadPlanner.plan(slideshow, DownloadKind.AUDIO_ONLY).single()
        assertEquals(DownloadKind.AUDIO_ONLY, p.kind)
        assertEquals("https://cdn/music.mp3", p.directUrl)
    }

    @Test fun slideshow_videoOnly_buildsASilentVideo() {
        val p = DownloadPlanner.plan(slideshow, DownloadKind.VIDEO_ONLY).single()
        assertEquals(DownloadKind.SLIDESHOW, p.kind)
        assertNull(p.audioUrl)
    }

    @Test fun slideshow_full_buildsVideoWithMusic() {
        val p = DownloadPlanner.plan(slideshow, DownloadKind.FULL).single()
        assertEquals(DownloadKind.SLIDESHOW, p.kind)
        assertEquals("https://cdn/music.mp3", p.audioUrl)
        assertEquals(3, p.imageUrls.size)
    }

    @Test fun onePicturePost_fullStillBuildsAVideoInsteadOfSavingOnlyAnImage() {
        val onePicture = slideshow.copy(imageUrls = listOf("https://cdn/only.jpg"))
        val p = DownloadPlanner.plan(onePicture, DownloadKind.FULL).single()
        assertEquals(DownloadKind.SLIDESHOW, p.kind)
        assertEquals(listOf("https://cdn/only.jpg"), p.imageUrls)
        assertEquals("https://cdn/music.mp3", p.audioUrl)
    }

    @Test(expected = UnsatisfiableDownloadException::class)
    fun slideshowWithoutMusic_audioOnly_isRejectedClearly() {
        DownloadPlanner.plan(slideshow.copy(audioUrl = null), DownloadKind.AUDIO_ONLY)
    }

    @Test(expected = UnsatisfiableDownloadException::class)
    fun picturePost_audioOnly_isRejectedClearly() {
        DownloadPlanner.plan(video(VideoSource.INSTAGRAM).copy(isImage = true), DownloadKind.AUDIO_ONLY)
    }

    @Test fun initialExtensions() {
        assertEquals("jpg", DownloadPlanner.initialExtension(DownloadKind.IMAGE_ONLY))
        assertEquals("m4a", DownloadPlanner.initialExtension(DownloadKind.AUDIO_ONLY))
        assertEquals("mp4", DownloadPlanner.initialExtension(DownloadKind.VIDEO_ONLY))
        assertEquals("mp4", DownloadPlanner.initialExtension(DownloadKind.FULL))
    }

    @Test fun picturePost_videoChoice_buildsAVideo_neverAStillPicture() {
        val pic = video(VideoSource.INSTAGRAM).copy(isImage = true, imageUrls = listOf("https://x/p.jpg"))
        for (k in listOf(DownloadKind.FULL, DownloadKind.VIDEO_ONLY)) {
            val jobs = DownloadPlanner.plan(pic, k)
            assertEquals(1, jobs.size)
            assertEquals(DownloadKind.SLIDESHOW, jobs.single().kind)
            assertEquals(listOf("https://x/p.jpg"), jobs.single().imageUrls)
        }
        assertEquals(DownloadKind.IMAGE_ONLY, DownloadPlanner.plan(pic, DownloadKind.IMAGE_ONLY).single().kind)
    }
}
