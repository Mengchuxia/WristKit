package dev.wristkit.ui

import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.os.SystemClock
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.wristkit.PlatformProfile
import dev.wristkit.wristlive.SourceSettings
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.extra.SuperArrow
import top.yukonga.miuix.kmp.extra.SuperSwitch
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical
import java.text.Collator
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
internal fun LinkageTabScreen(
    insets: PaddingValues,
    scrollModifier: Modifier,
    state: UnifiedConfigState,
    onOpenIslandSources: () -> Unit,
    onRefreshState: () -> Unit,
    onSetTargets: (List<SwitchTarget>, Boolean) -> Unit
) {
    val context = LocalContext.current
    var selectedSubTab by remember { mutableIntStateOf(0) }
    var enabled by remember { mutableStateOf(SourceSettings.isLinkageEnabled(context)) }
    var showBeta by remember { mutableStateOf(false) }
    val canEnable = !state.inProcessMode && !state.loading && state.rootAvailable
        && state.hostInstalled && state.lsposed.isCoreReady && SourceSettings.isSupportedPhone()
    // 勿扰联动与闹钟联动仅小米系提供：OPPO 系实测无法可靠实现，入口直接隐藏。
    val showDnd = remember { PlatformProfile.supportsDndLinkage() }
    val showAlarm = remember { PlatformProfile.supportsAlarmLinkage() }
    val tabs = remember {
        buildList {
            add("实况窗")
            if (showDnd) add("勿扰联动")
            if (showAlarm) add("闹钟联动")
        }
    }

    Box(Modifier.fillMaxSize()) {
        Column(
            Modifier.fillMaxSize().padding(
                top = insets.calculateTopPadding() + 6.dp
            )
        ) {
            Card(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)) {
                SuperSwitch(
                    title = "手表联动总开关",
                    summary = when {
                        state.inProcessMode -> "内置版仅提供界面精简"
                        !SourceSettings.isSupportedPhone() -> "仅支持小米系与 ColorOS 系手机"
                        state.loading -> "正在检查 Root 权限"
                        !state.rootAvailable -> "请授予 Root 权限"
                        !state.hostInstalled || !state.lsposed.isCoreReady -> "请安装华为运动健康并配置 LSPosed 作用域"
                        !enabled -> "默认关闭，开启前请阅读 Beta 使用说明"
                        else -> "已开启 Beta，可分别设置下方功能"
                    },
                    checked = enabled && canEnable,
                    enabled = canEnable,
                    onCheckedChange = { turnOn ->
                        if (turnOn) {
                            showBeta = true
                        } else {
                            SourceSettings.setLinkageEnabled(context, false)
                            enabled = false
                        }
                    }
                )
            }

            if (enabled && canEnable) {
                MiuixBlueTabRow(
                    tabs = tabs,
                    selectedIndex = selectedSubTab,
                    onSelected = { selectedSubTab = it },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)
                )
                val bottomPadding = insets.calculateBottomPadding()
                when (tabs[selectedSubTab]) {
                    "实况窗" -> SuperIslandLiveSubTab(scrollModifier, bottomPadding, state, onOpenIslandSources, onRefreshState)
                    "勿扰联动" -> DndSyncSubTab(scrollModifier, bottomPadding, state, onRefreshState)
                    else -> AlarmLinkageSubTab(scrollModifier, bottomPadding, state, onSetTargets)
                }
            }
        }

        LinkageBetaDialog(
            show = showBeta && canEnable,
            onCancel = { showBeta = false },
            onConfirm = {
                if (canEnable) {
                    SourceSettings.setLinkageEnabled(context, true)
                    enabled = true
                }
                showBeta = false
            }
        )
    }
}

@Composable
private fun LinkageBetaDialog(show: Boolean, onCancel: () -> Unit, onConfirm: () -> Unit) {
    var remaining by remember(show) { mutableIntStateOf(10) }
    LaunchedEffect(show) {
        if (!show) return@LaunchedEffect
        val deadline = SystemClock.elapsedRealtime() + 10_000L
        while (remaining > 0) {
            delay(100L)
            remaining = ((deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0) + 999L)
                .div(1000L).toInt()
        }
    }
    CenteredMiuixDialogHost(show = show, onDismissRequest = onCancel) {
        Text("手表联动 Beta", style = MiuixTheme.textStyles.title3, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(12.dp))
        Text(
            text = "仅供尝鲜。需要已 Root 且框架可用的小米系（HyperOS）或 ColorOS 系（OPPO / OnePlus / realme）手机，" +
                "并通过 LSPosed 启用模块。当前在 FIT 5 Pro 上验证。\n\n" +
                "• 实况窗：小米走超级岛，ColorOS 16 及以上走流体云（Android 16 原生 Live Updates）。" +
                "需开启华为运动健康的通知使用权，具体应用与场景需实测。\n" +
                "• 勿扰联动与闹钟联动目前仅小米系提供；OPPO 系实测无法可靠捕获闹钟响铃、" +
                "勿扰双向同步也未跑通，因此不展示对应入口。",
            style = MiuixTheme.textStyles.body2,
            modifier = Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())
        )
        Spacer(Modifier.height(16.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            ActionButton(text = "取消", onClick = onCancel, modifier = Modifier.weight(1f))
            ActionButton(
                text = if (remaining == 0) "确认开启" else "确认（${remaining}s）",
                onClick = { if (remaining == 0) onConfirm() },
                enabled = remaining == 0,
                primary = true,
                modifier = Modifier.weight(1f)
            )
        }
    }
}

@Composable
private fun AlarmLinkageSubTab(
    scrollModifier: Modifier,
    bottomPadding: Dp,
    state: UnifiedConfigState,
    onSetTargets: (List<SwitchTarget>, Boolean) -> Unit
) {
    val context = LocalContext.current
    val clockTarget = remember { SwitchTarget.Layout("watchlink.enabled", defaultEnabled = true) }
    var calendarAlarm by remember { mutableStateOf(SourceSettings.isCalendarAlarmEnabled(context)) }
    LazyColumn(
        modifier = scrollModifier.fillMaxSize().overScrollVertical(),
        contentPadding = PaddingValues(start = 12.dp, top = 12.dp, end = 12.dp, bottom = 12.dp + bottomPadding)
    ) {
        item {
            Card(Modifier.fillMaxWidth()) {
                SuperSwitch(
                    title = "系统闹钟同步至手表",
                    summary = "需要在 LSPosed 中勾选${PlatformProfile.clockDisplayName()}。修改后重启华为运动健康生效",
                    checked = ConfigStore.isTargetChecked(state, clockTarget),
                    enabled = state.canWrite && state.deskClockInstalled,
                    onCheckedChange = { onSetTargets(listOf(clockTarget), it) }
                )
                // 该 Tab 仅小米系可见（supportsAlarmLinkage），日历闹钟恒可用。
                if (PlatformProfile.supportsAlarmLinkage()) {
                    SuperSwitch(
                        title = "日历闹钟同步至手表",
                        summary = "需要 Android 14+，在 LSPosed 中勾选日历，并在日程开启闹钟提醒",
                        enabled = android.os.Build.VERSION.SDK_INT >= 34 && ConfigStore.isTargetChecked(state, clockTarget),
                        checked = calendarAlarm,
                        onCheckedChange = {
                            calendarAlarm = it
                            SourceSettings.setCalendarAlarmEnabled(context, it)
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun SuperIslandLiveSubTab(
    scrollModifier: Modifier,
    bottomPadding: Dp,
    state: UnifiedConfigState,
    onOpenIslandSources: () -> Unit,
    onRefreshState: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var liveEnabled by remember { mutableStateOf(SourceSettings.isLiveEnabled(context)) }
    var syncAllFocus by remember { mutableStateOf(SourceSettings.isSyncAllFocus(context)) }
    var syncMedia by remember { mutableStateOf(SourceSettings.isSyncMedia(context)) }
    var syncCall by remember { mutableStateOf(SourceSettings.isSyncCall(context)) }

    val allSources = remember(state.loading, state.statusMessage) {
        SourceSettings.list(context).values.toList()
    }
    val checkedCount = remember(allSources, liveEnabled, syncAllFocus) {
        allSources.count { SourceSettings.enabled(context, it.pkg) }
    }
    val hasSystemCatalog = remember(allSources) { SourceSettings.hasXiaomiCatalog(context) }
    val isColoros = remember { PlatformProfile.family() == PlatformProfile.Family.COLOROS }
    // 选项按机型能力显隐，而不是摆一个永远拿不到数据的开关。
    val supportsMediaLive = remember { PlatformProfile.supportsMediaLive() }
    val supportsCatalog = remember { PlatformProfile.hasSourceCatalog() }
    val livePlatformName = if (isColoros) "流体云" else "超级岛"

    LazyColumn(
        modifier = scrollModifier
            .fillMaxSize()
            .overScrollVertical(),
        contentPadding = PaddingValues(top = 4.dp, bottom = 24.dp + bottomPadding)
    ) {
        if (!state.healthNotificationListenerEnabled) {
            item {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 4.dp),
                    insideMargin = PaddingValues(14.dp)
                ) {
                    HomeDocksBanner(
                        title = "未开启运动健康通知使用权",
                        detail = "开启后才能拦截${livePlatformName}通知并转发至手表实况窗",
                        ok = false,
                        actionLabel = if (state.rootAvailable) "一键开启" else "去设置",
                        onAction = {
                            if (state.rootAvailable) {
                                scope.launch {
                                    val ok = ConfigStore.enableHealthNotificationListenerViaRoot(context)
                                    onRefreshState()
                                    if (!ok) openNotificationListenerSettings(context)
                                }
                            } else {
                                openNotificationListenerSettings(context)
                            }
                        }
                    )
                }
                Spacer(Modifier.height(8.dp))
            }
        }

        item { SmallTitle(text = "同步设置") }
        item {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp)
            ) {
                SuperSwitch(
                    title = "启用实况窗",
                    summary = "将${livePlatformName}通知转换为手表实况窗",
                    checked = liveEnabled,
                    onCheckedChange = {
                        liveEnabled = it
                        SourceSettings.setLiveEnabled(context, it)
                    }
                )
                // 同步范围：二选一，比开关更直观——用户一眼知道当前生效模式。
                Text(
                    text = "同步范围",
                    style = MiuixTheme.textStyles.subtitle,
                    color = MiuixTheme.colorScheme.onSurface,
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp)
                )
                Spacer(Modifier.height(8.dp))
                MiuixBlueTabRow(
                    tabs = listOf("全部应用", "仅选中应用"),
                    selectedIndex = if (syncAllFocus) 0 else 1,
                    onSelected = { idx ->
                        syncAllFocus = idx == 0
                        SourceSettings.setSyncAllFocus(context, syncAllFocus)
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp)
                )
                Text(
                    text = if (syncAllFocus) {
                        "自动同步所有检测到卡片的应用，无需勾选"
                    } else {
                        "只同步「选择应用」里勾选的应用，其余忽略"
                    },
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 6.dp)
                )
                Spacer(Modifier.height(4.dp))
                if (supportsMediaLive) {
                    SuperSwitch(
                        title = "媒体播放实况",
                        summary = if (isColoros) "转发哔哩哔哩/抖音/音乐播放卡到手表（探针采集）" else "转发媒体播放超级岛到手表",
                        checked = syncMedia,
                        enabled = liveEnabled,
                        onCheckedChange = {
                            syncMedia = it
                            SourceSettings.setSyncMedia(context, it)
                        }
                    )
                }
                SuperSwitch(
                    title = "通话状态实况",
                    checked = syncCall,
                    enabled = liveEnabled,
                    onCheckedChange = {
                        syncCall = it
                        SourceSettings.setSyncCall(context, it)
                    }
                )
                Text(
                    text = "刷新节奏\n" +
                        "• 只在内容真正变化时更新：标题、状态、进度一变立刻推，内容不变就不推，" +
                        "与${livePlatformName}自己的下发节奏一致。\n" +
                        "• 倒计时和秒表不显示会走的秒数，改写固定时刻（如「预计 14:32 结束」" +
                        "「22:15 起」）。手表拿到的是静态文字、不会自己跳秒，" +
                        "而固定时刻渲染一次就永久正确，所以这类卡片全程只推一两次；" +
                        "进入最后一分钟会再提示一次「即将结束」。",
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 12.dp)
                )
            }
            Spacer(Modifier.height(12.dp))
        }

        item { SmallTitle(text = "来源应用") }
        item {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp)
            ) {
                SuperArrow(
                    title = "选择应用",
                    summary = if (syncAllFocus) {
                        "全部应用模式，关掉开关 = 屏蔽该应用"
                    } else {
                        "已选 $checkedCount / ${allSources.size} 个"
                    },
                    onClick = onOpenIslandSources
                )
                if (supportsCatalog) {
                    // 超级岛来源名单是小米专属能力，ColorOS 没有对等目录可刷新。
                    SuperArrow(
                        title = "刷新系统超级岛名单",
                        summary = if (hasSystemCatalog) "已同步系统名单" else "打开小米焦点通知页自动获取",
                        onClick = { openXiaomiFocusSettings(context) }
                    )
                }
            }
            Spacer(Modifier.height(12.dp))
        }

    }
}

@Composable
internal fun SuperIslandSourcesSubPage(
    onBack: () -> Unit
) {
    val context = LocalContext.current
    var searchQuery by remember { mutableStateOf("") }
    var selectedFilter by remember { mutableIntStateOf(0) }
    var catalogTick by remember { mutableIntStateOf(0) }
    val enabledMap = remember { mutableStateMapOf<String, Boolean>() }

    val allSources = remember(catalogTick) {
        val collator = Collator.getInstance(Locale.SIMPLIFIED_CHINESE)
        val list = SourceSettings.list(context).values.sortedWith { a, b ->
            collator.compare(a.title, b.title)
        }
        list.forEach { src ->
            // 显示生效态：全部应用模式下「从未设置」按开启显示（默认转发），
            // 用户关掉后才显示关闭——开关状态和实际转发行为保持一致。
            enabledMap[src.pkg] = SourceSettings.effectiveEnabled(context, src.pkg)
        }
        list
    }

    LaunchedEffect(Unit) {
        catalogTick++
    }

    // 分类标签按平台改名：小米叫超级岛，ColorOS 叫流体云；媒体分类两个平台都可用。
    val isColoros = remember { PlatformProfile.family() == PlatformProfile.Family.COLOROS }
    val liveName = if (isColoros) "流体云" else "超级岛"
    val filterTabs = remember {
        listOf("全部", "已启用", "服务卡", "媒体")
    }
    val filteredSources = remember(allSources, searchQuery, selectedFilter, enabledMap.toMap()) {
        val q = searchQuery.trim().lowercase(Locale.ROOT)
        allSources.filter { src ->
            val matchQuery = q.isEmpty()
                || src.title.lowercase(Locale.ROOT).contains(q)
                || src.pkg.lowercase(Locale.ROOT).contains(q)
            val matchFilter = when (selectedFilter) {
                1 -> enabledMap[src.pkg] == true
                2 -> (src.categories and (SourceSettings.FOCUS or SourceSettings.OBSERVED or SourceSettings.SYSTEM)) != 0
                3 -> (src.categories and (SourceSettings.MEDIA or SourceSettings.CALL)) != 0
                else -> true
            }
            matchQuery && matchFilter
        }
    }

    val totalChecked = enabledMap.values.count { it }

    CollapsingPage(
        title = "选择应用",
        onBack = onBack
    ) { insets, scrollModifier ->
        LazyColumn(
            modifier = scrollModifier
                .fillMaxSize()
                .consumeWindowInsets(insets)
                .overScrollVertical(),
            contentPadding = pageContentPadding(insets),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // 说明卡：用户第一次进来知道列表怎么来的、开关什么时候生效。
            item(key = "help") {
                val syncAll = SourceSettings.isSyncAllFocus(context)
                SectionCard {
                    Text(
                        text = "应用会在产生第一张卡片时自动出现在这里，无需手动添加。" +
                            "时钟、外卖、打车等常用应用已默认开启。\n" +
                            if (syncAll) {
                                "当前是「全部应用」模式：默认同步所有应用，" +
                                    "关掉某个开关 = 屏蔽该应用（含京东/美团这类跳转服务卡）。改动立即生效。"
                            } else {
                                "当前是「仅选中应用」模式：打开开关 = 转发到手表，关闭 = 忽略。改动立即生效。"
                            },
                        style = MiuixTheme.textStyles.body2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                    )
                }
            }
            item(key = "filter_card") {
                SectionCard {
                    TextField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it },
                        label = "搜索应用名称或包名",
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(10.dp))
                    MiuixBlueTabRow(
                        tabs = filterTabs,
                        selectedIndex = selectedFilter,
                        onSelected = { selectedFilter = it },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(10.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        ActionButton(
                            text = "全选（${filteredSources.size}）",
                            enabled = filteredSources.isNotEmpty(),
                            onClick = {
                                filteredSources.forEach { s ->
                                    enabledMap[s.pkg] = true
                                    SourceSettings.setEnabled(context, s.pkg, true)
                                }
                            },
                            modifier = Modifier.weight(1f)
                        )
                        ActionButton(
                            text = "清空",
                            enabled = filteredSources.isNotEmpty(),
                            onClick = {
                                filteredSources.forEach { s ->
                                    enabledMap[s.pkg] = false
                                    SourceSettings.setEnabled(context, s.pkg, false)
                                }
                            },
                            modifier = Modifier.weight(1f)
                        )
                    }
                    if (filteredSources.size < allSources.size) {
                        Text(
                            text = "按钮作用于当前筛选出的 ${filteredSources.size} 个应用",
                            style = MiuixTheme.textStyles.body2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            modifier = Modifier.padding(top = 6.dp)
                        )
                    }
                }
            }

            item(key = "count_title") {
                SmallTitle(
                    text = "应用列表（显示 ${filteredSources.size} · 已选 $totalChecked）",
                    insideMargin = PaddingValues(horizontal = 12.dp, vertical = 2.dp)
                )
            }

            item(key = "app_list") {
                Card(modifier = Modifier.fillMaxWidth()) {
                    if (filteredSources.isEmpty()) {
                        BasicComponent(
                            title = "暂无匹配应用",
                            summary = if (isColoros) {
                                "请更换搜索关键词；流体云来源由系统在应用首次推卡时自动登记"
                            } else {
                                "请更换搜索关键词或在上一页刷新系统超级岛名单"
                            }
                        )
                    } else {
                        filteredSources.forEach { src ->
                            SuperSwitch(
                                title = src.title,
                                summary = "${categoryBadge(src.categories, liveName)} · ${src.pkg}",
                                checked = enabledMap[src.pkg] == true,
                                onCheckedChange = { next ->
                                    enabledMap[src.pkg] = next
                                    SourceSettings.setEnabled(context, src.pkg, next)
                                }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DndSyncSubTab(
    scrollModifier: Modifier,
    bottomPadding: Dp,
    state: UnifiedConfigState,
    onRefreshState: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var dndMode by remember { mutableIntStateOf(SourceSettings.getDndMode(context)) }
    var phoneDndOn by remember { mutableStateOf(SourceSettings.isPhoneDndActive(context)) }
    var policyGranted by remember { mutableStateOf(SourceSettings.hasDndPolicyAccess(context)) }
    var lastDir by remember { mutableStateOf(SourceSettings.getLastDndSyncDir(context)) }
    var lastTime by remember { mutableStateOf(SourceSettings.getLastDndSyncTime(context)) }
    var lastState by remember { mutableIntStateOf(SourceSettings.getLastDndSyncState(context)) }
    var status by remember { mutableStateOf(SourceSettings.getDndStatus(context)) }
    var passApps by remember { mutableStateOf(SourceSettings.getDndPassApps(context)) }
    var showPassPicker by remember { mutableStateOf(false) }

    val refreshLocal: () -> Unit = {
        dndMode = SourceSettings.getDndMode(context)
        phoneDndOn = SourceSettings.isPhoneDndActive(context)
        policyGranted = SourceSettings.hasDndPolicyAccess(context)
        lastDir = SourceSettings.getLastDndSyncDir(context)
        lastTime = SourceSettings.getLastDndSyncTime(context)
        lastState = SourceSettings.getLastDndSyncState(context)
        status = SourceSettings.getDndStatus(context)
    }

    val prefs = remember(context) { context.getSharedPreferences("sources", Context.MODE_PRIVATE) }
    DisposableEffect(prefs) {
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key?.startsWith("dnd.") == true) refreshLocal()
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    val statusText = when (status) {
        "phone_permission" -> "请授予勿扰控制权限"
        "phone_failed" -> "手机系统未应用手表的勿扰状态"
        else -> ""
    }
    val lastSyncText = remember(lastDir, lastTime, lastState) {
        if (lastDir != "watch_to_phone" || lastTime <= 0L) "暂无记录"
        else {
            val stateText = if (lastState == 1) "开启" else "关闭"
            val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(lastTime))
            "手机已$stateText · $ts"
        }
    }
    val needsPolicyAccess = dndMode == SourceSettings.DND_WATCH_TO_PHONE

    LazyColumn(
        modifier = scrollModifier
            .fillMaxSize()
            .overScrollVertical(),
        contentPadding = PaddingValues(top = 4.dp, bottom = 24.dp + bottomPadding)
    ) {
        if (needsPolicyAccess && !policyGranted) {
            item {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 4.dp),
                    insideMargin = PaddingValues(14.dp)
                ) {
                    HomeDocksBanner(
                        title = "未授予勿扰控制权限",
                        detail = "手表同步勿扰至手机需要勿扰控制权限",
                        ok = false,
                        actionLabel = if (state.rootAvailable) "一键开启" else "去设置",
                        onAction = {
                            if (state.rootAvailable) {
                                scope.launch {
                                    val ok = ConfigStore.grantDndPolicyViaRoot(context)
                                    refreshLocal()
                                    onRefreshState()
                                    if (!ok) openDndPolicySettings(context)
                                }
                            } else {
                                openDndPolicySettings(context)
                            }
                        }
                    )
                }
                Spacer(Modifier.height(8.dp))
            }
        }

        item { SmallTitle(text = "勿扰联动") }
        item {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp)
            ) {
                SuperSwitch(
                    title = "手表同步勿扰至手机",
                    summary = "在手表切换免打扰，手机跟随",
                    checked = dndMode == SourceSettings.DND_WATCH_TO_PHONE,
                    onCheckedChange = { checked ->
                        val mode = if (checked) SourceSettings.DND_WATCH_TO_PHONE else SourceSettings.DND_OFF
                        SourceSettings.setDndMode(context, mode)
                        refreshLocal()
                    }
                )
                SuperArrow(
                    title = "勿扰时仍推送到手表",
                    summary = if (passApps.isEmpty()) {
                        "未选择：勿扰期间全部拦截"
                    } else {
                        "已选 ${passApps.size} 个应用，勿扰期间照常推送"
                    },
                    onClick = { showPassPicker = true }
                )
                BasicComponent(
                    title = "手机勿扰状态",
                    endActions = {
                        Text(
                            text = if (phoneDndOn) "已开启" else "未开启",
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            style = MiuixTheme.textStyles.body2
                        )
                    }
                )
                if (statusText.isNotEmpty()) {
                    BasicComponent(title = "联动状态", summary = statusText)
                }
                BasicComponent(
                    title = "最近联动记录",
                    endActions = {
                        Text(
                            text = lastSyncText,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            style = MiuixTheme.textStyles.body2
                        )
                    }
                )
            }
            Spacer(Modifier.height(12.dp))
            if (showPassPicker) {
                DndPassPickerDialog(
                    selected = passApps,
                    onToggle = { pkg ->
                        val next = passApps.toMutableSet()
                        if (!next.add(pkg)) next.remove(pkg)
                        passApps = next
                        SourceSettings.setDndPassApps(context, next)
                    },
                    onDismiss = { showPassPicker = false }
                )
            }
        }

        item { SmallTitle(text = "快捷操作") }
        item {
            SectionCard(
                modifier = Modifier.padding(horizontal = 12.dp)
            ) {
                ActionButton(
                    text = "刷新当前状态",
                    onClick = {
                        refreshLocal()
                        onRefreshState()
                        Toast.makeText(context, "已刷新", Toast.LENGTH_SHORT).show()
                    }
                )
            }
        }
    }
}

/**
 * 勿扰穿透应用选择器。
 *
 * 用 Dialog 承载而不是内嵌展开，因为宿主页面本身是 LazyColumn，
 * 嵌套一个可滚动的 LazyColumn 会触发无限高度约束。
 */
@Composable
private fun DndPassPickerDialog(
    selected: Set<String>,
    onToggle: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    var query by remember { mutableStateOf("") }
    val apps = remember {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        runCatching {
            pm.queryIntentActivities(intent, 0)
                .mapNotNull { it.activityInfo?.applicationInfo }
                .distinctBy { it.packageName }
                .filter { it.packageName != context.packageName }
                .map { it.packageName to pm.getApplicationLabel(it).toString() }
                .sortedWith(compareBy(Collator.getInstance(Locale.SIMPLIFIED_CHINESE)) { it.second })
        }.getOrDefault(emptyList())
    }
    val filtered = remember(apps, query) {
        if (query.isBlank()) apps
        else apps.filter { it.second.contains(query, true) || it.first.contains(query, true) }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Card(Modifier.padding(20.dp).fillMaxWidth().height(520.dp)) {
            Column(Modifier.fillMaxSize().padding(12.dp)) {
                Text(text = "勿扰时仍推送到手表", style = MiuixTheme.textStyles.title3)
                Text(
                    text = "手机进入勿扰后，所选应用的通知仍会推送到手表。",
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                )
                Spacer(Modifier.height(8.dp))
                TextField(
                    value = query,
                    onValueChange = { query = it },
                    label = "搜索应用名称或包名",
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(8.dp))
                LazyColumn(Modifier.weight(1f)) {
                    items(filtered.size) { index ->
                        val (pkg, label) = filtered[index]
                        SuperSwitch(
                            title = label,
                            summary = pkg,
                            checked = selected.contains(pkg),
                            onCheckedChange = { onToggle(pkg) }
                        )
                    }
                }
                ActionButton(text = "完成", onClick = onDismiss)
            }
        }
    }
}

private fun categoryBadge(categories: Int, liveName: String = "超级岛"): String {
    val parts = mutableListOf<String>()
    // 内容类型优先展示（用户关心的是"什么卡"，不是"怎么被发现的"）。
    if ((categories and SourceSettings.MEDIA) != 0) parts.add("媒体")
    if ((categories and SourceSettings.CALL) != 0) parts.add("通话")
    if ((categories and SourceSettings.FOCUS) != 0) parts.add("服务")
    // 发现渠道放后面，只在没有内容类型时兜底显示。
    if (parts.isEmpty()) {
        if ((categories and SourceSettings.SYSTEM) != 0) parts.add("自动发现")
        else if ((categories and SourceSettings.OBSERVED) != 0) parts.add("自动发现")
    }
    return if (parts.isEmpty()) "自动发现" else parts.joinToString(" · ")
}

internal fun openXiaomiFocusSettings(context: Context) {
    val ok = runCatching {
        context.startActivity(
            Intent("miui.settings.FOCUS_NOTIFICATION_SETTINGS")
                .putExtra("display_type", 5)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        true
    }.getOrDefault(false)
    if (!ok) {
        Toast.makeText(context, "未找到小米超级岛焦点通知设置页", Toast.LENGTH_SHORT).show()
    }
}

internal fun openDndPolicySettings(context: Context) {
    val ok = runCatching {
        context.startActivity(
            Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        true
    }.getOrDefault(false)
    if (!ok) {
        Toast.makeText(context, "无法打开系统勿扰权限设置", Toast.LENGTH_SHORT).show()
    }
}

internal fun openNotificationListenerSettings(context: Context) {
    runCatching {
        context.startActivity(
            Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }.onFailure {
        Toast.makeText(context, "无法打开通知使用权设置", Toast.LENGTH_SHORT).show()
    }
}
