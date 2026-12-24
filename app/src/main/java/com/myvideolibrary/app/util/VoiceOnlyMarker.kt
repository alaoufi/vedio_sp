package com.myvideolibrary.app.util

/**
 * Marks a clip produced by voice isolation so it is unmistakable in the library:
 * the card shows a «صوت فقط» badge and file info states it plainly. The mark is
 * stored as a visible tag (survives renaming and backup/restore); clips isolated
 * before this mark existed are recognised by their old «… صوت» title suffix.
 */
object VoiceOnlyMarker {
    // Badge + file-info mark for voice-isolated clips.
    const val TAG = "صوت فقط"

    fun isVoiceOnly(title: String?, tags: String?): Boolean {
        val tagList = tags?.split(',')?.map { it.trim() } ?: emptyList()
        if (tagList.any { it == TAG }) return true
        val t = title?.trim() ?: return false
        // New suffix, plus the old ambiguous one (optionally numbered: «… صوت 2»).
        return Regex("""\s(—\s*)?صوت(\s+فقط)?(\s+\d+)?$""").containsMatchIn(t)
    }

    /**
     * Category a voice-only clip may keep and still appear with the clips in
     * the general library: a hidden/password-protected category would exclude
     * it from that view entirely, so it is dropped (null = uncategorised).
     */
    fun surfaceCategory(category: String?, blocked: Set<String>): String? {
        val c = category?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return if (blocked.any { it.trim().equals(c, ignoreCase = true) }) null else c
    }

    /** [tags] with the voice-only tag added once, keeping the clip's other tags. */
    fun withTag(tags: String?): String {
        val list = tags?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() } ?: emptyList()
        return (list + TAG).distinct().joinToString(",")
    }
}
