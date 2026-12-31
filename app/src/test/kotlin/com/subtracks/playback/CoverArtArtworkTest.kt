package com.subtracks.playback

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CoverArtArtworkTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun artworkUrisRoundTripThroughTheCoverArtId() {
        val coverArtId = "al-123/with space"
        val uri = CoverArtArtwork.uri(coverArtId)

        assertEquals(CoverArtArtwork.SCHEME, uri.scheme)
        assertEquals(coverArtId, CoverArtArtwork.coverArtId(uri))
        assertNull(CoverArtArtwork.sourceId(uri))
    }

    /** Android Auto's media card beside the map only loads content:// artwork for the playing track. */
    @Test
    fun withASourceThePlayingArtworkIsTheCarsContentUri() {
        val coverArtId = "al-123/with space"
        val uri = CoverArtArtwork.uri(coverArtId, 7)

        assertEquals(ContentResolver.SCHEME_CONTENT, uri.scheme)
        assertEquals(AutoArtUris.cover(context, 7, coverArtId), uri)
        assertEquals(coverArtId, CoverArtArtwork.coverArtId(uri))
        assertEquals(7L, CoverArtArtwork.sourceId(uri))
    }

    @Test
    fun nonCoverArtUrisAreRejected() {
        assertNull(CoverArtArtwork.coverArtId(Uri.parse("https://example.test/art")))
        assertNull(CoverArtArtwork.coverArtId(AutoArtUris.artist(context, 7, "ar1")))
        assertNull(CoverArtArtwork.coverArtId(Uri.parse("content://other.app.autoart/cover/7/al1")))
    }
}
