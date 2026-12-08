package io.github.jazzybeen.androiddynamicisland.vpn.embedded

import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.net.*
import android.os.*
import io.github.jazzybeen.androiddynamicisland.R
import io.github.jazzybeen.androiddynamicisland.data.VpnProfileStore
import io.github.jazzybeen.androiddynamicisland.data.VpnLocation
import io.github.jazzybeen.androiddynamicisland.data.IslandSettings
import io.github.jazzybeen.androiddynamicisland.ui.MainActivity
import io.github.jazzybeen.androiddynamicisland.vpn.VpnAutoConnect
import io.github.jazzybeen.androiddynamicisland.vpn.VpnCoordinator
import io.nekohasekai.libbox.*
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.util.concurrent.Executors

data class TunnelStatus(val connected:Boolean=false,val busy:Boolean=false,val message:String="Готов к подключению")

/** Owns the tunnel, not another VPN app. All native lifecycle work is serialized away from the UI. */
class IslandVpnService:VpnService(){
    private val worker=Executors.newSingleThreadExecutor()
    private var engine:BoxService?=null
    private var platform:TunnelPlatform?=null
    @Volatile private var stopping=false
    override fun onStartCommand(intent:Intent?,flags:Int,startId:Int):Int{
        // STOP only ever comes from the user (island, tile, notification), so it also cancels auto-connect.
        if(intent?.action==STOP){expectedStop=true;automatic=false;IslandSettings(this).apply{expectedConnected(false);vpnWanted(false)};stopping=true;setStatus(TunnelStatus(busy=true,message="Отключение…"));worker.execute{closeTunnel();setStatus(TunnelStatus(message="Отключено"));stopSelf()};return START_NOT_STICKY}
        // Android's own always-on VPN starts the service with the plain VpnService action.
        val alwaysOn=intent?.action==SERVICE_INTERFACE
        if(intent?.action!=START&&!alwaysOn){stopSelf();return START_NOT_STICKY}
        if(engine!=null||status.busy)return START_NOT_STICKY
        automatic=alwaysOn||intent?.getBooleanExtra(AUTOMATIC,false)==true
        val startedAt=SystemClock.elapsedRealtime()
        IslandSettings(this).vpnWanted(true)
        stopping=false;expectedStop=false;setStatus(TunnelStatus(busy=true,message="Подключение…"))
        val notice=notification("Подключение…")
        if(Build.VERSION.SDK_INT>=34){
            try{startForeground(21,notice,ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED)}
            catch(_:RuntimeException){startForeground(21,notice,ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)}
        }else startForeground(21,notice)
        worker.execute{
            var stage="профиль"
            try{
                // Without consent there is nothing to retry until the user grants it in the app.
                if(prepare(this)!=null){IslandSettings(this).vpnWanted(false);error("VPN permission required")}
                val store = VpnProfileStore(this)
                val profile = store.read() ?: error("No profile")
                val settings = IslandSettings(this)
                VpnLocation.remember(this, profile)
                settings.responseTime(-1)
                if(stopping)return@execute
                stage="запуск ядра"
                val directory=File(noBackupFilesDir,"vpn-core").apply{mkdirs()}
                Libbox.setup(SetupOptions().apply{basePath=directory.absolutePath;workingPath=directory.absolutePath;tempPath=cacheDir.absolutePath;fixAndroidStack=true})

                fun connect(candidate: JSONObject): Int {
                    check(!stopping)
                    stage = "запуск ядра"
                    val coreStartedAt = SystemClock.elapsedRealtime()
                    val adapter = TunnelPlatform(this@IslandVpnService)
                    platform = adapter
                    val box = Libbox.newService(TunnelConfig.runtime(candidate), adapter)
                    engine = box
                    box.start()
                    check(!stopping)
                    android.util.Log.i(TAG, "Core started in ${SystemClock.elapsedRealtime() - coreStartedAt} ms")
                    stage = "проверка сети"
                    setStatus(TunnelStatus(busy = true, message = "Проверка подключения…"))
                    return checkNotNull(probeTunnel()) { "Tunnel connectivity check failed" }
                }

                val (latency, updated) = connectSavedProfile(profile, ::connect) { error ->
                    closeTunnel()
                    if (stopping) null else {
                        android.util.Log.i(TAG, "Saved profile failed; phase=$stage; category=${error.javaClass.simpleName}")
                        refreshProfile(profile)
                    }
                }
                if (stopping) return@execute
                if (updated != null) {
                    try {
                        store.write(updated)
                    } catch (saveError: Exception) {
                        android.util.Log.i(TAG, "Could not save refreshed profile; category=${saveError.javaClass.simpleName}")
                    }
                    VpnLocation.remember(this, updated)
                }
                if (stopping) return@execute
                settings.responseTime(latency)
                VpnAutoConnect.connected()
                setStatus(TunnelStatus(true, false, "Подключено"))
                android.util.Log.i(TAG, "VPN ready in ${SystemClock.elapsedRealtime() - startedAt} ms; probe=$latency ms; refreshed=${updated != null}")
                getSystemService(NotificationManager::class.java).notify(21,notification("VPN подключён"))
            }catch(error:Exception){
                closeTunnel()
                android.util.Log.i(TAG,"Startup failed; phase=$stage; category=${error.javaClass.simpleName}")
                if(!stopping){setStatus(TunnelStatus(message=if(stage=="проверка сети")"Не удалось проверить интернет через VPN"else"Не удалось запустить VPN. Проверь профиль"));stopSelf()}
            }
        }
        return START_NOT_STICKY
    }
    private fun refreshProfile(profile: JSONObject): JSONObject? {
        val provider = profile.optJSONObject("provider") ?: return null
        if (stopping || !VpnAutoConnect.online(this)) return null
        setStatus(TunnelStatus(busy = true, message = "Обновление профиля…"))
        val started = SystemClock.elapsedRealtime()
        return try {
            ProviderApi.load(
                provider.getString("host"), provider.getString("key"), provider.getString("deviceId"),
                provider.optString("locationId"), provider.optString("gatewayName")
            ).put("fetchedAt", System.currentTimeMillis())
        } catch (error: Exception) {
            android.util.Log.i(TAG, "Profile refresh failed; category=${error.javaClass.simpleName}")
            null
        } finally {
            android.util.Log.i(TAG, "Profile refresh took ${SystemClock.elapsedRealtime() - started} ms")
        }
    }
    private fun probeTunnel(): Int? {
        val manager = getSystemService(ConnectivityManager::class.java)
        repeat(10) {
            if (stopping) return null
            @Suppress("DEPRECATION")
            val network = manager.allNetworks.firstOrNull { candidate ->
                val caps = manager.getNetworkCapabilities(candidate)
                caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) && caps.ownerUid == android.os.Process.myUid()
            }
            if (network != null) {
                val probes: List<() -> Int?> = PROBE_ENDPOINTS.map { endpoint -> { probe(network, endpoint) } }
                return firstSuccessfulProbe(probes, timeoutMs = 8_000) { stopping }
            }
            Thread.sleep(150)
        }
        android.util.Log.i(TAG, "VPN network was not published")
        return null
    }
    private fun probe(network: Network, endpoint: String): Int? {
        val began = SystemClock.elapsedRealtime()
        return try {
            val connection = network.openConnection(URI(endpoint).toURL()) as HttpURLConnection
            try {
                connection.connectTimeout = 7_000
                connection.readTimeout = 7_000
                connection.instanceFollowRedirects = false
                connection.useCaches = false
                val code = connection.responseCode
                if (code == 204) (SystemClock.elapsedRealtime() - began).toInt().coerceAtLeast(1)
                else {
                    android.util.Log.i(TAG, "Connectivity probe returned HTTP $code")
                    null
                }
            } finally {
                connection.disconnect()
            }
        } catch (error: Exception) {
            android.util.Log.i(TAG, "Connectivity probe failed; category=${error.javaClass.simpleName}")
            null
        }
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
    // Another VPN app took over or the user withdrew consent: auto-connect must not fight back.
    override fun onRevoke(){stopping=true;IslandSettings(this).vpnWanted(false);worker.execute{closeTunnel();setStatus(TunnelStatus(message="VPN отключён системой"));stopSelf()}}
    override fun onDestroy(){stopping=true;worker.execute{closeTunnel();if(status.connected||status.busy)setStatus(TunnelStatus(message="Отключено"))};worker.shutdown();super.onDestroy()}
    companion object{
        private const val TAG = "IslandVpn"
        private val PROBE_ENDPOINTS = listOf("https://cp.cloudflare.com/generate_204", "https://www.gstatic.com/generate_204")
        private const val START="island.vpn.START"
        private const val STOP="island.vpn.STOP"
        private const val AUTOMATIC="island.vpn.AUTOMATIC"
        @Volatile var status=TunnelStatus();private set
        @Volatile var expectedStop=false;private set
        /** The current attempt was not requested by a tap, so progress and failures stay off the island. */
        @Volatile var automatic=false;private set
        fun start(context:Context,automatic:Boolean=false){context.startForegroundService(Intent(context,IslandVpnService::class.java).setAction(START).putExtra(AUTOMATIC,automatic))}
        fun stop(context:Context){context.startService(Intent(context,IslandVpnService::class.java).setAction(STOP))}
    }
}
