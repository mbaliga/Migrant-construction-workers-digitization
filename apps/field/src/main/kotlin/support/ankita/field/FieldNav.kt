package support.ankita.field

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import support.ankita.api.http.ApiException
import support.ankita.api.http.OfflineException
import support.ankita.api.http.Session
import support.ankita.api.routing.AppKind
import support.ankita.api.routing.RoleRouter
import support.ankita.api.routing.RoomSet
import support.ankita.core.sync.SyncWorker
import support.ankita.core.ui.EmulationBanner
import support.ankita.core.ui.ErrorPanel
import support.ankita.core.ui.Loading
import support.ankita.field.admin.AdminRooms
import support.ankita.field.auth.LoginFlow
import support.ankita.field.tech.TechRooms
import support.ankita.field.ui.LocalFieldApp
import support.ankita.field.ui.LocalReadOnly
import java.time.Instant
import androidx.compose.ui.res.stringResource

/** Top-level state: signed out (login screens), resolving the profile, or one room set. */
sealed interface Screen {
    data object Login : Screen
    data object Resolving : Screen
    data class Rooms(val set: RoomSet) : Screen
}

@Composable
fun FieldRoot(app: FieldApp, invite: MutableState<String?>, onLanguageChanged: () -> Unit) {
    val scope = rememberCoroutineScope()
    var screen by remember { mutableStateOf<Screen>(if (app.core.api.isSignedIn()) Screen.Resolving else Screen.Login) }

    fun resolve() {
        screen = Screen.Resolving
        scope.launch {
            val emu = app.emulation
            if (emu != null) {
                screen = Screen.Rooms(RoomSet.EmulatedTechRooms(emu.techDisplay, emu.expiresAt))
                return@launch
            }
            screen = try {
                val profile = app.core.api.profile()
                app.lastProfile = profile
                if (profile.role == "field_tech") (profile.subject ?: profile.sub)?.let { app.mirror.keepFor(it, profile.regionIds) }
                Screen.Rooms(RoleRouter.route(AppKind.FIELD, profile))
            } catch (e: OfflineException) {
                // No signal: techs keep working from the local copy with the last known profile.
                app.lastProfile?.let { Screen.Rooms(RoleRouter.route(AppKind.FIELD, it)) } ?: Screen.Login
            } catch (e: ApiException) {
                // a server that restarts has signed nobody out
                app.lastProfile?.takeIf { e.isServerTrouble }?.let { Screen.Rooms(RoleRouter.route(AppKind.FIELD, it)) } ?: Screen.Login
            } catch (e: Exception) {
                Screen.Login
            }
            if ((screen as? Screen.Rooms)?.set is RoomSet.TechRooms) SyncWorker.schedule(app)
        }
    }

    fun endEmulation() {
        val emu = app.emulation ?: return
        app.emulation = null
        app.core.api.useSession(emu.adminSession)
        scope.launch {
            runCatching { app.core.api.endEmulation(emu.sessionId) }
            resolve()
        }
    }

    DisposableEffect(app) {
        app.core.sessionExpiredListener = {
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                if (app.emulation != null) endEmulation() else screen = Screen.Login
            }
        }
        onDispose { app.core.sessionExpiredListener = null }
    }
    LaunchedEffect(Unit) { if (screen == Screen.Resolving) resolve() }
    LaunchedEffect(invite.value) { if (invite.value != null && screen != Screen.Login && app.emulation == null) screen = Screen.Login }

    CompositionLocalProvider(LocalFieldApp provides app) {
        when (val s = screen) {
            Screen.Login -> LoginFlow(invite = invite, onSignedIn = { resolve() }, onLanguageChanged = onLanguageChanged)
            Screen.Resolving -> Loading()
            is Screen.Rooms -> when (val set = s.set) {
                is RoomSet.TechRooms -> TechRooms(onSignedOut = { screen = Screen.Login })
                is RoomSet.AdminRooms -> AdminRooms(
                    set = set,
                    onSignedOut = { screen = Screen.Login },
                    onEmulationStarted = { resolve() },
                )
                is RoomSet.EmulatedTechRooms -> EmulatedRooms(app, set, onEnd = { endEmulation() })
                is RoomSet.WrongApp -> ErrorPanel(stringResource(R.string.f_wrong_app), onRetry = {
                    scope.launch {
                        runCatching { app.core.api.logout() }
                        app.signOutLocal(forgetDevice = false)
                        screen = Screen.Login
                    }
                })
                RoomSet.WorkerRooms -> ErrorPanel(stringResource(R.string.f_wrong_app), onRetry = { screen = Screen.Login })
            }
        }
    }
}

/** Tech rooms, read-only, under a persistent banner with a countdown; ends itself at expiry. */
@Composable
private fun EmulatedRooms(app: FieldApp, set: RoomSet.EmulatedTechRooms, onEnd: () -> Unit) {
    var now by remember { mutableStateOf(Instant.now()) }
    LaunchedEffect(set) {
        while (true) {
            now = Instant.now()
            if (!now.isBefore(set.expiresAt)) {
                onEnd()
                break
            }
            delay(1000)
        }
    }
    val emu = app.emulation
    Column {
        EmulationBanner(emu?.techDisplay ?: set.techDisplay, RoleRouter.countdown(RoleRouter.remaining(set, now)), onEnd)
        CompositionLocalProvider(LocalReadOnly provides true) {
            TechRooms(onSignedOut = onEnd)
        }
    }
}

/** Start view-as-tech: keep the admin session aside, switch to the short read-only token. */
suspend fun startEmulation(app: FieldApp, techId: String, techDisplay: String, reason: String) {
    val admin = app.core.api.currentSession() ?: error("not signed in")
    val r = app.core.api.startEmulation(techId, reason)
    val expires = Instant.parse(r.session.expiresAt)
    app.emulation = Emulation(r.session.id, r.session.techEmployeeCode ?: techDisplay, expires, admin)
    app.core.api.useSession(Session(r.accessToken, null, "field_tech", expires.toEpochMilli()))
}
