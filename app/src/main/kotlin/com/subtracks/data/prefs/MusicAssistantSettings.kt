package com.subtracks.data.prefs

data class MusicAssistantSettings(
    val enabled: Boolean = false,
    val url: String = "",
    val sourceId: Long? = null,
    val username: String? = null,
    val preferredGroupLeader: String? = null,
    val tokenCiphertext: String? = null,
) {
    fun isAvailableFor(activeSourceId: Long?): Boolean =
        enabled && sourceId != null && sourceId == activeSourceId && url.isNotBlank() && tokenCiphertext != null
}
