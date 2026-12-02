package com.savinkopav.flutter_geolocation_provider

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location as AndroidLocation
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import io.flutter.embedding.engine.plugins.activity.ActivityPluginBinding
import io.flutter.plugin.common.PluginRegistry
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal class SimpleGeolocationImpl(
    private val applicationContext: Context,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) : SimpleGeolocationApi, PluginRegistry.RequestPermissionsResultListener {

    private val locationScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var activityBinding: ActivityPluginBinding? = null
    private var permissionRequest: PermissionRequest? = null

    fun onActivityAttach(binding: ActivityPluginBinding) {
        binding.addRequestPermissionsResultListener(this)
        activityBinding = binding
    }

    fun onActivityDetach() {
        val binding = activityBinding
        activityBinding = null

        try {
            binding?.removeRequestPermissionsResultListener(this)
        } catch (error: RuntimeException) {
            Log.w(TAG, "Failed to remove permission listener", error)
        }

        val cancellation = CancellationException("Location activity detached")
        locationScope.coroutineContext.cancelChildren(cancellation)
        finishPermissionRequest(Result.failure(cancellation))
    }

    fun onEngineDetach() {
        try {
            onActivityDetach()
        } finally {
            locationScope.cancel()
        }
    }

    override fun requestLocationPermission(callback: (Result<Unit>) -> Unit) {
        var startedRequest: PermissionRequest? = null
        try {
            if (hasLocationPermission()) {
                reply(callback, Result.success(Unit))
                return
            }

            val activity = checkNotNull(activityBinding?.activity) {
                "Location permission requires an attached activity"
            }
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
                reply(callback, Result.failure(LocationAccessDenied()))
                return
            }

            val pending = permissionRequest
            if (pending != null) {
                pending.callbacks.add(callback)
                return
            }

            val request = PermissionRequest(nextPermissionRequestCode, mutableListOf(callback))
            nextPermissionRequestCode = (nextPermissionRequestCode + 1) and 0xFFFF
            startedRequest = request
            permissionRequest = request
            activity.requestPermissions(LOCATION_PERMISSIONS, request.code)
        } catch (error: RuntimeException) {
            val result = Result.failure<Unit>(error)
            if (startedRequest == null) {
                reply(callback, result)
            } else if (permissionRequest === startedRequest) {
                finishPermissionRequest(result)
            }
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ): Boolean {
        if (permissionRequest?.code != requestCode) return false

        val result = try {
            val activity = checkNotNull(activityBinding?.activity) {
                "Location permission requires an attached activity"
            }
            when {
                permissions.isEmpty() || grantResults.isEmpty() -> Result.failure(LocationAccessDenied())
                permissions.indices.any { index ->
                    permissions[index] in LOCATION_PERMISSIONS &&
                        grantResults.getOrNull(index) == PackageManager.PERMISSION_GRANTED
                } -> Result.success(Unit)
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
                    LOCATION_PERMISSIONS.any { activity.shouldShowRequestPermissionRationale(it) } ->
                    Result.failure(LocationAccessDenied())
                else -> Result.failure(LocationAccessPermanentlyDenied())
            }
        } catch (error: RuntimeException) {
            Result.failure(error)
        }
        finishPermissionRequest(result)
        return true
    }

    override fun getLastLocation(callback: (Result<Location>) -> Unit) {
        launchLocationRequest(callback) {
            val manager = if (activityBinding == null) null else getLocationManager()
            val cached = manager?.let {
                requireLocationPermission()
                readLatestCachedLocation(it)
            }
            // Flutter callers receive (0, 0) when the cache is unavailable or empty.
            cached?.toPigeonLocation() ?: Location(0.0, 0.0)
        }
    }

    override fun requestLocationUpdates(callback: (Result<Location>) -> Unit) {
        launchLocationRequest(callback) {
            checkNotNull(activityBinding) { "Location requires an attached activity" }
            requireLocationPermission()
            val manager = getLocationManager() ?: throw LocationProviderDenied()
            awaitLocation(manager).toPigeonLocation()
        }
    }

    override fun dispose() {
        locationScope.coroutineContext.cancelChildren(CancellationException("Location request disposed"))
    }

    private fun launchLocationRequest(
        callback: (Result<Location>) -> Unit,
        request: suspend () -> Location
    ) {
        // Pigeon calls on the platform thread. Enter the request before detach can cancel it.
        locationScope.launch(start = CoroutineStart.UNDISPATCHED) {
            val result = try {
                ensureActive()
                Result.success(request())
            } catch (cancelled: CancellationException) {
                reply(callback, Result.failure(cancelled))
                throw cancelled
            } catch (_: SecurityException) {
                Result.failure(LocationAccessDenied())
            } catch (error: Exception) {
                Result.failure(error)
            }
            reply(callback, result)
        }
    }

    private fun getLocationManager(): LocationManager? =
        applicationContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager

    private fun requireLocationPermission() {
        if (!hasLocationPermission()) throw LocationAccessDenied()
    }

    private suspend fun readLatestCachedLocation(manager: LocationManager): AndroidLocation? =
        withContext(ioDispatcher) {
            var latest: AndroidLocation? = null
            for (provider in manager.allProviders) {
                ensureActive()
                if (!isLocationProvider(provider) && provider != LocationManager.PASSIVE_PROVIDER) {
                    continue
                }
                val candidate = getCachedLocation(manager, provider) ?: continue
                if (latest == null || candidate.measurementTime > latest.measurementTime) {
                    latest = candidate
                }
            }
            latest
        }

    private suspend fun awaitLocation(manager: LocationManager): AndroidLocation {
        val providers = manager.getProviders(true).filter(::isLocationProvider)
        if (providers.isEmpty()) throw LocationProviderDenied()

        var listener: LocationListener? = null
        var pendingFix: CancellableContinuation<AndroidLocation>?
        try {
            return withTimeoutOrNull(LOCATION_TIMEOUT_MILLIS) {
                suspendCancellableCoroutine<AndroidLocation> { continuation ->
                    pendingFix = continuation
                    val enabledProviders = mutableSetOf<String>()
                    val requestListener = object : LocationListener {
                        override fun onLocationChanged(location: AndroidLocation) {
                            pendingFix?.takeIf { it.isActive }?.resume(location)
                        }

                        override fun onProviderEnabled(provider: String) {
                            enabledProviders.add(provider)
                        }

                        override fun onProviderDisabled(provider: String) {
                            enabledProviders.remove(provider)
                            if (enabledProviders.isEmpty()) {
                                pendingFix?.takeIf { it.isActive }
                                    ?.resumeWithException(LocationProviderDenied())
                            }
                        }

                        @Suppress("OVERRIDE_DEPRECATION")
                        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
                    }
                    listener = requestListener

                    var registrationError: RuntimeException? = null
                    for (provider in providers) {
                        try {
                            // This overload delivers callbacks on the calling thread's Looper.
                            manager.requestLocationUpdates(provider, 0L, 0f, requestListener)
                            enabledProviders.add(provider)
                        } catch (_: IllegalArgumentException) {
                            // The provider may have disappeared since it was listed.
                        } catch (_: SecurityException) {
                            // Some Android versions require fine permission for specific providers.
                        } catch (error: RuntimeException) {
                            registrationError = error
                        }
                    }
                    if (enabledProviders.isEmpty() && continuation.isActive) {
                        val failure = when {
                            !hasLocationPermission() -> LocationAccessDenied()
                            registrationError != null -> registrationError
                            else -> LocationProviderDenied()
                        }
                        continuation.resumeWithException(failure)
                    }
                }
            } ?: throw ProviderNotResponding()
        } finally {
            // Drop the suspended call even if Android cannot unregister the listener.
            pendingFix = null
            listener?.let {
                try {
                    manager.removeUpdates(it)
                } catch (error: RuntimeException) {
                    Log.w(TAG, "Failed to remove location updates", error)
                }
            }
        }
    }

    private fun getCachedLocation(manager: LocationManager, provider: String): AndroidLocation? =
        try {
            manager.getLastKnownLocation(provider)
        } catch (_: IllegalArgumentException) {
            null
        } catch (denied: SecurityException) {
            if (!hasLocationPermission()) throw denied
            null
        }

    private fun isLocationProvider(provider: String): Boolean =
        provider == LocationManager.GPS_PROVIDER ||
            provider == LocationManager.NETWORK_PROVIDER ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && provider == LocationManager.FUSED_PROVIDER)

    private val AndroidLocation.measurementTime: Long
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1) {
            elapsedRealtimeNanos
        } else {
            time
        }

    private fun AndroidLocation.toPigeonLocation() = Location(latitude, longitude)

    private fun hasLocationPermission(): Boolean {
        val packageManager = applicationContext.packageManager
        val packageName = applicationContext.packageName
        return LOCATION_PERMISSIONS.any {
            packageManager.checkPermission(it, packageName) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun finishPermissionRequest(result: Result<Unit>) {
        val request = permissionRequest ?: return
        permissionRequest = null
        request.callbacks.forEach { callback -> reply(callback, result) }
    }

    private fun <T> reply(callback: (Result<T>) -> Unit, result: Result<T>) {
        try {
            callback(result)
        } catch (error: RuntimeException) {
            // The messenger may already have consumed the reply, so it cannot be retried.
            Log.w(TAG, "Failed to send geolocation result", error)
        }
    }

    private class PermissionRequest(
        val code: Int,
        val callbacks: MutableList<(Result<Unit>) -> Unit>
    )

    private companion object {
        const val TAG = "SimpleGeolocationImpl"
        const val LOCATION_TIMEOUT_MILLIS = 20_000L
        // Shared on the platform thread so late results cannot match the next engine's request.
        var nextPermissionRequestCode = 0x4C00
        val LOCATION_PERMISSIONS = arrayOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
    }
}
