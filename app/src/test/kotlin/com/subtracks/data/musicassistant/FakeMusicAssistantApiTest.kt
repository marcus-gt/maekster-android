package com.subtracks.data.musicassistant

import com.subtracks.data.musicassistant.FakeMusicAssistantApi.Companion.BATHROOM
import com.subtracks.data.musicassistant.FakeMusicAssistantApi.Companion.KITCHEN
import com.subtracks.data.musicassistant.FakeMusicAssistantApi.Companion.LIVING_ROOM
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FakeMusicAssistantApiTest {
    private val ma = FakeMusicAssistantApi().apply { albums[ALBUM] = listOf("t1", "t2", "t3", "t4") }

    private fun test(block: suspend CoroutineScope.() -> Unit) =
        runBlocking {
            ma.connect("wss://nas.example.ts.net:8095/ws", FakeMusicAssistantApi.TOKEN)
            block()
        }

    @Test
    fun aWrongTokenIsAuthFailedAndCommandsNeedAConnection() =
        runBlocking {
            assertTrue(runCatching { ma.players() }.exceptionOrNull() is MusicAssistantException.Disconnected)

            assertTrue(runCatching { ma.connect("wss://x/ws", "expired") }.exceptionOrNull() is MusicAssistantException.AuthFailed)

            assertTrue(ma.connection.value is MaConnectionState.AuthFailed)
        }

    @Test
    fun aMembersSyncedToLagsItsLeaderUntilTheJoinSettles() =
        test {
            ma.playMedia(LIVING_ROOM, listOf("opensubsonic://album/$ALBUM"), MaQueueOption.Replace)
            val kitchenJoined =
                async(start = CoroutineStart.UNDISPATCHED) {
                    ma.events.filterIsInstance<MaEvent.PlayerUpdated>().first {
                        it.player.playerId == KITCHEN &&
                            it.player.syncedTo == LIVING_ROOM
                    }
                }

            ma.setMembers(LIVING_ROOM, add = listOf(KITCHEN))

            assertEquals(listOf(LIVING_ROOM, KITCHEN), ma.player(LIVING_ROOM).groupMembers)
            assertNull(ma.player(KITCHEN).syncedTo)
            assertEquals("the member's own, empty queue", 0, ma.activeQueue(KITCHEN).items)

            ma.settleGroupChanges()

            assertEquals(LIVING_ROOM, kitchenJoined.await().player.syncedTo)
            assertEquals(LIVING_ROOM, ma.player(KITCHEN).queueId)
            assertEquals(4, ma.activeQueue(KITCHEN).items)
        }

    @Test
    fun startItemNeedsMasUriAndDropsTheTracksBeforeIt() =
        test {
            val raw =
                runCatching {
                    ma.playMedia(
                        LIVING_ROOM,
                        listOf("opensubsonic://album/$ALBUM"),
                        MaQueueOption.Replace,
                        "opensubsonic://track/t3",
                    )
                }
            assertEquals(FakeMusicAssistantApi.NOTHING_TO_PLAY, (raw.exceptionOrNull() as MusicAssistantException.Command).code)

            val start = ma.itemByUri("opensubsonic://track/t3").uri
            ma.playMedia(LIVING_ROOM, listOf("opensubsonic://album/$ALBUM"), MaQueueOption.Replace, start)

            val queue = ma.queue(LIVING_ROOM)
            assertEquals(2, queue.items)
            assertEquals(0, queue.currentIndex)
            assertEquals("t3", queue.currentItem?.streamDetails?.itemId)
            assertEquals(MaPlaybackState.Playing, queue.state)
        }

    @Test
    fun enqueueOptionsPlaceItemsAroundTheCurrentOne() =
        test {
            ma.playMedia(LIVING_ROOM, listOf("opensubsonic://track/a", "opensubsonic://track/b"), MaQueueOption.Replace)
            ma.playMedia(LIVING_ROOM, listOf("opensubsonic://track/n"), MaQueueOption.Next)
            ma.playMedia(LIVING_ROOM, listOf("opensubsonic://track/z"), MaQueueOption.Add)

            assertEquals(listOf("a", "n", "b", "z"), ids(LIVING_ROOM))
            assertEquals(0, ma.queue(LIVING_ROOM).currentIndex)

            ma.playMedia(LIVING_ROOM, listOf("opensubsonic://track/p"), MaQueueOption.Play)

            assertEquals(listOf("a", "p", "n", "b", "z"), ids(LIVING_ROOM))
            assertEquals(
                "p",
                ma
                    .queue(LIVING_ROOM)
                    .currentItem
                    ?.streamDetails
                    ?.itemId,
            )
        }

    @Test
    fun groupVolumeScalesFromASnapshotLikeTheLiveTest() =
        test {
            ma.groupMany(LIVING_ROOM, listOf(KITCHEN, BATHROOM))
            ma.settleGroupChanges()
            assertEquals(5, ma.player(LIVING_ROOM).groupVolume)

            ma.setGroupVolume(LIVING_ROOM, 2)
            assertEquals(listOf(0, 2, 2), volumes())

            ma.setGroupVolume(LIVING_ROOM, 5)
            assertEquals(listOf(0, 5, 5), volumes())

            ma.setVolume(KITCHEN, 3)
            assertEquals(listOf(0, 3, 5), volumes())
            assertEquals(5, ma.player(LIVING_ROOM).groupVolume)
        }

    @Test
    fun transferMovesTheQueueAndLeavesTheSourcesGroup() =
        test {
            ma.playMedia(LIVING_ROOM, listOf("opensubsonic://album/$ALBUM"), MaQueueOption.Replace)
            ma.next(LIVING_ROOM)
            ma.seek(LIVING_ROOM, 5)
            ma.setMembers(LIVING_ROOM, add = listOf(KITCHEN))
            ma.settleGroupChanges()

            ma.transfer(LIVING_ROOM, BATHROOM)

            val bathroom = ma.queue(BATHROOM)
            assertEquals(4, bathroom.items)
            assertEquals(1, bathroom.currentIndex)
            assertEquals(5.0, bathroom.elapsedTime, 0.0)
            assertEquals(MaPlaybackState.Playing, bathroom.state)
            assertEquals(0, ma.queue(LIVING_ROOM).items)
            assertEquals(LIVING_ROOM, ma.player(KITCHEN).syncedTo)
        }

    @Test
    fun ungroupingTheLeaderHandsTheQueueToARemainingMember() =
        test {
            ma.playMedia(BATHROOM, listOf("opensubsonic://album/$ALBUM"), MaQueueOption.Replace)
            ma.setMembers(BATHROOM, add = listOf(KITCHEN))
            ma.settleGroupChanges()

            ma.ungroup(BATHROOM)
            ma.settleGroupChanges()

            assertEquals(4, ma.queue(KITCHEN).items)
            assertEquals(0, ma.queue(BATHROOM).items)
            assertNull(ma.player(KITCHEN).syncedTo)
            assertEquals(emptyList<String>(), ma.player(BATHROOM).groupMembers)
        }

    private suspend fun ids(queueId: String) = ma.queueItems(queueId, limit = 100, offset = 0).map { it.streamDetails?.itemId }

    private suspend fun volumes() = listOf(LIVING_ROOM, KITCHEN, BATHROOM).map { ma.player(it).volumeLevel }

    private companion object {
        const val ALBUM = "exampleAlbumId00000002"
    }
}
