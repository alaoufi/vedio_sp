package com.myvideolibrary.app.data.backup

import org.junit.Assert.assertEquals
import org.junit.Test

class BackupFolderPolicyTest {
    @Test fun savedFolderIsReusedWithoutPicker() {
        val saved = BackupFolderAccess("content://tree/backup", true, true, true)
        assertEquals(
            BackupFolderDecision.Use(saved.uri),
            BackupFolderPolicy.resolve(listOf(saved, null))
        )
    }

    @Test fun autoFolderIsFallbackWhenManualFolderIsLost() {
        val lost = BackupFolderAccess("content://tree/lost", false, true, false)
        val auto = BackupFolderAccess("content://tree/auto", true, true, true)
        assertEquals(
            BackupFolderDecision.Use(auto.uri),
            BackupFolderPolicy.resolve(listOf(lost, auto))
        )
    }

    @Test fun pickerOnlyForFirstChoiceOrRealPermissionLoss() {
        assertEquals(
            BackupFolderDecision.ChooseFirst,
            BackupFolderPolicy.resolve(listOf(null, null))
        )
        val lost = BackupFolderAccess("content://tree/lost", false, false, false)
        assertEquals(
            BackupFolderDecision.PermissionLost(lost.uri),
            BackupFolderPolicy.resolve(listOf(lost, null))
        )
    }
}
