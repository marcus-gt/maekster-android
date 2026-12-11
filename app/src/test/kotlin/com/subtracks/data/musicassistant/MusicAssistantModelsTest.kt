package com.subtracks.data.musicassistant

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

// Robolectric for the real org.json.
@RunWith(AndroidJUnit4::class)
class MusicAssistantModelsTest {
    @Test
    fun aPlayerReadsTheFieldsCastingNeedsAndIgnoresTheRest() {
        val player =
            MaJson.player(
                JSONObject(
                    """
                    {"player_id": "AA0000000003", "display_name": "Bathroom", "provider": "bluesound",
                     "available": true, "playback_state": "playing", "a_future_field": {"x": 1},
                     "volume_level": 8, "volume_muted": false, "volume_control": "native", "mute_control": "native",
                     "group_volume": 10, "group_members": ["AA0000000003", "AA0000000002", "AA0000000001"],
                     "synced_to": null, "can_group_with": ["AA0000000002", "AA0000000001"],
                     "active_source": "AA0000000003",
                     "supported_features": ["play_media", "seek", "volume_set", "set_members"],
                     "current_media": {"uri": "library://track/1439", "title": "Midnight Mood", "artist": "Bill Evans",
                       "album": "Alone", "duration": 322, "queue_item_id": "7904e8b1", "image_url": null}}
                    """.trimIndent(),
                ),
            )!!

        assertEquals("Bathroom", player.displayName)
        assertEquals(MaPlaybackState.Playing, player.playbackState)
        assertEquals(8, player.volumeLevel)
        assertEquals(10, player.groupVolume)
        assertEquals(listOf("AA0000000003", "AA0000000002", "AA0000000001"), player.groupMembers)
        assertNull("a JSON null is not the text \"null\"", player.syncedTo)
        assertEquals("AA0000000003", player.queueId)
        assertTrue(player.supportsVolume)
        assertFalse(player.onOtherSource)
        assertEquals("Midnight Mood", player.currentMedia?.title)
        assertEquals(322.0, player.currentMedia?.durationSeconds)
        assertNull(player.currentMedia?.imageUrl)
    }

    @Test
    fun aPlayerWithOnlyAnIdGetsDefaults() {
        val player = MaJson.player(JSONObject("""{"player_id": "AA0000000002"}"""))!!

        assertEquals(MaPlayer("AA0000000002"), player)
        assertFalse(player.supportsVolume)
        assertFalse(player.onOtherSource)
        assertNull(MaJson.player(JSONObject("""{"display_name": "No id"}""")))
    }

    @Test
    fun aMemberCommandsItsLeadersQueueAndAnotherInputIsNotCasting() {
        val member = MaJson.player(JSONObject("""{"player_id": "AA0000000002", "synced_to": "AA0000000001"}"""))!!
        val onTurntable =
            MaJson.player(JSONObject("""{"player_id": "AA0000000001", "active_source": "xdynamic-Source6", "volume_control": "none"}"""))!!

        assertEquals("AA0000000001", member.queueId)
        assertTrue(onTurntable.onOtherSource)
        assertFalse(onTurntable.supportsVolume)
    }

    @Test
    fun aQueueAndItsItemsAreRead() {
        val queue =
            MaJson.queue(
                JSONObject(
                    """
                    {"queue_id": "AA0000000003", "display_name": "Bathroom", "active": true, "state": "playing",
                     "items": 12, "current_index": 2, "index_in_buffer": 2,
                     "elapsed_time": 228.17, "elapsed_time_last_updated": 1796993576.41,
                     "shuffle_enabled": false, "repeat_mode": "all", "flow_mode": true, "next_item": null,
                     "current_item": {"queue_item_id": "ceab28a7", "name": "Bill Evans - Here's That Rainy Day",
                       "duration": 323, "index": 2, "available": true,
                       "image": {"type": "thumb", "path": "al-exampleAlbumId00000002_6ad23e4f", "provider": "opensubsonic--AbCd1234"},
                       "streamdetails": {"provider": "opensubsonic--AbCd1234", "item_id": "exampleTrackId00000001", "duration": 323},
                       "media_item": {"uri": "library://track/1441", "name": "Here's That Rainy Day", "track_number": 2,
                         "disc_number": 1, "duration": 323, "artists": [{"name": "Bill Evans"}],
                         "provider_mappings": [{"provider_domain": "opensubsonic", "provider_instance": "opensubsonic--AbCd1234",
                           "item_id": "exampleTrackId00000001", "available": true, "audio_format": {"content_type": "flac"}}],
                         "album": {"uri": "library://album/178",
                           "provider_mappings": [{"provider_domain": "opensubsonic", "item_id": "exampleAlbumId00000002"}]}}}}
                    """.trimIndent(),
                ),
            )!!

        assertEquals(MaPlaybackState.Playing, queue.state)
        assertEquals(12, queue.items)
        assertEquals(2, queue.currentIndex)
        assertEquals(228.17, queue.elapsedTime, 0.0)
        assertEquals(1796993576.41, queue.elapsedTimeLastUpdated!!, 0.0)
        assertEquals(MaRepeatMode.All, queue.repeatMode)
        assertNull(queue.nextItem)
        val item = queue.currentItem!!
        assertEquals("exampleTrackId00000001", item.streamDetails?.itemId)
        assertEquals("al-exampleAlbumId00000002_6ad23e4f", item.image?.path)
        assertEquals(listOf("Bill Evans"), item.mediaItem?.artistNames)
        assertEquals(
            "exampleTrackId00000001",
            item.mediaItem
                ?.providerMappings
                ?.single()
                ?.itemId,
        )
        assertEquals(
            "exampleAlbumId00000002",
            item.mediaItem
                ?.album
                ?.providerMappings
                ?.single()
                ?.itemId,
        )
    }

    @Test
    fun aQueueItemNotYetBufferedHasNoStreamDetails() {
        val item = MaJson.queueItem(JSONObject("""{"queue_item_id": "a", "streamdetails": null, "media_item": null}"""))!!

        assertEquals(MaQueueItem("a"), item)
    }

    @Test
    fun aSparseQueueGetsDefaults() {
        assertEquals(MaPlayerQueue("AA0000000001"), MaJson.queue(JSONObject("""{"queue_id": "AA0000000001"}""")))
        assertEquals(MaRepeatMode.Unknown, MaJson.queue(JSONObject("""{"queue_id": "q", "repeat_mode": "something-new"}"""))!!.repeatMode)
        assertNull(MaJson.queue(JSONObject("""{"items": 3}""")))
    }

    @Test
    fun serverInfoToleratesMissingFields() {
        assertEquals(MaServerInfo(null, "2.11.0", null, null, null), MaJson.serverInfo(JSONObject("""{"server_version": "2.11.0"}""")))
    }

    @Test
    fun eventsCastingUsesAreReadAndOthersDropped() {
        fun event(text: String) = MaJson.event(JSONObject(text))

        assertEquals(
            MaEvent.PlayerUpdated(MaPlayer("AA0000000002", volumeLevel = 5)),
            event("""{"event": "player_updated", "object_id": "AA0000000002", "data": {"player_id": "AA0000000002", "volume_level": 5}}"""),
        )
        assertEquals(
            MaEvent.PlayerRemoved("AA0000000002"),
            event("""{"event": "player_removed", "object_id": "AA0000000002", "data": null}"""),
        )
        assertEquals(
            MaEvent.QueueUpdated(MaPlayerQueue("AA0000000001", items = 3)),
            event("""{"event": "queue_updated", "object_id": "AA0000000001", "data": {"queue_id": "AA0000000001", "items": 3}}"""),
        )
        assertEquals(
            MaEvent.QueueItemsUpdated("AA0000000001"),
            event("""{"event": "queue_items_updated", "object_id": "AA0000000001", "data": {"queue_id": "AA0000000001"}}"""),
        )
        assertEquals(
            MaEvent.QueueTimeUpdated("AA0000000001", 61.0),
            event("""{"event": "queue_time_updated", "object_id": "AA0000000001", "data": 61}"""),
        )
        assertEquals(
            MaEvent.MediaItemPlayed("library://track/1441", 30.0, false),
            event(
                """{"event": "media_item_played", "object_id": "library://track/1441", "data": {"seconds_played": 30, "fully_played": false}}""",
            ),
        )
        assertNull(event("""{"event": "playlog_updated", "object_id": "x", "data": {}}"""))
    }
}
