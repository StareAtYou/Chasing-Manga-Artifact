package com.chasingmanga.android

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Android schedules background checks according to network and battery availability. */
class UpdateCheckService : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var check: Job? = null

    override fun onStartJob(parameters: JobParameters): Boolean {
        check =
            scope.launch {
                var retry = false
                try {
                    val repository = MangaRepository.get(applicationContext)
                    repository.awaitReady()
                    repository.checkUpdates()
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    retry = true
                } finally {
                    jobFinished(parameters, retry)
                }
            }
        return true
    }

    override fun onStopJob(parameters: JobParameters): Boolean {
        check?.cancel()
        return true
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val JOB_ID = 0x434D01

        fun schedule(context: Context) {
            val scheduler = context.getSystemService(JobScheduler::class.java)
            if (scheduler.getPendingJob(JOB_ID) != null) return
            scheduler.schedule(
                JobInfo.Builder(JOB_ID, ComponentName(context, UpdateCheckService::class.java))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setPeriodic(30 * 60 * 1000L)
                    .setPersisted(true)
                    .build()
            )
        }
    }
}
