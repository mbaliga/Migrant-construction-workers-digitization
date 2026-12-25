package support.ankita.worker

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.AccountBox
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.Home
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import support.ankita.worker.screens.AskScreen
import support.ankita.worker.screens.ClaimDetailScreen
import support.ankita.worker.screens.ClaimStartScreen
import support.ankita.worker.screens.ClaimsScreen
import support.ankita.worker.screens.ConsentsScreen
import support.ankita.worker.screens.DetailsScreen
import support.ankita.worker.screens.EraseScreen
import support.ankita.worker.screens.FamilyScreen
import support.ankita.worker.screens.ForgotPinScreen
import support.ankita.worker.screens.HelpScreen
import support.ankita.worker.screens.HomeScreen
import support.ankita.worker.screens.LanguageScreen
import support.ankita.worker.screens.NomineeScreen
import support.ankita.worker.screens.OtpScreen
import support.ankita.worker.screens.PhoneScreen
import support.ankita.worker.screens.PinLoginScreen
import support.ankita.worker.screens.RecordScreen
import support.ankita.worker.screens.RenewalScreen
import support.ankita.worker.screens.SchemeDetailScreen
import support.ankita.worker.screens.SetPinScreen
import support.ankita.worker.screens.StaffCodeScreen
import support.ankita.worker.ui.LocalWorkerApp

/** Routes. Phone numbers never go into routes; the pending phone lives in [LoginFlow] in memory only. */
object Routes {
    const val LANG = "lang"
    const val PHONE = "phone"
    const val OTP = "otp"
    const val SET_PIN = "set_pin"
    const val PIN_LOGIN = "pin_login"
    const val FORGOT_PIN = "forgot_pin"
    const val STAFF_CODE = "staff_code"
    const val HOME = "home"
    const val SCHEME = "scheme/{code}"
    const val RECORD = "record"
    const val RENEWAL = "renewal"
    const val NOMINEE = "nominee"
    const val FAMILY = "family"
    const val CLAIMS = "claims"
    const val CLAIM = "claim/{id}"
    const val CLAIM_START = "claim_start?code={code}"
    const val DETAILS = "details"
    const val CONSENTS = "consents"
    const val ERASE = "erase"
    const val HELP = "help"
    const val ASK = "ask"

    fun scheme(code: String) = "scheme/$code"
    fun claim(id: String) = "claim/$id"
    fun claimStart(code: String?) = if (code == null) "claim_start" else "claim_start?code=$code"
}

/** In-memory state of the phone + OTP flow (W2/W4/W5). */
object LoginFlow {
    var phoneE164: String? = null
    var purpose: String = "login"
}

private data class Tab(val route: String, val label: Int, val icon: ImageVector)

private val TABS = listOf(
    Tab(Routes.HOME, R.string.w_tab_home, Icons.Filled.Home),
    Tab(Routes.CLAIMS, R.string.w_tab_claims, Icons.AutoMirrored.Filled.List),
    Tab(Routes.RECORD, R.string.w_tab_record, Icons.Filled.AccountBox),
    Tab(Routes.HELP, R.string.w_tab_help, Icons.Filled.Call),
)

@Composable
fun WorkerRoot(app: WorkerApp, onLanguageChanged: () -> Unit) {
    val nav = rememberNavController()
    // Decided once. Worked out again after signing in, it would turn into HOME, and the redrawn graph would skip the "make a PIN" screen.
    val start = remember {
        when {
            app.core.settings.language == null -> Routes.LANG
            app.core.api.isSignedIn() && app.workerId != null -> Routes.HOME
            else -> Routes.PHONE
        }
    }
    DisposableEffect(app) {
        app.core.sessionExpiredListener = {
            // Called from an OkHttp thread: hop to the main thread before navigating.
            android.os.Handler(android.os.Looper.getMainLooper()).post { nav.goToLogin() }
        }
        onDispose { app.core.sessionExpiredListener = null }
    }
    val backStack by nav.currentBackStackEntryAsState()
    val route = backStack?.destination?.route
    CompositionLocalProvider(LocalWorkerApp provides app) {
        Scaffold(
            contentWindowInsets = WindowInsets(0),
            bottomBar = {
                if (route in TABS.map { it.route }) {
                    NavigationBar {
                        TABS.forEach { tab ->
                            NavigationBarItem(
                                selected = route == tab.route,
                                onClick = {
                                    nav.navigate(tab.route) {
                                        popUpTo(nav.graph.findStartDestination().id) { saveState = true }
                                        launchSingleTop = true
                                        restoreState = true
                                    }
                                },
                                icon = { Icon(tab.icon, contentDescription = null) },
                                label = { Text(stringResource(tab.label)) },
                            )
                        }
                    }
                }
            },
        ) { padding ->
            NavHost(nav, startDestination = start, modifier = Modifier.padding(padding).consumeWindowInsets(padding)) {
                composable(Routes.LANG) {
                    LanguageScreen { lang ->
                        val changed = app.core.settings.language != lang
                        app.core.settings.language = lang
                        // leave this screen first: the redrawn app comes back to wherever it was, and one tap has to be enough
                        if (nav.previousBackStackEntry == null) nav.navigate(Routes.PHONE) { popUpTo(Routes.LANG) { inclusive = true } } else nav.popBackStack()
                        if (changed) onLanguageChanged()
                    }
                }
                composable(Routes.PHONE) {
                    PhoneScreen(
                        onCodeSent = { nav.navigate(Routes.OTP) },
                        onUsePin = { nav.navigate(Routes.PIN_LOGIN) },
                        onStaffCode = { nav.navigate(Routes.STAFF_CODE) },
                        onLanguage = { nav.navigate(Routes.LANG) },
                    )
                }
                composable(Routes.OTP) {
                    OtpScreen(onBack = { nav.popBackStack() }, onSignedIn = { firstLogin ->
                        if (firstLogin) nav.navigate(Routes.SET_PIN) { popUpTo(nav.graph.id) { inclusive = true } } else nav.goHome()
                    })
                }
                composable(Routes.STAFF_CODE) {
                    StaffCodeScreen(onBack = { nav.popBackStack() }, onSignedIn = { nav.navigate(Routes.SET_PIN) { popUpTo(nav.graph.id) { inclusive = true } } })
                }
                composable(Routes.SET_PIN) { SetPinScreen(onDone = { nav.goHome() }) }
                composable(Routes.PIN_LOGIN) {
                    PinLoginScreen(onBack = { nav.popBackStack() }, onSignedIn = { nav.goHome() }, onForgot = { nav.navigate(Routes.FORGOT_PIN) })
                }
                composable(Routes.FORGOT_PIN) { ForgotPinScreen(onBack = { nav.popBackStack() }, onDone = { nav.popBackStack() }, onSignedIn = { nav.goHome() }) }
                composable(Routes.HOME) {
                    HomeScreen(
                        onScheme = { nav.navigate(Routes.scheme(it)) },
                        onAsk = { nav.navigate(Routes.ASK) },
                        onRenewal = { nav.navigate(Routes.RENEWAL) },
                    )
                }
                composable(Routes.SCHEME) { entry ->
                    val code = entry.arguments?.getString("code").orEmpty()
                    SchemeDetailScreen(code, onBack = { nav.popBackStack() }, onStartClaim = { nav.navigate(Routes.claimStart(code)) }, onRenewal = { nav.navigate(Routes.RENEWAL) }, onNominee = { nav.navigate(Routes.NOMINEE) })
                }
                composable(Routes.RECORD) {
                    RecordScreen(
                        onOpen = { nav.navigate(it) },
                        onSignedOut = {
                            app.signOutLocal()
                            nav.goToLogin()
                        },
                    )
                }
                composable(Routes.RENEWAL) { RenewalScreen(onBack = { nav.popBackStack() }, onHelp = { nav.navigate(Routes.HELP) }) }
                composable(Routes.NOMINEE) { NomineeScreen(onBack = { nav.popBackStack() }) }
                composable(Routes.FAMILY) { FamilyScreen(onBack = { nav.popBackStack() }) }
                composable(Routes.CLAIMS) { ClaimsScreen(onClaim = { nav.navigate(Routes.claim(it)) }, onStart = { nav.navigate(Routes.claimStart(null)) }) }
                composable(Routes.CLAIM) { entry -> ClaimDetailScreen(entry.arguments?.getString("id").orEmpty(), onBack = { nav.popBackStack() }) }
                composable(Routes.CLAIM_START) { entry ->
                    ClaimStartScreen(entry.arguments?.getString("code"), onBack = { nav.popBackStack() }, onStarted = { nav.navigate(Routes.claim(it)) { popUpTo(Routes.CLAIMS) } })
                }
                composable(Routes.DETAILS) { DetailsScreen(onBack = { nav.popBackStack() }) }
                composable(Routes.CONSENTS) { ConsentsScreen(onBack = { nav.popBackStack() }) }
                composable(Routes.ERASE) { EraseScreen(onBack = { nav.popBackStack() }) }
                composable(Routes.HELP) { HelpScreen() }
                composable(Routes.ASK) {
                    AskScreen(onBack = { nav.popBackStack() }, onNavigate = { nav.navigate(it) { popUpTo(Routes.HOME) } })
                }
            }
        }
    }
}

private fun NavHostController.goHome() = navigate(Routes.HOME) { popUpTo(graph.id) { inclusive = true } }

private fun NavHostController.goToLogin() = navigate(Routes.PHONE) { popUpTo(graph.id) { inclusive = true } }

/** After a sign-in: remember whose it is, and check that this is a worker. Nothing here needs the network, so a right code is never spent for nothing. */
suspend fun finishLogin(app: WorkerApp): Boolean = withContext(Dispatchers.IO) {
    val me = app.core.api.signedInAs() ?: app.core.api.me()
    if (me.role != "worker") {
        runCatching { app.core.api.logout() }
        app.signOutLocal()
        false
    } else {
        app.workerId = me.sub
        support.ankita.core.sync.SyncWorker.schedule(app)
        true
    }
}
