package support.ankita.core.ui

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import support.ankita.api.http.ApiException
import support.ankita.api.http.OfflineException
import support.ankita.api.http.SessionExpiredException
import support.ankita.core.R
import support.ankita.core.security.BiometricCancelledException
import support.ankita.core.security.BiometricUnavailableException

/** UI state of one load. */
sealed interface Load<out T> {
    data object Loading : Load<Nothing>
    data class Ready<T>(val value: T) : Load<T>
    data class Failed(val error: Throwable) : Load<Nothing>
}

class LoadHandle<T>(val state: Load<T>, val reload: () -> Unit)

/** Runs [block] when the keys change or [LoadHandle.reload] is called. */
@Composable
fun <T> rememberLoad(vararg keys: Any?, block: suspend () -> T): LoadHandle<T> {
    var tick by remember { mutableIntStateOf(0) }
    var state by remember(*keys) { mutableStateOf<Load<T>>(Load.Loading) }
    LaunchedEffect(*keys, tick) {
        state = Load.Loading
        state = try {
            Load.Ready(block())
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Load.Failed(e)
        }
    }
    return LoadHandle(state) { tick++ }
}

/** Error -> user words. Codes come from problem+json; nothing from the request is echoed. */
object ErrorText {
    @StringRes
    fun of(e: Throwable): Int = when (e) {
        is OfflineException -> R.string.core_err_offline
        is SessionExpiredException -> R.string.core_err_session
        is BiometricCancelledException -> R.string.core_err_biometric_cancelled
        is BiometricUnavailableException -> R.string.core_err_biometric_unavailable
        is ApiException -> when {
            e.status == 401 -> R.string.core_err_session
            e.status == 403 && e.code == "emulation_read_only" -> R.string.core_err_read_only
            e.status == 403 && e.code == "device_revoked" -> R.string.core_err_device_revoked
            e.status == 403 -> R.string.core_err_forbidden
            e.status == 404 -> R.string.core_err_not_found
            e.status == 409 -> R.string.core_err_conflict
            e.status == 422 -> R.string.core_err_validation
            e.status == 429 -> R.string.core_err_rate_limited
            e.status == 501 -> R.string.core_err_not_configured
            else -> R.string.core_err_generic
        }
        else -> R.string.core_err_generic
    }
}
