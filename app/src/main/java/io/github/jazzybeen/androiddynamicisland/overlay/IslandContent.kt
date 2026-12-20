package io.github.jazzybeen.androiddynamicisland.overlay

import android.content.Context
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.material3.Text
import androidx.lifecycle.*
import androidx.savedstate.*
import io.github.jazzybeen.androiddynamicisland.data.IslandSettings
import io.github.jazzybeen.androiddynamicisland.ui.CountryFlag
import io.github.jazzybeen.androiddynamicisland.ui.CloseBadge

/** Two content layouts share one animated silhouette; neither samples the screen behind it. */
class IslandContent(context:Context,private val compact:Boolean):LifecycleOwner,SavedStateRegistryOwner,ViewModelStoreOwner{
    private val registry=LifecycleRegistry(this)
    private val saved=SavedStateRegistryController.create(this)
    override val lifecycle:Lifecycle get()=registry
    override val savedStateRegistry:SavedStateRegistry get()=saved.savedStateRegistry
    override val viewModelStore=ViewModelStore()
    val view=ComposeView(context)
    private var message by mutableStateOf("")
    private var complete by mutableStateOf(false)
    private var connected by mutableStateOf(false)
    private var country by mutableStateOf("VPN")
    private var city by mutableStateOf("Мой сервер")
    private var code by mutableStateOf("")
    private var response by mutableIntStateOf(-1)
    private var info by mutableStateOf("")
    private var look by mutableStateOf(IslandLook.from(context))
    init{
        saved.performAttach();saved.performRestore(null);registry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        attachToRoot(view);view.setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
        view.setContent{
            val look=look
            Box(Modifier.fillMaxSize().background(look.fillColor,RoundedCornerShape(50))){
                if(compact){
                    Row(Modifier.fillMaxSize().padding(start=7.dp,end=13.dp),verticalAlignment=Alignment.CenterVertically){
                        CountryFlag(code,26);Spacer(Modifier.weight(1f))
                        // Keep the middle clear for the physical camera, including multiword alerts.
                        val progress = !complete && info.isNotBlank()
                        Text(
                            info.ifBlank { if (connected && response > 0) "$response мс" else if (connected) "Вкл." else "Выкл." },
                            modifier = Modifier.widthIn(max = if (progress) 88.dp else 76.dp),
                            fontFamily = look.font,
                            color = when {
                                complete && info.isNotBlank() && !connected -> look.negative
                                look.material && connected && info.isBlank() -> look.positive
                                else -> look.text
                            },
                            fontSize = if (progress) 10.5.sp else if (info.isBlank()) 15.sp else 12.sp,
                            lineHeight = if (info.isBlank()) 20.sp else 14.sp,
                            maxLines = if (progress || info.isBlank()) 1 else 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }else{
                    Row(Modifier.fillMaxSize().padding(horizontal=16.dp),verticalAlignment=Alignment.CenterVertically){
                        CountryFlag(code,48);Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)){
                            Text(country,fontFamily=look.font,color=look.secondary,fontSize=13.sp,lineHeight=17.sp,maxLines=1,overflow=TextOverflow.Ellipsis)
                            Spacer(Modifier.height(4.dp))
                            Text(if(complete&&connected)city else message,fontFamily=look.font,fontWeight=if(look.material)FontWeight.Medium else FontWeight.SemiBold,color=look.text,fontSize=19.sp,lineHeight=23.sp,maxLines=1,overflow=TextOverflow.Ellipsis)
                        }
                        Spacer(Modifier.width(10.dp))
                        CloseBadge(look,48)
                    }
                }
            }
        }
        registry.handleLifecycleEvent(Lifecycle.Event.ON_START);registry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
    }
    @JvmOverloads fun update(text:String,complete:Boolean,connected:Boolean,notice:String=""){
        this.message=text;this.complete=complete;this.connected=connected;look=IslandLook.from(view.context)
        info=notice
        val settings=IslandSettings(view.context);country=settings.vpnCountry();city=settings.vpnCity();code=settings.vpnCountryCode();response=settings.responseTime()
    }
    fun attachToRoot(root:android.view.View){root.setViewTreeLifecycleOwner(this);root.setViewTreeSavedStateRegistryOwner(this);root.setViewTreeViewModelStoreOwner(this)}
    fun close(){registry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY);view.disposeComposition();viewModelStore.clear()}
}
