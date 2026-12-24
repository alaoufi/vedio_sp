package com.myvideolibrary.app.audio

/**
 * Loudness **normalization** planning: bring a clip to a consistent target
 * loudness, turning quiet clips up and loud clips down.
 *
 * This complements [BoostPlanner] (which always makes downloads louder than
 * the original): normalization has no forced minimum gain, so an already-loud
 * clip is attenuated instead of pushed into the limiter. Pure and
 * deterministic for unit tests; measurement comes from [LoudnessMeter] via
 * [AudioBooster.measure].
 */
object NormalizationPlanner {

    /** ≈ −14 LUFS: the common streaming target; speech/music sit comfortably. */
    const val DEFAULT_TARGET_DB = -14.0

    /** Never boost more than this, so near-silent noise is not pumped up. */
    const val MAX_BOOST_DB = 18.0

    /** Never attenuate more than this. */
    const val MAX_CUT_DB = 12.0

    /**
     * Gain in dB that moves [stats] to [targetDb], clamped to
     * [−MAX_CUT_DB, +MAX_BOOST_DB]. Silent material gets 0 dB.
     * Peaks pushed over the ceiling are handled by the look-ahead limiter in
     * the playback/export path, so no extra peak cap is applied here.
     */
    fun gainDb(
        stats: LoudnessStats,
        targetDb: Double = DEFAULT_TARGET_DB,
        maxBoostDb: Double = MAX_BOOST_DB,
        maxCutDb: Double = MAX_CUT_DB
    ): Double {
        if (stats.isSilent) return 0.0
        val wanted = targetDb - stats.gatedRmsDb
        return wanted.coerceIn(-maxCutDb, maxBoostDb)
            .coerceIn(ClipVolumeStore.MIN_GAIN_DB, ClipVolumeStore.MAX_GAIN_DB)
    }

    /** Builds the persistable per-clip setting for a measured clip. */
    fun settingFor(
        stats: LoudnessStats,
        targetDb: Double = DEFAULT_TARGET_DB
    ): ClipVolumeSetting = ClipVolumeSetting(
        mode = ClipVolumeMode.NORMALIZE,
        gainDb = gainDb(stats, targetDb),
        targetDb = targetDb,
        measuredPeakDb = stats.peakDb,
        measuredRmsDb = stats.gatedRmsDb
    )
}
