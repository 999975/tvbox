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
}
