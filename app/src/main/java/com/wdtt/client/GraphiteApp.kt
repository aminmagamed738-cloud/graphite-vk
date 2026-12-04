package com.wdtt.client

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.widget.Toast
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.core.graphics.drawable.toBitmap
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.wdtt.client.ui.LogsTab
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private val GraphiteColors = darkColorScheme(
    primary=Color(0xFFF2F3F5), onPrimary=Color(0xFF111215),
    primaryContainer=Color(0xFF303238), onPrimaryContainer=Color.White,
    secondary=Color(0xFFC6CBD3), secondaryContainer=Color(0xFF25272D),
    onSecondaryContainer=Color(0xFFF2F3F5), background=Color(0xFF101114),
    onBackground=Color(0xFFF1F2F4), surface=Color(0xFF191B20),
    onSurface=Color(0xFFF1F2F4), surfaceVariant=Color(0xFF25272D),
    onSurfaceVariant=Color(0xFFAEB3BF), outline=Color(0xFF626773),
    outlineVariant=Color(0xFF34373F), error=Color(0xFFFFB4AB)
)
private val commandMutex=Mutex()
private val callMutex=Mutex()
private val routingMutex=Mutex()

@Composable
fun MainScreen(settingsStore: SettingsStore, themeMode:String="dark", onThemeChange:(String)->Unit={},
    isDynamicColor:Boolean=false, onDynamicColorChange:(Boolean)->Unit={},
    currentPalette:String="graphite", onPaletteChange:(String)->Unit={}) {
    MaterialTheme(colorScheme=GraphiteColors, typography=WDTTTypography) {
        GraphiteRoot(settingsStore)
    }
}

@Composable
private fun GraphiteRoot(store:SettingsStore) {
    val ctx=LocalContext.current
    val scope=rememberCoroutineScope()
    val cfg=remember{GraphiteConfig.get(ctx)}
    val mode by cfg.role.collectAsStateWithLifecycle()
    val pager=rememberPagerState(pageCount={if(mode=="admin")4 else 3})
    LaunchedEffect(mode){if(mode=="admin")pager.scrollToPage(3) else if(pager.currentPage>2)pager.scrollToPage(0)}
    val autoInterval by store.updateCheckIntervalHours.collectAsStateWithLifecycle(12)
    var autoUpdate by remember { mutableStateOf<AppReleaseInfo?>(null) }
    LaunchedEffect(autoInterval) {
        if(autoInterval>0) while(isActive) {
            val release=runCatching{fetchLatestReleaseInfo(BuildConfig.VERSION_NAME)}.getOrNull()
            if(release!=null && isNewerVersion(BuildConfig.VERSION_NAME,release.versionTag)) autoUpdate=release
            delay(autoInterval*3600000L)
        }
    }
    if(autoUpdate!=null) AlertDialog(onDismissRequest={autoUpdate=null},title={Text("Доступно обновление")},text={Text(autoUpdate!!.versionTag)},confirmButton={TextButton(onClick={autoUpdate=null;scope.launch{pager.animateScrollToPage(2)}}){Text("Открыть")}},dismissButton={TextButton(onClick={autoUpdate=null}){Text("Позже")}})
    var logs by rememberSaveable { mutableStateOf(false) }
    var setup by rememberSaveable { mutableStateOf(false) }
    val peer by store.peer.collectAsStateWithLifecycle("")
    LaunchedEffect(Unit) {
        store.saveVkAuthMode("account")
        store.saveThemeMode("dark")
        store.saveAutoSwitchToLogs(false)
        store.saveHasSeenWelcomeDialog(true)
        store.saveConnectionMode(SettingsStore.CONNECTION_MODE_VPN)
        store.saveTurnHosts("")
        store.saveConnectionPipelineEnabled(true)
        setup=false
    }
    Surface(Modifier.fillMaxSize(),color=MaterialTheme.colorScheme.background) {
        Box(Modifier.fillMaxSize().safeDrawingPadding()) {
            Column(Modifier.fillMaxSize().padding(bottom=88.dp)) {
                Row(Modifier.fillMaxWidth().padding(24.dp,20.dp),verticalAlignment=Alignment.CenterVertically) {
                    GraphiteMark(Modifier.size(30.dp))
                    Spacer(Modifier.width(10.dp))
                    Text("GRAPHITE",style=MaterialTheme.typography.titleMedium,letterSpacing=3.sp)
                    Spacer(Modifier.weight(1f))
                    Text("VK / TURN",style=MaterialTheme.typography.labelMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
                    IconButton(onClick={setup=true}) { Icon(Icons.Outlined.Tune,"Настроить сервер") }
                }
                HorizontalPager(pager,modifier=Modifier.weight(1f),verticalAlignment=Alignment.Top) { page ->
                    when(page) {
                        0 -> TunnelPage(store,onSetup={setup=true})
                        1 -> RoutingPage(store)
                        2 -> SettingsPage(store,onLogs={logs=true},onSetup={setup=true})
                        3 -> GraphiteAdminPage()
                    }
                }
            }
            GraphiteDock(mode=="admin",pager.currentPage,{scope.launch{pager.animateScrollToPage(it)}},Modifier.align(Alignment.BottomCenter))
        }
    }
    if(mode.isBlank())GraphiteRoleDialog { cfg.setRole(it);if(it=="user")setup=true }
    if(setup) {if(mode=="user")GraphiteSubscriptionDialog{setup=false} else ServerDialog(store,{setup=false})}
    if(logs) {
        androidx.compose.ui.window.Dialog(onDismissRequest={logs=false},properties=androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth=false)) {
            Surface(Modifier.fillMaxSize(),color=MaterialTheme.colorScheme.background) {
                Column(Modifier.safeDrawingPadding()) {
                    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                        IconButton(onClick={logs=false}){Icon(Icons.Outlined.ArrowBack,"Назад")}
                        Text("Диагностика",style=MaterialTheme.typography.titleLarge)
                    }
                    LogsTab()
                }
            }
        }
    }
}

@Composable
private fun GraphiteMark(modifier:Modifier=Modifier) {
    Canvas(modifier) {
        val w=size.width;val h=size.height
        val p=Path().apply {
            moveTo(w*.53f,h*.06f);lineTo(w*.92f,h*.29f);lineTo(w*.92f,h*.72f)
            lineTo(w*.53f,h*.95f);lineTo(w*.1f,h*.72f);lineTo(w*.1f,h*.29f);close()
        }
        drawPath(p,Brush.linearGradient(listOf(Color(0xFFF5F6F8),Color(0xFF6A707C),Color(0xFFE4E7EC))))
        val cut=Path().apply{moveTo(w*.53f,h*.27f);lineTo(w*.73f,h*.39f);lineTo(w*.33f,h*.63f);lineTo(w*.33f,h*.39f);close()}
        drawPath(cut,Color(0xFF15161A))
        drawLine(Color(0xFF15161A),Offset(w*.53f,h*.57f),Offset(w*.73f,h*.69f),w*.09f)
    }
}

@Composable
private fun GraphiteDock(admin:Boolean,page:Int,onPage:(Int)->Unit,modifier:Modifier=Modifier) {
    val icons=listOf(Icons.Outlined.PowerSettingsNew,Icons.Outlined.AltRoute,Icons.Outlined.Tune)+(if(admin)listOf(Icons.Outlined.AdminPanelSettings)else emptyList())
    val labels=listOf("VPN","Маршруты","Настройки")+(if(admin)listOf("Админка")else emptyList())
    val position by animateFloatAsState(page.toFloat(),spring(dampingRatio=.82f,stiffness=360f),label="dock")
    BoxWithConstraints(modifier.fillMaxWidth().padding(horizontal=24.dp,vertical=10.dp)
        .clip(RoundedCornerShape(32.dp))
        .background(Brush.verticalGradient(listOf(Color(0xFF2A2D34),Color(0xFF191B20))))
        .border(1.dp,Color(0xFF454951),RoundedCornerShape(32.dp))) {
        val cell=(maxWidth-12.dp)/labels.size
        Box(Modifier.padding(6.dp).offset(x=cell*position).width(cell).height(58.dp)
            .clip(RoundedCornerShape(26.dp)).background(Brush.linearGradient(listOf(Color(0xFF4D525D),Color(0xFF30343C),Color(0xFF777C86)))))
        var dragX by remember{mutableFloatStateOf(0f)}
        val widthPx=with(LocalDensity.current){maxWidth.toPx()}
        Row(Modifier.fillMaxWidth().padding(6.dp).pointerInput(widthPx,admin) {
            detectHorizontalDragGestures(onDragStart={dragX=it.x},onDragEnd={},onDragCancel={}) { change,delta ->
                change.consume();dragX+=delta
                onPage((dragX/(widthPx/labels.size)).toInt().coerceIn(0,labels.lastIndex))
            }
        }) {
            labels.forEachIndexed { i,label ->
                Column(Modifier.weight(1f).height(58.dp).clip(RoundedCornerShape(26.dp)).clickable(role=Role.Tab){onPage(i)},
                    horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.Center) {
                    Icon(icons[i],label,Modifier.size(22.dp),tint=if(page==i)Color.White else Color(0xFFAEB3BF))
                    Text(label,fontSize=11.sp,color=if(page==i)Color.White else Color(0xFFAEB3BF))
                }
            }
        }
    }
}

@Composable
private fun TunnelPage(store:SettingsStore,onSetup:()->Unit) {
    val ctx=LocalContext.current;val scope=rememberCoroutineScope()
    val running by TunnelManager.running.collectAsStateWithLifecycle()
    val connecting by TunnelManager.isConnecting.collectAsStateWithLifecycle()
    val reconnecting by TunnelManager.isReconnecting.collectAsStateWithLifecycle()
    val workers by TunnelManager.activeWorkers.collectAsStateWithLifecycle()
    val error by TunnelManager.lastFatalError.collectAsStateWithLifecycle()
    val peer by store.peer.collectAsStateWithLifecycle("")
    val hashes by store.vkHashes.collectAsStateWithLifecycle("")
    var busy by remember{mutableStateOf(false)}
    var startJob by remember{mutableStateOf<Job?>(null)}
    var loginBusy by remember{mutableStateOf(false)}
    var loggedIn by remember{mutableStateOf(VkAuthWebViewManager.hasVkSessionCookie())}
    var callBusy by remember{mutableStateOf(false)}
    val cfg=remember{GraphiteConfig.get(ctx)}
    val callLimit by cfg.calls.collectAsStateWithLifecycle()
    val role by cfg.role.collectAsStateWithLifecycle()
    val status=when{reconnecting->"Восстановление";connecting->"Подключение";running->"VPN включён";else->"VPN выключен"}
    val stateColor=if(running)Color(0xFF9DE6C1) else if(connecting||reconnecting)Color(0xFFFFD38A) else Color(0xFFC6CBD3)
    val transition=rememberInfiniteTransition(label="silver")
    val shine by transition.animateFloat(0f,1f,infiniteRepeatable(tween(6000, easing=LinearEasing),RepeatMode.Reverse),label="sheen")
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal=24.dp),horizontalAlignment=Alignment.CenterHorizontally) {
        Spacer(Modifier.height(16.dp))
        Text(status,style=MaterialTheme.typography.headlineMedium,color=stateColor)
        Spacer(Modifier.height(8.dp))
        Text(if(peer.isBlank())"Добавьте подписку или свой сервер" else peer,style=MaterialTheme.typography.bodyMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(32.dp))
        Box(contentAlignment=Alignment.Center,modifier=Modifier.size(216.dp)
            .background(Brush.radialGradient(listOf(Color.White.copy(alpha=if(running).09f else .035f),Color.Transparent)),CircleShape)) {
            Canvas(Modifier.fillMaxSize()) {
                drawCircle(if(running)Color(0xFF64D7A2)else Color(0xFF30333B),radius=size.minDimension*.49f,style=androidx.compose.ui.graphics.drawscope.Stroke(1.dp.toPx()))
                drawCircle(Brush.linearGradient(listOf(Color(0xFF363A43),Color(0xFFDADEE5),Color(0xFF363A43)),start=Offset(size.width*shine,0f),end=Offset(size.width,size.height)),radius=size.minDimension*.42f,style=androidx.compose.ui.graphics.drawscope.Stroke(2.dp.toPx()))
            }
            Box(Modifier.size(156.dp).clip(CircleShape).background(Brush.linearGradient(if(running)listOf(Color(0xFF5D8D79),Color(0xFF254A3A),Color(0xFF142B22))else listOf(Color(0xFF464B55),Color(0xFF25282F),Color(0xFF14161B))))
                .border(1.dp,Color(0xFF555B65),CircleShape).clickable(role=Role.Button) {
                    if(busy||running||connecting||reconnecting){startJob?.cancel();TunnelControl.stop(ctx);busy=false;return@clickable}
                    if(peer.isBlank()){onSetup();return@clickable}
                    busy=true
                    startJob=scope.launch {
                        try {
                            commandMutex.withLock {
                                if(running||connecting||reconnecting) TunnelControl.stop(ctx)
                                else {
                                    if(role=="user") {
                                        GraphiteServerTurn.prepareStart(ctx)
                                    } else {
                                        VkAccountSetup.enableAndLogin(ctx).getOrThrow()
                                        GraphiteCallPool.ensure(ctx).getOrThrow()
                                        loggedIn=VkAuthWebViewManager.hasVkSessionCookie()
                                    }
                                    val attempt=currentCoroutineContext()[Job]
                                    ensureActive()
                                    MainActivity.currentActivity?.prepareVpnThen{
                                        if(attempt?.isCancelled==false)TunnelControl.startFromSavedSettings(ctx)
                                    }
                                }
                                delay(1200)
                            }
                        } catch(e:CancellationException){throw e}
                        catch(e:Exception){Toast.makeText(ctx,e.message?:"Не удалось подключиться",Toast.LENGTH_LONG).show()}
                        finally {busy=false}
                    }
                },contentAlignment=Alignment.Center) {
                if(busy||connecting||reconnecting) CircularProgressIndicator(Modifier.size(62.dp),color=Color.White,strokeWidth=2.dp)
                else Icon(Icons.Outlined.PowerSettingsNew,if(running)"Отключить VPN" else "Включить VPN",Modifier.size(62.dp),tint=if(running)Color(0xFFB8FFDC) else Color(0xFFB9BFCA))
            }
        }
        Spacer(Modifier.height(16.dp))
        Text(if(running)"●  ВКЛЮЧЁН · нажмите для отключения" else if(connecting||reconnecting)"Подключение · нажмите для отмены" else "Нажмите большую кнопку, чтобы включить",style=MaterialTheme.typography.bodyMedium,color=stateColor)
        Spacer(Modifier.height(28.dp))
        if(role=="admin")Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(12.dp)) {
            Metric("Транспорт","VK TURN",Modifier.weight(1f))
            Metric("Потоки",if(running)workers.toString() else "—",Modifier.weight(1f))
        }
        Spacer(Modifier.height(16.dp))
        if(role=="admin")GraphitePanel {
            Row(verticalAlignment=Alignment.CenterVertically) {
                Icon(Icons.Outlined.AccountCircle,null,Modifier.size(32.dp))
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text("Аккаунт VK",style=MaterialTheme.typography.titleMedium)
                    Text(if(loggedIn)"Подключён" else "Войдите для работы туннеля",style=MaterialTheme.typography.bodyMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
                }
                TextButton(enabled=!loginBusy,onClick={
                    loginBusy=true
                    TunnelManager.scope.launch(Dispatchers.Main) {
                        try {
                            val result=VkAccountSetup.enableAndLogin(ctx)
                            loggedIn=VkAuthWebViewManager.hasVkSessionCookie()
                            result.exceptionOrNull()?.let{Toast.makeText(ctx,"Вход не завершён",Toast.LENGTH_LONG).show()}
                        } finally {loginBusy=false}
                    }
                }) {Text(if(loginBusy)"Вход…" else if(loggedIn)"Войти ещё" else "Войти")}
            }
            HorizontalDivider(Modifier.padding(vertical=12.dp),color=MaterialTheme.colorScheme.outlineVariant)
            val count=hashes.split(',').count{it.isNotBlank()}
            Row(verticalAlignment=Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Звонки VK",style=MaterialTheme.typography.titleMedium)
                    Text("Готово: $count · выдано: $callLimit",style=MaterialTheme.typography.bodyMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
                }
                TextButton(enabled=loggedIn&&!callBusy&&!running&&!connecting,onClick={
                    callBusy=true
                    TunnelManager.scope.launch(Dispatchers.Main) {
                        try {
                            callMutex.withLock {
                                GraphiteCallPool.ensure(ctx).onSuccess{Toast.makeText(ctx,"Звонков готово: $it",Toast.LENGTH_SHORT).show()}.onFailure{Toast.makeText(ctx,it.message?:"VK не создал звонки",Toast.LENGTH_LONG).show()}
                            }
                        } finally{callBusy=false}
                    }
                }) {Text(if(callBusy)"Создание…" else if(count>=callLimit)"Готово" else "Подготовить")}
            }
        }
        if(error!=null) Text("Соединение не установлено. Откройте диагностику.",Modifier.padding(top=16.dp),color=MaterialTheme.colorScheme.error,style=MaterialTheme.typography.bodyMedium)
        Spacer(Modifier.height(24.dp))
    }
}

@Composable private fun GraphitePanel(content:@Composable ColumnScope.()->Unit) {
    Surface(Modifier.fillMaxWidth(),shape=RoundedCornerShape(24.dp),color=MaterialTheme.colorScheme.surface,border=BorderStroke(1.dp,MaterialTheme.colorScheme.outlineVariant)) {
        Column(Modifier.padding(18.dp),content=content)
    }
}
@Composable private fun Metric(label:String,value:String,modifier:Modifier) {
    Surface(modifier,shape=RoundedCornerShape(20.dp),color=MaterialTheme.colorScheme.surface) {
        Column(Modifier.padding(18.dp)) {
            Text(label,style=MaterialTheme.typography.bodyMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(6.dp));Text(value,style=MaterialTheme.typography.titleLarge)
        }
    }
}

data class GraphiteAppItem(val name:String,val pkg:String,val icon:ImageBitmap,val system:Boolean)

@Composable
private fun RoutingPage(store:SettingsStore) {
    val ctx=LocalContext.current;val scope=rememberCoroutineScope()
    val raw by store.excludedApps.collectAsStateWithLifecycle("")
    val whitelist by store.isWhitelist.collectAsStateWithLifecycle(false)
    val routes by store.bypassRoutes.collectAsStateWithLifecycle("")
    val running by TunnelManager.running.collectAsStateWithLifecycle()
    val connecting by TunnelManager.isConnecting.collectAsStateWithLifecycle()
    val locked=running||connecting
    val selected=remember(raw){raw.split(',').filter{it.isNotBlank()}.toSet()}
    var query by rememberSaveable{mutableStateOf("")}
    var showSystem by rememberSaveable{mutableStateOf(false)}
    var apps by remember{mutableStateOf<List<GraphiteAppItem>>(emptyList())}
    var loading by remember{mutableStateOf(true)}
    LaunchedEffect(Unit) {
        apps=withContext(Dispatchers.IO) {
            ctx.packageManager.getInstalledApplications(PackageManager.GET_META_DATA)
                .filter{it.packageName!=ctx.packageName}
                .mapNotNull { a -> runCatching {
                    GraphiteAppItem(a.loadLabel(ctx.packageManager).toString(),a.packageName,a.loadIcon(ctx.packageManager).toBitmap(72,72).asImageBitmap(),a.flags and ApplicationInfo.FLAG_SYSTEM!=0)
                }.getOrNull() }.sortedBy{it.name.lowercase()}
        };loading=false
    }
    val visible=remember(apps,query,showSystem,selected){apps.filter{(showSystem||!it.system||it.pkg in selected)&&(it.name.contains(query,true)||it.pkg.contains(query,true))}.sortedByDescending{it.pkg in selected}}
    Column(Modifier.fillMaxSize().padding(horizontal=24.dp)) {
        Text("Маршрутизация",style=MaterialTheme.typography.headlineLarge)
        Spacer(Modifier.height(8.dp))
        Text(if(locked)"Изменения доступны после отключения" else "Выбрано: ${selected.size}",style=MaterialTheme.typography.bodyMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(16.dp))
        GraphitePanel {
            Row(verticalAlignment=Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Только выбранные",style=MaterialTheme.typography.titleMedium)
                    Text(if(whitelist)"Выбранные → VK" else "Выбранные → напрямую",style=MaterialTheme.typography.bodyMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Switch(checked=whitelist,enabled=!locked,onCheckedChange={scope.launch{store.saveExceptionsMode(it)}})
            }
            HorizontalDivider(Modifier.padding(vertical=8.dp),color=MaterialTheme.colorScheme.outlineVariant)
            Row(verticalAlignment=Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Сервисы РФ",style=MaterialTheme.typography.titleMedium)
                    Text("Банки и госуслуги — напрямую",style=MaterialTheme.typography.bodyMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Switch(checked=GraphiteRfRules.isEnabled(routes),enabled=!locked,onCheckedChange={checked->scope.launch{store.saveBypassRoutes(GraphiteRfRules.apply(routes,checked))}})
            }
        }
        Spacer(Modifier.height(12.dp))
        OutlinedTextField(value=query,onValueChange={query=it},singleLine=true,placeholder={Text("Найти приложение")},leadingIcon={Icon(Icons.Outlined.Search,null)},shape=RoundedCornerShape(18.dp),modifier=Modifier.fillMaxWidth())
        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
            Text("Системные",Modifier.weight(1f),style=MaterialTheme.typography.bodyMedium)
            Switch(showSystem,{showSystem=it})
        }
        if(loading) LinearProgressIndicator(Modifier.fillMaxWidth())
        LazyColumn(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(4.dp),contentPadding=PaddingValues(bottom=16.dp)) {
            items(visible,key={it.pkg}) { app ->
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
                    .background(if(app.pkg in selected)Color(0xFF272A31) else Color.Transparent)
                    .clickable(enabled=!locked,role=Role.Checkbox){scope.launch{
                        routingMutex.withLock {
                        val current=store.excludedApps.first().split(',').filter{it.isNotBlank()}.toMutableSet()
                        if(!current.add(app.pkg))current.remove(app.pkg)
                        store.saveExcludedApps(current.sorted().joinToString(","))
                        }
                    }}.padding(12.dp),verticalAlignment=Alignment.CenterVertically) {
                    Image(app.icon,null,Modifier.size(42.dp).clip(RoundedCornerShape(10.dp)))
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(app.name,maxLines=1,overflow=TextOverflow.Ellipsis,style=MaterialTheme.typography.titleMedium)
                        Text(app.pkg,maxLines=1,overflow=TextOverflow.Ellipsis,fontSize=12.sp,color=MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Checkbox(app.pkg in selected,null,enabled=!locked)
                }
            }
        }
    }
}

@Composable
private fun SettingsPage(store:SettingsStore,onLogs:()->Unit,onSetup:()->Unit) {
    val ctx=LocalContext.current;val scope=rememberCoroutineScope()
    var updateState by remember{mutableStateOf("")}
    var checking by remember{mutableStateOf(false)}
    var workers by remember{mutableFloatStateOf(4f)}
    val running by TunnelManager.running.collectAsStateWithLifecycle()
    val cfg=remember{GraphiteConfig.get(ctx)}
    val mode by cfg.role.collectAsStateWithLifecycle()
    val interval by store.updateCheckIntervalHours.collectAsStateWithLifecycle(12)
    LaunchedEffect(Unit){workers=store.vkAccountWorkersPerHash.first().toFloat()}
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal=24.dp),verticalArrangement=Arrangement.spacedBy(16.dp)) {
        Text("Настройки",style=MaterialTheme.typography.headlineLarge)
        GraphitePanel {
            SettingAction(if(mode=="user")"Подписка" else "Мой VPN-сервер",Icons.Outlined.Dns,onSetup)
            SettingAction("Режим: "+if(mode=="admin")"администратор" else "пользователь",Icons.Outlined.ManageAccounts){cfg.setRole("")}
            HorizontalDivider(color=MaterialTheme.colorScheme.outlineVariant)
            SettingAction("Диагностика",Icons.Outlined.Terminal,onLogs)
        }
        if(mode=="admin")GraphitePanel {
            Text("Потоки на звонок",style=MaterialTheme.typography.titleMedium)
            Text(if(mode=="user")"Выдано: ${cfg.calls.value} звонков × ${cfg.workers.value} потоков" else "${workers.toInt()} · рекомендуется 4",style=MaterialTheme.typography.bodyMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
            Slider(value=workers,onValueChange={workers=it},valueRange=1f..8f,steps=6,enabled=!running&&mode!="user",onValueChangeFinished={scope.launch{store.saveVkAccountWorkersPerHash(workers.toInt())}})
        }
        GraphitePanel {
            Row(verticalAlignment=Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Обновления",style=MaterialTheme.typography.titleMedium)
                    Text("Проверять каждые 12 часов",style=MaterialTheme.typography.bodyMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Switch(interval>0,{enabled->scope.launch{store.saveUpdateCheckIntervalHours(if(enabled)12 else -1)}})
            }
            if(updateState.isNotBlank())Text(updateState,Modifier.padding(top=12.dp),style=MaterialTheme.typography.bodyMedium)
            OutlinedButton(enabled=!checking,onClick={
                checking=true
                scope.launch {
                    try {
                        val release=fetchLatestReleaseInfo(BuildConfig.VERSION_NAME,includePrerelease=true)
                        if(release==null)updateState="Не удалось проверить обновления"
                        else if(!isNewerVersion(BuildConfig.VERSION_NAME,release.versionTag))updateState="Установлена последняя версия"
                        else if(release.downloadUrl==null)updateState="Файл обновления ещё не опубликован"
                        else downloadUpdate(ctx,release.downloadUrl,release.versionTag).collect { state ->
                            when(state) {
                                is DownloadState.Downloading -> updateState="Загрузка ${(state.progress*100).toInt()}%"
                                is DownloadState.Finished -> {updateState=if(installApk(ctx,state.file))"Подтвердите установку в Android" else "Разрешите установку для Graphite и вернитесь в приложение"}
                                is DownloadState.Error -> updateState="Ошибка обновления: ${state.message}"
                                else -> Unit
                            }
                        }
                    } catch(e:CancellationException){throw e}
                    catch(e:Exception){updateState=e.message?:"Не удалось проверить обновление"}
                    finally{checking=false}
                }
            },modifier=Modifier.fillMaxWidth().padding(top=12.dp)) {Icon(Icons.Outlined.SystemUpdate,null);Spacer(Modifier.width(8.dp));Text(if(checking)"Проверка…" else "Обновить")}
        }
        Text("Graphite ${BuildConfig.VERSION_NAME}",color=MaterialTheme.colorScheme.onSurfaceVariant,style=MaterialTheme.typography.bodyMedium)
        TextButton(onClick={ctx.startActivity(Intent(Intent.ACTION_VIEW,Uri.parse("https://github.com/aminmagamed738-cloud/graphite-vk")))}){Text("Исходный код · GPLv3")}
        Spacer(Modifier.height(8.dp))
    }
}

@Composable private fun SettingAction(text:String,icon:androidx.compose.ui.graphics.vector.ImageVector,onClick:()->Unit) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable(onClick=onClick).padding(vertical=16.dp),verticalAlignment=Alignment.CenterVertically) {
        Icon(icon,null);Spacer(Modifier.width(12.dp));Text(text,Modifier.weight(1f),style=MaterialTheme.typography.titleMedium);Icon(Icons.Outlined.ChevronRight,null)
    }
}

@Composable
private fun ServerDialog(store:SettingsStore,onDismiss:()->Unit) {
    val scope=rememberCoroutineScope();val ctx=LocalContext.current
    var host by rememberSaveable{mutableStateOf("")};var port by rememberSaveable{mutableStateOf("56000")};var password by remember{mutableStateOf("")};var hashes by rememberSaveable{mutableStateOf("")}
    var error by remember{mutableStateOf("")};var busy by remember{mutableStateOf(false)}
    val running by TunnelManager.running.collectAsStateWithLifecycle()
    val connecting by TunnelManager.isConnecting.collectAsStateWithLifecycle()
    LaunchedEffect(Unit){host=store.peer.first().substringBefore(':');port=store.serverDtlsPort.first().toString();password=store.connectionPassword.first();hashes=store.vkHashes.first()}
    AlertDialog(onDismissRequest=onDismiss,title={Text("Ваш сервер")},text={
        Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(12.dp)) {
            OutlinedTextField(host,{host=it},label={Text("IPv4 или домен")},singleLine=true)
            OutlinedTextField(port,{port=it.filter{c->c.isDigit()}},label={Text("Порт TURN-туннеля")},singleLine=true)
            OutlinedTextField(password,{password=it},label={Text("Пароль WDTT")},singleLine=true,visualTransformation=PasswordVisualTransformation())
            OutlinedTextField(hashes,{hashes=it},label={Text("Ссылки звонков · необязательно")},minLines=2,maxLines=3)
            if(running||connecting)Text("Сначала отключите туннель",color=MaterialTheme.colorScheme.error)
            if(error.isNotBlank())Text(error,color=MaterialTheme.colorScheme.error)
        }
    },confirmButton={TextButton(enabled=!busy&&!running&&!connecting,onClick={
        val p=port.toIntOrNull()
        if(host.isBlank()||host.contains(Regex("[\\s/:]"))||p==null||p !in 1..65535||password.isBlank()){error="Проверьте адрес, порт и пароль";return@TextButton}
        busy=true;scope.launch {
            try {
                store.save(host.trim(),hashes,"",4,"udp",9000)
                store.saveConnectionPassword(password)
                store.savePorts(p,56001,9000);store.saveManualPortsEnabled(true)
                store.saveVkAuthMode("account");store.saveTurnHosts("")
                onDismiss()
            }finally{busy=false}
        }
    }){Text("Сохранить")}},dismissButton={TextButton(onClick=onDismiss){Text("Отмена")}})
}
