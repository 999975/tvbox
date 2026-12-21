package com.tvbox.app.data

import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoTogetherProtocolTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun decodesOfficialRoomResponseFields() {
        val room = json.decodeFromString<VideoTogetherRoom>(
            """
            {
              "name": "movie-room",
              "lastUpdateClientTime": 1797887598.5,
              "lastUpdateServerTime": 1797887598.6,
              "playbackRate": 1.25,
              "currentTime": 128.5,
              "paused": false,
              "url": "https://media.example/video.m3u8",
              "duration": 3600.0,
              "public": false,
              "protected": true,
              "videoTitle": "Test Movie",
              "backgroundUrl": "",
              "m3u8Url": "https://media.example/video.m3u8",
              "uuid": "room-id",
              "waitForLoadding": false,
              "memberCount": 2,
              "timestamp": 1797887598.7,
              "futureServerField": "ignored"
            }
            """.trimIndent(),
        )

        assertEquals("movie-room", room.name)
        assertEquals(128.5, room.currentTime, 0.001)
        assertEquals(1.25, room.playbackRate, 0.001)
        assertEquals("Test Movie", room.videoTitle)
        assertEquals("https://media.example/video.m3u8", room.m3u8Url)
        assertTrue(room.isProtected)
        assertEquals(2, room.memberCount)
    }
    @Test
    fun hlsRegistryResolvesOfficialPlaylistIndexes() {
        val playlistUrl = "https://media.example/path/index.m3u8?token=abc"
        val content = """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXTINF:6.0,
            segment-001.ts?sig=one
            #EXTINF:6.0,
            https://cdn.example/segment-002.ts
        """.trimIndent()

        VideoTogetherHlsRegistry.capture(playlistUrl, content)

        assertEquals(
            "https://media.example/path/segment-001.ts?sig=one",
            VideoTogetherHlsRegistry.mediaUrl(playlistUrl, 0),
        )
        assertEquals(
            "https://cdn.example/segment-002.ts",
            VideoTogetherHlsRegistry.mediaUrl(playlistUrl, 1),
        )
        assertEquals(null, VideoTogetherHlsRegistry.mediaUrl(playlistUrl, 2))
        assertEquals(content, VideoTogetherHlsRegistry.content(playlistUrl))
    }

}
