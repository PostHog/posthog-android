package com.posthog.android.internal

import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.posthog.android.mockPermission
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@RunWith(AndroidJUnit4::class)
internal class PostHogAndroidNetworkStatusTest {
    private val context = mock<Context>()

    private fun getSut(registrationExecutor: Executor = Executor { it.run() }): PostHogAndroidNetworkStatus {
        return PostHogAndroidNetworkStatus(context, registrationExecutor)
    }

    private fun mockCapabilities(
        wifi: Boolean = false,
        bluetooth: Boolean = false,
        cellular: Boolean = false,
    ): NetworkCapabilities {
        return mock<NetworkCapabilities>().also {
            whenever(it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)).thenReturn(wifi)
            whenever(it.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH)).thenReturn(bluetooth)
            whenever(it.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)).thenReturn(cellular)
        }
    }

    @Test
    fun `returns connected if no connectivity manager`() {
        assertTrue(getSut().isConnected())
    }

    @Test
    fun `returns connected and does not register if no permission`() {
        val sut = getSut()
        val connectivityManager = mockPermission(context, PackageManager.PERMISSION_DENIED)

        sut.register {}

        assertTrue(sut.isConnected())
        verifyNoInteractions(connectivityManager)
    }

    @Test
    fun `isConnected synchronously resolves unknown state`() {
        val sut = getSut()
        val connectivityManager = mockPermission(context)

        assertFalse(sut.isConnected())

        verify(connectivityManager).activeNetwork
    }

    @Test
    @Config(sdk = [34])
    fun `relies on callback without querying connectivity service`() {
        val sut = getSut()
        val connectivityManager = mockPermission(context)

        sut.register {}

        assertTrue(sut.isConnected())
        assertTrue(sut.getNetworkProperties().isEmpty())
        verify(connectivityManager, never()).activeNetwork
    }

    @Test
    @Config(sdk = [34])
    fun `updates connectivity and properties from callback`() {
        val sut = getSut()
        val connectivityManager = mockPermission(context)
        val callbackCaptor = argumentCaptor<ConnectivityManager.NetworkCallback>()
        var availableCalls = 0

        sut.register { availableCalls++ }
        verify(connectivityManager).registerDefaultNetworkCallback(callbackCaptor.capture())

        val network = mock<Network>()
        val capabilities = mockCapabilities(wifi = true)

        callbackCaptor.firstValue.onAvailable(network)
        callbackCaptor.firstValue.onCapabilitiesChanged(network, capabilities)

        assertTrue(sut.isConnected())
        assertEquals(1, availableCalls)
        assertEquals(
            mapOf(
                "\$network_wifi" to true,
                "\$network_bluetooth" to false,
                "\$network_cellular" to false,
            ),
            sut.getNetworkProperties(),
        )

        callbackCaptor.firstValue.onLost(network)

        assertFalse(sut.isConnected())
        assertTrue(sut.getNetworkProperties().isEmpty())
    }

    @Test
    @Config(sdk = [34])
    fun `does not restore a previous default network after handover`() {
        val sut = getSut()
        val connectivityManager = mockPermission(context)
        val callbackCaptor = argumentCaptor<ConnectivityManager.NetworkCallback>()
        sut.register {}
        verify(connectivityManager).registerDefaultNetworkCallback(callbackCaptor.capture())

        val wifiNetwork = mock<Network>()
        val cellularNetwork = mock<Network>()
        callbackCaptor.firstValue.onAvailable(wifiNetwork)
        callbackCaptor.firstValue.onCapabilitiesChanged(wifiNetwork, mockCapabilities(wifi = true))
        callbackCaptor.firstValue.onAvailable(cellularNetwork)
        callbackCaptor.firstValue.onCapabilitiesChanged(cellularNetwork, mockCapabilities(cellular = true))

        // A late callback from the previously-default network must not replace the snapshot.
        callbackCaptor.firstValue.onCapabilitiesChanged(wifiNetwork, mockCapabilities(wifi = true))
        assertEquals(true, sut.getNetworkProperties()["\$network_cellular"])

        callbackCaptor.firstValue.onLost(cellularNetwork)

        assertFalse(sut.isConnected())
        assertTrue(sut.getNetworkProperties().isEmpty())
    }

    @Test
    @Config(sdk = [34])
    fun `registers one system callback and notifies every listener`() {
        val sut = getSut()
        val connectivityManager = mockPermission(context)
        val callbackCaptor = argumentCaptor<ConnectivityManager.NetworkCallback>()
        var firstCalls = 0
        var secondCalls = 0

        sut.register { firstCalls++ }
        sut.register { secondCalls++ }

        verify(connectivityManager, times(1)).registerDefaultNetworkCallback(callbackCaptor.capture())

        callbackCaptor.firstValue.onAvailable(mock())

        assertEquals(1, firstCalls)
        assertEquals(1, secondCalls)
    }

    @Test
    @Config(sdk = [23])
    fun `refreshes snapshot from isConnected on API 23`() {
        val sut = getSut()
        val connectivityManager = mockPermission(context)
        val network = mock<Network>()
        val capabilities = mockCapabilities(bluetooth = true)
        whenever(connectivityManager.activeNetwork).thenReturn(network)
        whenever(connectivityManager.getNetworkCapabilities(network)).thenReturn(capabilities)

        sut.register {}
        assertTrue(sut.getNetworkProperties().isEmpty())

        assertTrue(sut.isConnected())

        assertEquals(true, sut.getNetworkProperties()["\$network_bluetooth"])
    }

    @Test
    @Config(sdk = [34])
    fun `refreshes snapshot from isConnected when callback registration fails`() {
        val sut = getSut()
        val connectivityManager = mockPermission(context)
        val network = mock<Network>()
        val capabilities = mockCapabilities(cellular = true)
        whenever(connectivityManager.activeNetwork).thenReturn(network)
        whenever(connectivityManager.getNetworkCapabilities(network)).thenReturn(capabilities)
        whenever(connectivityManager.registerDefaultNetworkCallback(any())).thenThrow(IllegalStateException("limit"))

        sut.register {}
        assertTrue(sut.getNetworkProperties().isEmpty())

        assertTrue(sut.isConnected())

        assertEquals(true, sut.getNetworkProperties()["\$network_cellular"])
    }

    @Test
    @Config(sdk = [34])
    fun `synchronous fallback refreshes changed properties`() {
        val sut = getSut()
        val connectivityManager = mockPermission(context)
        val wifiNetwork = mock<Network>()
        val cellularNetwork = mock<Network>()
        val wifiCapabilities = mockCapabilities(wifi = true)
        val cellularCapabilities = mockCapabilities(cellular = true)
        whenever(connectivityManager.registerDefaultNetworkCallback(any())).thenThrow(IllegalStateException("limit"))
        whenever(connectivityManager.activeNetwork).thenReturn(wifiNetwork)
        whenever(connectivityManager.getNetworkCapabilities(wifiNetwork)).thenReturn(wifiCapabilities)
        sut.register {}

        assertTrue(sut.isConnected())
        assertEquals(true, sut.getNetworkProperties()["\$network_wifi"])

        whenever(connectivityManager.activeNetwork).thenReturn(cellularNetwork)
        whenever(connectivityManager.getNetworkCapabilities(cellularNetwork)).thenReturn(cellularCapabilities)

        assertTrue(sut.isConnected())
        assertEquals(true, sut.getNetworkProperties()["\$network_cellular"])
    }

    @Test
    @Config(sdk = [34])
    fun `synchronous fallback fails open and retries`() {
        val sut = getSut()
        val connectivityManager = mockPermission(context)
        whenever(connectivityManager.registerDefaultNetworkCallback(any())).thenThrow(IllegalStateException("limit"))
        whenever(connectivityManager.activeNetwork).thenThrow(IllegalStateException("service unavailable"))
        sut.register {}

        assertTrue(sut.isConnected())
        assertTrue(sut.isConnected())

        verify(connectivityManager, times(2)).activeNetwork
    }

    @Test
    @Config(sdk = [34])
    fun `unregisters callback and clears snapshot`() {
        val sut = getSut()
        val connectivityManager = mockPermission(context)
        val callbackCaptor = argumentCaptor<ConnectivityManager.NetworkCallback>()
        sut.register {}
        verify(connectivityManager).registerDefaultNetworkCallback(callbackCaptor.capture())

        val network = mock<Network>()
        callbackCaptor.firstValue.onAvailable(network)
        callbackCaptor.firstValue.onCapabilitiesChanged(network, mockCapabilities(wifi = true))

        sut.unregister()
        callbackCaptor.firstValue.onAvailable(network)
        callbackCaptor.firstValue.onCapabilitiesChanged(network, mockCapabilities(wifi = true))

        verify(connectivityManager).unregisterNetworkCallback(callbackCaptor.firstValue)
        assertTrue(sut.getNetworkProperties().isEmpty())
    }

    @Test
    @Config(sdk = [34])
    fun `registers the callback on the registration executor, not the caller`() {
        val pending = mutableListOf<Runnable>()
        val sut = getSut { pending.add(it) }
        val connectivityManager = mockPermission(context)

        sut.register {}

        verify(connectivityManager, never()).registerDefaultNetworkCallback(any())
        assertFalse(sut.isConnected())
        verify(connectivityManager).activeNetwork

        pending.single().run()

        verify(connectivityManager).registerDefaultNetworkCallback(any())
    }

    @Test
    @Config(sdk = [34])
    fun `unregister before the pending registration runs skips ConnectivityManager calls`() {
        val pending = mutableListOf<Runnable>()
        val sut = getSut { pending.add(it) }
        val connectivityManager = mockPermission(context)
        sut.register {}

        sut.unregister()
        pending.single().run()

        verify(connectivityManager, never()).registerDefaultNetworkCallback(any())
        verify(connectivityManager, never()).unregisterNetworkCallback(any<ConnectivityManager.NetworkCallback>())
    }

    @Test
    @Config(sdk = [34])
    fun `unregister during in-flight registration defers cleanup to the registration worker`() {
        val sut = getSut()
        val connectivityManager = mockPermission(context)
        val events = mutableListOf<String>()
        whenever(connectivityManager.unregisterNetworkCallback(any<ConnectivityManager.NetworkCallback>())).then {
            events.add("unregister")
        }
        whenever(connectivityManager.registerDefaultNetworkCallback(any())).then {
            events.add("register-start")
            sut.unregister()
            events.add("register-end")
        }

        sut.register {}

        assertEquals(listOf("register-start", "register-end", "unregister"), events)
    }

    @Test
    @Config(sdk = [34])
    fun `restart while the first registration is pending keeps only the new callback`() {
        val pending = mutableListOf<Runnable>()
        val sut = getSut { pending.add(it) }
        val connectivityManager = mockPermission(context)
        val callbackCaptor = argumentCaptor<ConnectivityManager.NetworkCallback>()
        var availableCalls = 0
        sut.register {}
        sut.unregister()
        sut.register { availableCalls++ }

        pending.toList().forEach { it.run() }

        verify(connectivityManager).registerDefaultNetworkCallback(callbackCaptor.capture())
        verify(connectivityManager, never()).unregisterNetworkCallback(any<ConnectivityManager.NetworkCallback>())
        callbackCaptor.firstValue.onAvailable(mock())
        assertEquals(1, availableCalls)
    }

    @Test
    @Config(sdk = [34])
    fun `onAvailable delivered during registration reaches listeners`() {
        val sut = getSut()
        val connectivityManager = mockPermission(context)
        var availableCalls = 0
        whenever(connectivityManager.registerDefaultNetworkCallback(any())).then {
            it.getArgument<ConnectivityManager.NetworkCallback>(0).onAvailable(mock())
        }

        sut.register { availableCalls++ }

        assertEquals(1, availableCalls)
    }

    @Test
    @Config(sdk = [34])
    fun `snapshot read before the first callback does not overwrite it`() {
        val sut = getSut()
        val connectivityManager = mockPermission(context)
        whenever(connectivityManager.registerDefaultNetworkCallback(any())).then {
            val callback = it.getArgument<ConnectivityManager.NetworkCallback>(0)
            whenever(connectivityManager.activeNetwork).then {
                callback.onAvailable(mock())
                null
            }
            sut.isConnected()
        }

        sut.register {}

        assertTrue(sut.isConnected())
    }

    @Test
    @Config(sdk = [34])
    fun `default executor registers on PostHogNetworkStatusThread`() {
        val connectivityManager = mockPermission(context)
        val registered = CountDownLatch(1)
        var threadName: String? = null
        whenever(connectivityManager.registerDefaultNetworkCallback(any())).then {
            threadName = Thread.currentThread().name
            registered.countDown()
        }

        PostHogAndroidNetworkStatus(context).register {}

        assertTrue(registered.await(5, TimeUnit.SECONDS))
        assertEquals("PostHogNetworkStatusThread", threadName)
    }

    @Test
    @Config(sdk = [34])
    fun `online fallback snapshot does not outlive registration without a callback`() {
        val pending = mutableListOf<Runnable>()
        val sut = getSut { pending.add(it) }
        val connectivityManager = mockPermission(context)
        val network = mock<Network>()
        val capabilities = mockCapabilities(wifi = true)
        whenever(connectivityManager.activeNetwork).thenReturn(network)
        whenever(connectivityManager.getNetworkCapabilities(network)).thenReturn(capabilities)
        sut.register {}
        assertTrue(sut.isConnected())

        pending.single().run()

        assertTrue(sut.getNetworkProperties().isEmpty())
    }

    @Test
    @Config(sdk = [34])
    fun `falls back to synchronous queries when the registration executor rejects work`() {
        val sut = getSut { throw RejectedExecutionException("rejected") }
        val connectivityManager = mockPermission(context)
        val network = mock<Network>()
        whenever(connectivityManager.activeNetwork).thenReturn(network)
        val capabilities = mockCapabilities(wifi = true)
        whenever(connectivityManager.getNetworkCapabilities(network)).thenReturn(capabilities)

        sut.register {}

        assertTrue(sut.isConnected())
        assertEquals(true, sut.getNetworkProperties()["\$network_wifi"])
        sut.unregister()
        verify(connectivityManager, never()).unregisterNetworkCallback(any<ConnectivityManager.NetworkCallback>())
    }
}
