package de.bergform.app.data

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.google.gson.Gson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.roundToLong

private val Context.bergformSettings by preferencesDataStore(name = "bergform_settings")

enum class RideSaveResult { ADDED, MERGED, ALREADY_IMPORTED }

/**
 * Stores each ride in its own private app file. This avoids rewriting a potentially
 * multi-megabyte JSON blob every time one ride is imported or removed.
 */
class RideStore(context: Context) {
    private val appContext = context.applicationContext
    private val ridesDirectory = File(appContext.filesDir, "rides")
    private val gson = Gson()
    private val mutex = Mutex()
    private val themeKey = stringPreferencesKey("theme_mode")
    private val _rides = MutableStateFlow<List<Ride>>(emptyList())
    private val loaded = CompletableDeferred<Unit>()

    val rides: Flow<List<Ride>> = _rides.asStateFlow()
    val themeMode: Flow<String> = appContext.bergformSettings.data.map { it[themeKey] ?: "system" }

    init {
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                ridesDirectory.mkdirs()
                val loadedRides = ridesDirectory.listFiles { file -> file.isFile && file.extension == "json" }
                    .orEmpty()
                    .mapNotNull { file -> runCatching { gson.fromJson(file.readText(), Ride::class.java) }.getOrNull() }
                    .filter { it.id.isNotBlank() }
                    .sortedByDescending { it.startEpochMs }
                _rides.value = loadedRides
            } finally {
                loaded.complete(Unit)
            }
        }
    }

    suspend fun setThemeMode(mode: String) {
        appContext.bergformSettings.edit { it[themeKey] = mode }
    }

    suspend fun deleteRide(rideId: String) = withContext(Dispatchers.IO) {
        loaded.await()
        mutex.withLock {
            val rideFile = File(ridesDirectory, "$rideId.json")
            if (rideFile.exists() && !rideFile.delete()) {
                throw IllegalStateException("Die Fahrt konnte nicht aus dem lokalen Speicher gelöscht werden.")
            }
            _rides.value = _rides.value.filterNot { it.id == rideId }
        }
    }

    /** Updates editable ride metadata without re-importing the original source file. */
    suspend fun updateRide(ride: Ride) = withContext(Dispatchers.IO) {
        loaded.await()
        mutex.withLock {
            if (_rides.value.none { it.id == ride.id }) {
                throw IllegalStateException("Diese Fahrt ist nicht mehr vorhanden.")
            }
            writeRideAtomically(ride)
            _rides.value = _rides.value.map { if (it.id == ride.id) ride else it }
                .sortedByDescending { it.startEpochMs }
        }
    }

    /** Reports whether a ride was added, merged with another source, or already imported. */
    suspend fun addOrMerge(incoming: Ride): RideSaveResult = withContext(Dispatchers.IO) {
        loaded.await()
        mutex.withLock {
            val current = _rides.value.toMutableList()
            val incomingSourceIds = incoming.sourceId.split('|').filter(String::isNotBlank).toSet()
            val exactDuplicate = current.firstOrNull { existing ->
                existing.sourceId.split('|').any { it in incomingSourceIds }
            }
            if (exactDuplicate != null) {
                // A Samsung Health ride may have been imported before optional metrics
                // or its route were granted. Let the user retry that exact session to
                // enrich missing fields; ordinary repeated file imports stay idempotent.
                val isHealthRetry = incomingSourceIds.any { it.startsWith("health-connect:") }
                if (isHealthRetry) {
                    val enriched = mergeRides(exactDuplicate, incoming)
                    if (enriched != exactDuplicate) {
                        writeRideAtomically(enriched)
                        _rides.value = current.map { if (it.id == exactDuplicate.id) enriched else it }
                            .sortedByDescending { it.startEpochMs }
                        return@withLock RideSaveResult.MERGED
                    }
                }
                return@withLock RideSaveResult.ALREADY_IMPORTED
            }

            val duplicateIndex = current.indexOfFirst { existing -> RideMatching.isSameRide(existing, incoming) }
            val result: Ride
            val saveResult: RideSaveResult
            if (duplicateIndex >= 0) {
                result = mergeRides(current[duplicateIndex], incoming)
                current[duplicateIndex] = result
                saveResult = RideSaveResult.MERGED
            } else {
                result = incoming
                current.add(result)
                saveResult = RideSaveResult.ADDED
            }

            writeRideAtomically(result)
            _rides.value = current.sortedByDescending { it.startEpochMs }
            saveResult
        }
    }

    private fun mergeRides(old: Ride, incoming: Ride): Ride {
        fun sourceQuality(source: String): Int {
            val parts = source.split(" + ")
            return when {
                parts.any { it.startsWith("FIT ·", ignoreCase = true) || it.equals("FIT", ignoreCase = true) } -> 3
                parts.any { it.startsWith("Samsung Health", ignoreCase = true) } -> 2
                parts.any { it.startsWith("GPX ·", ignoreCase = true) || it.equals("GPX", ignoreCase = true) } -> 1
                else -> 0
            }
        }
        val preferIncoming = sourceQuality(incoming.source) > sourceQuality(old.source)
        fun <T> choose(oldValue: T?, newValue: T?): T? = when {
            oldValue == null -> newValue
            newValue == null -> oldValue
            preferIncoming -> newValue
            else -> oldValue
        }

        val mergedStart = when {
            old.startTimeKnown && incoming.startTimeKnown -> minOf(old.startEpochMs, incoming.startEpochMs)
            old.startTimeKnown -> old.startEpochMs
            incoming.startTimeKnown -> incoming.startEpochMs
            else -> minOf(old.startEpochMs, incoming.startEpochMs)
        }
        val mergedSamples = mergeSamples(
            oldSamples = old.samples,
            newSamples = incoming.samples,
            oldStartEpochMs = old.startEpochMs,
            newStartEpochMs = incoming.startEpochMs,
            mergedStartEpochMs = mergedStart,
            preferIncoming = preferIncoming
        )
        val useIncomingRoute = when {
            old.route.isEmpty() -> true
            incoming.route.isEmpty() -> false
            incoming.route.size > old.route.size -> true
            incoming.route.size == old.route.size && preferIncoming -> true
            else -> false
        }
        val selectedRoute = if (useIncomingRoute) incoming.route else old.route
        val selectedRouteStart = if (useIncomingRoute) incoming.startEpochMs else old.startEpochMs
        val mergedRoute = selectedRoute.map { point ->
            point.copy(
                secondsFromStart = point.secondsFromStart?.let { seconds ->
                    (selectedRouteStart + (seconds * 1000.0).roundToLong() - mergedStart).coerceAtLeast(0L) / 1000.0
                }
            )
        }

        val useIncomingDistance = when {
            old.distanceMeters == null -> incoming.distanceMeters != null
            incoming.distanceMeters == null -> false
            old.distanceEstimated && !incoming.distanceEstimated -> true
            !old.distanceEstimated && incoming.distanceEstimated -> false
            else -> preferIncoming
        }
        val useIncomingAscent = when {
            old.ascentMeters == null -> incoming.ascentMeters != null
            incoming.ascentMeters == null -> false
            old.ascentEstimated && !incoming.ascentEstimated -> true
            !old.ascentEstimated && incoming.ascentEstimated -> false
            else -> preferIncoming
        }

        return old.copy(
            source = (old.source.split(" + ") + incoming.source.split(" + ")).distinct().joinToString(" + "),
            sourceId = (old.sourceId.split('|') + incoming.sourceId.split('|')).distinct().joinToString("|"),
            startEpochMs = mergedStart,
            durationSeconds = choose(old.durationSeconds, incoming.durationSeconds),
            movingSeconds = choose(old.movingSeconds, incoming.movingSeconds),
            distanceMeters = if (useIncomingDistance) incoming.distanceMeters else old.distanceMeters,
            distanceEstimated = if (useIncomingDistance) incoming.distanceEstimated else old.distanceEstimated,
            ascentMeters = if (useIncomingAscent) incoming.ascentMeters else old.ascentMeters,
            ascentEstimated = if (useIncomingAscent) incoming.ascentEstimated else old.ascentEstimated,
            startTimeKnown = old.startTimeKnown || incoming.startTimeKnown,
            avgSpeedMps = choose(old.avgSpeedMps, incoming.avgSpeedMps),
            maxSpeedMps = choose(old.maxSpeedMps, incoming.maxSpeedMps),
            avgPowerWatts = choose(old.avgPowerWatts, incoming.avgPowerWatts),
            maxPowerWatts = choose(old.maxPowerWatts, incoming.maxPowerWatts),
            avgCadenceRpm = choose(old.avgCadenceRpm, incoming.avgCadenceRpm),
            maxCadenceRpm = choose(old.maxCadenceRpm, incoming.maxCadenceRpm),
            avgHeartRateBpm = choose(old.avgHeartRateBpm, incoming.avgHeartRateBpm),
            maxHeartRateBpm = choose(old.maxHeartRateBpm, incoming.maxHeartRateBpm),
            caloriesKcal = choose(old.caloriesKcal, incoming.caloriesKcal),
            route = mergedRoute,
            samples = mergedSamples,
            // Keep the user's original motor classification when merging another source.
            withoutMotor = old.withoutMotor,
            isTargetClimbTest = old.isTargetClimbTest || incoming.isTargetClimbTest,
            climbStops = old.climbStops ?: incoming.climbStops,
            bikeName = old.bikeName.ifBlank { incoming.bikeName }
        )
    }

    private fun mergeSamples(
        oldSamples: List<RideSample>,
        newSamples: List<RideSample>,
        oldStartEpochMs: Long,
        newStartEpochMs: Long,
        mergedStartEpochMs: Long,
        preferIncoming: Boolean
    ): List<RideSample> {
        val keyed = sortedMapOf<Long, RideSample>()

        fun mergePoint(old: RideSample?, new: RideSample): RideSample {
            if (old == null) return new
            fun <T> value(oldValue: T?, newValue: T?): T? = when {
                oldValue == null -> newValue
                newValue == null -> oldValue
                preferIncoming -> newValue
                else -> oldValue
            }
            return old.copy(
                latitude = value(old.latitude, new.latitude),
                longitude = value(old.longitude, new.longitude),
                altitudeMeters = value(old.altitudeMeters, new.altitudeMeters),
                speedMps = value(old.speedMps, new.speedMps),
                powerWatts = value(old.powerWatts, new.powerWatts),
                cadenceRpm = value(old.cadenceRpm, new.cadenceRpm),
                heartRateBpm = value(old.heartRateBpm, new.heartRateBpm)
            )
        }

        fun insert(samples: List<RideSample>, sourceStartEpochMs: Long) {
            samples.forEach { sample ->
                // Align records by absolute activity time. Different sources often round
                // their session start to slightly different seconds.
                val absoluteMs = sourceStartEpochMs + (sample.secondsFromStart * 1000.0).roundToLong()
                val key = (absoluteMs / 250.0).roundToLong()
                val rebased = sample.copy(secondsFromStart = (absoluteMs - mergedStartEpochMs).coerceAtLeast(0L) / 1000.0)
                keyed[key] = mergePoint(keyed[key], rebased)
            }
        }
        insert(oldSamples, oldStartEpochMs)
        insert(newSamples, newStartEpochMs)
        return keyed.values.toList()
    }

    private fun writeRideAtomically(ride: Ride) {
        if (!ridesDirectory.exists() && !ridesDirectory.mkdirs()) {
            throw IllegalStateException("Der lokale Speicherordner konnte nicht angelegt werden.")
        }
        val destination = File(ridesDirectory, "${ride.id}.json")
        val temporary = File(ridesDirectory, "${ride.id}.json.tmp")
        temporary.writeText(gson.toJson(ride))
        if (!temporary.renameTo(destination)) {
            temporary.copyTo(destination, overwrite = true)
            temporary.delete()
        }
    }
}
