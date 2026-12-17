package app.viora.sync

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import app.viora.VioraGraph
import app.viora.data.resolveCurrentSemester
import app.viora.auth.LocalAccountManager
import app.viora.auth.SessionResolution
import app.viora.widget.NextClassWidgetProvider
import kotlinx.coroutines.CancellationException
import java.util.concurrent.TimeUnit

class VioraSyncWorker(
    context: Context,
    parameters: WorkerParameters,
) : CoroutineWorker(context, parameters) {
    private val isRecovery get() = VioraSyncScheduler.RECOVERY_WORK in tags

    override suspend fun doWork(): Result {
        val scheduler = VioraSyncScheduler(applicationContext)
        if (!scheduler.canSync()) return Result.success()
        val graph = VioraGraph(applicationContext)
        val profile = graph.syncDiagnostics.start(if (isRecovery) "recovery" else "background")
        val (result, outcome) = try {
            runSync(graph, scheduler)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            scheduler.applyRecovery(syncRecovery(SessionResolution.Ready, listOf(kotlin.Result.failure(failure)), isRecovery), isRecovery)
            Result.failure() to "sync failed"
        }
        graph.syncDiagnostics.finish(profile, outcome)
        return result
    }

    private suspend fun runSync(graph: VioraGraph, scheduler: VioraSyncScheduler): Pair<Result, String> {
        var semesterId = graph.settings.getString(VioraGraph.KEY_SEMESTER_ID, null)
        val firstDiscovery = semesterId == null
        var semesterName = graph.settings.getString(VioraGraph.KEY_SEMESTER_NAME, null)
        val refresh = graph.sessions.refreshResources {
            var timetablePrefetched = false
            val discovery = runCatching {
                val options = graph.gateway.semesters()
                val selection = resolveCurrentSemester(graph, options)
                if (selection.savedSemesterUnavailable) {
                    throw java.io.IOException("The saved semester is temporarily missing from VTOP")
                }
                val selected = options.firstOrNull { it.id == selection.selectedId }
                    ?: error("No semester is available on VTOP")
                timetablePrefetched = selection.timetablePrefetched
                if (selected.id != semesterId) {
                    graph.settings.edit().putString(VioraGraph.KEY_SEMESTER_ID, selected.id)
                        .putString(VioraGraph.KEY_SEMESTER_NAME, selected.name).commit()
                    semesterId = selected.id
                    semesterName = selected.name
                }
                Unit
            }
            val failure = discovery.exceptionOrNull()
            if (failure is CancellationException) throw failure
            if (failure != null) return@refreshResources listOf(discovery)
            val id = semesterId ?: return@refreshResources listOf(discovery)
            listOf(
                discovery,
                graph.exams.refresh(id),
                if (timetablePrefetched) kotlin.Result.success(Unit) else graph.timetable.refresh(id, semesterName ?: id),
                graph.attendance.refresh(id),
                graph.assignments.refresh(id),
                graph.results.refresh(id),
                graph.extras.refresh(id, graph.database.academicDao().courses(id).map { it.code to it.faculty }),
            )
        }
        scheduler.applyRecovery(syncRecovery(refresh.resolution, refresh.resources, isRecovery), isRecovery)
        return when (refresh.resolution) {
            SessionResolution.Ready -> {
                if (refresh.resources.firstOrNull()?.isFailure == true) return Result.failure() to "discovery failed"
                val id = semesterId ?: return Result.failure() to "semester unavailable"
                if (firstDiscovery) scheduler.schedule()
                graph.notifications.publishUpcoming(id)
                graph.reminders.schedule(id)
                NextClassWidgetProvider.updateAll(applicationContext)
                if (refresh.resources.all { it.isSuccess }) Result.success() to "success"
                else Result.failure() to "partial failure"
            }
            SessionResolution.SignInRequired -> Result.failure() to "credentials required"
            SessionResolution.VerificationRequired -> Result.failure() to "verification required"
            SessionResolution.RecoveryPending -> Result.failure() to "session unavailable"
            SessionResolution.Unavailable -> Result.failure() to "network unavailable"
        }
    }
}

class VioraSyncScheduler(private val context: Context) {
    private val settings = context.getSharedPreferences(VioraGraph.SETTINGS_NAME, Context.MODE_PRIVATE)

    internal fun pendingNotice(): String? {
        val pending = settings.getString(ACTION_KEY, null)
        return SyncRecovery.entries.firstOrNull { it.name == pending }?.signInNotice
    }

    internal fun canSync() = settings.getBoolean(VioraGraph.KEY_CONFIGURED, false) && pendingNotice() == null

    internal fun cancelRecovery() {
        WorkManager.getInstance(context).cancelUniqueWork(RECOVERY_WORK)
    }

    internal fun applyRecovery(action: SyncRecovery, isRecovery: Boolean = false) {
        if (!canSync()) return
        settings.edit().putString(ACTION_KEY, action.name).apply()
        if (isRecovery) return // A one-off must never cancel itself or enqueue a successor.
        if (action != SyncRecovery.RETRY) {
            cancelRecovery()
            return
        }
        val request = OneTimeWorkRequestBuilder<VioraSyncWorker>()
            .setInitialDelay(RECOVERY_DELAY_MINUTES, TimeUnit.MINUTES)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .addTag(LocalAccountManager.VIORA_SYNC_TAG)
            .addTag(RECOVERY_WORK)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(RECOVERY_WORK, ExistingWorkPolicy.KEEP, request)
    }

    fun schedule(hours: Long = context.getSharedPreferences(VioraGraph.SETTINGS_NAME, Context.MODE_PRIVATE).getInt("sync_hours", 6).toLong()) {
        val request = PeriodicWorkRequestBuilder<VioraSyncWorker>(hours.coerceIn(1, 24), TimeUnit.HOURS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .addTag(LocalAccountManager.VIORA_SYNC_TAG)
            .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            UNIQUE_WORK,
            ExistingPeriodicWorkPolicy.UPDATE,
            request,
        )
    }

    companion object {
        const val UNIQUE_WORK = "viora-periodic-academic-sync"
        internal const val RECOVERY_WORK = "viora-recover-academic-sync"
        internal const val ACTION_KEY = "sync_recovery_action"
    }
}
