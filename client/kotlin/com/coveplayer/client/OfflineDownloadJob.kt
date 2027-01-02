package com.coveplayer.client

import android.annotation.TargetApi
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.net.Network
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import com.coveplayer.core.ServerError
import okhttp3.Call
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Response
import java.io.InterruptedIOException
import java.util.concurrent.Executors

@TargetApi(21)
internal class OfflineDownloadAttempt(private val network: Network?) {
    @Volatile var stopped = false
        private set
    private var call: Call? = null

    fun checkRunning() {
        if (stopped) throw InterruptedIOException("系统暂停下载")
    }

    fun bind(client: OkHttpClient): OkHttpClient = network?.let { route ->
        val dns = object : Dns {
            override fun lookup(hostname: String) = route.getAllByName(hostname).toList()
        }
        client.newBuilder().socketFactory(route.socketFactory).dns(dns).build()
    } ?: client

    fun execute(request: Call): Response {
        synchronized(this) {
            checkRunning()
            call = request
        }
        return request.execute()
    }

    @Synchronized fun stop() {
        stopped = true
        call?.cancel()
    }
}

@TargetApi(21)
class OfflineDownloadJob : JobService() {
    private val attempts = mutableMapOf<Int, OfflineDownloadAttempt>()
    private val main = Handler(Looper.getMainLooper())
    private val worker by lazy { Executors.newFixedThreadPool(if (reducedMemory()) 1 else 2) }

    override fun onCreate() {
        super.onCreate()
        val network = getSharedPreferences("network", Context.MODE_PRIVATE)
        TrustedCertificates.load(this)
        lanHttpEnabled = network.getBoolean("lanHttp", true)
        AppProxy.load(network)
    }

    override fun onStartJob(params: JobParameters): Boolean {
        val id = params.extras.getString("downloadId") ?: return false
        val attempt = OfflineDownloadAttempt(if (Build.VERSION.SDK_INT >= 28) params.network else null)
        attempts.put(params.jobId, attempt)?.stop()
        worker.execute {
            if (attempt.stopped) return@execute
            val retry = try {
                OfflineVideos(applicationContext).runScheduled(id, params.jobId, attempt)
            } catch (error: ServerError) {
                android.util.Log.w("OfflineDownload", "下载任务清单不可用", error)
                false
            } catch (error: RuntimeException) {
                android.util.Log.w("OfflineDownload", "下载任务读取失败", error)
                true
            }
            main.post {
                if (attempts[params.jobId] === attempt) {
                    attempts.remove(params.jobId)
                    jobFinished(params, retry)
                }
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        attempts.remove(params.jobId)?.stop()
        return true
    }

    override fun onDestroy() {
        attempts.values.forEach { it.stop() }
        attempts.clear()
        worker.shutdownNow()
        super.onDestroy()
    }

    companion object {
        private fun scheduler(context: Context) = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler

        fun ensure(context: Context, id: String, jobId: Int, unmetered: Boolean): Boolean = try {
            val jobs = scheduler(context)
            val existing = if (Build.VERSION.SDK_INT >= 24) jobs.getPendingJob(jobId)
                else jobs.allPendingJobs.firstOrNull { it.id == jobId }
            val networkType = if (unmetered) JobInfo.NETWORK_TYPE_UNMETERED else JobInfo.NETWORK_TYPE_ANY
            // API 21 的 PersistableBundle 不支持布尔值，直接比对任务实际网络约束。
            if (existing?.extras?.getString("downloadId") == id && existing.networkType == networkType) true else {
                val job = JobInfo.Builder(jobId, ComponentName(context, OfflineDownloadJob::class.java))
                    .setExtras(PersistableBundle().apply { putString("downloadId", id) })
                    .setRequiredNetworkType(networkType)
                    .setPersisted(true)
                    .setBackoffCriteria(30_000L, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                    .setMinimumLatency(15_000L)
                    .build()
                jobs.schedule(job) == JobScheduler.RESULT_SUCCESS
            }
        } catch (error: RuntimeException) {
            android.util.Log.w("OfflineDownload", "无法安排下载恢复", error)
            false
        }

        fun cancel(context: Context, jobId: Int) {
            try {
                scheduler(context).cancel(jobId)
            } catch (error: RuntimeException) {
                android.util.Log.w("OfflineDownload", "无法取消系统下载任务", error)
            }
        }
    }
}
