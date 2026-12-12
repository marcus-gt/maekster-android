package com.subtracks.data.musicassistant

import com.subtracks.data.model.AlbumSongItem
import com.subtracks.data.model.CoverArtRef
import com.subtracks.data.model.Song
import com.subtracks.data.model.coverArtKey
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CastQueueMapperTest {
    @Test
    fun streamedDuplicateWinsAndVisibleMirrorSuppliesMetadataAndArtwork() =
        runTest {
            val song = Song(7, "streamed", "album", "artist", "Mirror title", "Mirror album", "Mirror artist", 120, 1, 1, null)
            val mapper =
                CastQueueMapper({ source, ids ->
                    assertEquals(7L, source)
                    assertEquals(listOf("streamed"), ids)
                    listOf(AlbumSongItem(song, "mirror-art"))
                }) { source, id -> CoverArtRef("https://example.test/rest/getCoverArt", coverArtKey(source, id, false)) }
            val remote = media("library://track/11", mapping("merged"), mapping("streamed"))
            val result =
                mapper
                    .map(
                        7,
                        listOf(MaQueueItem("item", streamDetails = MaStreamDetails("provider", "streamed"), mediaItem = remote)),
                    ).single()
            assertEquals(
                CastQueueItem("item", 7, "streamed", "Mirror title", listOf("Mirror artist"), "Mirror album", 120_000, "mirror-art"),
                result,
            )
            assertEquals("7:mirror-art:false", mapper.artwork(result)?.cacheKey)
        }

    @Test
    fun providerUriUsesFirstOpenSubsonicMappingAndMissingMirrorUsesMaMetadata() =
        runTest {
            val mapper =
                CastQueueMapper({ _, ids ->
                    assertEquals(listOf("navidrome"), ids)
                    emptyList()
                }) { _, _ -> error("No artwork lookup during mapping") }
            val remote =
                media(
                    "opensubsonic--instance://track/misleading",
                    mapping("other", "other-provider"),
                    mapping("navidrome"),
                    mapping("second"),
                )
            val item = MaQueueItem("item", image = MaImage("thumb", "album-art", null), mediaItem = remote)
            val unmapped = item.copy(queueItemId = "unmapped", mediaItem = remote.copy(providerMappings = emptyList()))
            val result = mapper.map(1, listOf(item, unmapped))
            assertEquals(
                CastQueueItem("item", 1, "navidrome", "Remote title", listOf("First", "Second"), "Remote album", 8_500, "album-art"),
                result.first(),
            )
            assertNull(result.last().songId)
        }

    @Test
    fun loopbackImageIsIgnored() =
        runTest {
            val mapper = CastQueueMapper({ _, _ -> emptyList() }, { _, _ -> error("Unexpected artwork lookup") })
            val item = MaQueueItem("item", image = MaImage("thumb", "http://127.0.0.1:1234/share/image", null))
            val result = mapper.map(1, listOf(item)).single()
            assertNull(result.coverArtId)
            assertNull(mapper.artwork(result))
        }

    private fun mapping(
        id: String,
        domain: String = "opensubsonic",
    ) = MaProviderMapping(domain, null, id, true)

    private fun media(
        uri: String,
        vararg mappings: MaProviderMapping,
    ) = MaMediaItem(
        uri,
        "remote",
        "library",
        "Remote title",
        "track",
        providerMappings = mappings.toList(),
        album = MaMediaItem(null, null, null, "Remote album", "album"),
        artistNames = listOf("First", "Second"),
        durationSeconds = 8.5,
    )
}
