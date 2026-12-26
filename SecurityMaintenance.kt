package app.family.igguard

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log

/** Android may defer background work; archive readers must enforce expiry independently. */
object ArchiveMaintenance {
    private const val JOB_ID=0x49474752
    /** Second schedule of the same job class, for a child phone: heartbeat and relay poll that need neither Notification access nor Accessibility. */
    const val HEARTBEAT_ID=JOB_ID+1
    const val PARENT_POLL_ID=JOB_ID+2

    /** shortcut: the poll only starts the relay connection and the job ends, so a parent change may wait for the next 15-minute run; upgrade if that proves too slow. */
    fun backgroundTick(ctx:Context) {
        if(!GuardEngine.isChildMode(ctx))return
        GuardEngine.finishPendingStop(ctx)
        GuardEngine.refreshMonitoringDisclosure(ctx)   // a restart or a swipe removes it
        GuardEngine.checkPasswordLockoutRemainingSec(ctx)
        GuardEngine.reportNoticePause(ctx)
        GuardEngine.checkAndSendChildHeartbeatIfDue(ctx)
        GuardEngine.retryPendingAlerts(ctx)
        GuardEngine.pollChannelOnce(ctx,since="all")
    }

    fun scheduleParentPoll(ctx:Context) {
        val app=ctx.applicationContext
        // Without a network condition Android may block the connection of a job of an app that is rarely opened.
        val poll=JobInfo.Builder(PARENT_POLL_ID,ComponentName(app,ArchiveMaintenanceJob::class.java)).setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setPeriodic(15*60_000L).setPersisted(true).build()
        if(app.getSystemService(JobScheduler::class.java)?.schedule(poll)!=JobScheduler.RESULT_SUCCESS)Log.w("IGGuard","Android refused parent relay poll scheduling")
    }

    fun schedule(ctx:Context) {
        val app=ctx.applicationContext
        val scheduler=app.getSystemService(JobScheduler::class.java) ?: return
        if(!GuardEngine.isParentMode(app))scheduler.cancel(PARENT_POLL_ID)
        else {   // also while the service runs: only the job survives a restart
            @Suppress("DEPRECATION") val network=scheduler.getPendingJob(PARENT_POLL_ID)?.networkType ?: JobInfo.NETWORK_TYPE_NONE
            if(network==JobInfo.NETWORK_TYPE_NONE)scheduleParentPoll(app)   // none yet, or one of an earlier version
        }
        if(!GuardEngine.isChildMode(app))scheduler.cancel(HEARTBEAT_ID)
        else if(scheduler.getPendingJob(HEARTBEAT_ID)==null) {
            val tick=JobInfo.Builder(HEARTBEAT_ID,ComponentName(app,ArchiveMaintenanceJob::class.java))
                .setPeriodic(15*60_000L).setPersisted(true).build()   // 15 minutes is the shortest period Android allows
            if(scheduler.schedule(tick)!=JobScheduler.RESULT_SUCCESS)Log.w("IGGuard","Android refused heartbeat scheduling")
        }
        // Frequent component/UI refreshes must not postpone an already scheduled cleanup.
        if(scheduler.getPendingJob(JOB_ID)!=null)return
        val job=JobInfo.Builder(JOB_ID,ComponentName(app,ArchiveMaintenanceJob::class.java))
            .setPeriodic(86_400_000L).setPersisted(true).build()
        if(scheduler.schedule(job)!=JobScheduler.RESULT_SUCCESS)
            Log.w("IGGuard","Android refused archive maintenance scheduling")
    }

    /**
     * The daily clean-up. A date that ran ahead of the time the phone was really on since the last one would let records expire that
     * are only hours old, so that run is left out; the next one measures from here.
     */
    internal fun dailyPrune(ctx:Context,now:Long=System.currentTimeMillis()) {
        val prefs=LocalVault.preferences(ctx);val monotonic=GuardEngine.monotonicClock();val boot=GuardEngine.bootMarker(ctx)
        val sameBoot=prefs.getString("prune_boot",null)==boot
        val jumped=sameBoot && now-prefs.getLong("prune_wall",now)-(monotonic-prefs.getLong("prune_rt",monotonic))>60*60_000L
        prefs.edit().putLong("prune_wall",now).putLong("prune_rt",monotonic).putString("prune_boot",boot).commit()
        if(jumped)RiskLocal.maintain(ctx) else pruneAll(ctx,now)
    }
    fun pruneAll(ctx:Context,now:Long=System.currentTimeMillis()):Int {
        if(Thread.currentThread().isInterrupted)throw InterruptedException()
        // FamilyEvidence requires the archive keys on open; failures propagate without resetting them.
        val pruned = FamilyEvidence(ctx).use { archive ->
            val signedOnly=GuardEngine.isParentMode(ctx) && GuardEngine.familyQrOnly(ctx)
            val child=GuardEngine.isChildMode(ctx)
            if(!GuardEngine.isParentMode(ctx))archive.forgetOtherCaptures(if(child)GuardEngine.getChannelTopic(ctx) else "")
            val scopes=archive.readableDatabase.rawQuery(
                "SELECT scope FROM evidence UNION SELECT scope FROM outbox UNION SELECT scope FROM fragments UNION SELECT scope FROM capture_windows UNION SELECT scope FROM risk_store UNION SELECT scope FROM risk_threads UNION SELECT scope FROM risk_results UNION SELECT scope FROM risk_unknown UNION SELECT scope FROM risk_authors UNION SELECT scope FROM risk_partial UNION SELECT scope FROM risk_scores UNION SELECT scope FROM risk_state UNION SELECT scope FROM risk_replay UNION SELECT scope FROM risk_tombstones UNION SELECT scope FROM risk_deleted UNION SELECT scope FROM sent_log UNION SELECT scope FROM capture_seen"+
                    (if(signedOnly)" UNION SELECT scope FROM seen" else ""),null
            ).use { cursor -> buildList {while(cursor.moveToNext())add(cursor.getString(0))} }
            scopes.sumOf { scope ->
                if(Thread.currentThread().isInterrupted)throw InterruptedException()
                if(child)archive.pruneChild(scope,now) else archive.pruneExpired(scope,now,signedOnly)
            }
        }
        // The scoring store exists only while scores-only mode is accepted and on; anything else is wiped here.
        RiskLocal.maintain(ctx)
        return pruned
    }
}

class ArchiveMaintenanceJob : JobService() {
    private val workers=HashMap<Int,Thread>()
    private val completion=Handler(Looper.getMainLooper())

    override fun onStartJob(params:JobParameters):Boolean {
        Lang.load(this)
        val worker=Thread({
            val retry=try {
                if(params.jobId==ArchiveMaintenance.HEARTBEAT_ID)ArchiveMaintenance.backgroundTick(applicationContext)
                else if(params.jobId==ArchiveMaintenance.PARENT_POLL_ID)ParentAlertService.pollRelayAndWait(applicationContext)
                else { GuardEngine.retireLeftoverRendezvous(applicationContext); GuardEngine.retireReplacedRooms(applicationContext); ArchiveMaintenance.dailyPrune(applicationContext); RiskLocal.remindImportIfDue(applicationContext) }
                false
            } catch(_:Exception){true}
            val current=Thread.currentThread()
            completion.post {
                val mine=synchronized(workers){(workers[params.jobId]===current).also{if(it)workers.remove(params.jobId)}}
                if(mine)jobFinished(params,retry)
            }
        },"Archive maintenance")
        synchronized(workers){workers[params.jobId]=worker}
        worker.start()
        return true
    }

    override fun onStopJob(params:JobParameters):Boolean {
        synchronized(workers){workers.remove(params.jobId)}?.interrupt()
        return true
    }

    override fun onDestroy() {
        synchronized(workers){workers.values.toList().also{workers.clear()}}.forEach{it.interrupt()}
        super.onDestroy()
    }
}
