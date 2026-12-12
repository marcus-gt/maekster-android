package com.subtracks.playback

import android.content.ComponentName
import android.content.Context
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.subtracks.data.repo.DownloadRepository
import com.subtracks.data.repo.SourceRepository
import java.util.concurrent.Executor

interface PlayerConnection {
    fun connect(
        onConnected: (PlayerHandle) -> Unit,
        onDisconnected: () -> Unit,
    )
}

class MediaSessionConnection(
    private val context: Context,
    private val sourceRepository: SourceRepository,
    private val downloads: DownloadRepository,
) : PlayerConnection {
    private var binding: MediaController? = null

    override fun connect(
        onConnected: (PlayerHandle) -> Unit,
        onDisconnected: () -> Unit,
    ) {
        val token = SessionToken(context, ComponentName(context, PlaybackService::class.java))
        val future =
            MediaController
                .Builder(context, token)
                .setListener(
                    object : MediaController.Listener {
                        override fun onDisconnected(controller: MediaController) {
                            if (binding !== controller) return
                            binding = null
                            onDisconnected()
                        }
                    },
                ).buildAsync()
        future.addListener(
            {
                val controller = runCatching { future.get() }.getOrNull()
                // The controller keeps the service bound while the local queue uses the phone player directly.
                val player = PlaybackService.phonePlayer
                if (controller?.isConnected != true || player == null) {
                    controller?.release()
                    onDisconnected()
                } else {
                    binding = controller
                    onConnected(Media3PlayerHandle(player, sourceRepository, downloads))
                }
            },
            Executor { it.run() },
        )
    }
}
