package com.nuvio.tv.core.tracking

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TrackingProviderRegistryTest {

    @Test
    fun `a build with no tracker key has no providers (the hub stays hidden)`() {
        val registry = TrackingProviderRegistry(emptySet())
        assertFalse(registry.hasProviders)
        assertTrue(registry.connectedProviderIds().isEmpty())
        assertTrue(registry.scrobblers().isEmpty())
    }

    @Test
    fun `providers come in display order whatever the binding order`() {
        val registry = TrackingProviderRegistry(
            setOf(FakeTrackingProvider(TrackingProviderId.SIMKL, true), FakeTrackingProvider(TrackingProviderId.MDBLIST, true))
        )
        assertTrue(registry.hasProviders)
        assertEquals(listOf(TrackingProviderId.MDBLIST, TrackingProviderId.SIMKL), registry.providers().map { it.descriptor.id })
    }

    @Test
    fun `connected state follows each provider's sign-in`() {
        val simkl = FakeTrackingProvider(TrackingProviderId.SIMKL, connected = false)
        val registry = TrackingProviderRegistry(setOf(simkl, FakeTrackingProvider(TrackingProviderId.MDBLIST, true)))
        assertEquals(setOf(TrackingProviderId.MDBLIST), registry.connectedProviderIds())
        assertFalse(registry.isAuthenticated(TrackingProviderId.SIMKL))

        simkl.authenticated.value = true
        assertEquals(setOf(TrackingProviderId.MDBLIST, TrackingProviderId.SIMKL), registry.connectedProviderIds())
    }

    @Test
    fun `only providers that can scrobble take playback reports, connected or not`() {
        val registry = TrackingProviderRegistry(
            setOf(
                FakeTrackingProvider(TrackingProviderId.MDBLIST, connected = true, capabilities = setOf(TrackingCapability.LIBRARY_READ)),
                FakeTrackingProvider(TrackingProviderId.SIMKL, connected = false)
            )
        )
        // Whether the playing profile is connected is the coordinator's question (Spec 201 L16-09).
        assertEquals(listOf(TrackingProviderId.SIMKL), registry.scrobblers().map { it.providerId })

        val setup = FakeProviderSetup()
        val notSetUp = TrackingProviderRegistry(setOf(FakeTrackingProvider(TrackingProviderId.SIMKL, connected = false, setup = setup)))
        assertTrue(notSetUp.scrobblers().isEmpty())
        setup.hint.value = "1a2b"
        assertEquals(1, notSetUp.scrobblers().size)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `two providers with one id are refused`() {
        TrackingProviderRegistry(
            setOf(FakeTrackingProvider(TrackingProviderId.SIMKL, true), FakeTrackingProvider(TrackingProviderId.SIMKL, false))
        )
    }
}
