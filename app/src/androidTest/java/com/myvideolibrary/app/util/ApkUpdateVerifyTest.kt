package com.myvideolibrary.app.util

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** On a real Android: the pre-install check accepts only a complete, newer build of this app. */
@RunWith(AndroidJUnit4::class)
class ApkUpdateVerifyTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val ownApk = File(ctx.packageCodePath)

    @Test fun sameAppNewerBuild_isAccepted() {
        assertEquals(ApkUpdateInstaller.Verdict.Ok, ApkUpdateInstaller.verify(ctx, ownApk, currentVersion = 0))
    }

    @Test fun sameOrOlderBuild_isRejected_insteadOfFlashingTheInstaller() {
        val v = ctx.packageManager.getPackageInfo(ctx.packageName, 0).longVersionCode
        assertTrue(ApkUpdateInstaller.verify(ctx, ownApk, currentVersion = v) is ApkUpdateInstaller.Verdict.NotNewer)
    }

    @Test fun truncatedDownload_isRejected() {
        val cut = File(ctx.cacheDir, "truncated.apk")
        ownApk.inputStream().use { input -> cut.outputStream().use { out ->
            val buf = ByteArray(200_000); out.write(buf, 0, input.read(buf))
        } }
        assertEquals(ApkUpdateInstaller.Verdict.Unreadable, ApkUpdateInstaller.verify(ctx, cut, currentVersion = 0))
        cut.delete()
    }
}
