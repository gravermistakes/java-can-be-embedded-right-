package com.sorora.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Badge
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Chat
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material.icons.filled.ReceiptLong
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Card
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.sorora.app.ui.screens.BotLabScreen
import com.sorora.app.ui.screens.ConsoleScreen
import com.sorora.app.ui.screens.ForgeScreen
import com.sorora.app.ui.screens.LedgerScreen
import com.sorora.app.ui.screens.MindScreen
import com.sorora.app.ui.screens.NetsScreen
import com.sorora.app.ui.screens.TerminalScreen
import com.sorora.app.ui.screens.VaultScreen

/**
 * Destinations.
 *
 * Five in the bottom bar, four behind Control. The split is by how often a
 * destination is touched, not by what it is about: Console, Terminal, Mind and
 * Ledger are read within a single turn, while modules, secrets, integrations and
 * bot configuration are touched between sessions. Putting all eight in the bar
 * would cost every one of them legibility on a phone.
 */
enum class Destination(val route: String, val label: String, val icon: ImageVector) {
    CONSOLE("console", Strings.Tabs.CONSOLE, Icons.Default.Chat),
    TERMINAL("terminal", Strings.Tabs.TERMINAL, Icons.Default.Terminal),
    MIND("mind", Strings.Tabs.MIND, Icons.Default.Psychology),
    LEDGER("ledger", Strings.Tabs.LEDGER, Icons.Default.ReceiptLong),
    CONTROL("control", Strings.Tabs.CONTROL, Icons.Default.Tune),
    ;

    companion object {
        val bottomBar = entries
    }
}

/** The four destinations reachable through the Control hub. */
enum class HubDestination(
    val route: String,
    val label: String,
    val subtitle: String,
    val icon: ImageVector,
) {
    FORGE("forge", Strings.Hub.FORGE, Strings.Hub.FORGE_SUBTITLE, Icons.Default.Build),
    VAULT("vault", Strings.Hub.VAULT, Strings.Hub.VAULT_SUBTITLE, Icons.Default.Lock),
    NETS("nets", Strings.Hub.NETS, Strings.Hub.NETS_SUBTITLE, Icons.Default.Hub),
    BOT_LAB("botlab", Strings.Hub.BOT_LAB, Strings.Hub.BOT_LAB_SUBTITLE, Icons.Default.Badge),
}

@Composable
fun SororaApp(navController: NavHostController = rememberNavController()) {
    val backStack by navController.currentBackStackEntryAsState()
    val route = backStack?.destination?.route

    Scaffold(
        bottomBar = {
            NavigationBar {
                Destination.bottomBar.forEach { destination ->
                    NavigationBarItem(
                        selected = route == destination.route ||
                            (destination == Destination.CONTROL && route.isHubRoute()),
                        onClick = {
                            navController.navigate(destination.route) {
                                popUpTo(Destination.CONSOLE.route) { saveState = true }
                                launchSingleTop = true
                                restoreState = true
                            }
                        },
                        icon = { Icon(destination.icon, contentDescription = destination.label) },
                        label = { Text(destination.label) },
                    )
                }
            }
        },
    ) { padding ->
        NavHost(
            navController = navController,
            startDestination = Destination.CONSOLE.route,
            modifier = Modifier.padding(padding),
        ) {
            composable(Destination.CONSOLE.route) { ConsoleScreen() }
            composable(Destination.TERMINAL.route) { TerminalScreen() }
            composable(Destination.MIND.route) { MindScreen() }
            composable(Destination.LEDGER.route) { LedgerScreen() }
            composable(Destination.CONTROL.route) {
                ControlHub(onOpen = { navController.navigate(it.route) })
            }
            hubDestinations()
        }
    }
}

private fun NavGraphBuilder.hubDestinations() {
    composable(HubDestination.FORGE.route) { ForgeScreen() }
    composable(HubDestination.VAULT.route) { VaultScreen() }
    composable(HubDestination.NETS.route) { NetsScreen() }
    composable(HubDestination.BOT_LAB.route) { BotLabScreen() }
}

private fun String?.isHubRoute(): Boolean =
    this != null && HubDestination.entries.any { it.route == this }

/**
 * The Control hub.
 *
 * Forge is the highest-stakes screen in the app — it is where the agent rewrites
 * itself — and hubbing it costs visibility. The mitigation is that its card carries
 * a pending-approval badge, so anything waiting on a human decision surfaces here
 * without the human having to go looking.
 */
@Composable
fun ControlHub(
    onOpen: (HubDestination) -> Unit,
    pendingApprovals: Int = 0,
    modifier: Modifier = Modifier,
) {
    LazyVerticalGrid(
        columns = GridCells.Fixed(2),
        modifier = modifier.fillMaxSize().padding(16.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        items(HubDestination.entries) { destination ->
            HubCard(
                destination = destination,
                badgeCount = if (destination == HubDestination.FORGE) pendingApprovals else 0,
                onClick = { onOpen(destination) },
            )
        }
    }
}

@Composable
private fun HubCard(
    destination: HubDestination,
    badgeCount: Int,
    onClick: () -> Unit,
) {
    Card(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            BadgedBox(
                badge = { if (badgeCount > 0) Badge { Text(badgeCount.toString()) } },
            ) {
                Icon(destination.icon, contentDescription = null)
            }
            Text(destination.label, style = MaterialTheme.typography.titleMedium)
            Text(
                destination.subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** Shared zero-state. Every screen has one and they should all look the same. */
@Composable
fun EmptyState(message: String, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier.fillMaxSize().padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            message,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
