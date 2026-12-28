package com.zekikoese

import java.net.URL
import java.net.URLDecoder

/*
 * Stabile Schlüssel für Favoriten, Verlauf, Wiedergabepositionen und Gesehen-Haken.
 *
 * Xtream-Stream-Adressen enthalten Benutzer und Passwort. Als Schlüssel taugen sie deshalb nicht:
 * Nach einem neuen Zugang beim selben Anbieter wären alle Favoriten verloren. Der Schlüssel
 * besteht stattdessen aus Server, Art und Stream-ID ("xt:host/live/123"). Adressen, die nicht
 * zum Zugang gehören, bleiben unverändert ihr eigener Schlüssel.
 */

private const val KEY_PREFIX = "xt:"
private val STREAM_KINDS = setOf("live", "movie", "series")

/** Server ohne Port, kleingeschrieben — identifiziert den Anbieter unabhängig von den Zugangsdaten. */
fun providerHost(baseUrl: String): String =
    runCatching { URL(baseUrl).host.lowercase() }.getOrNull()?.ifEmpty { null } ?: baseUrl.lowercase()

/** Schlüssel eines Streams; ohne passenden [account] die Adresse selbst. */
fun streamKey(url: String, account: XtreamAccount?): String {
    if (account == null) return url
    val hostStart = url.indexOf("://").takeIf { it > 0 }?.plus(3) ?: return url
    val pathStart = url.indexOf('/', hostStart).takeIf { it > 0 } ?: return url
    val segments = url.substring(pathStart + 1).substringBefore('?').split('/')
    val hasKind = segments.size == 4 && segments[0] in STREAM_KINDS
    if (!hasKind && segments.size != 3) return url
    val (user, password, file) = segments.takeLast(3)
    if (!sameCredential(user, account.username) || !sameCredential(password, account.password)) return url
    val id = file.substringBefore('.')
    if (id.isEmpty() || !id.all(Char::isDigit)) return url
    val host = url.substring(hostStart, pathStart).substringBefore(':').lowercase()
    return "$KEY_PREFIX$host/${if (hasKind) segments[0] else "live"}/$id"
}

private fun sameCredential(segment: String, value: String): Boolean =
    segment == value || runCatching { URLDecoder.decode(segment, "UTF-8") }.getOrNull() == value

/**
 * Ergänzt die stabilen Schlüssel einer Senderliste. Ist der Zugang der Playlist nicht bekannt
 * ([known]), wird er aus den Adressen abgeleitet — zählt dann aber nur, wenn die Mehrheit der
 * Sender ihn nutzt, sonst ist es kein Xtream-Muster.
 * Aufwendig bei großen Listen, daher nicht auf dem Main-Thread aufrufen.
 */
fun withStableKeys(channels: List<Channel>, known: XtreamAccount? = null): List<Channel> {
    if (known != null) return channels.map { it.copy(key = streamKey(it.url, known)) }
    val account = detectXtreamFromChannels(channels) ?: return channels
    val keyed = channels.map { it.copy(key = streamKey(it.url, account)) }
    return if (keyed.count { it.key != it.url } * 2 > channels.size) keyed else channels
}
