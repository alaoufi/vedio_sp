package com.myvideolibrary.app.ui.stats

import android.app.AlertDialog
import android.content.Context
import android.widget.ScrollView
import android.widget.TextView
import com.myvideolibrary.app.data.health.BackupConfirmation
import com.myvideolibrary.app.data.health.BackupRestorer
import com.myvideolibrary.app.data.health.LibraryLiveTestRunner
import com.myvideolibrary.app.data.health.LibraryTestStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * In-app entry point for the two-phase library live test (see
 * [LibraryLiveTestRunner]). Wire it to a settings/statistics button.
 *
 * Phase 1 needs only an isolated store factory (in-memory database).
 * Phase 2 additionally needs a confirmed backup + a replace-style restorer;
 * when either is unavailable the live button explains that instead of
 * running — it never falls back to an append-style restore.
 */
object LibraryLiveTestDialog {

    fun show(
        context: Context,
        scope: CoroutineScope,
        isolatedStoreFactory: suspend () -> LibraryTestStore,
        liveStore: LibraryTestStore,
        confirmedBackupProvider: suspend () -> BackupConfirmation?,
        restorer: BackupRestorer?,
        runner: LibraryLiveTestRunner = LibraryLiveTestRunner()
    ) {
        val runId = System.currentTimeMillis().toString()
        AlertDialog.Builder(context)
            .setTitle("اختبار حي للفلاتر والبحث")
            .setMessage(
                "المرحلة المعزولة تجرب بيانات اختبار في قاعدة مؤقتة ولا تمس مكتبتك.\n" +
                    "المرحلة الحية تجرب على مكتبتك بعد نسخة مؤكدة، ثم تحذف بيانات " +
                    "الاختبار وتستورد النسخة وتقارن الأعداد. لا تعدّل المكتبة أثناءها."
            )
            .setPositiveButton("المرحلة المعزولة") { _, _ ->
                runAndShow(context, scope, "جارٍ تشغيل المرحلة المعزولة…") {
                    runner.runIsolated(isolatedStoreFactory(), runId).summaryAr()
                }
            }
            .setNeutralButton("المرحلة الحية") { _, _ ->
                confirmLive(context) {
                    runAndShow(context, scope, "جارٍ تشغيل المرحلة الحية…") {
                        val confirmation = confirmedBackupProvider()
                        when {
                            confirmation == null ->
                                "لا توجد نسخة احتياطية مؤكدة الاستعادة. " +
                                    "خذ نسخة وتحقق من استعادتها في بيئة معزولة أولًا."
                            restorer == null ->
                                "لا توجد استعادة استبدالية متاحة، والاستعادة الإضافية " +
                                    "ستضاعف المكتبة. أُوقف الاختبار الحي."
                            else -> runner.runLive(
                                store = liveStore,
                                runId = runId,
                                confirmation = confirmation,
                                restorer = restorer,
                                userConfirmed = true
                            ).summaryAr()
                        }
                    }
                }
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun confirmLive(context: Context, onConfirm: () -> Unit) {
        AlertDialog.Builder(context)
            .setTitle("تأكيد المرحلة الحية")
            .setMessage(
                "ستُضاف بيانات اختبار مؤقتة إلى مكتبتك ثم تُحذف، وبعدها تُستورد " +
                    "النسخة الاحتياطية المؤكدة وتُقارن الأعداد بما قبل الاختبار. " +
                    "لا تعدّل المكتبة حتى ينتهي. متابعة؟"
            )
            .setPositiveButton("نعم، ابدأ") { _, _ -> onConfirm() }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun runAndShow(
        context: Context,
        scope: CoroutineScope,
        progressText: String,
        block: suspend () -> String
    ) {
        val textView = TextView(context).apply {
            text = progressText
            setPadding(48, 32, 48, 32)
            setTextIsSelectable(true)
        }
        val dialog = AlertDialog.Builder(context)
            .setTitle("نتيجة الاختبار الحي")
            .setView(ScrollView(context).apply { addView(textView) })
            .setPositiveButton("إغلاق", null)
            .show()
        scope.launch {
            val result = runCatching { withContext(Dispatchers.IO) { block() } }
                .getOrElse { "فشل التشغيل: ${it.message}" }
            if (dialog.isShowing) textView.text = result
        }
    }
}
