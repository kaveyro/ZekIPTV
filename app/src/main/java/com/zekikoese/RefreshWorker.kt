package com.zekikoese

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/**
 * Aktualisiert Playlist und EPG periodisch im Hintergrund (alle 12 h), damit die App
 * beim Öffnen bereits frische Daten hat — wichtig auf dem Fire TV Stick, wo die App
 * selten lange offen bleibt.
 */
class RefreshWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val repository = PlaylistRepository(applicationContext)
        val url = repository.urlFlow.first()
        if (url.isBlank()) return@withContext Result.success()

        // Playlist aktualisieren (Fehler tolerieren — alter Stand bleibt dann erhalten).
        val channels = runCatching {
            Http.maybeGunzip(Http.openStream(url)).use { M3uParser().parse(it) }
        }.getOrNull()
        // Inzwischen in der App eine andere Playlist gewählt? Dann deren Sender nicht überschreiben.
        if (repository.urlFlow.first() != url) return@withContext Result.success()
        if (channels != null && channels.isNotEmpty()) {
            repository.saveChannels(channels, url)
        }

        // EPG aktualisieren.
        val epgChannels = channels ?: repository.loadChannels()
        val sources = repository.epgSourcesFlow.first()
        var epgFailed = false
        if (epgChannels.isNotEmpty() && sources.isNotEmpty()) {
            runCatching {
                val result = EpgFetcher.fetch(epgChannels, sources)
                val old = if (result.failedSources > 0) repository.loadEpgCache() else null
                val merged = EpgFetcher.merge(
                    epgChannels, old?.programmes.orEmpty(), old?.nameToId.orEmpty(), result
                )
                epgFailed = merged == null
                if (merged != null && merged.programmes.isNotEmpty() && repository.urlFlow.first() == url) {
                    repository.saveEpgCache(merged.programmes, merged.nameToId, merged.keptIds)
                }
            }
        }
        // Anbieter gerade nicht erreichbar: bald erneut versuchen statt erst in 12 Stunden.
        if ((channels.isNullOrEmpty() || epgFailed) && runAttemptCount < MAX_RETRIES) Result.retry() else Result.success()
    }

    companion object {
        private const val MAX_RETRIES = 3

        /** Plant den periodischen Refresh (einmalig; bestehende Planung bleibt erhalten). */
        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<RefreshWorker>(12, TimeUnit.HOURS)
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build()
                )
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                "zekiptv_auto_refresh",
                ExistingPeriodicWorkPolicy.KEEP,
                request
            )
        }
    }
}
