package com.myvideolibrary.app.ui.stats

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import com.myvideolibrary.app.data.health.HealthStatus
import com.myvideolibrary.app.data.health.LibraryHealth
import com.myvideolibrary.app.data.health.LibraryHealthReport

/**
 * Programmatic "صحة المكتبة" card for the statistics screen: matching
 * counts, missing files, duplicates, backup age and vessel sizes.
 *
 * No layout XML or string resources needed; drop the returned view into any
 * container and call [bind] whenever a fresh report is collected. Text
 * colours inherit the theme (only the status dot is coloured), so it works
 * in light and dark mode.
 */
object LibraryHealthCard {

    fun create(context: Context): LinearLayout {
        val pad = dp(context, 16)
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
    }

    fun bind(card: LinearLayout, report: LibraryHealthReport) {
        val context = card.context
        card.removeAllViews()

        card.addView(TextView(context).apply {
            text = "صحة المكتبة  ${dot(report.overall)}"
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
        })
        card.addView(TextView(context).apply {
            val filtered = report.filteredVideos
            text = if (filtered != null && filtered != report.totalVideos) {
                "الكل ${report.totalVideos} مقطعًا، المعروض حاليًا $filtered"
            } else {
                "الكل ${report.totalVideos} مقطعًا"
            }
            alpha = 0.75f
            setPadding(0, dp(context, 4), 0, dp(context, 8))
        })

        for (check in report.checks) {
            card.addView(row(context, check.status, check.titleAr, check.detailAr))
        }

        if (report.vessels.isNotEmpty()) {
            card.addView(TextView(context).apply {
                text = "إجمالي الأوعية: ${LibraryHealth.formatBytesAr(report.totalVesselBytes)}"
                setPadding(0, dp(context, 8), 0, 0)
                alpha = 0.75f
            })
        }
    }

    private fun row(
        context: Context,
        status: HealthStatus,
        title: String,
        detail: String
    ): View {
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(context, 6), 0, dp(context, 6))
        }
        container.addView(TextView(context).apply {
            text = dot(status)
            setTextColor(color(status))
            setPadding(0, 0, dp(context, 8), 0)
        })
        container.addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
            )
            addView(TextView(context).apply {
                text = title
                typeface = Typeface.DEFAULT_BOLD
            })
            addView(TextView(context).apply {
                text = detail
                alpha = 0.8f
            })
        })
        return container
    }

    private fun dot(status: HealthStatus): String = when (status) {
        HealthStatus.OK -> "● سليم"
        HealthStatus.WARN -> "● تنبيه"
        HealthStatus.FAIL -> "● مشكلة"
    }

    private fun color(status: HealthStatus): Int = when (status) {
        HealthStatus.OK -> Color.rgb(46, 125, 50)
        HealthStatus.WARN -> Color.rgb(239, 140, 0)
        HealthStatus.FAIL -> Color.rgb(198, 40, 40)
    }

    private fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()
}
