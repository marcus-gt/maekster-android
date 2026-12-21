package com.subtracks.data.musicassistant

import com.subtracks.data.prefs.MusicAssistantSettings
import com.subtracks.data.prefs.fakeUserPreferences
import com.subtracks.data.security.FakeCredentialStore
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MusicAssistantSettingsRepositoryTest {
    private val prefs = fakeUserPreferences()
    private val credentials = FakeCredentialStore()
    private val api = FakeMusicAssistantApi(validToken = TOKEN)
    private var activeSourceId: Long? = SOURCE
    private var connections = 0
    private val repository =
        MusicAssistantSettingsRepository(prefs, credentials, { activeSourceId }) {
            connections++
            api
        }

    @Test
    fun offAndMissingCredentialsCreateNoConnections() =
        runTest {
            assertEquals(MusicAssistantSettings(), prefs.musicAssistant().first())
            assertEquals(MusicAssistantTestResult.Failure.Unavailable, repository.testConnection(SOURCE, URL, TOKEN))
            repository.setEnabled(true)
            assertEquals(MusicAssistantTestResult.Failure.NeedsToken, repository.testConnection(SOURCE, URL, ""))
            assertEquals(MusicAssistantTestResult.Failure.InvalidAddress, repository.testConnection(SOURCE, "", TOKEN))
            assertEquals(0, connections)
        }

    @Test
    fun offlineModeBlocksEvenAnExplicitConnectionTest() =
        runTest {
            repository.setEnabled(true)
            prefs.setOfflineMode(true)
            assertEquals(MusicAssistantTestResult.Failure.Offline, repository.testConnection(SOURCE, URL, TOKEN))
            assertEquals(0, connections)
        }

    @Test
    fun aSuccessfulTestSealsTheTokenAndBindsTheActiveSource() =
        runTest {
            repository.setEnabled(true)
            val result = repository.testConnection(SOURCE, " $URL ", " $TOKEN ") as MusicAssistantTestResult.Success
            assertEquals("Fake MA", result.connection.server.name)
            assertEquals("2.10.16", result.connection.server.serverVersion)
            assertEquals("user", result.connection.user?.role)
            assertTrue(api.connection.value is MaConnectionState.Disconnected)
            prefs.setMusicAssistantPreferredGroupLeader("speaker-test")
            val saved = prefs.musicAssistant().first()
            assertEquals(URL, saved.url)
            assertEquals(SOURCE, saved.sourceId)
            assertEquals("maekster", saved.username)
            assertEquals("speaker-test", saved.preferredGroupLeader)
            assertFalse(saved.tokenCiphertext == TOKEN)
            assertEquals(TOKEN, saved.tokenCiphertext?.let(credentials::decrypt))
            assertTrue(saved.isAvailableFor(SOURCE))
            assertFalse(saved.isAvailableFor(2))
            assertFalse(saved.isAvailableFor(null))

            repository.setEnabled(false)
            assertEquals(MusicAssistantTestResult.Failure.Unavailable, repository.testConnection(SOURCE, URL, ""))
            assertEquals(1, connections)
            assertFalse(prefs.musicAssistant().first().isAvailableFor(SOURCE))
            repository.disconnect()
            assertEquals(MusicAssistantSettings(), prefs.musicAssistant().first())
            assertEquals(1, connections)
        }

    @Test
    fun savedCredentialsAreNeverSentToAnotherAddressOrUsedForAnotherSource() =
        runTest {
            repository.setEnabled(true)
            repository.testConnection(SOURCE, URL, TOKEN)
            assertEquals(MusicAssistantTestResult.Failure.NeedsToken, repository.testConnection(SOURCE, "https://other.example", ""))
            activeSourceId = 2
            assertEquals(MusicAssistantTestResult.Failure.Unavailable, repository.testConnection(SOURCE, URL, TOKEN))
            assertEquals(MusicAssistantTestResult.Failure.NeedsToken, repository.testConnection(2, URL, ""))
            assertEquals(1, connections)
            assertEquals(SOURCE, prefs.musicAssistant().first().sourceId)
        }

    @Test
    fun rejectedAndUnreadableTokensNeedReplacement() =
        runTest {
            repository.setEnabled(true)
            assertEquals(MusicAssistantTestResult.Failure.NeedsToken, repository.testConnection(SOURCE, URL, "wrong"))
            assertNull(prefs.musicAssistant().first().tokenCiphertext)
            repository.testConnection(SOURCE, URL, TOKEN)
            api.validToken = "replacement"
            assertEquals(MusicAssistantTestResult.Failure.NeedsToken, repository.testConnection(SOURCE, URL, ""))
            assertTrue(repository.state.first().needsToken)
            assertNull(prefs.musicAssistant().first().tokenCiphertext)
            assertTrue(api.connection.value is MaConnectionState.Disconnected)

            assertTrue(repository.testConnection(SOURCE, URL, "replacement") is MusicAssistantTestResult.Success)
            credentials.loseKey()
            assertTrue(repository.state.first().needsToken)
            assertEquals(MusicAssistantTestResult.Failure.NeedsToken, repository.testConnection(SOURCE, URL, ""))
            assertEquals(4, connections)
        }

    private companion object {
        const val SOURCE = 1L
        const val URL = "https://music-assistant.example"
        const val TOKEN = "test-token"
    }
}
