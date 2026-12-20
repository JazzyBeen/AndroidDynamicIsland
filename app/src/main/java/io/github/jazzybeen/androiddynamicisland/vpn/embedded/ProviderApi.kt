package io.github.jazzybeen.androiddynamicisland.vpn.embedded

import org.json.JSONArray
import org.json.JSONObject
import java.io.InterruptedIOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** Optional adapter for the connection/list + connection/connect provider API. */
object ProviderApi{
    internal const val SOTA_ORIGIN = "https://sotacdn.net"
    internal class RateLimit(val seconds:Long):IllegalStateException("Провайдер ограничил частоту запросов. Повтори через $seconds с.")
    private val blockedUntil = ConcurrentHashMap<String, Long>()

    internal fun reportsRateLimit(code: Int, payload: String): Boolean {
        if (code == 429) return true
        if (!payload.trimStart().startsWith("{")) return false
        val json = runCatching { JSONObject(payload) }.getOrNull() ?: return false
        if (json.has("configuration")) return false
        val response = json.optJSONObject("response")
        if (json.optInt("code") == 429 || response?.optInt("code") == 429) return true
        val errors = listOf(response?.optString("error"), json.optString("error"), json.optString("message"), json.optString("detail"))
        return errors.filterNotNull().any {
            val message = it.lowercase().replace('_',' ').replace('-',' ')
            message.contains("rate limit") || message.contains("too many requests")
        }
    }
    /**
     * [countryCode] picks the location the user chose in their own VPN app; [hint] (that app's
     * notification text) narrows it to the matching gateway when it names a city or server.
     */
    fun load(host:String,key:String,deviceId:String,locationId:String?=null,gatewayName:String?=null,countryCode:String?=null,hint:String="",waitForLimit:((Long)->Unit)?=null):JSONObject{
        val origin = connectionOrigin(host)
        var canWait = waitForLimit != null
        fun fetch(url: String): String {
            try { return request(url, key, deviceId) } catch (limit: RateLimit) {
                if (!canWait || limit.seconds > 90) throw limit
                canWait = false
                waitForLimit?.invoke(limit.seconds)
                return request(url, key, deviceId)
            }
        }
        val locations = JSONArray(fetch("$origin/api/v1/public/connection/list"))
        val available = (0 until locations.length()).mapNotNull(locations::optJSONObject)
            .filter { (it.optJSONArray("gateways")?.length() ?: 0) > 0 }
        val location = available.firstOrNull { it.optString("id") == locationId }
            ?: available.firstOrNull { !countryCode.isNullOrBlank() && it.optString("shortname").equals(countryCode, true) }
            ?: available.firstOrNull { it.optBoolean("is_best") } ?: available.firstOrNull() ?: error("Нет доступных серверов")
        val gateways = location.getJSONArray("gateways")
        val all = (0 until gateways.length()).mapNotNull(gateways::optJSONObject).filter { it.optString("name").isNotBlank() }
        val preferred = all.firstOrNull { it.optString("name") == gatewayName }
            ?: all.firstOrNull { g -> listOf(g.optString("name"),g.optString("city")).any { it.length >= 3 && hint.contains(it,true) } }
        for (gateway in (listOfNotNull(preferred) + all).distinctBy { it.optString("name") }.take(3)) {
            val name = gateway.getString("name")
            val result = JSONObject(fetch("$origin/api/v1/public/connection/connect?gate_id=${encode(location.optString("id"))}&gateway_name=${encode(name)}"))
            val raw = result.opt("configuration")
            val config = when (raw) {
                is JSONObject -> raw
                is String -> raw.trim().takeIf { it.startsWith("{") }?.let(::JSONObject)
                else -> null
            } ?: continue
            val profile = try { TunnelConfig.importGateway(config, gateway.optString("address")) }
                          catch (_: TunnelConfig.UnusableGateway) { continue }
            return profile.put("name",location.optString("name","Мой VPN"))
                .put("countryCode",location.optString("shortname"))
                .put("city",gateway.optString("city",location.optJSONObject("meta")?.optString("city").orEmpty()))
                .put("provider",JSONObject().put("host",origin).put("key",key).put("deviceId",deviceId)
                    .put("locationId",location.optString("id")).put("gatewayName",name))
                .put("expiration",result.optString("expiration_at"))
        }
        throw TunnelConfig.UnusableGateway()
    }
    fun origin(host:String):String{
        val base=URI(if(host.contains("://"))host.trim() else "https://${host.trim()}")
        require(base.scheme=="https"&&base.host!=null&&base.rawUserInfo==null&&base.rawQuery==null&&base.rawFragment==null&&base.path.orEmpty() in setOf("","/")){"Укажи HTTPS-адрес API без пути"}
        return "https://${base.rawAuthority}"
    }
    internal fun connectionOrigin(host: String): String {
        val base = origin(host)
        return if (base.equals("https://sotacdn.com", ignoreCase = true)) SOTA_ORIGIN else base
    }
    fun locations(host:String,key:String,deviceId:String):JSONArray{
        require(key.isNotBlank()&&!key.contains('\n')&&!key.contains('\r')){"Нужен ключ доступа"}
        return JSONArray(request("${connectionOrigin(host)}/api/v1/public/connection/list",key,deviceId))
    }
    private fun request(url:String,key:String,deviceId:String):String{
        require(key.isNotBlank() && '\n' !in key && '\r' !in key){"Нужен ключ доступа"}
        if (Thread.currentThread().isInterrupted) throw InterruptedIOException("Profile request cancelled")
        val uri=URI(url)
        val remaining=(blockedUntil[uri.rawAuthority] ?: 0L) - TimeUnit.NANOSECONDS.toMillis(System.nanoTime())
        if(remaining>0)throw RateLimit((remaining+999)/1000)
        val connection=uri.toURL().openConnection() as HttpURLConnection
        try{
            connection.connectTimeout = 15_000
            connection.readTimeout = 20_000
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("X-Access-Key",key);connection.setRequestProperty("X-Hwid",deviceId)
            connection.setRequestProperty("User-Agent","AndroidDynamicIsland");connection.setRequestProperty("Accept","application/json")
            val code=connection.responseCode
            val stream=if(code==200)connection.inputStream else connection.errorStream
            val body=stream?.use{input->
                val output=java.io.ByteArrayOutputStream();val chunk=ByteArray(8192)
                while (true) {
                    if (Thread.currentThread().isInterrupted) throw InterruptedIOException("Profile request cancelled")
                    val count = input.read(chunk)
                    if (count < 0) break
                    require(output.size() + count <= 1_048_576) { "Ответ API слишком большой" }
                    output.write(chunk, 0, count)
                }
                output.toString("UTF-8")
            }.orEmpty()
            if(reportsRateLimit(code,body)){
                val date=connection.getHeaderFieldDate("Retry-After",-1)
                val seconds=(connection.getHeaderField("Retry-After")?.trim()?.toLongOrNull()
                    ?: if(date>0)(date-System.currentTimeMillis()+999)/1000 else 30L).coerceIn(1,Int.MAX_VALUE.toLong())
                blockedUntil[uri.rawAuthority]=TimeUnit.NANOSECONDS.toMillis(System.nanoTime())+seconds*1000
                throw RateLimit(seconds)
            }
            when(code){200->return body;401,403->error("Проверь ключ и состояние подписки");402->error("Подписка закончилась");else->error("API провайдера ответил ошибкой (HTTP $code)")}
        }finally{connection.disconnect()}
    }
    private fun encode(value:String)=URLEncoder.encode(value,"UTF-8")
}
