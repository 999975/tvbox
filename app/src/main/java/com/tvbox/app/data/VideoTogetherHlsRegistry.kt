package com.tvbox.app.data

import java.net.URI

/**
 * Small in-process index of HLS playlists observed by Media3.
 * It stores playlist text only; media segments are never downloaded or relayed here.
 */
internal object VideoTogetherHlsRegistry {
    private const val MAX_PLAYLISTS = 32
    private const val MAX_PLAYLIST_CHARS = 2 * 1024 * 1024
    private val playlists = LinkedHashMap<String, String>(MAX_PLAYLISTS, 0.75f, true)

    @Synchronized
    fun capture(url: String, content: String) {
        if (url.isBlank() || content.isBlank() || content.length > MAX_PLAYLIST_CHARS) return
        val scheme = runCatching { URI(url).scheme?.lowercase() }.getOrNull()
        if (scheme != "http" && scheme != "https") return
        playlists[url] = content
        while (playlists.size > MAX_PLAYLISTS) {
            val oldest = playlists.entries.iterator()
            if (oldest.hasNext()) {
                oldest.next()
                oldest.remove()
            } else break
        }
    }

    @Synchronized
    fun content(url: String): String? = playlists[url]

    @Synchronized
    fun mediaUrl(url: String, index: Int): String? {
        if (index < 0) return null
        val content = playlists[url] ?: return null
        val base = runCatching { URI(url) }.getOrNull() ?: return null
        var current = 0
        for (rawLine in content.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            if (current++ != index) continue
            val resolved = runCatching { base.resolve(line).toString() }.getOrNull() ?: return null
            val scheme = runCatching { URI(resolved).scheme?.lowercase() }.getOrNull()
            return resolved.takeIf { scheme == "http" || scheme == "https" }
        }
        return null
    }
}
