package support.ankita.field.tech

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.CancellationSignal
import androidx.core.content.ContextCompat
import androidx.core.location.LocationCompat
import androidx.core.location.LocationManagerCompat
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

data class Fix(val lat: Double, val lng: Double, val accuracyM: Double, val mock: Boolean)

/** One fresh fix from the platform LocationManager (no Play services dependency). Null when none within [timeoutMs]. */
object Locator {
    val ASK = arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)

    fun allowed(context: Context): Boolean = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    /** Where the phone was within the last hour: enough for a form filled in inside a building. */
    @SuppressLint("MissingPermission")
    fun last(context: Context): Fix? {
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        return listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER).mapNotNull { runCatching { lm.getLastKnownLocation(it) }.getOrNull() }
            .filter { System.currentTimeMillis() - it.time < 3_600_000 }.maxByOrNull { it.time }
            ?.let { Fix(it.latitude, it.longitude, if (it.hasAccuracy()) it.accuracy.toDouble() else 9999.0, LocationCompat.isMock(it)) }
    }

    @SuppressLint("MissingPermission") // callers ask for it first ([allowed], [ASK])
    suspend fun current(context: Context, timeoutMs: Long = 30_000): Fix? {
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        // inside a building the satellites may not be heard: then the place that the phone network gives, before giving up
        val on = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER).filter { lm.isProviderEnabled(it) }
        return on.firstNotNullOfOrNull { ask(context, lm, it, if (on.size == 1) timeoutMs else if (it == LocationManager.GPS_PROVIDER) timeoutMs * 2 / 3 else timeoutMs / 3) }
    }

    @SuppressLint("MissingPermission")
    private suspend fun ask(context: Context, lm: LocationManager, provider: String, timeoutMs: Long): Fix? {
        val loc: Location? = withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine { cont ->
                val cancel = CancellationSignal()
                cont.invokeOnCancellation { cancel.cancel() }
                LocationManagerCompat.getCurrentLocation(lm, provider, cancel, ContextCompat.getMainExecutor(context)) { l ->
                    if (cont.isActive) cont.resume(l)
                }
            }
        }
        return loc?.let { Fix(it.latitude, it.longitude, if (it.hasAccuracy()) it.accuracy.toDouble() else 9999.0, LocationCompat.isMock(it)) }
    }
}
