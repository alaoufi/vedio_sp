package com.myvideolibrary.app.ui.stats

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.myvideolibrary.app.data.local.dao.CategoryCount
import com.myvideolibrary.app.data.local.dao.SourceCount
import com.myvideolibrary.app.data.local.entity.VideoEntity
import com.myvideolibrary.app.data.repository.VideoRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/** Everything the statistics screen shows about the library. */
data class StatsUiState(
    val videoCount: Int = 0,
    val totalSize: Long = 0,
    val totalDuration: Long = 0,
    val totalPlays: Int = 0,
    val categoryCounts: List<CategoryCount> = emptyList(),
    val sourceCounts: List<SourceCount> = emptyList(),
    val mostPlayed: List<VideoEntity> = emptyList(),
    val recentlyPlayed: List<VideoEntity> = emptyList(),
    val todayAdded: Int = 0,
    val todayPlayed: Int = 0,
    val continueCount: Int = 0,
    val failedDownloads: Int = 0,
    val missingFiles: Int = 0,
    val duplicateGroups: Int = 0,
    val freeBytes: Long = 0,
    val totalBytes: Long = 0
)

@HiltViewModel
class StatsViewModel @Inject constructor(
    repository: VideoRepository,
    private val database: com.myvideolibrary.app.data.local.AppDatabase,
    @dagger.hilt.android.qualifiers.ApplicationContext
    private val context: android.content.Context
) : ViewModel() {

    private val extras = kotlinx.coroutines.flow.MutableStateFlow(StatsUiState())

    init {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            runCatching {
                val videos = database.videoDao().getAllOnce()
                val dayStart = java.util.Calendar.getInstance().apply {
                    set(java.util.Calendar.HOUR_OF_DAY, 0)
                    set(java.util.Calendar.MINUTE, 0)
                    set(java.util.Calendar.SECOND, 0)
                    set(java.util.Calendar.MILLISECOND, 0)
                }.timeInMillis
                val stat = android.os.StatFs(context.filesDir.absolutePath)
                extras.value = StatsUiState(
                    todayAdded = videos.count { it.createdDate >= dayStart },
                    todayPlayed = videos.count { (it.lastPlayedDate ?: 0) >= dayStart },
                    continueCount = videos.count {
                        it.mediaType != "image" && it.lastPlayedPosition > 3000 &&
                            (it.duration <= 0 || it.lastPlayedPosition < it.duration * 95 / 100)
                    },
                    failedDownloads = database.downloadDao()
                        .getByStatus("FAILED").size,
                    missingFiles = videos.count {
                        !it.isLinkOnly && it.localPath.isNotBlank() &&
                            !it.localPath.startsWith("content://") &&
                            !java.io.File(it.localPath).isFile
                    },
                    duplicateGroups = videos.mapNotNull { it.contentHash }
                        .groupingBy { it }.eachCount().values.count { it > 1 },
                    freeBytes = stat.availableBytes,
                    totalBytes = stat.totalBytes
                )
            }
        }
    }

    private val totals = combine(
        repository.observeCount(),
        repository.observeTotalSize(),
        repository.observeTotalDuration(),
        repository.observeTotalPlays()
    ) { count, size, duration, plays -> Totals(count, size, duration, plays) }

    private val lists = combine(
        repository.observeCategoryCounts(),
        repository.observeSourceCounts(),
        repository.observeMostPlayed(5),
        repository.observeRecentlyPlayed(5)
    ) { categories, sources, mostPlayed, recent -> Lists(categories, sources, mostPlayed, recent) }

    val state: StateFlow<StatsUiState> = combine(totals, lists, extras) { t, l, x ->
        StatsUiState(
            videoCount = t.count,
            totalSize = t.size,
            totalDuration = t.duration,
            totalPlays = t.plays,
            categoryCounts = l.categories,
            sourceCounts = l.sources,
            mostPlayed = l.mostPlayed,
            recentlyPlayed = l.recent,
            todayAdded = x.todayAdded, todayPlayed = x.todayPlayed,
            continueCount = x.continueCount, failedDownloads = x.failedDownloads,
            missingFiles = x.missingFiles, duplicateGroups = x.duplicateGroups,
            freeBytes = x.freeBytes, totalBytes = x.totalBytes
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), StatsUiState())

    private data class Totals(val count: Int, val size: Long, val duration: Long, val plays: Int)
    private data class Lists(
        val categories: List<CategoryCount>,
        val sources: List<SourceCount>,
        val mostPlayed: List<VideoEntity>,
        val recent: List<VideoEntity>
    )
}
