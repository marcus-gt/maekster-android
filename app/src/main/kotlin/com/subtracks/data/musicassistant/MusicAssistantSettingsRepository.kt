package com.subtracks.data.musicassistant

import com.subtracks.data.prefs.UserPreferences
import com.subtracks.data.security.CredentialStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class MusicAssistantSettingsState(
    val enabled: Boolean = false,
    val url: String = "",
    val sourceId: Long? = null,
    val username: String? = null,
    val needsToken: Boolean = false,
)

sealed interface MusicAssistantTestResult {
    data class Success(
        val connection: MaConnectionState.Connected,
    ) : MusicAssistantTestResult

    enum class Failure : MusicAssistantTestResult { NeedsToken, InvalidAddress, Unreachable, SaveFailed, Unavailable, Offline }
}

class MusicAssistantSettingsRepository(
    private val prefs: UserPreferences,
    private val credentials: CredentialStore,
    private val activeSourceId: suspend () -> Long?,
    private val access: MusicAssistantConnectionAccess = MusicAssistantConnectionAccess(),
    private val createApi: () -> MusicAssistantApi,
) {
    private val operation = Mutex()

    val state =
        prefs.musicAssistant().map {
            MusicAssistantSettingsState(
                enabled = it.enabled,
                url = it.url,
                sourceId = it.sourceId,
                username = it.username,
                needsToken = it.sourceId != null && it.tokenCiphertext?.let(credentials::decrypt).isNullOrBlank(),
            )
        }

    suspend fun setEnabled(enabled: Boolean) {
        operation.withLock { prefs.setMusicAssistantEnabled(enabled) }
    }

    suspend fun disconnect() {
        operation.withLock { prefs.clearMusicAssistantAccount() }
    }

    suspend fun testConnection(
        sourceId: Long,
        address: String,
        enteredToken: String,
    ): MusicAssistantTestResult =
        operation.withLock {
            val settings = prefs.musicAssistant().first()
            if (!settings.enabled || activeSourceId() != sourceId) return@withLock MusicAssistantTestResult.Failure.Unavailable

            val url = address.trim()
            if (url.isBlank()) return@withLock MusicAssistantTestResult.Failure.InvalidAddress
            val savedCiphertext =
                settings.tokenCiphertext.takeIf { enteredToken.isBlank() && settings.isAvailableFor(sourceId) && settings.url == url }
            val token = enteredToken.trim().ifEmpty { savedCiphertext?.let(credentials::decrypt).orEmpty() }
            if (token.isBlank()) return@withLock MusicAssistantTestResult.Failure.NeedsToken

            access.probe {
                if (prefs.offlineMode().first()) return@probe MusicAssistantTestResult.Failure.Offline
                val api = createApi()
                try {
                    val connection = api.connect(url, token)
                    if (activeSourceId() != sourceId) return@probe MusicAssistantTestResult.Failure.Unavailable
                    val ciphertext = savedCiphertext ?: credentials.encrypt(token)
                    if (prefs.setMusicAssistantAccount(url, sourceId, connection.user?.username, ciphertext)) {
                        MusicAssistantTestResult.Success(connection)
                    } else {
                        MusicAssistantTestResult.Failure.Unavailable
                    }
                } catch (failure: CancellationException) {
                    throw failure
                } catch (_: MusicAssistantException.AuthFailed) {
                    savedCiphertext?.let { prefs.rejectMusicAssistantToken(it) }
                    MusicAssistantTestResult.Failure.NeedsToken
                } catch (_: MusicAssistantException.InvalidAddress) {
                    MusicAssistantTestResult.Failure.InvalidAddress
                } catch (_: MusicAssistantException) {
                    MusicAssistantTestResult.Failure.Unreachable
                } catch (_: Exception) {
                    MusicAssistantTestResult.Failure.SaveFailed
                } finally {
                    api.disconnect()
                }
            }
        }
}
