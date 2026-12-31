package site.litzs.pulse

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import site.litzs.pulse.data.*
import site.litzs.pulse.reader.IncomingBook
import site.litzs.pulse.rss.BriefDocument
import site.litzs.pulse.rss.BriefNotices
import site.litzs.pulse.rss.BriefSource
import site.litzs.pulse.ui.*
import site.litzs.pulse.ui.theme.ChajianTheme
import site.litzs.pulse.widget.CardEditor
import site.litzs.pulse.widget.BeeWidget
import site.litzs.pulse.widget.Face
import site.litzs.pulse.widget.WidgetLibrary
import site.litzs.pulse.widget.RefreshPlan
import site.litzs.pulse.widget.SourceSchedule
import site.litzs.pulse.widget.canPoll

private data class Launch(
    val target: Destination,
    val widgetId: Int,
    val serial: Long,
    val book: android.net.Uri? = null,
    val bookMime: String? = null,
    val ruleLink: String? = null,
    val sharedText: SharedText? = null,
    val briefToken: String? = null,
    val articleToken: String? = null,
    val beeQuick: Boolean = false,
    val beeLocal: Boolean = false,
    val beeTarget: Int = 0,
)

/** One delivery to the unlocked UI. Never replay a private link after re-entering the phone gate. */
private class SharedText(private var pending: String?) {
    fun take(): String? = pending.also { pending = null }
}

class MainActivity : ComponentActivity() {
    companion object {
        const val ACTION_TOOLS = "site.litzs.pulse.OPEN_COMPUTER_TOOLS"
    }

    private var launchTarget by mutableStateOf<Launch?>(null)

    internal val pageKeys = site.litzs.pulse.reader.ReadingKeyDispatcher()

    override fun onStop() {
        if (!isChangingConfigurations) site.litzs.pulse.reader.PrivateShelf.lock()
        super.onStop()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        LauncherIcons.recoverLegacy(this, intent?.component)
        enableEdgeToEdge(
            statusBarStyle =
                SystemBarStyle.light(
                    android.graphics.Color.TRANSPARENT,
                    android.graphics.Color.TRANSPARENT,
                )
        )
        site.litzs.pulse.widget.RefreshPlan.entries.forEach { it.schedule(this) }
        site.litzs.pulse.rss.ReaderSchedule.reconcile(this)
        site.litzs.pulse.rss.ReaderCards.redraw(this)
        if (savedInstanceState == null) accept(intent)
        if (intent.isTextShare()) setIntent(intent.cloneFilter())
        setContent { ChajianTheme { PhoneGate { RemoteControlApp(launchTarget = launchTarget) } } }
    }

    private fun Intent.isTextShare() = action == Intent.ACTION_SEND &&
        type?.substringBefore(';')?.trim().equals("text/plain", true)

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // A share is a one-time delivery. Keep the original activity launch identity.
        if (!intent.isTextShare()) setIntent(intent)
        accept(intent)
    }

    private fun accept(intent: Intent) {
        val source = runCatching {
            when (intent.action) {
                Intent.ACTION_VIEW -> intent.data
                Intent.ACTION_SEND -> if (IncomingBook.mime(intent.type) == "application/epub+zip")
                    (androidx.core.content.IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, android.net.Uri::class.java)
                        ?: intent.clipData?.takeIf { it.itemCount == 1 }?.getItemAt(0)?.uri)
                    else null
                else -> null
            }?.takeIf {
                it.scheme == "content" && !it.authority.isNullOrBlank() &&
                    it.authority?.substringAfterLast('@')?.startsWith(packageName) == false
            }
        }.getOrNull()
        val ruleLink = intent.dataString?.takeIf { link ->
            intent.action==Intent.ACTION_VIEW && link.length <= 12_288 && link.startsWith("legado://import/",true) &&
                runCatching { site.litzs.pulse.reader.RuleLinks.parse(link) }.isSuccess
        }
        val shared = if (intent.isTextShare()) {
            runCatching {
                intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.takeIf { it.length in 1..65_536 }?.toString()
            }.getOrNull()
        } else null
        val briefNotice = site.litzs.pulse.rss.BriefNotices.isNotice(intent)
        val briefToken = site.litzs.pulse.rss.BriefNotices.tokenFrom(intent)
        val articleToken = site.litzs.pulse.rss.ReaderCards.consumeArticle(intent)
        val target = when {
            source != null || ruleLink != null -> Destination.BOOKS
            shared != null -> Destination.INTERESTS
            articleToken != null -> if (Part.READ_YOU.enabled(this)) Destination.READ_YOU else Destination.SETTINGS
            briefNotice -> if (Part.READ_YOU.enabled(this)) Destination.READ_YOU else Destination.SETTINGS
            site.litzs.pulse.rss.ReaderCards.consume(intent) -> Destination.READ_YOU
            intent.action == BeeWidget.NEW || intent.action == BeeWidget.OPEN ->
                if (Part.BEECOUNT.enabled(this)) Destination.BEECOUNT else Destination.SETTINGS
            else -> Destination.fromAction(intent.action)
        }
        if (target != Destination.HOME)
            launchTarget =
                Launch(
                    target,
                    intent.getIntExtra(android.appwidget.AppWidgetManager.EXTRA_APPWIDGET_ID, 0),
                    android.os.SystemClock.elapsedRealtimeNanos(),
                    source,
                    source?.let { IncomingBook.mime(intent.type) },
                    ruleLink,
                    shared?.takeIf { Part.INTERESTS.enabled(this) }?.let(::SharedText),
                    briefToken = briefToken,
                    articleToken = articleToken,
                    beeQuick = intent.action == BeeWidget.NEW,
                    beeLocal = intent.action == BeeWidget.OPEN,
                    beeTarget = intent.getIntExtra(BeeWidget.TARGET, 0).takeIf { it in 1..10 } ?: 0,
                )
    }
}

@Composable
private fun RemoteControlApp(
    appViewModel: AppViewModel = viewModel(),
    pulse: PulseViewModel = viewModel(),
    launchTarget: Launch?,
) {
    val context = LocalContext.current
    val revision by Part.revision.collectAsStateWithLifecycle()
    val activeParts = remember(revision) { Part.active(context) }
    val roots = remember(activeParts,revision){ ModuleLayout.visible(context,activeParts) }
    var node by rememberSaveable { mutableStateOf("") }
    var selectedProvider by rememberSaveable { mutableStateOf<String?>(null) }
    var path by rememberSaveable {
        mutableStateOf<List<String>>(arrayListOf(Destination.HOME.name))
    }
    val tab = Destination.valueOf(path.last())
    var beeQuick by remember { mutableLongStateOf(0L) }
    var beeTarget by remember { mutableStateOf(0) }
    LaunchedEffect(tab) { if (tab != Destination.BEECOUNT) beeQuick = 0L }
    LaunchedEffect(activeParts) { if(Part.MUSIC in activeParts)LitzPlayer.restore(context) }
    val musicWindow = rememberSaveable(saver = MusicWindow.saver) { MusicWindow() }
    var incomingBook by rememberSaveable { mutableStateOf<android.net.Uri?>(null) }
    var incomingRule by remember { mutableStateOf<String?>(null) }
    var sharedText by remember { mutableStateOf<String?>(null) }
    var pendingBrief by remember { mutableStateOf<BriefDocument?>(null) }
    var pendingArticle by remember { mutableStateOf<String?>(null) }
    var homeTarget by remember { mutableStateOf<HomeUpdateTarget?>(null) }
    var incomingMime by rememberSaveable { mutableStateOf<String?>(null) }
    var followWidget by rememberSaveable { mutableIntStateOf(0) }
    var bookWidget by rememberSaveable { mutableIntStateOf(0) }
    var bookEntry by rememberSaveable { mutableLongStateOf(0L) }
    val open: (Destination) -> Unit = { dest ->
        if (dest != Destination.BOOKS) followWidget = 0
        if (dest == Destination.READING) {
            bookWidget = 0
            bookEntry++
        }
        val index = path.indexOf(dest.name)
        path =
            when {
                dest == Destination.HOME -> arrayListOf(dest.name)
                dest in roots -> arrayListOf(Destination.HOME.name, dest.name)
                else -> ArrayList(if (index >= 0) path.take(index + 1) else path + dest.name)
            }
    }
    val savedScreens = rememberSaveableStateHolder()
    var trafficWidget by rememberSaveable { mutableIntStateOf(0) }
    var cardId by rememberSaveable { mutableIntStateOf(0) }
    var duplicate by rememberSaveable { mutableStateOf(false) }
    var template by rememberSaveable { mutableStateOf(Face.ORBIT.name) }
    var editorKey by rememberSaveable { mutableLongStateOf(0L) }
    val editCard: (Int, Boolean, Face) -> Unit = { id, copy, face ->
        savedScreens.removeState("CARD-$editorKey")
        editorKey++
        cardId = id
        duplicate = copy
        template = face.name
        open(Destination.CARD)
    }
    val scope = rememberCoroutineScope()
    val motion = rememberReturnMotion(path)
    val haptics = LocalHapticFeedback.current
    val changeTab: (Destination) -> Unit = { dest ->
        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        open(dest)
    }
    val slide=remember { TabMotion(scope) }
    val rootTab=if(tab in listOf(Destination.VIDEOS,Destination.HEALTH) && Destination.RSS in roots && path.size==2)Destination.RSS else tab
    val rootActive=rootTab in roots
    val slideTarget=slide.preview
    LaunchedEffect(tab,roots){slide.reset()}
    fun pop(expected: List<String>) {
        if (expected.size > 1 && path == expected) path = ArrayList(expected.dropLast(1))
    }
    val back: () -> Unit = {
        val expected = path
        if (expected.size > 1) motion.complete { pop(expected) }
    }
    LaunchedEffect(launchTarget) {
        launchTarget?.let {
            homeTarget = null
            beeTarget = it.beeTarget
            beeQuick = when {
                Part.BEECOUNT !in activeParts -> 0L
                it.beeQuick -> it.serial
                it.beeLocal -> -it.serial
                else -> 0L
            }
            sharedText = it.sharedText?.take()?.takeIf { Part.INTERESTS in activeParts }
            incomingRule = it.ruleLink?.takeIf { Part.READER in activeParts }
            incomingMime = it.bookMime
            incomingBook = it.book?.takeIf { Part.READER in activeParts }
            if (it.target == Destination.READING) {
                bookWidget = it.widgetId
                bookEntry = it.serial
            }
            followWidget = if (it.target == Destination.BOOKS && it.widgetId > 0 &&
                it.book == null && it.ruleLink == null && Part.READER in activeParts) it.widgetId else 0
            trafficWidget = if (it.target == Destination.WIDGETS) it.widgetId else 0
            if (it.target == Destination.CARD) {
                cardId = it.widgetId
                template = Face.ORBIT.name
                duplicate = false
                editorKey = it.serial
                path =
                    arrayListOf(
                        Destination.HOME.name,
                        Destination.WIDGETS.name,
                        Destination.CARD.name,
                    )
            } else if (it.target == Destination.HOME) path = arrayListOf(Destination.HOME.name)
            else path = arrayListOf(Destination.HOME.name, it.target.name)
        }
    }
    val briefDestination by rememberUpdatedState(tab)
    LaunchedEffect(launchTarget?.serial) {
        val token = launchTarget?.briefToken
        if (token == null) {
            pendingBrief = null
            return@LaunchedEffect
        }
        val document = withContext(Dispatchers.IO) { BriefNotices.claim(context, token) }
        if (document != null) withFrameNanos { }
        pendingBrief = document?.takeIf { briefDestination == Destination.READ_YOU }
    }
    LaunchedEffect(launchTarget?.serial) {
        val token = launchTarget?.articleToken
        if (token == null) {
            pendingArticle = null
            return@LaunchedEffect
        }
        pendingArticle = withContext(Dispatchers.IO) {
            site.litzs.pulse.rss.ReaderCards.claimTarget(context, token)
        }?.takeIf { launchTarget?.target == Destination.READ_YOU && Part.READ_YOU in activeParts }
    }
    LaunchedEffect(tab, activeParts) {
        if (tab !in listOf(Destination.READ_YOU, Destination.INTERESTS) || !activeParts.accessible(tab)) {
            homeTarget = null
        }
        if (tab != Destination.READ_YOU || Part.READ_YOU !in activeParts) {
            pendingBrief = null
            pendingArticle = null
        }
    }
    val readerAccountsRevision by site.litzs.pulse.rss.ReaderSchedule.accountsChanged.collectAsStateWithLifecycle()
    LaunchedEffect(readerAccountsRevision) {
        (homeTarget as? HomeUpdateTarget.Article)?.let {
            if (site.litzs.pulse.rss.ReaderSchedule.owner(context) != it.account) homeTarget = null
        }
        pendingBrief = pendingBrief?.takeIf { BriefSource.isCurrentAccount(context, it.account) }
        pendingArticle = null
    }
    incomingRule?.takeIf { Part.READER in activeParts && tab == Destination.BOOKS }?.let { link ->
        key(launchTarget?.serial) { RuleSubscriptions(link,openBook={ book ->
            ReaderStore.rememberAt(context,ReaderStore.progress(context,book),opened=true)
            incomingRule=null
            open(Destination.READING)
        }) { incomingRule=null } }
    }
    incomingBook?.let { uri ->
        if (Part.READER in activeParts && tab == Destination.BOOKS)
            key(uri, incomingMime) {
                ReceiveBook(uri, incomingMime, { incomingBook = null }) {
                    incomingBook = null
                    open(Destination.READING)
                }
            }
    }
    val currentPath = path
    FollowBack(motion, enabled = path.size > 1, start = {
        if (slide.preview != null) slide.reset()
    }) { pop(currentPath) }
    var tool by rememberSaveable { mutableIntStateOf(0) }
    val ui by appViewModel.ui.collectAsStateWithLifecycle()
    val settings by appViewModel.settings.collectAsStateWithLifecycle()
    val status by pulse.ui.collectAsStateWithLifecycle()
    val owner = LocalLifecycleOwner.current
    val profile = settings.pairing
    if (!settings.loaded) {
        StartingPanel()
        return
    }
    val rssRevision by site.litzs.pulse.widget.RefreshPlan.changed.collectAsStateWithLifecycle()
    // An upgrade can retain a valid signing key and monitor URL but lack a separate service URL.
    // Recovery stays off the gate: an offline phone can immediately open all local content.
    var awaitingProfile by remember(profile?.url) { mutableStateOf(profile != null && !settings.servicesReady) }
    LaunchedEffect(owner, profile, activeParts, settings.servicesReady) {
        if (profile == null || settings.servicesReady || activeParts.none { it in
            setOf(Part.DEVICES, Part.AI, Part.RSS, Part.READ_YOU, Part.MUSIC, Part.TOOLS, Part.BLOG) }) return@LaunchedEffect
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            val repo = SettingsRepository(context)
            var retry = 60_000L
            while (!ConnectionRecovery.restore(repo)) {
                delay(retry)
                retry = (retry * 2).coerceAtMost(300_000L)
            }
        }
    }
    LaunchedEffect(profile, settings.servicesReady) {
        SourceSchedule.reconcile(context)
        if (awaitingProfile && settings.servicesReady) {
            site.litzs.pulse.rss.ReaderSchedule.reconcile(context)
            site.litzs.pulse.rss.ReaderCards.redraw(context)
            awaitingProfile = false
            if (Part.AI in activeParts && tab != Destination.AI &&
                RefreshPlan.QUOTA.clock(context).let { it.periodSeconds > 0 && it.canPoll(context) }) {
                try {
                    QuotaService(context).refreshVisible()
                    if (QuotaAlerts.enabled(context)) QuotaAlerts.evaluate(context)
                    site.litzs.pulse.widget.QuotaWidgetProvider.update(context)
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { /* retain the most recent reading */ }
            }
        }
    }
    LaunchedEffect(owner, tab, profile, activeParts, rssRevision, settings.servicesReady) {
        val rssClock = RefreshPlan.RSS.clock(context)
        val deviceClock = RefreshPlan.DEVICES.clock(context)
        val queueClock = RefreshPlan.MUSIC.clock(context)
        if (profile != null && activeParts.accessible(tab))
            owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                try {
                    if (settings.servicesReady && tab in listOf(Destination.HOME, Destination.LIBRARY)) {
                        val now = System.currentTimeMillis() / 1000
                        if (
                            Part.RSS in activeParts &&
                                    rssClock.periodSeconds > 0 && rssClock.canPoll(context) &&
                                    now - Highlights.get(context, Part.RSS).at >= rssClock.periodSeconds
                        )
                            launch { pulse.loadFeeds(profile) }
                        if (
                            Part.MUSIC in activeParts &&
                                    queueClock.periodSeconds > 0 && queueClock.canPoll(context) &&
                                    now - Highlights.get(context, Part.MUSIC).at >= queueClock.periodSeconds
                        )
                            launch {
                                try {
                                    Highlights.music(
                                        context,
                                        Station.call(profile, "/music/status"),
                                    )
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (_: Exception) {}
                            }
                    }
                    if (
                        Part.DEVICES in activeParts &&
                            tab in
                                listOf(
                                    Destination.HOME,
                                    Destination.DEVICES,
                                    Destination.MANAGE,
                                    Destination.DETAIL,
                                    Destination.TOOLS,
                                    Destination.CONNECTION,
                                )
                    ) {
                            val prior = !context.getSharedPreferences("refresh", 0).contains("clock-DEVICES")
                            val seconds = if (prior && !deviceClock.manual) {
                                if (tab == Destination.HOME) 20 else 10
                            } else deviceClock.periodSeconds
                            while (seconds > 0) {
                                if (deviceClock.canPoll(context)) pulse.loadNodes(profile)
                                if (tab == Destination.CONNECTION) break
                                delay(seconds * 1000L)
                            }
                    } else if (settings.servicesReady && tab.part == Part.RSS) {
                        pulse.useSavedFeeds()
                        launch { pulse.followScheduledFeeds() }
                        val sources = SourceSchedule.all(context)
                        while (true) {
                            val seconds = SourceSchedule.foregroundSeconds(context, rssClock, sources)
                            if (seconds == 0) {
                                if (rssClock.periodSeconds == 0 && sources.none { it.clock.periodSeconds > 0 }) break
                                delay(60_000L)
                                continue
                            }
                            val age = System.currentTimeMillis() / 1000 - Highlights.get(context, Part.RSS).at
                            if (age >= seconds || age < 0) {
                                pulse.loadFeeds(profile)
                                delay(seconds * 1000L)
                            } else delay((seconds - age) * 1000L)
                        }
                    }
                } finally {
                    pulse.markCached()
                }
            }
    }
    UpdateNotice(open)
    val musicAllowed = Part.MUSIC in activeParts
    val showMusicBar = musicAllowed && tab !in setOf(Destination.READING, Destination.CARD)
    LaunchedEffect(musicAllowed) { if (!musicAllowed) { musicWindow.close(); musicWindow.reveal() } }
    CompositionLocalProvider(LocalParts provides activeParts, LocalDock provides roots, LocalMusicWindow provides musicWindow) {
        val previewing = motion.active
        Column(Modifier.fillMaxSize().background(Paper)){
        GlobalPlayback(musicWindow, rootActive, musicPage = tab == Destination.MUSIC,
            enabled = showMusicBar, modifier = Modifier.weight(1f)) {
        Box(Modifier.fillMaxSize().background(Paper)
            .then(if (rootActive && !previewing) Modifier.tabMotion(rootTab,roots,slide,changeTab) else Modifier)) {
            val visible = if (rootActive&&slideTarget!=null&&slideTarget!=tab) listOf(slideTarget.name,tab.name)
                else if (previewing && path.size>1) path.takeLast(2) else path.takeLast(1)
            visible.forEach { route ->
                key(route) {
                    val tab = Destination.valueOf(route)
                    val behind = route != path.last()
                    val layer = Modifier.fillMaxSize().graphicsLayer {
                        val frame = if (slideTarget != null && rootActive) slideFrame(slide.distance,slide.side,behind)
                            else returnFrame(motion.fraction, motion.edge, behind)
                        translationX = size.width * frame.x
                        translationY = size.height * frame.y
                        scaleX = frame.scale
                        scaleY = frame.scale
                        alpha = frame.opacity
                        clip = frame.corners > 0f
                        shape = if (clip) RoundedCornerShape(frame.corners.dp) else androidx.compose.ui.graphics.RectangleShape
                        shadowElevation = frame.shadow.dp.toPx()
                    }.testTag(if (behind) "litz-return-destination" else "litz-current-page")
                    Column(
                        layer
                            .background(Paper)
                            .then(
                                if (tab == Destination.READING) Modifier
                                else if(rootActive)Modifier.windowInsetsPadding(WindowInsets.systemBars.only(WindowInsetsSides.Top+WindowInsetsSides.Horizontal))
                                else Modifier.systemBarsPadding()
                            )
                            .imePadding()
                    ) {
                        if (tab !in roots && !(rootActive && rootTab==Destination.RSS && !behind) &&
                            tab != Destination.READING && !(tab.part == Part.READ_YOU && activeParts.accessible(tab))) {
                            Row(
                                Modifier.fillMaxWidth().height(48.dp).padding(horizontal = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                TextButton(
                                    onClick = back,
                                    colors = ButtonDefaults.textButtonColors(contentColor = Print),
                                ) {
                                    Icon(
                                        Icons.AutoMirrored.Filled.ArrowBack,
                                        contentDescription = "返回",
                                    )
                                    Spacer(Modifier.width(6.dp))
                                    Text(
                                        path
                                            .getOrNull(path.indexOf(route) - 1)
                                            ?.let { Destination.valueOf(it).title }
                                            .orEmpty()
                                    )
                                }
                                Spacer(Modifier.weight(1f))
                                if (tab !in listOf(Destination.CONNECTION, Destination.INTERESTS, Destination.LIBRARY, Destination.BOOKS))
                                    IconButton(onClick = { open(Destination.SETTINGS) }) {
                                        Icon(Icons.Default.Settings, "设置", tint = Print)
                                    }
                            }
                        }
                        Surface(Modifier.weight(1f).fillMaxWidth(), color = Ink) {
                            savedScreens.SaveableStateProvider(
                                if (tab == Destination.CARD) "CARD-$editorKey" else tab.name
                            ) {
                                if (!activeParts.accessible(tab)) Sleeping(tab, open)
                                else
                                    when (tab) {
                                        Destination.ABOUT -> About(open)
                                        Destination.BLOG -> BlogDesk(!behind,settings)
                                        Destination.BEECOUNT -> site.litzs.pulse.beecount.BeeCountDesk(active = !behind, quickEntry = beeQuick, quickTarget = beeTarget)
                                        Destination.INTERESTS -> site.litzs.pulse.interests.InterestDesk(
                                            active = !behind,
                                            shared = sharedText,
                                            consumed = { sharedText = null },
                                            openRss = { open(Destination.READ_YOU) },
                                            initialRepository = homeTarget as? HomeUpdateTarget.Repository,
                                            onRepositoryOpen = { homeTarget = null },
                                        )
                                        Destination.HOME -> Workspace(settings, status, open = { dest ->
                                            if (dest == Destination.TOOLS) tool = 0
                                            open(dest)
                                        }, visible = !behind) { target ->
                                            val destination = when (target) {
                                                is HomeUpdateTarget.Article -> Destination.READ_YOU
                                                is HomeUpdateTarget.Repository -> Destination.INTERESTS
                                            }
                                            if (path.last() == Destination.HOME.name && activeParts.accessible(destination)) {
                                                homeTarget = target
                                                open(destination)
                                            }
                                        }
                                        Destination.LIBRARY ->
                                            Workspace(settings, status, open, library = true, visible = !behind)
                                        Destination.TRAFFIC -> TrafficDesk(active = !behind)
                                        Destination.MUSIC -> MusicDesk(settings, active = !behind)
                                        Destination.BOOKS -> Bookshelf(
                                            active = !behind,
                                            followWidget = followWidget,
                                            consumeFollow = { followWidget = 0 },
                                        ) { open(Destination.READING) }
                                        Destination.READING ->
                                            key(bookEntry) { ReadingRoom(back, bookWidget) }
                                        Destination.UPDATES -> UpdatesPage()
                                        Destination.SETTINGS -> PreferencesDesk(settings,open)
                                        Destination.MODULES -> ModulePreferences(open)
                                        Destination.SCHEDULE -> SchedulePreferences(profile)
                                        Destination.DETAIL -> DeviceDetail(settings, node, open, status)
                                        Destination.GATEWAY ->
                                            if (behind) Heading("飞牛网关")
                                            else GatewayDesk(settings) { open(Destination.CONNECTION) }
                                        Destination.NAS ->
                                            if (behind) Heading("飞牛 NAS")
                                            else site.litzs.pulse.ops.NasDesk(settings, open)
                                        Destination.OPS ->
                                            if (behind) Heading("巡检与备份")
                                            else site.litzs.pulse.ops.OpsDesk(0, open)
                                        Destination.OPS_BACKUP ->
                                            if (behind) Heading("备份中心")
                                            else site.litzs.pulse.ops.OpsDesk(2, open)
                                        Destination.OPS_SETTINGS ->
                                            if (behind) Heading("巡检设置")
                                            else site.litzs.pulse.ops.OpsDesk(4, open)
                                        Destination.MANAGE ->
                                            ManageDevices(settings, {open(Destination.CONNECTION)}, status) {
                                                scope.launch {
                                                    profile?.let { pulse.loadNodes(it, manual = true) }
                                                }
                                            }
                                        Destination.AI ->
                                            SubscriptionDesk(
                                                settings,
                                                { id ->
                                                    selectedProvider = id
                                                    open(Destination.PROVIDERS)
                                                },
                                                active = !behind,
                                            )
                                        Destination.PROVIDERS ->
                                            ProviderManager(
                                                settings,
                                                initialProvider = selectedProvider,
                                                close = back,
                                            )
                                        Destination.DEVICES ->
                                            Monitors(settings, status, open, refresh = {
                                                if (profile != null && settings.servicesReady) pulse.loadNodes(profile, manual = true)
                                                else open(Destination.CONNECTION)
                                            }) { id ->
                                                node = id
                                                open(Destination.DETAIL)
                                            }
                                        Destination.WIDGETS ->
                                            WidgetLibrary(
                                                settings,
                                                { open(Destination.AI) },
                                                editCard,
                                                trafficWidget,
                                            ) {
                                                trafficWidget = 0
                                            }
                                        Destination.CARD ->
                                            CardEditor(
                                                settings,
                                                cardId,
                                                duplicate,
                                                Face.valueOf(template),
                                                back,
                                            )
                                        Destination.READ_YOU, Destination.RSS_RESUME ->
                                            if (behind) Heading("RSS 阅读", "最新文章")
                                            else RssReaderHost(profile, status.index, embedded = true,
                                                start = if (tab == Destination.RSS_RESUME) ReaderStart.Resume
                                                    else ReaderStart.Inbox, initialBrief = pendingBrief,
                                                onBriefOpen = { pendingBrief = null },
                                                initialArticle = pendingArticle,
                                                onArticleOpen = { pendingArticle = null },
                                                homeArticle = homeTarget as? HomeUpdateTarget.Article,
                                                onHomeArticleOpen = { homeTarget = null }, close = back)
                                        Destination.RSS,
                                        Destination.HEALTH,
                                        Destination.VIDEOS ->
                                            FeedsScreen(
                                                profile,
                                                status,
                                                listOf(
                                                        Destination.RSS,
                                                        Destination.HEALTH,
                                                        Destination.VIDEOS,
                                                    )
                                                    .indexOf(tab),
                                                { index ->
                                                    path =
                                                        ArrayList(
                                                            path.dropLast(1) +
                                                                listOf(
                                                                        Destination.RSS,
                                                                        Destination.HEALTH,
                                                                        Destination.VIDEOS,
                                                                    )[index]
                                                                    .name
                                                        )
                                                },
                                                { open(Destination.CONNECTION) },
                                                { profile?.let(pulse::reloadFeeds) },
                                            ) { feed ->
                                                profile?.let { pulse.refreshFeeds(it, feed) }
                                            }
                                        Destination.CONNECTION ->
                                            SettingsScreen(
                                                ui,
                                                settings,
                                                appViewModel::saveConnection,
                                                appViewModel::saveDefaultCommand,
                                                appViewModel::testConnection,
                                                status,
                                                appViewModel::setLegacyEnabled,
                                            )
                                        Destination.TOOLS ->
                                            Column {
                                                if (settings.legacyEnabled)
                                                    Row(
                                                        Modifier.fillMaxWidth()
                                                            .padding(horizontal = 12.dp),
                                                        horizontalArrangement =
                                                            Arrangement.SpaceEvenly,
                                                    ) {
                                                        listOf("本机", "截图", "文件", "剪贴板")
                                                            .forEachIndexed { index, text ->
                                                                FilterChip(
                                                                    selected = tool == index,
                                                                    onClick = { tool = index },
                                                                    label = { Text(text) },
                                                                )
                                                            }
                                                    }
                                                when (if (settings.legacyEnabled) tool else 0) {
                                                    0 ->
                                                        DashboardScreen(
                                                            ui,
                                                            settings,
                                                            appViewModel::refreshStatus,
                                                            appViewModel::reconnect,
                                                            { open(Destination.AI) },
                                                            appViewModel::addReminder,
                                                            appViewModel::removeReminder,
                                                            appViewModel::syncWidgetSnapshot,
                                                            cloudPanel =
                                                                if (settings.legacyEnabled) null
                                                                else {
                                                                    {
                                                                        DesktopTools(
                                                                            settings,
                                                                            status,
                                                                        ) {
                                                                            open(Destination.CONNECTION)
                                                                        }
                                                                    }
                                                                },
                                                        )
                                                    1 ->
                                                        ScreenshotScreen(
                                                            ui,
                                                            appViewModel::takeScreenshot,
                                                        )
                                                    2 -> FilesScreen(ui, appViewModel::uploadFile)
                                                    3 ->
                                                        ClipboardScreen(
                                                            ui,
                                                            appViewModel::fetchClipboard,
                                                            appViewModel::sendClipboard,
                                                        )
                                                }
                                            }
                                    }
                            }
                        }
                            if (!rootActive && tab in roots) Dock(tab, open)
                    }
                }
            }
        }
        }
        if (rootActive) Box(Modifier.background(Paper).navigationBarsPadding()
            .then(if (!previewing) Modifier.tabMotion(rootTab, roots, slide, changeTab, rail = true) else Modifier)) {
            val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
            Dock(rootTab, slide, motion) { dest ->
                if (slide.preview == null && !motion.active) {
                    val later = ringOffset(roots.indexOf(rootTab), roots.indexOf(dest), roots.size) > 0
                    slide.drag(dest, if (later != rtl) -1 else 1, 0f)
                    slide.finish(true, changeTab)
                }
            }
        }
        }
        if (musicAllowed && musicWindow.page >= 0) {
            PlayerRoom(settings.pairing, initialPage = musicWindow.page, close = musicWindow::close)
        }
    }
}
