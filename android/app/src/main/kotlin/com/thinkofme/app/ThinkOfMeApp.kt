package com.thinkofme.app

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavDestination
import androidx.navigation.toRoute
import com.thinkofme.core.data.Telemetry
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.runtime.remember
import androidx.compose.animation.scaleOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.Crossfade
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import com.thinkofme.core.designsystem.component.PrimaryButton
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import android.content.pm.PackageManager
import android.content.Context
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.thinkofme.core.designsystem.component.pressable
import com.thinkofme.core.designsystem.icon.AppIcons
import com.thinkofme.core.designsystem.theme.AppTheme
import com.thinkofme.core.ui.R
import com.thinkofme.feature.account.OnboardingScreen
import com.thinkofme.feature.account.SettingsRoute
import com.thinkofme.feature.account.SignInScreen
import com.thinkofme.feature.account.settingsScreen
import com.thinkofme.feature.circles.CirclesRoute
import com.thinkofme.feature.circles.JoinRoute
import com.thinkofme.feature.circles.circlesScreens
import com.thinkofme.feature.home.HomeRoute
import com.thinkofme.feature.home.homeScreen
import com.thinkofme.feature.occasions.OccasionsRoute
import com.thinkofme.feature.occasions.occasionsScreen
import com.thinkofme.feature.wishes.EditWishRoute
import com.thinkofme.feature.wishes.MyListRoute
import com.thinkofme.feature.wishes.PersonRoute
import com.thinkofme.feature.wishes.WishRoute
import com.thinkofme.feature.wishes.wishesScreens
import kotlinx.coroutines.flow.Flow

/** Something the app was opened with: a shared link or an invite. */
sealed interface IncomingIntent {
    data class SharedText(val text: String) : IncomingIntent
    data class Invite(val code: String) : IncomingIntent

    /** A tapped notification. */
    data class OpenPerson(val personId: String) : IncomingIntent
    data class OpenWish(val wishId: String, val ownerId: String) : IncomingIntent
    data class OpenTab(val tab: String) : IncomingIntent

    companion object {
        /** Reads the routing fields the backend puts on every push. */
        fun fromPush(data: Map<String, String?>): IncomingIntent? = when (data["screen"]) {
            "wish" -> {
                val wishId = data["wishId"]; val ownerId = data["ownerId"]
                if (wishId != null && ownerId != null) OpenWish(wishId, ownerId) else null
            }
            "person" -> data["personId"]?.let(::OpenPerson)
            "myList", "dates", "home" -> OpenTab(data.getValue("screen")!!)
            else -> null
        }
    }
}

@Composable
fun ThinkOfMeApp(
    incoming: Flow<IncomingIntent>,
    onIncomingHandled: () -> Unit,
    webClientId: String?,
    onPrivacyOptions: (() -> Unit)?,
) {
    val vm: AppViewModel = hiltViewModel()
    val gate by vm.gate.collectAsStateWithLifecycle()

    LaunchedEffect(gate) {
        when (gate) {
            AppGate.SignedOut -> Telemetry.screen("sign_in")
            AppGate.NeedsProfile -> Telemetry.screen("onboarding")
            else -> Unit
        }
    }

    Crossfade(gate, label = "gate", modifier = Modifier.background(AppTheme.colors.canvas)) { current ->
        when (current) {
            AppGate.Loading -> Box(Modifier.fillMaxSize().background(AppTheme.colors.canvas))
            AppGate.SignedOut -> SignInScreen(webClientId)
            AppGate.NeedsProfile -> OnboardingScreen()
            AppGate.Ready -> {
                LaunchedEffect(Unit) { vm.registerDevice() }
                AskForNotifications()
                MainNavigation(incoming, onIncomingHandled, onPrivacyOptions)
            }
        }
    }
}

/**
 * The first time, a short screen says what notifications are for (birthday and date reminders,
 * gift updates) before Android's own prompt, whose text can't be changed. Later launches ask
 * directly, as before; Android stops asking by itself after two refusals.
 */
@Composable
private fun AskForNotifications() {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    if (granted) return
    val prefs = remember { context.getSharedPreferences("prompts", Context.MODE_PRIVATE) }
    var explaining by remember { mutableStateOf(!prefs.getBoolean(EXPLAINED_NOTIFICATIONS, false)) }
    if (explaining) {
        val proceed = {
            prefs.edit().putBoolean(EXPLAINED_NOTIFICATIONS, true).apply()
            explaining = false
            launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        Dialog(onDismissRequest = proceed) {
            Column(
                Modifier.clip(RoundedCornerShape(28.dp)).background(AppTheme.colors.surface).padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(Modifier.size(72.dp).clip(CircleShape).background(AppTheme.colors.accent), contentAlignment = Alignment.Center) {
                    Icon(AppIcons.Bell, contentDescription = null, tint = AppTheme.colors.onAccent, modifier = Modifier.size(32.dp))
                }
                Text(stringResource(R.string.notif_prompt_title), style = AppTheme.type.title, color = AppTheme.colors.ink, textAlign = TextAlign.Center)
                Text(stringResource(R.string.notif_prompt_body), style = AppTheme.type.body, color = AppTheme.colors.inkMuted, textAlign = TextAlign.Center)
                PrimaryButton(stringResource(R.string.onboarding_continue), proceed, Modifier.fillMaxWidth().padding(top = 8.dp))
            }
        }
    } else {
        LaunchedEffect(Unit) { launcher.launch(Manifest.permission.POST_NOTIFICATIONS) }
    }
}

private const val EXPLAINED_NOTIFICATIONS = "notifications_explained"

private enum class Tab(val route: Any, val icon: ImageVector, val label: Int) {
    Home(HomeRoute, AppIcons.Home, R.string.tab_home),
    MyList(MyListRoute, AppIcons.Heart, R.string.tab_my_list),
    Circles(CirclesRoute, AppIcons.People, R.string.tab_circles),
    Dates(OccasionsRoute, AppIcons.Calendar, R.string.tab_dates),
}

@Composable
private fun MainNavigation(incoming: Flow<IncomingIntent>, onIncomingHandled: () -> Unit, onPrivacyOptions: (() -> Unit)?) {
    val nav = rememberNavController()
    val entry by nav.currentBackStackEntryAsState()
    val destination = entry?.destination
    val currentTab = Tab.entries.firstOrNull { tab -> destination?.hasRoute(tab.route::class) == true }
    LaunchedEffect(entry?.id) { entry?.let { Telemetry.screen(screenName(it)) } }

    LaunchedEffect(Unit) {
        incoming.collect { intent ->
            when (intent) {
                is IncomingIntent.SharedText -> nav.navigate(EditWishRoute(sharedText = intent.text))
                is IncomingIntent.Invite -> nav.navigate(JoinRoute(intent.code))
                is IncomingIntent.OpenPerson -> nav.navigate(PersonRoute(intent.personId))
                is IncomingIntent.OpenWish -> nav.navigate(WishRoute(intent.wishId, intent.ownerId))
                is IncomingIntent.OpenTab -> when (intent.tab) {
                    "myList" -> nav.switchTab(Tab.MyList)
                    "dates" -> nav.switchTab(Tab.Dates)
                    else -> nav.switchTab(Tab.Home)
                }
            }
            onIncomingHandled()
        }
    }

    Box(Modifier.fillMaxSize().background(AppTheme.colors.canvas)) {
        // Pushing a screen glides it in from the side while the old one fades back; tabs fade through.
        fun NavDestination.isTab() = Tab.entries.any { hasRoute(it.route::class) }
        val glide = tween<IntOffset>(420, easing = CubicBezierEasing(0.2f, 0.9f, 0.2f, 1f))
        NavHost(
            nav,
            startDestination = HomeRoute,
            modifier = Modifier.fillMaxSize(),
            enterTransition = {
                if (initialState.destination.isTab() && targetState.destination.isTab()) fadeIn(tween(260, delayMillis = 60)) + scaleIn(tween(320), initialScale = 0.985f)
                else fadeIn(tween(300)) + slideIntoContainer(AnimatedContentTransitionScope.SlideDirection.Start, glide) { it / 5 }
            },
            exitTransition = {
                if (initialState.destination.isTab() && targetState.destination.isTab()) fadeOut(tween(140))
                else fadeOut(tween(220)) + scaleOut(tween(420), targetScale = 0.97f)
            },
            popEnterTransition = { fadeIn(tween(300)) + scaleIn(tween(420), initialScale = 0.97f) },
            popExitTransition = { fadeOut(tween(220)) + slideOutOfContainer(AnimatedContentTransitionScope.SlideDirection.End, glide) { it / 5 } },
        ) {
            homeScreen(
                onOpenPerson = { nav.navigate(PersonRoute(it)) },
                onOpenProfile = { nav.navigate(SettingsRoute) },
                onCreateCircle = { nav.switchTab(Tab.Circles) },
            )
            wishesScreens(
                onBack = { nav.popBackStack() },
                onOpenWish = { id, owner -> nav.navigate(WishRoute(id, owner)) },
                onEditWish = { id -> nav.navigate(EditWishRoute(wishId = id)) },
            )
            circlesScreens(
                onBack = { nav.popBackStack() },
                onOpenPerson = { nav.navigate(PersonRoute(it)) },
                onJoinCode = { nav.navigate(JoinRoute(it)) },
            )
            occasionsScreen(onOpenPerson = { nav.navigate(PersonRoute(it)) })
            settingsScreen(onBack = { nav.popBackStack() }, onPrivacyOptions = onPrivacyOptions)
        }

        AnimatedVisibility(
            visible = currentTab != null,
            enter = slideInVertically { it } + fadeIn(),
            exit = slideOutVertically { it } + fadeOut(),
            modifier = Modifier.align(Alignment.BottomCenter),
        ) {
            BottomBar(current = currentTab, onSelect = { nav.switchTab(it) }, onAdd = { nav.navigate(EditWishRoute()) })
        }
    }
}

/** Screen names shared with iOS (docs/ANALYTICS.md). */
private fun screenName(entry: NavBackStackEntry): String {
    val d = entry.destination
    return when {
        d.hasRoute(HomeRoute::class) -> "home"
        d.hasRoute(MyListRoute::class) -> "my_list"
        d.hasRoute(CirclesRoute::class) -> "circles"
        d.hasRoute(OccasionsRoute::class) -> "dates"
        d.hasRoute(PersonRoute::class) -> "person"
        d.hasRoute(WishRoute::class) -> "wish"
        d.hasRoute(EditWishRoute::class) -> if (entry.toRoute<EditWishRoute>().wishId == null) "add_wish" else "edit_wish"
        d.hasRoute(JoinRoute::class) -> "join"
        d.hasRoute(SettingsRoute::class) -> "settings"
        else -> "other"
    }
}

private fun NavHostController.switchTab(tab: Tab) {
    navigate(tab.route) {
        popUpTo(graph.findStartDestination().id) { saveState = true }
        launchSingleTop = true
        restoreState = true
    }
}

@Composable
private fun BottomBar(current: Tab?, onSelect: (Tab) -> Unit, onAdd: () -> Unit) {
    val colors = AppTheme.colors
    Column(Modifier.fillMaxWidth().background(colors.surface).border(width = 1.dp, color = colors.hairline)) {
        Row(
            Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.navigationBars).padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceAround,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Tab.entries.take(2).forEach { TabItem(it, it == current, onSelect) }
            Box(
                Modifier.size(48.dp).clip(CircleShape).background(colors.accent).pressable(onAdd),
                contentAlignment = Alignment.Center,
            ) { Icon(AppIcons.Plus, stringResource(R.string.action_add_wish), tint = colors.onAccent, modifier = Modifier.size(24.dp)) }
            Tab.entries.drop(2).forEach { TabItem(it, it == current, onSelect) }
        }
    }
}

@Composable
private fun TabItem(tab: Tab, selected: Boolean, onSelect: (Tab) -> Unit) {
    val color by animateColorAsState(if (selected) AppTheme.colors.accentText else AppTheme.colors.inkMuted, tween(220), label = "tab")
    // The icon hops when its tab becomes the selected one.
    val hop = remember { Animatable(1f) }
    LaunchedEffect(selected) {
        if (selected) {
            hop.snapTo(0.8f)
            hop.animateTo(1f, spring(dampingRatio = 0.4f, stiffness = 380f))
        }
    }
    Column(
        Modifier.width(64.dp).clip(CircleShape).pressable(onClick = { onSelect(tab) }, role = Role.Tab).padding(vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(tab.icon, null, tint = color, modifier = Modifier.size(24.dp).graphicsLayer { scaleX = hop.value; scaleY = hop.value })
        Text(stringResource(tab.label), style = AppTheme.type.tab, color = color, maxLines = 1)
    }
}
