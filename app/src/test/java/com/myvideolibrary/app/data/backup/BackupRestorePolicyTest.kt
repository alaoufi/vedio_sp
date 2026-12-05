package com.myvideolibrary.app.data.backup

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupRestorePolicyTest {
    @Test
    fun metadataOnlyNeverInsertsAnUnmatchedVideo() {
        assertFalse(BackupRestorePolicy.shouldInsertUnmatched(metadataOnly = true))
        assertFalse(BackupRestorePolicy.shouldInsertUnmatched(metadataOnly = false, hasPlayableSource = false))
        assertTrue(BackupRestorePolicy.shouldInsertUnmatched(metadataOnly = false, hasPlayableSource = true))
    }
}
