package dev.pocketworkbench.runtime

import android.app.*
import android.content.Intent
import android.os.IBinder
import android.os.PowerManager
import dev.pocketworkbench.MainActivity
import dev.pocketworkbench.R
import dev.pocketworkbench.WorkbenchApp
import dev.pocketworkbench.data.WorkbenchState
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

class AgentService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var monitor: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private val repository get() = (application as WorkbenchApp).repository

    override fun onCreate() {
        super.onCreate()
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("runtime", "Local coding runtime", NotificationManager.IMPORTANCE_LOW))
        wakeLock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PocketWorkbench:LocalTask").apply { setReferenceCounted(false) }
        startForeground(1, notification("Starting on-device engine", false))
    }

    private fun notification(detail: String, active: Boolean): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, AgentService::class.java).setAction("stop"), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, "runtime").setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle("Pocket Workbench").setContentText(detail).setOnlyAlertOnce(true)
            .setContentIntent(open).addAction(Notification.Action.Builder(null, "Stop runtime", stop).build())
            .setOngoing(true).setShowWhen(false).setCategory(Notification.CATEGORY_SERVICE)
            .setProgress(0, 0, active).build()
    }

    private data class ActivityNotice(val text: String, val busy: Boolean, val closed: Boolean)

    private fun notice(state: WorkbenchState): ActivityNotice {
        val tasks = state.projectTasks.count { it.active }
        val busy = state.activeChat != null || state.dependencyOperation != null || tasks > 0 || state.toolsChecking || state.connecting
        val detail = when {
            state.approvals.isNotEmpty() || state.questions.isNotEmpty() -> "Your input is needed in Pocket Workbench"
            state.connecting -> "Connecting local engine"
            state.activeChat != null -> "Codex is working on this phone"
            state.dependencyOperation != null -> "Installing project dependencies"
            tasks > 0 -> "$tasks local task(s) running"
            else -> "Ready for your next task"
        }
        return ActivityNotice(detail, busy, !state.connecting && !state.connected && !state.projectLoading)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "stop") {
            repository.rememberRuntimeEnabled(false)
            repository.stopRuntime()
            stopSelf()
        } else {
            monitor?.cancel()
            monitor = scope.launch {
                repository.state.first { it.loaded }
                repository.startRuntime()
                repository.state.map(::notice).distinctUntilChanged().collect { current ->
                    if (current.closed) {
                        stopSelf()
                        return@collect
                    }
                    if (current.busy) {
                        // Bound each acquisition. Idle engines never hold a wake lock.
                        if (wakeLock?.isHeld == false) wakeLock?.acquire(30 * 60 * 1000L)
                    } else if (wakeLock?.isHeld == true) wakeLock?.release()
                    getSystemService(NotificationManager::class.java).notify(1, notification(current.text, current.busy))
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        if (wakeLock?.isHeld == true) wakeLock?.release()
        repository.stopRuntime()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
