package io.github.jazzybeen.androiddynamicisland.ui

import android.content.ClipboardManager
import android.content.Intent
import android.graphics.drawable.ColorDrawable
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.horizontalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import io.github.jazzybeen.androiddynamicisland.data.IslandSettings
import io.github.jazzybeen.androiddynamicisland.data.VpnLocation
import io.github.jazzybeen.androiddynamicisland.data.VpnProfileStore
import io.github.jazzybeen.androiddynamicisland.system.VpnNotificationListener
import io.github.jazzybeen.androiddynamicisland.vpn.VpnClientBridge
import io.github.jazzybeen.androiddynamicisland.vpn.VpnCoordinator
import io.github.jazzybeen.androiddynamicisland.vpn.embedded.*
import io.nekohasekai.libbox.Libbox
import kotlinx.coroutines.*
import org.json.JSONObject

/**
 * Builds the embedded profile from the access key the user copies in their provider's app and brings
 * back on the clipboard. Known providers have a preset origin; other origins require confirmation.
 * The server is the provider's best one, or the place used last time. Nothing is
 * read from the other app's private data; the tunnel and its settings then live only in this app.
 */
object AutoSetupDialog{
    private sealed interface Stage{
        data object Intro:Stage
        data object Working:Stage
        data class Ask(val field:String,val message:String,val suggestion:String=""):Stage
        data class Done(val title:String,val detail:String):Stage
        data class Failed(val message:String):Stage
    }

    fun show(activity:ComponentActivity,importOnOpen:Boolean=false,after:()->Unit){
        val dialog=ComponentDialog(activity)
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog.setCanceledOnTouchOutside(false)
        val settings=IslandSettings(activity)
        // App stores declare a VpnService for their own downloads; they are never a provider's client.
        val stores=setOf("com.xiaomi.mipicks","ru.vk.store","com.android.vending","com.huawei.appmarket","com.sec.android.app.samsungapps","com.heytap.market","com.oppo.market")
        val installed=VpnClientBridge.discover(activity).filter{it.packageName()!=activity.packageName&&it.packageName() !in stores}
        val sota=VpnClientBridge.NATIVE_CONNECT_PACKAGE
        val clients=(installed+listOf(VpnClientBridge.Client(sota,"Sota VPN"))).distinctBy{it.packageName()}
        dialog.setContentView(ComposeView(dialog.context).apply{setContent{AppTheme{
            val look=LocalLook.current
            var client by remember{mutableStateOf(clients.firstOrNull{it.packageName()==settings.vpnPackage()}?:clients.firstOrNull{it.packageName()==VpnClientBridge.NATIVE_CONNECT_PACKAGE}?:clients.firstOrNull())}
            var stage by remember{mutableStateOf<Stage>(Stage.Intro)}
            val steps=remember{mutableStateListOf<Pair<Boolean,String>>()}
            var input by remember{mutableStateOf("")};var host by remember{mutableStateOf("")}
            var savedKey by remember{mutableStateOf(false)}
            val scope=rememberCoroutineScope()
            val appName=client?.label()

            var waiting by remember{mutableStateOf(false)}
            var readWhenFocused by remember{mutableStateOf(importOnOpen&&client?.packageName()==sota&&installed.any{it.packageName()==sota})}
            LaunchedEffect(Unit){
                savedKey=withContext(Dispatchers.IO){runCatching{VpnProfileStore(activity).read()?.optJSONObject("provider")?.optString("key").orEmpty().isNotBlank()}.getOrDefault(false)}
            }
            fun run(){
                if(stage==Stage.Working)return
                val typed=SetupInput.classify(input)
                if(input.isNotBlank()&&typed==null){stage=Stage.Failed("Это не похоже на ключ доступа или ссылку vless://");return}
                stage=Stage.Working;steps.clear()
                val pkg=client?.packageName()
                scope.launch{
                    stage=runInterruptible(Dispatchers.IO){
                        try{
                            fun step(ok:Boolean,text:String){scope.launch{steps.add(ok to text)}}
                            // If the provider's own app is connected right now, keep the country it is using.
                            val country=if(ProviderDiscovery.externalVpnActive(activity))ProviderDiscovery.exitCountry()else ""
                            if(country.isNotBlank())step(true,"Страна как сейчас в «${appName?:"VPN-приложении"}»: ${SetupHosts.countryName(country)}")
                            val previous=runCatching{VpnProfileStore(activity).read()?.optJSONObject("provider")}.getOrNull()
                            val profile:JSONObject=when(typed){
                                is SetupInput.Config->{
                                    step(true,"Конфигурация принята")
                                    TunnelConfig.importProfile(typed.text).apply{if(country.isNotBlank()){put("name",SetupHosts.countryName(country));put("countryCode",country)}}
                                }
                                else->{
                                    val knownOrigin=ProviderDiscovery.knownOrigin(pkg)
                                    val sameProvider=pkg==settings.vpnPackage()||(knownOrigin!=null&&knownOrigin==previous?.optString("host"))
                                    val prior=previous?.takeIf{sameProvider}
                                    val accessKey=(typed as? SetupInput.Key)?.value?:prior?.optString("key").orEmpty()
                                    if(accessKey.isBlank())return@runInterruptible Stage.Ask("key","Скопируй ключ доступа в «${appName?:"VPN-приложении"}» и вернись — или вставь его сюда.")
                                    step(true,if(typed is SetupInput.Key)"Ключ принят" else "Используется сохранённый ключ")
                                    val deviceId=settings.providerDeviceId()
                                    val origin=knownOrigin
                                        ?:host.takeIf{it.isNotBlank()}?.let(ProviderApi::origin)
                                        ?:prior?.optString("host")?.takeIf{it.isNotBlank()}
                                    if(origin==null){
                                        val suggestion=pkg?.let{ProviderDiscovery.suggestApi(ProviderDiscovery.apkCandidates(activity,it))}
                                        return@runInterruptible Stage.Ask("host","Подтверди HTTPS-адрес своего провайдера перед отправкой ключа.",suggestion.orEmpty())
                                    }
                                    step(true,"Получаю конфигурацию от $origin")
                                    // Same key as before: stay where the user was. New key or a live country: let it decide.
                                    val stay=country.isBlank()&&prior?.optString("key")==accessKey
                                    ProviderApi.load(origin,accessKey,deviceId,
                                        locationId=if(stay)previous?.optString("locationId") else null,
                                        gatewayName=if(stay)previous?.optString("gatewayName") else null,
                                        countryCode=country,hint=VpnNotificationListener.textOf(pkg)) { seconds ->
                                        step(true,"Провайдер просит подождать. Повторю запрос через $seconds с.")
                                        Thread.sleep(seconds*1000)
                                    }
                                }
                            }
                            Libbox.checkConfig(TunnelConfig.runtime(profile))
                            ensureActive()
                            profile.put("fetchedAt",System.currentTimeMillis());VpnProfileStore(activity).write(profile)
                            VpnLocation.remember(activity,profile)
                            settings.embeddedVpn(true);settings.vpnName(profile.optString("name","Мой VPN"));if(pkg!=null)settings.vpnPackage(pkg)
                            step(true,"Профиль сохранён и зашифрован")
                            Stage.Done("${VpnLocation.emoji(settings.vpnCountryCode())} ${settings.vpnCountry()}",settings.vpnCity())
                        }catch(e:CancellationException){throw e}catch(e:Exception){Stage.Failed(e.message?.takeIf{it.length<160}?:"Не удалось настроить профиль")}
                    }
                    if(stage is Stage.Done){input="";VpnCoordinator.get(activity).clientChanged()}
                }
            }
            /** The key the user just copied in the provider's app; read only on their way back for this purpose. */
            fun takeFromClipboard(){
                val copied=runCatching{activity.getSystemService(ClipboardManager::class.java)?.primaryClip?.takeIf{it.itemCount>0}?.getItemAt(0)?.text?.toString()}.getOrNull()
                when(val found=SetupInput.fromClipboard(copied,client?.packageName()==sota)){
                    is SetupInput.Key->{input=found.value;run()}
                    is SetupInput.Config->{input=found.text;run()}
                    else->stage=Stage.Ask("key","Скопируй ключ доступа${appName?.let{" из «$it»"}.orEmpty()} и нажми «Взять из буфера».")
                }
            }
            // Android lets an app read the clipboard only while it has focus, i.e. once the user is back here.
            DisposableEffect(Unit){
                val observer=LifecycleEventObserver{_,event->if(event==Lifecycle.Event.ON_RESUME&&waiting){waiting=false;readWhenFocused=true}}
                activity.lifecycle.addObserver(observer);onDispose{activity.lifecycle.removeObserver(observer)}
            }
            val focused=LocalWindowInfo.current.isWindowFocused
            LaunchedEffect(focused,readWhenFocused){
                if(focused&&readWhenFocused){readWhenFocused=false;takeFromClipboard()}
            }
            LaunchedEffect(stage){(stage as? Stage.Ask)?.suggestion?.takeIf{it.isNotBlank()}?.let{host=it}}
            fun openClient(){
                val launch=client?.let{activity.packageManager.getLaunchIntentForPackage(it.packageName())}?:return
                waiting=true;activity.startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            @Composable fun Steps(size:Int){
                steps.forEach{(ok,text)->Row(Modifier.padding(vertical=4.dp),verticalAlignment=Alignment.CenterVertically){Box(Modifier.size(8.dp).background(if(ok)look.positive else look.secondary,CircleShape));Spacer(Modifier.width(10.dp));Label(text,size,look.secondary)}}
            }

            Column(Modifier.fillMaxWidth().padding(16.dp).background(if(look.material)MaterialTheme.colorScheme.surfaceContainerHigh else look.card,RoundedCornerShape(28.dp)).padding(22.dp).verticalScroll(rememberScrollState()).imePadding()){
                Label("Подключение VPN",24,bold=!look.material);Spacer(Modifier.height(12.dp))
                when(val s=stage){
                    Stage.Intro->{
                        Label("Скопируй ключ из «$appName» или готовую ссылку VLESS. Остров загрузит и проверит профиль.",14,look.secondary)
                        if(clients.size>1){
                            Spacer(Modifier.height(14.dp))
                            Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(8.dp)){clients.forEach{c->FilterChip(c==client,{client=c;input="";host=""},label={Label(c.label(),13)})}}
                        }
                        Spacer(Modifier.height(18.dp));PrimaryButton("Настроить из буфера"){takeFromClipboard()}
                        if(client?.let{activity.packageManager.getLaunchIntentForPackage(it.packageName())}!=null)SecondaryAction("Скопировать ключ в «$appName»"){openClient()}
                        if(savedKey)SecondaryAction("Использовать сохранённый ключ"){input="";run()}
                        SecondaryAction("Ввести вручную"){dialog.dismiss();VpnSetupDialog.show(activity,after)}
                    }
                    Stage.Working->{
                        Steps(14)
                        Row(Modifier.padding(top=10.dp),verticalAlignment=Alignment.CenterVertically){CircularProgressIndicator(Modifier.size(18.dp),color=look.accent,strokeWidth=2.dp);Spacer(Modifier.width(10.dp));Label("Настраиваю…",13,look.secondary)}
                    }
                    is Stage.Ask->{
                        Steps(13)
                        Spacer(Modifier.height(10.dp));Label(s.message,14)
                        Spacer(Modifier.height(12.dp))
                        if(s.field=="key")PrimaryButton("Взять из буфера"){takeFromClipboard()}
                        else OutlinedTextField(host,{host=it},label={Text("Адрес API")},placeholder={Text("https://api.example.com")},singleLine=true,keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Uri),modifier=Modifier.fillMaxWidth())
                        if(s.field=="host"){Spacer(Modifier.height(16.dp));PrimaryButton("Использовать этот адрес",enabled=host.isNotBlank()){run()}}
                        if(s.field=="key"&&client?.let{activity.packageManager.getLaunchIntentForPackage(it.packageName())}!=null)SecondaryAction("Скопировать ключ в «$appName»"){openClient()}
                        SecondaryAction("Другой способ"){stage=Stage.Intro}
                    }
                    is Stage.Done->{
                        Label(s.title,22,bold=true);if(s.detail.isNotBlank()){Spacer(Modifier.height(2.dp));Label(s.detail,14,look.secondary)}
                        Spacer(Modifier.height(14.dp));Steps(13)
                        Spacer(Modifier.height(12.dp))
                        if(settings.autoConnect())Label("Дальше VPN включается сам — после перезагрузки телефона и обрыва связи. Выключить это можно в разделе VPN.",12,look.secondary)
                        if(appName!=null){Spacer(Modifier.height(6.dp));Label("Android держит один VPN: если «$appName» сейчас подключён, он отключится, когда включится остров.",12,look.secondary)}
                        Spacer(Modifier.height(18.dp));PrimaryButton("Подключить"){dialog.dismiss();after()}
                    }
                    is Stage.Failed->{
                        Label(s.message,14,look.danger)
                        Spacer(Modifier.height(18.dp));PrimaryButton("Повторить"){if(input.isNotBlank()||savedKey)run()else stage=Stage.Intro}
                        SecondaryAction("Ввести вручную"){dialog.dismiss();VpnSetupDialog.show(activity,after)}
                    }
                }
                if(stage !is Stage.Done){Spacer(Modifier.height(2.dp));Box(Modifier.fillMaxWidth().clickable{dialog.dismiss()}.padding(10.dp),contentAlignment=Alignment.Center){Label("Отмена",13,look.secondary)}}
            }
        }}})
        dialog.window?.setBackgroundDrawable(ColorDrawable(android.graphics.Color.TRANSPARENT));dialog.window?.setDimAmount(.8f)
        dialog.show();dialog.window?.setLayout(-1,-2)
    }
}
