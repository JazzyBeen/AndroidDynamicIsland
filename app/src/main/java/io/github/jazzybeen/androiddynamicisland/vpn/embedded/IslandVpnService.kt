package io.github.jazzybeen.androiddynamicisland.vpn.embedded

import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.net.*
import android.os.*
import android.util.Log
import io.github.jazzybeen.androiddynamicisland.R
import io.github.jazzybeen.androiddynamicisland.data.VpnProfileStore
import io.github.jazzybeen.androiddynamicisland.data.IslandSettings
import io.github.jazzybeen.androiddynamicisland.ui.MainActivity
import io.github.jazzybeen.androiddynamicisland.vpn.VpnAutoConnect
import io.github.jazzybeen.androiddynamicisland.vpn.VpnCoordinator
import io.nekohasekai.libbox.*
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.util.concurrent.Executors

data class TunnelStatus(val connected:Boolean=false,val busy:Boolean=false,val message:String="Готов к подключению")

/** Commands and status are serialized on main. Only the worker touches the native tunnel. */
class IslandVpnService : VpnService() {
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var engine: BoxService? = null
    private var platform: TunnelPlatform? = null
    private val attempt = TunnelAttempt()

    override fun onCreate() {
        super.onCreate()
        current = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) {
            stop(this)
            return START_NOT_STICKY
        }
        if (status.busy || status.connected || attempt.cancelled) return START_NOT_STICKY
        val alwaysOn = intent?.action == SERVICE_INTERFACE
        val background = intent?.getBooleanExtra(AUTOMATIC, false) == true
        val settings = IslandSettings(this)
        // The watchdog may have enqueued START just before the user tapped the cross.
        if ((intent?.action != START && !alwaysOn) ||
            (background && !(settings.autoConnect() && settings.embeddedVpn() && settings.vpnWanted()))) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        automatic = alwaysOn || background
        expectedStop = false
        val startedAt = SystemClock.elapsedRealtime()
        setStatus(TunnelStatus(busy = true, message = "Подключение…"))
        val notice = notification("Подключение…")
        if (Build.VERSION.SDK_INT >= 34) {
            try { startForeground(21, notice, ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED) }
            catch (_: RuntimeException) { startForeground(21, notice, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE) }
        } else startForeground(21, notice)
        worker.execute { connect(startedAt) }
        return START_NOT_STICKY
    }

    private fun connect(startedAt: Long) {
        var stage = "permission"
        try {
            attempt.ensureActive()
            check(prepare(this) == null)
            stage = "profile"
            val profile = checkNotNull(VpnProfileStore(this).read())
            attempt.ensureActive()
            stage = "core"
            val directory = File(noBackupFilesDir, "vpn-core").apply { mkdirs() }
            Libbox.setup(SetupOptions().apply {
                basePath = directory.absolutePath
                workingPath = directory.absolutePath
                tempPath = cacheDir.absolutePath
                fixAndroidStack = true
            })
            val adapter = TunnelPlatform(this)
            platform = adapter
            val box = Libbox.newService(TunnelConfig.runtime(profile), adapter)
            engine = box
            attempt.ensureActive()
            box.start()
            attempt.ensureActive()
            Log.i(TAG, "Core started in ${SystemClock.elapsedRealtime() - startedAt} ms")
            stage = "network"
            val latency = checkNotNull(probeTunnel())
            main.post {
                if (current !== this || attempt.cancelled) return@post
                IslandSettings(this).apply { responseTime(latency); vpnWanted(true) }
                VpnAutoConnect.connected()
                setStatus(TunnelStatus(true, false, "Подключено"))
                Log.i(TAG, "VPN ready in ${SystemClock.elapsedRealtime() - startedAt} ms; probe=$latency ms")
                getSystemService(NotificationManager::class.java).notify(21, notification("VPN подключён"))
            }
        } catch (error: Exception) {
            if (!attempt.cancelled) {
                closeTunnel()
                val message = when {
                    stage == "permission" -> "Разреши VPN в приложении"
                    stage == "profile" -> "Проверь профиль VPN"
                    !VpnAutoConnect.online(this) -> "Нет интернета"
                    stage == "network" -> "Сервер не отвечает"
                    else -> "Не удалось запустить VPN"
                }
                main.post {
                    if (current !== this || attempt.cancelled) return@post
                    Log.i(TAG, "Startup failed; phase=$stage; category=${error.javaClass.simpleName}")
                    // Retry after a lost connection, never loop after a failed manual start.
                    if (!automatic || stage == "permission" || stage == "profile") IslandSettings(this).vpnWanted(false)
                    setStatus(TunnelStatus(message = message))
                    stopSelf()
                }
            }
        } finally {
            // Some Android HTTP implementations wait for DNS in disconnect(). The native worker
            // must remain free to tear down the tunnel as soon as the user requests it.
            attempt.closeProbesAsync()
        }
    }

    @Suppress("DEPRECATION")
    private fun probeTunnel(): Int? {
        val manager = getSystemService(ConnectivityManager::class.java)
        val deadline = SystemClock.elapsedRealtime() + PROBE_BUDGET_MS
        val publishDeadline = SystemClock.elapsedRealtime() + 1500
        do {
            attempt.ensureActive()
            val network = manager.allNetworks.firstOrNull { candidate ->
                val caps = manager.getNetworkCapabilities(candidate)
                caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                    caps.ownerUid == android.os.Process.myUid()
            }
            if (network != null) {
                val probes: List<() -> Int?> = PROBE_ENDPOINTS.map { endpoint -> { probe(network, endpoint) } }
                return firstResultWithin(probes, deadline - SystemClock.elapsedRealtime()) { attempt.cancelled }
            }
            Thread.sleep(30)
        } while (SystemClock.elapsedRealtime() < publishDeadline)
        Log.i(TAG, "VPN network was not published")
        return null
    }

    private fun probe(network: Network, endpoint: String): Int? {
        val began = SystemClock.elapsedRealtime()
        return try {
            attempt.probeWhenReady {
                val connection = network.openConnection(URI(endpoint).toURL()) as HttpURLConnection
                attempt.useConnection(connection) {
                    connection.connectTimeout = PROBE_BUDGET_MS
                    connection.readTimeout = PROBE_BUDGET_MS
                    connection.instanceFollowRedirects = false
                    connection.useCaches = false
                    if (connection.responseCode == 204) (SystemClock.elapsedRealtime() - began).toInt().coerceAtLeast(1)
                    else null
                }
            }
        } catch (error: Exception) {
            if (!attempt.cancelled && !Thread.currentThread().isInterrupted) {
                val errno = generateSequence<Throwable>(error) { it.cause }
                    .filterIsInstance<android.system.ErrnoException>().firstOrNull()?.errno
                Log.i(TAG, "Connectivity probe failed; category=${error.javaClass.simpleName}; errno=$errno")
            }
            null
        }
    }

    private fun requestStop(user: Boolean) {
        if (attempt.cancelled) return
        val began = SystemClock.elapsedRealtime()
        val connecting = status.busy
        attempt.cancel()
        expectedStop = user
        automatic = false
        setStatus(TunnelStatus(busy = true, message = "Отключение…"))
        worker.execute {
            closeTunnel()
            main.post {
                if (current !== this) return@post
                setStatus(TunnelStatus(message = if (user) "Отключено" else "VPN отключён системой"))
                Log.i(TAG, "VPN stopped in ${SystemClock.elapsedRealtime() - began} ms; duringStartup=$connecting; user=$user")
                stopSelf()
            }
        }
    }

    override fun onRevoke() {
        main.post {
            if (current === this) {
                IslandSettings(this).vpnWanted(false)
                requestStop(false)
            }
        }
    }

    override fun onDestroy() {
        attempt.cancel()
        if (current === this) {
            current = null
            if (status.connected || status.busy) setStatus(TunnelStatus(message = "Отключено"))
        }
        worker.execute { closeTunnel() }
        worker.shutdown()
        super.onDestroy()
    }
    private fun notification(text:String):android.app.Notification{
        val manager=getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("island_vpn","VPN-подключение",NotificationManager.IMPORTANCE_LOW).apply{setSound(null,null);setShowBadge(false)})
        val open=PendingIntent.getActivity(this,21,Intent(this,MainActivity::class.java),PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val stop=PendingIntent.getService(this,22,Intent(this,IslandVpnService::class.java).setAction(STOP),PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return android.app.Notification.Builder(this,"island_vpn").setSmallIcon(R.drawable.ic_island).setContentTitle("Dynamic Island VPN").setContentText(text).setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true).addAction(android.app.Notification.Action.Builder(null,"Отключить",stop).build()).build()
    }
    private fun closeTunnel(){val active=engine;engine=null;runCatching{active?.close()};platform?.close();platform=null}
    private fun setStatus(value:TunnelStatus){status=value;VpnCoordinator.get(this).embeddedChanged(value)}
    companion object{
        private const val TAG = "IslandVpn"
        private const val PROBE_BUDGET_MS = 6_500
        private var current: IslandVpnService? = null
        private val PROBE_ENDPOINTS = listOf("https://cp.cloudflare.com/generate_204", "https://www.gstatic.com/generate_204")
        private const val START="island.vpn.START"
        private const val STOP="island.vpn.STOP"
        private const val AUTOMATIC="island.vpn.AUTOMATIC"
        @Volatile var status=TunnelStatus();private set
        @Volatile var expectedStop=false;private set
        /** The current attempt was not requested by a tap, so progress and failures stay off the island. */
        @Volatile var automatic=false;private set
        fun start(context:Context,automatic:Boolean=false){context.startForegroundService(Intent(context,IslandVpnService::class.java).setAction(START).putExtra(AUTOMATIC,automatic))}
        fun stop(context: Context) {
            // Clear intent even between retries, when Android has already destroyed the service.
            IslandSettings(context).apply { vpnWanted(false); expectedConnected(false) }
            current?.requestStop(true)
        }
    }
}
