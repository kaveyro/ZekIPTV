package com.zekikoese

import java.io.InputStream

/** Geparste Playlist: Sender und die im Kopf genannten EPG-Adressen (url-tvg / x-tvg-url). */
data class M3uPlaylist(val channels: List<Channel>, val epgUrls: List<String>)

class M3uParser {

    // tvg-logo="...", group-title="...", tvg-name="..." usw. aus der #EXTINF-Zeile ziehen.
    private val attrRegex = Regex("""([a-zA-Z0-9-]+)="([^"]*)"""")

    fun parse(inputStream: InputStream): List<Channel> = parsePlaylist(inputStream).channels

    fun parsePlaylist(inputStream: InputStream): M3uPlaylist {
        val channels = mutableListOf<Channel>()
        val epgUrls = LinkedHashSet<String>()
        var pendingNumber: Int? = null
        var pendingName: String? = null
        var pendingLogo: String? = null
        var pendingGroup: String? = null
        var pendingTvgId: String? = null
        // #EXTGRP / #EXTVLCOPT dürfen vor oder nach #EXTINF stehen — gelten bis zur URL-Zeile.
        var pendingExtGroup: String? = null
        var pendingUserAgent: String? = null
        var pendingReferrer: String? = null

        inputStream.bufferedReader().forEachLine { rawLine ->
            val line = rawLine.trim()
            when {
                line.startsWith("#EXTINF", ignoreCase = true) -> {
                    val attrs = attrRegex.findAll(line)
                        .associate { it.groupValues[1].lowercase() to it.groupValues[2] }

                    // Anzeigename: Text nach dem ersten Komma HINTER dem letzten Attribut.
                    // Nicht substringAfterLast: Kanalnamen dürfen selbst Kommas enthalten
                    // ("Sky Sport, HD" würde sonst zu "HD").
                    val lastQuote = line.lastIndexOf('"')
                    val nameComma = line.indexOf(',', startIndex = maxOf(lastQuote, 0))
                    val displayName = if (nameComma >= 0) line.substring(nameComma + 1).trim() else ""
                    pendingName = displayName.ifEmpty { null }
                        ?: attrs["tvg-name"]?.ifEmpty { null }
                        ?: "Unbenannt"
                    pendingLogo = attrs["tvg-logo"]?.ifEmpty { null }
                    pendingGroup = attrs["group-title"]?.ifEmpty { null }
                    pendingTvgId = attrs["tvg-id"]?.ifEmpty { null }
                    pendingNumber = attrs["tvg-chno"]?.trim()?.toIntOrNull()?.takeIf { it in 1..9999 }
                    // User-Agent als Attribut: "http-user-agent" (VLC-Stil) oder "user-agent" (Xtream-Panels).
                    (attrs["http-user-agent"] ?: attrs["user-agent"])?.ifEmpty { null }?.let { pendingUserAgent = it }
                    attrs["http-referrer"]?.ifEmpty { null }?.let { pendingReferrer = it }
                }

                // Kopfzeile (evtl. mit BOM): EPG-Adressen, mehrere durch Komma getrennt.
                line.removePrefix("\uFEFF").startsWith("#EXTM3U", ignoreCase = true) -> {
                    attrRegex.findAll(line)
                        .filter { it.groupValues[1].lowercase() in EPG_ATTRIBUTES }
                        .flatMap { it.groupValues[2].split(',') }
                        .map { it.trim() }
                        .filterTo(epgUrls) { it.startsWith("http://", true) || it.startsWith("https://", true) }
                }

                line.startsWith("#EXTGRP:", ignoreCase = true) -> {
                    pendingExtGroup = line.substringAfter(':').trim().ifEmpty { null }
                }

                line.startsWith("#EXTVLCOPT:", ignoreCase = true) -> {
                    val option = line.substringAfter(':')
                    val key = option.substringBefore('=').trim().lowercase()
                    val value = option.substringAfter('=', "").trim().ifEmpty { null }
                    when (key) {
                        "http-user-agent" -> pendingUserAgent = value
                        "http-referrer", "http-referer" -> pendingReferrer = value
                    }
                }

                line.isEmpty() || line.startsWith("#") -> {
                    // Kommentar/Direktive ohne URL -> ignorieren.
                }

                else -> {
                    // URL-Zeile: schließt den zuvor gesehenen #EXTINF ab.
                    val name = pendingName
                    if (name != null) {
                        channels.add(
                            Channel(
                                name = name,
                                url = line,
                                logo = pendingLogo,
                                group = pendingGroup ?: pendingExtGroup,
                                tvgId = pendingTvgId,
                                userAgent = pendingUserAgent,
                                referrer = pendingReferrer,
                                number = pendingNumber
                            )
                        )
                    }
                    pendingName = null
                    pendingLogo = null
                    pendingGroup = null
                    pendingTvgId = null
                    pendingExtGroup = null
                    pendingUserAgent = null
                    pendingReferrer = null
                    pendingNumber = null
                }
            }
        }

        return M3uPlaylist(channels, epgUrls.toList())
    }

    private companion object {
        val EPG_ATTRIBUTES = setOf("url-tvg", "x-tvg-url", "tvg-url")
    }
}
