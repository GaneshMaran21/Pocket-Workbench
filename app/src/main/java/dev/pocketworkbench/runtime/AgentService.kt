package dev.pocketworkbench.runtime

import android.app.*
import android.content.Intent
import android.os.IBinder
import dev.pocketworkbench.MainActivity
import dev.pocketworkbench.R
import dev.pocketworkbench.WorkbenchApp
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

class AgentService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var monitor: Job? = null
    override fun onCreate() {
        super.onCreate()
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("runtime", "Local coding runtime", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, AgentService::class.java).setAction("stop"), PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(this, "runtime").setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle("Pocket Workbench").setContentText("On-device coding runtime is active")
            .setContentIntent(open).addAction(Notification.Action.Builder(null, "Stop runtime", stop).build()).setOngoing(true).build()
        startForeground(1, notification)
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val repository = (application as WorkbenchApp).repository
        if (intent?.action == "stop") { repository.stopRuntime(); stopSelf() } else {
            repository.startRuntime()
            monitor?.cancel()
            monitor = scope.launch {
                repository.state.first { !it.connecting && !it.connected }
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }
    override fun onDestroy() { scope.cancel(); (application as WorkbenchApp).repository.stopRuntime(); super.onDestroy() }
    override fun onBind(intent: Intent?): IBinder? = null
}
