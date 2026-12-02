package com.savinkopav.flutter_geolocation_provider

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location as AndroidLocation
import android.location.LocationListener
import android.location.LocationManager
import android.util.Log
import io.flutter.embedding.engine.plugins.activity.ActivityPluginBinding
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.mockito.ArgumentCaptor
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.eq
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockStatic
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`

@OptIn(ExperimentalCoroutinesApi::class)
internal class SimpleGeolocationImplTest {
    private val dispatcher = StandardTestDispatcher()
    private val scheduler = dispatcher.scheduler
    private val context = mock(Context::class.java)
    private val locationManager = mock(LocationManager::class.java)
    private val packageManager = mock(PackageManager::class.java)
    private val activityBinding = mock(ActivityPluginBinding::class.java)
    private lateinit var api: SimpleGeolocationImpl

    @BeforeTest
    fun attach() {
        Dispatchers.setMain(dispatcher)
        `when`(context.packageName).thenReturn(PACKAGE_NAME)
        `when`(context.packageManager).thenReturn(packageManager)
        `when`(context.getSystemService(Context.LOCATION_SERVICE)).thenReturn(locationManager)
        `when`(packageManager.checkPermission(Manifest.permission.ACCESS_FINE_LOCATION, PACKAGE_NAME))
            .thenReturn(PackageManager.PERMISSION_GRANTED)
        `when`(packageManager.checkPermission(Manifest.permission.ACCESS_COARSE_LOCATION, PACKAGE_NAME))
            .thenReturn(PackageManager.PERMISSION_DENIED)
        `when`(locationManager.getProviders(true)).thenReturn(listOf(LocationManager.GPS_PROVIDER))
        api = SimpleGeolocationImpl(context, dispatcher)
        api.onActivityAttach(activityBinding)
    }

    @AfterTest
    fun detach() {
        api.onEngineDetach()
        scheduler.runCurrent()
        Dispatchers.resetMain()
    }

    @Test
    fun gpsReturnsCoordinateWhenNetworkProviderDisappears() {
        `when`(locationManager.getProviders(true))
            .thenReturn(listOf(LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER))
        doThrow(IllegalArgumentException("Provider unavailable")).`when`(locationManager)
            .requestLocationUpdates(eq(LocationManager.NETWORK_PROVIDER), eq(0L), eq(0f), any(LocationListener::class.java))

        val results = mutableListOf<Result<Location>>()
        api.requestLocationUpdates { results.add(it) }
        scheduler.runCurrent()
        val listener = gpsListeners().single()
        listener.onLocationChanged(fix(53.9, 27.56))
        scheduler.advanceUntilIdle()

        assertEquals(Location(53.9, 27.56), results.single().getOrThrow())
        verify(locationManager).removeUpdates(listener)
    }

    @Test
    fun overlappingRequestsHaveIndependentListenersAndEachCompletesOnce() {
        val firstResults = mutableListOf<Result<Location>>()
        val secondResults = mutableListOf<Result<Location>>()
        api.requestLocationUpdates { firstResults.add(it) }
        api.requestLocationUpdates { secondResults.add(it) }
        scheduler.runCurrent()

        val (firstListener, secondListener) = gpsListeners(2)
        assertNotSame(firstListener, secondListener)
        firstListener.onLocationChanged(fix(1.0, 2.0))
        scheduler.runCurrent()
        assertTrue(secondResults.isEmpty())

        secondListener.onLocationChanged(fix(3.0, 4.0))
        scheduler.advanceUntilIdle()

        assertEquals(Location(1.0, 2.0), firstResults.single().getOrThrow())
        assertEquals(Location(3.0, 4.0), secondResults.single().getOrThrow())
        verify(locationManager).removeUpdates(firstListener)
        verify(locationManager).removeUpdates(secondListener)
    }

    @Test
    fun timeoutRemovesListenerAndIgnoresLateFix() {
        val results = mutableListOf<Result<Location>>()
        api.requestLocationUpdates { results.add(it) }
        scheduler.runCurrent()
        val listener = gpsListeners().single()

        scheduler.advanceTimeBy(19_999L)
        assertTrue(results.isEmpty())
        scheduler.advanceTimeBy(1L)
        scheduler.runCurrent()

        listener.onLocationChanged(fix(1.0, 2.0))
        scheduler.runCurrent()

        assertIs<ProviderNotResponding>(results.single().exceptionOrNull())
        verify(locationManager).removeUpdates(listener)
    }

    @Test
    fun disposeCancelsPendingFixAndAllowsAnotherRequest() {
        val cancelled = mutableListOf<Result<Location>>()
        api.requestLocationUpdates { cancelled.add(it) }
        scheduler.runCurrent()
        api.dispose()
        scheduler.runCurrent()

        val completed = mutableListOf<Result<Location>>()
        api.requestLocationUpdates { completed.add(it) }
        scheduler.runCurrent()
        val (oldListener, newListener) = gpsListeners(2)
        oldListener.onLocationChanged(fix(1.0, 2.0))
        newListener.onLocationChanged(fix(3.0, 4.0))
        scheduler.advanceUntilIdle()

        assertIs<CancellationException>(cancelled.single().exceptionOrNull())
        assertEquals(Location(3.0, 4.0), completed.single().getOrThrow())
        verify(locationManager).removeUpdates(oldListener)
        verify(locationManager).removeUpdates(newListener)
    }

    @Test
    fun getLastLocationBeforeActivityAttachReturnsZeroCoordinates() {
        val headlessApi = SimpleGeolocationImpl(context, dispatcher)
        try {
            val results = mutableListOf<Result<Location>>()
            headlessApi.getLastLocation { results.add(it) }
            scheduler.advanceUntilIdle()

            assertEquals(Location(0.0, 0.0), results.single().getOrThrow())
            verifyNoInteractions(context, locationManager, packageManager)
        } finally {
            headlessApi.onEngineDetach()
        }
    }

    @Test
    fun getLastLocationWithoutLocationServiceReturnsZeroCoordinates() {
        `when`(context.getSystemService(Context.LOCATION_SERVICE)).thenReturn(null)

        val results = mutableListOf<Result<Location>>()
        api.getLastLocation { results.add(it) }
        scheduler.advanceUntilIdle()

        assertEquals(Location(0.0, 0.0), results.single().getOrThrow())
        verifyNoInteractions(locationManager, packageManager)
    }

    @Test
    fun detachCancelsPendingCacheReadAndReattachAllowsAnotherRead() {
        val cancelled = mutableListOf<Result<Location>>()
        api.getLastLocation { cancelled.add(it) }
        api.onActivityDetach()
        scheduler.runCurrent()

        val detached = mutableListOf<Result<Location>>()
        api.getLastLocation { detached.add(it) }
        scheduler.advanceUntilIdle()

        val reattached = mock(ActivityPluginBinding::class.java)
        api.onActivityAttach(reattached)
        `when`(locationManager.allProviders).thenReturn(listOf(LocationManager.GPS_PROVIDER))
        val completed = mutableListOf<Result<Location>>()
        api.getLastLocation { completed.add(it) }
        scheduler.advanceUntilIdle()

        assertIs<CancellationException>(cancelled.single().exceptionOrNull())
        assertEquals(Location(0.0, 0.0), detached.single().getOrThrow())
        assertEquals(Location(0.0, 0.0), completed.single().getOrThrow())
        verify(activityBinding).removeRequestPermissionsResultListener(api)
        verify(reattached).addRequestPermissionsResultListener(api)
    }

    @Test
    fun engineDetachCancelsPendingFixAndRemovesListener() {
        val results = mutableListOf<Result<Location>>()
        api.requestLocationUpdates { results.add(it) }
        scheduler.runCurrent()
        val listener = gpsListeners().single()

        api.onEngineDetach()
        scheduler.runCurrent()
        listener.onLocationChanged(fix(1.0, 2.0))
        scheduler.advanceUntilIdle()

        assertIs<CancellationException>(results.single().exceptionOrNull())
        verify(locationManager).removeUpdates(listener)
        verify(activityBinding).removeRequestPermissionsResultListener(api)
    }

    @Test
    fun cacheUsesMostRecentFixAcrossProviders() {
        val gpsFix = fix(1.0, 2.0, timestamp = 100L)
        val networkFix = fix(3.0, 4.0, timestamp = 200L)
        `when`(locationManager.allProviders)
            .thenReturn(listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER))
        `when`(locationManager.getLastKnownLocation(LocationManager.GPS_PROVIDER))
            .thenReturn(gpsFix)
        `when`(locationManager.getLastKnownLocation(LocationManager.NETWORK_PROVIDER))
            .thenReturn(networkFix)

        val results = mutableListOf<Result<Location>>()
        api.getLastLocation { results.add(it) }
        scheduler.advanceUntilIdle()

        assertEquals(Location(3.0, 4.0), results.single().getOrThrow())
    }

    @Test
    fun deniedLocationRequestDoesNotPreventLaterApproximateLocation() {
        `when`(packageManager.checkPermission(Manifest.permission.ACCESS_FINE_LOCATION, PACKAGE_NAME))
            .thenReturn(PackageManager.PERMISSION_DENIED)
        val denied = mutableListOf<Result<Location>>()
        api.getLastLocation { denied.add(it) }
        scheduler.runCurrent()
        assertIs<LocationAccessDenied>(denied.single().exceptionOrNull())

        `when`(packageManager.checkPermission(Manifest.permission.ACCESS_COARSE_LOCATION, PACKAGE_NAME))
            .thenReturn(PackageManager.PERMISSION_GRANTED)
        val permission = mutableListOf<Result<Unit>>()
        api.requestLocationPermission { permission.add(it) }
        permission.single().getOrThrow()

        val completed = mutableListOf<Result<Location>>()
        api.requestLocationUpdates { completed.add(it) }
        scheduler.runCurrent()
        val listener = gpsListeners().single()
        listener.onLocationChanged(fix(3.0, 4.0))
        scheduler.advanceUntilIdle()

        assertEquals(Location(3.0, 4.0), completed.single().getOrThrow())
        verify(locationManager).removeUpdates(listener)
    }

    @Test
    fun permissionCheckFailureCompletesCallAndCanBeRetried() {
        val error = IllegalStateException("Package manager unavailable")
        `when`(packageManager.checkPermission(Manifest.permission.ACCESS_FINE_LOCATION, PACKAGE_NAME))
            .thenThrow(error)
            .thenReturn(PackageManager.PERMISSION_GRANTED)

        val failed = mutableListOf<Result<Unit>>()
        val retried = mutableListOf<Result<Unit>>()
        api.requestLocationPermission { failed.add(it) }
        api.requestLocationPermission { retried.add(it) }

        assertSame(error, failed.single().exceptionOrNull())
        retried.single().getOrThrow()
    }

    @Test
    fun locationServiceLookupFailureIsReturnedToCaller() {
        val error = IllegalStateException("Location service unavailable")
        `when`(context.getSystemService(Context.LOCATION_SERVICE)).thenThrow(error)

        val results = mutableListOf<Result<Location>>()
        api.getLastLocation { results.add(it) }
        scheduler.advanceUntilIdle()

        assertSame(error, results.single().exceptionOrNull())
    }

    @Test
    fun failedReplyIsAttemptedOnceAfterListenerCleanup() {
        val log = mockStatic(Log::class.java)
        try {
            val results = mutableListOf<Result<Location>>()
            api.requestLocationUpdates {
                results.add(it)
                throw IllegalStateException("Messenger detached")
            }
            scheduler.runCurrent()
            val listener = gpsListeners().single()

            listener.onLocationChanged(fix(1.0, 2.0))
            scheduler.advanceUntilIdle()

            assertEquals(Location(1.0, 2.0), results.single().getOrThrow())
            verify(locationManager).removeUpdates(listener)
            log.verify {
                Log.w(eq("SimpleGeolocationImpl"), eq("Failed to send geolocation result"), any(Throwable::class.java))
            }
        } finally {
            log.close()
        }
    }

    @Test
    fun failedPermissionListenerRemovalStillCancelsLocationRequest() {
        val log = mockStatic(Log::class.java)
        try {
            doThrow(IllegalStateException("Activity binding detached")).`when`(activityBinding)
                .removeRequestPermissionsResultListener(api)
            val results = mutableListOf<Result<Location>>()
            api.requestLocationUpdates { results.add(it) }
            scheduler.runCurrent()
            val listener = gpsListeners().single()

            api.onActivityDetach()
            scheduler.advanceUntilIdle()

            assertIs<CancellationException>(results.single().exceptionOrNull())
            verify(locationManager).removeUpdates(listener)
        } finally {
            log.close()
        }
    }

    @Test
    fun failedLocationListenerRemovalPreservesResultAndIgnoresLateFix() {
        val log = mockStatic(Log::class.java)
        try {
            val results = mutableListOf<Result<Location>>()
            api.requestLocationUpdates { results.add(it) }
            scheduler.runCurrent()
            val listener = gpsListeners().single()
            doThrow(IllegalStateException("Location service disconnected")).`when`(locationManager)
                .removeUpdates(listener)

            listener.onLocationChanged(fix(1.0, 2.0))
            scheduler.runCurrent()
            listener.onLocationChanged(fix(3.0, 4.0))
            scheduler.advanceUntilIdle()

            assertEquals(Location(1.0, 2.0), results.single().getOrThrow())
            verify(locationManager).removeUpdates(listener)
        } finally {
            log.close()
        }
    }

    private fun gpsListeners(count: Int = 1): List<LocationListener> {
        val captor = ArgumentCaptor.forClass(LocationListener::class.java)
        verify(locationManager, times(count))
            .requestLocationUpdates(eq(LocationManager.GPS_PROVIDER), eq(0L), eq(0f), captor.capture())
        return captor.allValues
    }

    private fun fix(latitude: Double, longitude: Double, timestamp: Long = 100L): AndroidLocation {
        val location = mock(AndroidLocation::class.java)
        `when`(location.latitude).thenReturn(latitude)
        `when`(location.longitude).thenReturn(longitude)
        `when`(location.time).thenReturn(timestamp)
        `when`(location.elapsedRealtimeNanos).thenReturn(timestamp)
        return location
    }

    private companion object {
        const val PACKAGE_NAME = "com.example.location"
    }
}
