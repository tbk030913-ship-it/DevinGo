package com.devingo.app.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.devingo.app.ChatViewModel
import com.devingo.app.Page
import com.devingo.app.Prefs
import com.devingo.app.acp.AcpSession
import com.devingo.app.acp.AgentType
import kotlinx.coroutines.launch

/**
 * Root navigation (spec §N): Home full-screen when no session is open; with
 * a session open, Home becomes the left drawer over the chat. Phase changes
 * cross-fade+scale. Session switches re-bind the shared connection's store —
 * no disconnect, no wait, no Home flash.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppShell(vm: ChatViewModel, prefs: Prefs) {
    val openTarget by vm.openTarget.collectAsState()
    // U6: which screen is up is its own state — a dropped socket shows a
    // banner on the chat page instead of snapping back to Home.
    val page by vm.page.collectAsState()
    val scope = rememberCoroutineScope()
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    // Shared with both Home surfaces so the drawer lists the same project
    // groups the user expanded on full-screen Home. homeState keeps the
    // list cache + display prefs alive while HomeScreen is uncomposed —
    // the drawer drops its content while closed (see below), so without it
    // every open cold-started on a skeleton; a fresh composition refreshes
    // in the background behind the cached rows.
    var expandedProjects by remember { mutableStateOf(prefs.expandedProjects) }
    val homeState = remember { HomeState() }
    val snackbarHostState = remember { SnackbarHostState() }

    // One background refresh per drawer opening; rows render the shared
    // `_devingo/sessions` cache immediately.
    LaunchedEffect(drawerState.targetValue) {
        if (drawerState.targetValue == DrawerValue.Open) {
            vm.refreshSessions(prefs.host.trim(), prefs.token.trim())
        }
    }

    // Something needs attention in a session that isn't on screen — the
    // snackbar's action jumps straight to it.
    LaunchedEffect(Unit) {
        vm.alerts.collect { alert ->
            val result = snackbarHostState.showSnackbar(
                message = alert.message,
                actionLabel = if (alert.openable) "打开" else null,
                duration = SnackbarDuration.Short,
            )
            if (result == SnackbarResult.ActionPerformed) {
                vm.openSession(alert.sessionId)
            }
        }
    }

    // Drawer picks pass the *current* prefs host+token so a settings-changed
    // host is noticed before the open (noteHost drops the stale epoch).
    fun pickSession(s: AcpSession) {
        scope.launch {
            drawerState.close()
            vm.openSession(s.sessionId, s.cwd, prefs.host.trim(), prefs.token.trim())
        }
    }

    // Keyed on the boolean, not the page — a Chat(A)→Chat(B) session switch
    // must rebind the store WITHOUT a transition recreating the chat tree.
    //
    // M11: the navigation reads as travel. Pushing onto Chat, the new page
    // slides in from the right edge (a quarter width — a nudge, not a
    // full-width flyover) while Home recedes a tenth to the left; popping
    // back is the exact inverse, so the two directions never confuse.
    val motion = LocalMotion.current
    AnimatedContent(
        targetState = page is Page.Chat,
        transitionSpec = {
            if (targetState) {
                (
                    slideInHorizontally(motion.slow()) { it / 4 } +
                        fadeIn(motion.enter())
                    ) togetherWith (
                    slideOutHorizontally(motion.slow()) { -it / 10 } +
                        fadeOut(motion.exit())
                    )
            } else {
                (
                    slideInHorizontally(motion.slow()) { -it / 10 } +
                        fadeIn(motion.enter())
                    ) togetherWith (
                    slideOutHorizontally(motion.slow()) { it / 4 } +
                        fadeOut(motion.exit())
                    )
            }
        },
        label = "page",
        modifier = Modifier.fillMaxSize(),
    ) { chatOpen ->
        if (chatOpen) {
            ModalNavigationDrawer(
                drawerState = drawerState,
                gesturesEnabled = drawerState.isOpen,
                scrimColor = Color.Black.copy(alpha = 0.08f),
                drawerContent = {
                    ModalDrawerSheet(
                        modifier = Modifier
                            .fillMaxHeight()
                            .fillMaxWidth(0.86f),
                        drawerContainerColor = MaterialTheme.colorScheme.surface,
                        drawerShape = androidx.compose.ui.graphics.RectangleShape,
                        drawerContentColor = MaterialTheme.colorScheme.onSurface,
                    ) {
                        // Compose Home only while the sheet is open or
                        // animating/dragging (targetValue flips to Open as
                        // soon as an open starts; currentValue stays Open
                        // until a close settles). A closed drawer is an
                        // empty placeholder off-screen, so streaming chunks
                        // never recompose the session list under it. The
                        // gate relies on gesturesEnabled = isOpen above:
                        // opens are programmatic only. If edge-swipe-to-open
                        // is ever enabled, a sub-threshold drag would make
                        // the partially slid-out sheet render empty.
                        if (drawerState.currentValue == DrawerValue.Open ||
                            drawerState.targetValue == DrawerValue.Open
                        ) {
                            HomeScreen(
                                vm = vm,
                                prefs = prefs,
                                drawerMode = true,
                                homeState = homeState,
                                expandedProjects = expandedProjects,
                                onExpandedChange = {
                                    expandedProjects = it
                                    prefs.expandedProjects = it
                                },
                                openTarget = openTarget,
                                onPickSession = ::pickSession,
                                onNewSession = { agentType ->
                                    scope.launch {
                                        drawerState.close()
                                        vm.newSession(
                                            null, prefs.host.trim(),
                                            prefs.token.trim(), agentType,
                                        )
                                    }
                                },
                                onNewSessionCwd = { cwd ->
                                    scope.launch {
                                        drawerState.close()
                                        vm.newSession(cwd, prefs.host.trim(), prefs.token.trim())
                                    }
                                },
                            )
                        }
                    }
                },
            ) {
                ChatScreen(
                    vm = vm,
                    onOpenDrawer = {
                        scope.launch { drawerState.open() }
                    },
                )
            }
        } else {
            HomeScreen(
                vm = vm,
                prefs = prefs,
                drawerMode = false,
                homeState = homeState,
                expandedProjects = expandedProjects,
                onExpandedChange = {
                    expandedProjects = it
                    prefs.expandedProjects = it
                },
                openTarget = openTarget,
                onPickSession = { s ->
                    scope.launch { startConnectFromHome(vm, prefs, s) }
                },
                onNewSession = { agentType ->
                    scope.launch { startConnectFromHome(vm, prefs, null, agentType) }
                },
                onNewSessionCwd = { cwd ->
                    scope.launch { startConnectCwd(vm, prefs, cwd) }
                },
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
    Box(Modifier.fillMaxSize()) {
        DevinSnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier.align(Alignment.BottomCenter),
        )
    }
}

private fun startConnectFromHome(
    vm: ChatViewModel,
    prefs: Prefs,
    s: AcpSession?,
    agentType: AgentType = AgentType.Default,
) {
    val host = prefs.host.trim()
    if (host.isEmpty()) return
    vm.connect(
        host,
        prefs.token.trim(),
        (s?.cwd ?: prefs.cwd.trim()),
        resumeSessionId = s?.sessionId,
        apiKey = prefs.apiKey,
        agentType = agentType,
    )
}

/** Project-group "+": fresh session rooted at that group's cwd. */
private fun startConnectCwd(vm: ChatViewModel, prefs: Prefs, cwd: String?) {
    val host = prefs.host.trim()
    if (host.isEmpty() || cwd.isNullOrBlank()) return
    vm.connect(
        host,
        prefs.token.trim(),
        cwd,
        resumeSessionId = null,
        apiKey = prefs.apiKey,
    )
}
