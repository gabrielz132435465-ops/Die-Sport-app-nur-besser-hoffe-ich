
package de.bergform.app.health

import android.content.Context
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.readRecord
import androidx.health.connect.client.records.*
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import de.bergform.app.data.HealthRideCandidate
import de.bergform.app.data.Ride
import de.bergform.app.data.RideSample
import de.bergform.app.data.TrackPoint
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.ConcurrentHashMap
import kotlin.reflect.KClass

/** Read-only Health Connect bridge. */
class HealthConnectGateway(context: Context) {
    private val appContext = context.applicationContext

    private val client: HealthConnectClient? by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        runCatching { HealthConnectClient.getOrCreate(appContext) }.getOrNull()
    }

    private val sessions = ConcurrentHashMap<String, ExerciseSessionRecord>()

    companion object {
        private const val SAMSUNG_HEALTH_PACKAGE = "com.sec.android.app.shealth"

        fun isAvailable(context: Context): Boolean =
            HealthConnectClient.getSdkStatus(context) == HealthConnectClient.SDK_AVAILABLE

        val sessionPermission: String =
            HealthPermission.getReadPermission(ExerciseSessionRecord::class)

        val metricPermissions: Set<String> = setOf(
            HealthPermission.getReadPermission(DistanceRecord::class),
            HealthPermission.getReadPermission(SpeedRecord::class),
            HealthPermission.getReadPermission(PowerRecord::class),
            HealthPermission.getReadPermission(HeartRateRecord::class),
            HealthPermission.getReadPermission(CyclingPedalingCadenceRecord::class),
            HealthPermission.getReadPermission(ElevationGainedRecord::class),
            HealthPermission.getReadPermission(TotalCaloriesBurnedRecord::class)
        )
    }

    suspend fun grantedPermissions(): Set<String> =
        client?.permissionController?.getGrantedPermissions() ?: emptySet()

    suspend fun listBikeSessions(): List<HealthRideCandidate> {
        val hc = client
            ?: throw IllegalStateException("Health Connect ist auf diesem Gerät nicht verfügbar.")

        val now = Instant.now()
        val range = TimeRangeFilter.between(now.minus(30, ChronoUnit.DAYS), now)

        val records = readAll(hc, ExerciseSessionRecord::class, range)
            .filter {
                it.exerciseType == ExerciseSessionRecord.EXERCISE_TYPE_BIKING &&
                    it.metadata.dataOrigin.packageName == SAMSUNG_HEALTH_PACKAGE
            }
            .sortedByDescending { it.startTime }

        sessions.clear()
        records.forEach { sessions[it.metadata.id] = it }

        return records.map { record ->
            HealthRideCandidate(
                recordId = record.metadata.id,
                name = record.title?.takeIf(String::isNotBlank) ?: "Radtour",
                startEpochMs = record.startTime.toEpochMilli(),
                endEpochMs = record.endTime.toEpochMilli(),
                durationSeconds =
                    (record.endTime.toEpochMilli() - record.startTime.toEpochMilli()) / 1000.0
            )
        }
    }

    suspend fun importSelected(
        candidate: HealthRideCandidate,
        route: ExerciseRoute? = null,
        withoutMotor: Boolean = true
    ): Ride {
        val hc = client
            ?: throw IllegalStateException("Health Connect ist nicht verfügbar.")

        val session = sessionFor(candidate)
            ?: throw IllegalStateException(
                "Die ausgewählte Tour ist nicht mehr verfügbar. Bitte lade die Liste erneut."
            )

        val range = TimeRangeFilter.between(session.startTime, session.endTime)
        val sourcePackage = session.metadata.dataOrigin.packageName

        val distances = readAuthorized(hc, DistanceRecord::class, range)
            .filter { it.metadata.dataOrigin.packageName == sourcePackage }

        val speedRecords = readAuthorized(hc, SpeedRecord::class, range)
            .filter { it.metadata.dataOrigin.packageName == sourcePackage }

        val powerRecords = readAuthorized(hc, PowerRecord::class, range)
            .filter { it.metadata.dataOrigin.packageName == sourcePackage }

        val cadenceRecords = readAuthorized(hc, CyclingPedalingCadenceRecord::class, range)
            .filter { it.metadata.dataOrigin.packageName == sourcePackage }

        val heartRecords = readAuthorized(hc, HeartRateRecord::class, range)
            .filter { it.metadata.dataOrigin.packageName == sourcePackage }

        val elevationRecords = readAuthorized(hc, ElevationGainedRecord::class, range)
            .filter { it.metadata.dataOrigin.packageName == sourcePackage }

        val calorieRecords = readAuthorized(hc, TotalCaloriesBurnedRecord::class, range)
            .filter { it.metadata.dataOrigin.packageName == sourcePackage }

        val distance = distances.sumOf { it.distance.inMeters }

        val speeds = speedRecords
            .flatMap { it.samples.map { sample -> sample.speed.inMetersPerSecond } }
            .filter { it >= 0.0 }

        val powers = powerRecords
            .flatMap { it.samples.map { sample -> sample.power.inWatts } }
            .filter { it >= 0.0 }

        val cadences = cadenceRecords
            .flatMap { it.samples.map { sample -> sample.revolutionsPerMinute } }
            .filter { it >= 0.0 }

        val heartRates = heartRecords
            .flatMap { it.samples.map { sample -> sample.beatsPerMinute.toDouble() } }
            .filter { it > 0.0 }

        val reportedAscent =
            elevationRecords.sumOf { it.elevation.inMeters }.takeIf { it > 0.0 }

        val calories =
            calorieRecords.sumOf { it.energy.inKilocalories }.takeIf { it > 0.0 }

        val samplesByTime = sortedMapOf<Long, RideSample>()

        fun updateSample(time: Instant, update: (RideSample) -> RideSample) {
            val elapsedMs =
                (time.toEpochMilli() - candidate.startEpochMs).coerceAtLeast(0L)

            val bucket = elapsedMs / 250L
            val current = samplesByTime[bucket]
                ?: RideSample(secondsFromStart = elapsedMs / 1000.0)

            samplesByTime[bucket] = update(current)
        }

        speedRecords.forEach { record ->
            record.samples.forEach { sample ->
                updateSample(sample.time) {
                    it.copy(speedMps = sample.speed.inMetersPerSecond)
                }
            }
        }

        powerRecords.forEach { record ->
            record.samples.forEach { sample ->
                updateSample(sample.time) {
                    it.copy(powerWatts = sample.power.inWatts)
                }
            }
        }

        cadenceRecords.forEach { record ->
            record.samples.forEach { sample ->
                updateSample(sample.time) {
                    it.copy(cadenceRpm = sample.revolutionsPerMinute)
                }
            }
        }

        heartRecords.forEach { record ->
            record.samples.forEach { sample ->
                updateSample(sample.time) {
                    it.copy(heartRateBpm = sample.beatsPerMinute.toDouble())
                }
            }
        }

        // Health Connect ExerciseRoute uses the property "route".
        val sortedLocations = route?.route?.sortedBy { it.time }.orEmpty()

        val routePoints = sortedLocations.map { location ->
            TrackPoint(
                latitude = location.latitude,
                longitude = location.longitude,
                altitudeMeters = location.altitude?.inMeters,
                secondsFromStart =
                    ((location.time.toEpochMilli() - candidate.startEpochMs)
                        .coerceAtLeast(0L)) / 1000.0
            )
        }

        sortedLocations.forEach { location ->
            val elapsedMs =
                (location.time.toEpochMilli() - candidate.startEpochMs).coerceAtLeast(0L)

            val bucket = elapsedMs / 250L

            samplesByTime[bucket] =
                (samplesByTime[bucket]
                    ?: RideSample(secondsFromStart = elapsedMs / 1000.0)).copy(
                    latitude = location.latitude,
                    longitude = location.longitude,
                    altitudeMeters = location.altitude?.inMeters
                )
        }

        val routeDistance = routePoints.zipWithNext().sumOf { (a, b) ->
            haversineMeters(
                a.latitude,
                a.longitude,
                b.latitude,
                b.longitude
            )
        }.takeIf { it > 0.0 }

        val selectedDistance =
            distance.takeIf { it > 0.0 } ?: routeDistance

        var previousAltitude: Double? = null
        var estimatedAscent = 0.0

        routePoints.forEach { point ->
            val altitude = point.altitudeMeters

            if (altitude != null) {
                previousAltitude?.let { previous ->
                    if (altitude - previous > 1.0) {
                        estimatedAscent += altitude - previous
                    }
                }
                previousAltitude = altitude
            }
        }

        val ascent =
            reportedAscent ?: estimatedAscent.takeIf { it > 0.0 }

        val duration =
            candidate.durationSeconds.takeIf { it > 0.0 }

        val avgSpeed = speeds.takeIf { it.isNotEmpty() }?.average()
            ?: if (selectedDistance != null && duration != null) {
                selectedDistance / duration
            } else {
                null
            }

        return Ride(
            source = "Samsung Health",
            sourceId = "health-connect:${candidate.recordId}",
            startEpochMs = candidate.startEpochMs,
            durationSeconds = duration,
            movingSeconds = null,
            distanceMeters = selectedDistance,
            distanceEstimated = distance <= 0.0 && routeDistance != null,
            ascentMeters = ascent,
            ascentEstimated = reportedAscent == null && ascent != null,
            avgSpeedMps = avgSpeed,
            maxSpeedMps = speeds.maxOrNull(),
            avgPowerWatts = powers.takeIf { it.isNotEmpty() }?.average(),
            maxPowerWatts = powers.maxOrNull(),
            avgCadenceRpm = cadences.takeIf { it.isNotEmpty() }?.average(),
            maxCadenceRpm = cadences.maxOrNull(),
            avgHeartRateBpm = heartRates.takeIf { it.isNotEmpty() }?.average(),
            maxHeartRateBpm = heartRates.maxOrNull(),
            caloriesKcal = calories,
            route = routePoints,
            samples = samplesByTime.values.toList(),
            withoutMotor = withoutMotor
        )
    }

    /** Reads the route result stored on the exercise session record. */
    suspend fun getRouteResult(candidate: HealthRideCandidate): ExerciseRouteResult? {
        val hc = client ?: return null
        val session = sessionFor(candidate) ?: return null

        return hc.readRecord<ExerciseSessionRecord>(session.metadata.id)
            .record
            .exerciseRouteResult
    }

    private suspend fun sessionFor(
        candidate: HealthRideCandidate
    ): ExerciseSessionRecord? {
        sessions[candidate.recordId]?.let { return it }

        val hc = client ?: return null

        val start =
            Instant.ofEpochMilli(candidate.startEpochMs).minusSeconds(2)

        val end =
            Instant.ofEpochMilli(candidate.endEpochMs).plusSeconds(2)

        val session = readAll(
            hc,
            ExerciseSessionRecord::class,
            TimeRangeFilter.between(start, end)
        ).firstOrNull {
            it.metadata.id == candidate.recordId &&
                it.metadata.dataOrigin.packageName == SAMSUNG_HEALTH_PACKAGE
        }

        if (session != null) {
            sessions[candidate.recordId] = session
        }

        return session
    }

    private fun haversineMeters(
        lat1: Double,
        lon1: Double,
        lat2: Double,
        lon2: Double
    ): Double {
        val earthRadius = 6_371_000.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)

        val a =
            kotlin.math.sin(dLat / 2.0) * kotlin.math.sin(dLat / 2.0) +
            kotlin.math.cos(Math.toRadians(lat1)) *
            kotlin.math.cos(Math.toRadians(lat2)) *
            kotlin.math.sin(dLon / 2.0) *
            kotlin.math.sin(dLon / 2.0)

        return 2.0 * earthRadius *
            kotlin.math.asin(kotlin.math.sqrt(a.coerceIn(0.0, 1.0)))
    }

    private suspend fun <T : Record> readAuthorized(
        hc: HealthConnectClient,
        type: KClass<T>,
        range: TimeRangeFilter
    ): List<T> = try {
        readAll(hc, type, range)
    } catch (_: SecurityException) {
        emptyList()
    }

    private suspend fun <T : Record> readAll(
        hc: HealthConnectClient,
        type: KClass<T>,
        range: TimeRangeFilter
    ): List<T> {
        val all = mutableListOf<T>()
        var pageToken: String? = null

        do {
            val response = hc.readRecords(
                ReadRecordsRequest(
                    recordType = type,
                    timeRangeFilter = range,
                    pageSize = 500,
                    pageToken = pageToken
                )
            )

            all += response.records
            pageToken = response.pageToken?.takeIf { it.isNotBlank() }

        } while (pageToken != null)

        return all
    }
}
