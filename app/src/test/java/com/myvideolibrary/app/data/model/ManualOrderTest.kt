package com.myvideolibrary.app.data.model

import org.junit.Assert.assertEquals
import org.junit.Test

class ManualOrderTest {
    @Test
    fun parseEncodeAndReconcileDiscardInvalidOrDeletedIds() {
        assertEquals(listOf(8L, 3L), ManualOrder.parse("8, 3,8,-1,nope"))
        assertEquals("8,3", ManualOrder.encode(listOf(8, 3, 8, 0)))
        assertEquals(listOf(3L, 9L, 8L), ManualOrder.reconcile(
            saved = listOf(3, 77),
            existingIds = setOf(3, 8, 9),
            newestFirstIds = listOf(9, 8, 3)
        ))
    }

    @Test
    fun restoreMapsBackupOrderOnlyToMatchedCurrentRows() {
        assertEquals("40,60", ManualOrder.remap("4,5,6", mapOf(4L to 40L, 6L to 60L)))
    }
}
