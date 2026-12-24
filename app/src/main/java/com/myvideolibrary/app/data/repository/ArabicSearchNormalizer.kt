package com.myvideolibrary.app.data.repository

/**
 * Arabic-tolerant text normalisation shared by the Kotlin side (the search
 * term / filter arguments) and the SQL side (the stored columns), so a search
 * for "احمد" finds "أَحْمَد" and "المدرسه" finds "المدرسة".
 *
 * Both sides are generated from the SAME tables below ([REMOVED_CODES],
 * [REPLACEMENTS], whitespace and digit rules): [normalize] applies them in
 * Kotlin, [sqlNormalizedExpression] emits an equivalent nested REPLACE(...)
 * chain for SQLite. If you add a rule, add it to the tables only — never to
 * one side alone, or counts and lists will silently disagree.
 *
 * Rules (kept deliberately small — see the parser-stack note in
 * [sqlNormalizedExpression]):
 *  - Hamza forms أ إ آ -> ا, ؤ -> و, ئ -> ي, ة -> ه, ى -> ي.
 *  - Main diacritics (fatha/damma/kasra/shadda/sukun) and tatweel (ـ)
 *    removed. Tanwin and Qur'anic marks are NOT removed; they usually sit
 *    at a word end, so a plain search term still substring-matches.
 *  - Tab/newline/NBSP and space runs -> one space, trimmed at both ends.
 *  - Digits are not folded (١٢ stays ١٢).
 *  - ASCII A-Z lower-cased. Non-ASCII Latin letters are deliberately NOT
 *    folded: SQLite LOWER() is ASCII-only, so folding them in Kotlin alone
 *    would make the two sides disagree.
 */
object ArabicSearchNormalizer {

    /** Code points deleted outright: tatweel + main tashkeel marks. */
    private val REMOVED_CODES: List<Int> = buildList {
        add(0x0640) // tatweel ـ
        addAll(0x064E..0x0652) // fatha, damma, kasra, shadda, sukun
    }

    /** Code point -> replacement code point. */
    private val REPLACEMENTS: Map<Int, Int> = mapOf(
        0x0622 to 0x0627, // آ -> ا
        0x0623 to 0x0627, // أ -> ا
        0x0625 to 0x0627, // إ -> ا
        0x0624 to 0x0648, // ؤ -> و
        0x0626 to 0x064A, // ئ -> ي
        0x0629 to 0x0647, // ة -> ه
        0x0649 to 0x064A, // ى -> ي
    )

    /** Whitespace code points folded to a plain space before collapsing. */
    private val WHITESPACE_CODES: List<Int> =
        listOf(0x0009, 0x000A, 0x00A0) // tab, newline, NBSP

    private val removedSet: Set<Int> = REMOVED_CODES.toSet()
    private val whitespaceSet: Set<Int> = WHITESPACE_CODES.toSet()

    /** Normalises [input] for comparison; null and blank become "". */
    fun normalize(input: String?): String {
        if (input.isNullOrEmpty()) return ""
        val out = StringBuilder(input.length)
        var pendingSpace = false
        for (ch in input) {
            val code = ch.code
            when {
                code in removedSet -> Unit
                code in whitespaceSet || ch == ' ' -> {
                    if (out.isNotEmpty()) pendingSpace = true
                }
                else -> {
                    if (pendingSpace) {
                        out.append(' ')
                        pendingSpace = false
                    }
                    out.append(normalizeChar(ch))
                }
            }
        }
        return out.toString()
    }

    private fun normalizeChar(ch: Char): Char {
        val code = ch.code
        REPLACEMENTS[code]?.let { return it.toChar() }
        if (ch in 'A'..'Z') return ch.lowercaseChar()
        return ch
    }

    /**
     * Escapes a literal string for use inside a LIKE pattern with
     * `ESCAPE '\'`, so a user-typed `%`, `_` or `\` matches itself instead
     * of acting as a wildcard.
     */
    fun escapeLike(literal: String): String {
        val out = StringBuilder(literal.length + 4)
        for (ch in literal) {
            if (ch == '\\' || ch == '%' || ch == '_') out.append('\\')
            out.append(ch)
        }
        return out.toString()
    }

    /**
     * `%term%` LIKE pattern for a raw user search term, normalised and
     * escaped. Returns null when nothing searchable remains (e.g. the term
     * was only diacritics), meaning "no search filter".
     */
    fun containsPattern(rawTerm: String?): String? {
        val normalized = normalize(rawTerm)
        if (normalized.isEmpty()) return null
        return "%" + escapeLike(normalized) + "%"
    }

    /**
     * SQL expression equivalent to [normalize] for a stored column/expression,
     * e.g. `sqlNormalizedExpression("title")`. NULL becomes ''.
     *
     * The chain is 18 nested REPLACE calls. That depth is a hard limit, not
     * a style choice: SQLite's parser stack overflows ("parser stack
     * overflow") around 23 nested REPLACE in a full filter query, verified
     * against desktop SQLite. Do not add rules here without re-testing the
     * full combined query (search x3 columns + category + tags) on device.
     * A stored normalised column (schema migration) is the future way to
     * widen the rules; deliberately not done here so this module needs no
     * migration.
     */
    fun sqlNormalizedExpression(columnExpr: String): String {
        var expr = "COALESCE($columnExpr, '')"
        for ((from, to) in REPLACEMENTS) {
            expr = "REPLACE($expr, CHAR($from), CHAR($to))"
        }
        for (code in REMOVED_CODES) {
            expr = "REPLACE($expr, CHAR($code), '')"
        }
        for (code in WHITESPACE_CODES) {
            expr = "REPLACE($expr, CHAR($code), ' ')"
        }
        // Collapse space runs: each pass at least halves the longest run.
        repeat(2) { expr = "REPLACE($expr, '  ', ' ')" }
        return "TRIM(LOWER($expr))"
    }
}
