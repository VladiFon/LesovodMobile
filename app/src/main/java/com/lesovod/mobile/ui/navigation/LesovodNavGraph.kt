package com.lesovod.mobile.ui.navigation

import com.lesovod.mobile.data.notifications.IncomingMarks
import kotlinx.coroutines.delay
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.lesovod.mobile.data.repository.NotificationsBadgeManager
import com.lesovod.mobile.data.repository.OfflineQueueManager
import com.lesovod.mobile.data.session.SessionExpiryBus
import com.lesovod.mobile.data.session.SessionManager
import com.lesovod.mobile.data.session.canReportBreakdown
import com.lesovod.mobile.data.session.canSmena
import com.lesovod.mobile.ui.components.QuickAction
import com.lesovod.mobile.ui.components.QuickActionIcons
import com.lesovod.mobile.ui.components.QuickActionsSheet
import com.lesovod.mobile.ui.kubaturnik.KubaturnikScreen
import com.lesovod.mobile.ui.lesokultury.InventarizatsiyaScreen
import com.lesovod.mobile.ui.lesokultury.PerevodScreen
import com.lesovod.mobile.ui.notes.NotesScreen
import com.lesovod.mobile.ui.notifications.NotificationsScreen
import com.lesovod.mobile.ui.proba.ProbaScreen
import com.lesovod.mobile.ui.screens.AttendanceScreen
import com.lesovod.mobile.ui.screens.BreakdownScreen
import com.lesovod.mobile.ui.screens.LoginScreen
import com.lesovod.mobile.ui.screens.MapScreen
import com.lesovod.mobile.ui.screens.MoreScreen
import com.lesovod.mobile.ui.screens.ProfileScreen
import com.lesovod.mobile.ui.screens.RegistrationScreen
import com.lesovod.mobile.ui.screens.StockScreen
import com.lesovod.mobile.ui.screens.TasksScreen
import com.lesovod.mobile.ui.screens.WorkReportScreen
import com.lesovod.mobile.ui.screens.WhatsNew
import com.lesovod.mobile.ui.screens.WhatsNewScreen
import com.lesovod.mobile.ui.screens.WhatsNewTarget
import com.lesovod.mobile.ui.tabel.TabelScreen
import com.lesovod.mobile.ui.igra.IgraScreen
import com.lesovod.mobile.ui.smena.SmenaScreen

@Composable
fun LesovodNavGraph() {
    val navController = rememberNavController()
    val context = LocalContext.current
    val startDestination = remember {
        if (SessionManager.getInstance(context).isLoggedIn) Screen.Tasks.route else Screen.Login.route
    }
    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(Unit) {
        SessionExpiryBus.events.collect {
            navController.navigate(Screen.Login.route) { popUpTo(0) }
            snackbarHostState.showSnackbar("Сессия истекла, войдите заново")
        }
    }

    Scaffold(snackbarHost = { SnackbarHost(snackbarHostState) }) { outerPadding ->
    Box(modifier = Modifier.padding(outerPadding)) {
    NavHost(navController = navController, startDestination = startDestination) {
        composable(Screen.Login.route) {
            LoginScreen(
                onLoginSuccess = {
                    navController.navigate(Screen.Tasks.route) {
                        popUpTo(Screen.Login.route) { inclusive = true }
                    }
                },
                onRegisterClick = { navController.navigate(Screen.Registration.route) },
            )
        }
        composable(Screen.Registration.route) {
            RegistrationScreen(onBackToLogin = { navController.popBackStack() })
        }
        composable(Screen.Tasks.route) {
            val ctxTasks = LocalContext.current
            // После обновления один раз показываем «Что нового».
            LaunchedEffect(Unit) {
                if (WhatsNew.shouldShow(ctxTasks)) navController.navigate(Screen.WhatsNew.route) { launchSingleTop = true }
            }
            MainScaffold(navController) {
                TasksScreen(
                    onOpenAttendance = { navController.navigate(Screen.Attendance.route) },
                    onOpenProba = { navController.navigate(Screen.Proba.route) },
                    onOpenNotifications = { navController.navigate(Screen.Notifications.route) },
                    onOpenWorkReport = { navController.navigate(Screen.WorkReport.route) { launchSingleTop = true } },
                    onOpenStock = { navController.openStock() },
                    onOpenTrelevka = { navController.navigate(Screen.Trelevka.route) },
                    onOpenBreakdown = { navController.navigate(Screen.Breakdown.route) },
                    onOpenIgra = { navController.navigate(Screen.Igra.route) },
                )
            }
        }
        composable(Screen.Attendance.route) {
            AttendanceScreen(onBack = { navController.popBackStack() })
        }
        composable(Screen.WorkReport.route) {
            val ctx = LocalContext.current
            val sess by SessionManager.getInstance(ctx).session.collectAsState()
            // Тракторист, харвестерщик, вальщик/лесоруб/лесовод отчитываются через «Отчёт за смену» — старый экран им не нужен.
            if (sess?.role?.canSmena == true) {
                SmenaScreen(onBack = { navController.popBackStack() }, onOpenProba = { navController.navigate(Screen.Proba.route) })
            } else MainScaffold(navController) {
                WorkReportScreen(
                    onReportBreakdown = { navController.navigate(Screen.Breakdown.route) },
                    onReportTrelevka = { navController.navigate(Screen.Trelevka.route) },
                )
            }
        }
        composable(Screen.Breakdown.route) {
            BreakdownScreen(onBack = { navController.popBackStack() })
        }
        composable(Screen.Trelevka.route) {
            SmenaScreen(onBack = { navController.popBackStack() }, onOpenProba = { navController.navigate(Screen.Proba.route) })
        }
        composable(Screen.Igra.route) {
            IgraScreen(onBack = { navController.popBackStack() })
        }
        composable(Screen.Proba.route) {
            ProbaScreen(onBack = { navController.popBackStack() })
        }
        composable(Screen.Stock.route) { MainScaffold(navController) { StockScreen() } }
        composable(Screen.Kubaturnik.route) {
            MainScaffold(navController) {
                KubaturnikScreen(
                    onOpenWorkReport = { navController.navigate(Screen.WorkReport.route) { launchSingleTop = true } },
                )
            }
        }
        composable(Screen.Map.route) {
            // на карте свой «+» (метка, фото, отчёт отсюда, что рядом) — общий не показываем
            MainScaffold(navController, showFab = false) {
                MapScreen(
                    onOpenStock = { id -> navController.openStock(id) },
                    onOpenReport = { navController.navigate(Screen.WorkReport.route) { launchSingleTop = true } },
                )
            }
        }
        composable(Screen.Notes.route) { MainScaffold(navController) { NotesScreen() } }
        composable(Screen.Profile.route) {
            MainScaffold(navController) {
                ProfileScreen(
                    onLogout = {
                        navController.navigate(Screen.Login.route) {
                            popUpTo(0)
                        }
                    },
                )
            }
        }
        composable(Screen.More.route) {
            MainScaffold(navController) {
                MoreScreen(
                    onOpenProfile = { navController.navigate(Screen.Profile.route) },
                    onOpenNotifications = { navController.navigate(Screen.Notifications.route) },
                    onOpenWorkReport = { navController.navigate(Screen.WorkReport.route) },
                    onOpenProba = { navController.navigate(Screen.Proba.route) },
                    onOpenInventarizatsiya = { navController.navigate(Screen.Inventarizatsiya.route) },
                    onOpenPerevod = { navController.navigate(Screen.Perevod.route) },
                    onOpenTabel = { navController.navigate(Screen.Tabel.route) },
                    onOpenSmena = { navController.navigate(Screen.Trelevka.route) },
                    onOpenIgra = { navController.navigate(Screen.Igra.route) },
                    onOpenBreakdown = { navController.navigate(Screen.Breakdown.route) },
                    onOpenStock = { navController.openStock() },
                    onOpenWhatsNew = { navController.navigate(Screen.WhatsNew.route) },
                )
            }
        }
        composable(Screen.WhatsNew.route) {
            WhatsNewScreen(
                onBack = { navController.popBackStack() },
                onShow = { target ->
                    val route = when (target) {
                        WhatsNewTarget.MORE -> Screen.More.route
                        WhatsNewTarget.PROFILE -> Screen.Profile.route
                        WhatsNewTarget.MAP -> Screen.Map.route
                    }
                    navController.navigate(route) {
                        popUpTo(Screen.WhatsNew.route) { inclusive = true }
                        launchSingleTop = true
                    }
                },
            )
        }
        composable(Screen.Tabel.route) {
            TabelScreen(onBack = { navController.popBackStack() })
        }
        composable(Screen.Notifications.route) {
            NotificationsScreen(
                onBack = { navController.popBackStack() },
                onOpenNote = {
                    navController.navigate(Screen.Notes.route) {
                        popUpTo(Screen.Notifications.route) { inclusive = true }
                    }
                },
                onOpenMap = {
                    navController.navigate(Screen.Map.route) {
                        popUpTo(Screen.Notifications.route) { inclusive = true }
                    }
                },
            )
        }
        composable(Screen.Inventarizatsiya.route) {
            InventarizatsiyaScreen(onBack = { navController.popBackStack() })
        }
        composable(Screen.Perevod.route) {
            PerevodScreen(onBack = { navController.popBackStack() })
        }
    }
    }
    }
}

/** Остатки по конкретной делянке: id — через [StockNavRequest], сам переход — как по вкладке «Остатки». */
fun NavHostController.openStock(delyankaId: Int? = null) {
    delyankaId?.let(StockNavRequest::open)
    navigate(Screen.Stock.route) {
        popUpTo(graph.findStartDestination().id) { saveState = true }
        launchSingleTop = true
        restoreState = true
    }
}

@Composable
private fun MainScaffold(
    navController: NavHostController,
    showFab: Boolean = true,
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val queueManager = remember { OfflineQueueManager.getInstance(context) }
    val pending by queueManager.pending.collectAsState()
    val blocked by OfflineQueueManager.blocked.collectAsState()
    if (blocked) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = {},
            title = { androidx.compose.material3.Text("Очередь требует проверки") },
            text = { androidx.compose.material3.Text("Сохранение не подтверждено. Не удаляйте данные и не отправляйте отчёт повторно. Обратитесь к специалисту.") },
            confirmButton = {}
        )
    }
    val session by SessionManager.getInstance(context).session.collectAsState()
    val role = session?.role
    // издание сервера (лесничество / лесопункт) меняет набор экранов — пересобрать меню
    val izdanie by com.lesovod.mobile.data.izdanie.Izdanie.state.collectAsState()
    val navItems = remember(role, izdanie) { bottomNavItems(role) }
    val badgeManager = remember { NotificationsBadgeManager.getInstance(context) }
    val unreadCount by badgeManager.unreadCount.collectAsState()
    LaunchedEffect(Unit) { badgeManager.refresh() }
    // метки от коллег: пока приложение открыто — раз в минуту, закрыто — WorkManager раз в 15 минут
    LaunchedEffect(session != null) {
        if (session == null) return@LaunchedEffect
        IncomingMarks.schedule(context)
        com.lesovod.mobile.data.update.AppUpdateManager.schedule(context)
        while (true) {
            IncomingMarks.check(context)
            badgeManager.refresh()
            delay(60_000)
        }
    }
    var showQuickActions by remember { mutableStateOf(false) }

    if (showQuickActions) {
        val actions = buildList {
            if (role?.canReportBreakdown == true) {
                add(QuickAction("Поломка", QuickActionIcons.Breakdown) { navController.navigate(Screen.Breakdown.route) })
            }
            if (role?.canSmena == true) {
                add(QuickAction("Отчёт за смену", QuickActionIcons.Trelevka) { navController.navigate(Screen.Trelevka.route) })
            }
            add(QuickAction("Заметка", QuickActionIcons.Note) { navController.navigate(Screen.Notes.route) })
        }
        QuickActionsSheet(actions = actions, onDismiss = { showQuickActions = false })
    }

    Scaffold(
        bottomBar = {
            val backStackEntry by navController.currentBackStackEntryAsState()
            val currentDestination = backStackEntry?.destination

            val lv = com.lesovod.mobile.ui.theme.LocalLv.current
            NavigationBar(containerColor = lv.nav, tonalElevation = 0.dp) {
                navItems.forEach { item ->
                    val selected = currentDestination?.hierarchy?.any { it.route == item.screen.route } == true
                    NavigationBarItem(
                        selected = selected,
                        onClick = {
                            if (!selected) {
                                navController.navigate(item.screen.route) {
                                    popUpTo(navController.graph.findStartDestination().id) {
                                        saveState = true
                                    }
                                    launchSingleTop = true
                                    restoreState = true
                                }
                            }
                        },
                        icon = {
                            if (item.screen == Screen.More && unreadCount > 0) {
                                BadgedBox(badge = { Badge { Text(unreadCount.coerceAtMost(99).toString()) } }) {
                                    Icon(item.icon, contentDescription = item.label)
                                }
                            } else {
                                Icon(item.icon, contentDescription = item.label)
                            }
                        },
                        label = {
                            Text(
                                item.label,
                                maxLines = 1,
                                style = androidx.compose.ui.text.TextStyle(
                                    fontFamily = com.lesovod.mobile.ui.theme.Manrope,
                                    fontWeight = if (selected) androidx.compose.ui.text.font.FontWeight.ExtraBold else androidx.compose.ui.text.font.FontWeight.SemiBold,
                                    fontSize = 13.sp,
                                ),
                            )
                        },
                        colors = androidx.compose.material3.NavigationBarItemDefaults.colors(
                            selectedIconColor = lv.gT,
                            selectedTextColor = lv.tx,
                            indicatorColor = lv.ind,
                            unselectedIconColor = lv.tx2,
                            unselectedTextColor = lv.tx2,
                        ),
                    )
                }
            }
        },
        floatingActionButton = {
            if (showFab) FloatingActionButton(
                onClick = { showQuickActions = true },
                shape = CircleShape,
                containerColor = MaterialTheme.colorScheme.tertiary,
                contentColor = MaterialTheme.colorScheme.onTertiary,
                modifier = Modifier.size(54.dp),
            ) {
                Icon(Icons.Filled.Add, contentDescription = "Быстрые действия")
            }
        },
    ) { innerPadding ->
        Column(modifier = Modifier.padding(innerPadding)) {
            if (pending.isNotEmpty()) {
                PendingSyncBanner(count = pending.size, onRetryNow = queueManager::retryNow)
            }
            Box(modifier = Modifier.weight(1f)) {
                content()
            }
        }
    }
}

@Composable
private fun PendingSyncBanner(count: Int, onRetryNow: () -> Unit) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiary.copy(alpha = 0.15f)),
        shape = RoundedCornerShape(0.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Не отправлено: $count — отправится само, когда появится связь",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onRetryNow) {
                Text("Повторить")
            }
        }
    }
}
