package com.zekikoese

import android.util.Log

/**
 * Lädt und parst alle konfigurierten EPG-Quellen für die gegebenen Kanäle.
 * Gemeinsame Logik für das ViewModel (manueller Refresh) und den
 * Hintergrund-Worker (periodischer Refresh). Blockierend — auf IO-Dispatcher aufrufen.
 */
object EpgFetcher {

    data class Result(
        val programmes: Map<String, List<EpgProgramme>>,
        val nameToId: Map<String, String>,
        val failedSources: Int
    )

    fun fetch(channels: List<Channel>, sources: Set<String>): Result {
        // Matching über tvg-id UND normalisierte Sendernamen (viele Anbieter nutzen Hash-IDs).
        val wantedIds = channels.mapNotNull { it.tvgId?.lowercase()?.ifEmpty { null } }.toSet()
        val wantedNames = channels.map { normalizeChannelName(it.name) }.filterTo(HashSet()) { it.isNotEmpty() }

        val programmes = HashMap<String, MutableList<EpgProgramme>>()
        val nameToId = HashMap<String, String>()
        var failures = 0
        for (source in sources) {
            runCatching {
                Http.maybeGunzip(Http.openStream(source)).use { input ->
                    val parsed = XmltvParser().parse(input, wantedIds, wantedNames)
                    parsed.programmes.forEach { (id, list) ->
                        programmes.getOrPut(id) { mutableListOf() }.addAll(list)
                    }
                    parsed.nameToId.forEach { (name, id) -> nameToId.putIfAbsent(name, id) }
                }
            }.onFailure {
                Log.e("EpgFetcher", "Fehler beim Laden von ${Http.redact(source)}", it)
                failures++
            }
        }
        programmes.values.forEach { list ->
            list.sortBy(EpgProgramme::startMs)
            XmltvParser.inferStopTimes(list)
        }
        return Result(programmes, nameToId, failures)
    }

    /** Neuer Stand nach einem Abruf. [keptIds] = aus dem bisherigen Stand übernommene Kanäle. */
    data class Merged(
        val programmes: Map<String, List<EpgProgramme>>,
        val nameToId: Map<String, String>,
        val keptIds: Set<String>
    )

    /**
     * Führt einen Abruf mit dem bisherigen Stand zusammen: Sind Quellen fehlgeschlagen, bleiben
     * deren Sendungen erhalten, statt den Programmführer zu leeren. Null = nichts Neues, der
     * bisherige Stand (samt Zeitstempel) soll unverändert bleiben.
     */
    fun merge(
        channels: List<Channel>,
        oldProgrammes: Map<String, List<EpgProgramme>>,
        oldNames: Map<String, String>,
        result: Result
    ): Merged? {
        if (result.failedSources == 0) return Merged(result.programmes, result.nameToId, emptySet())
        if (result.programmes.isEmpty()) return null
        val names = channels.mapTo(HashSet()) { normalizeChannelName(it.name) }
        val keptNames = oldNames.filter { (name, id) -> name in names && name !in result.nameToId && id in oldProgrammes }
        val wantedIds = channels.mapNotNullTo(HashSet()) { it.tvgId?.lowercase() } + keptNames.values
        val kept = oldProgrammes.filterKeys { it in wantedIds && it !in result.programmes }
        return Merged(result.programmes + kept, result.nameToId + keptNames, kept.keys)
    }
}
