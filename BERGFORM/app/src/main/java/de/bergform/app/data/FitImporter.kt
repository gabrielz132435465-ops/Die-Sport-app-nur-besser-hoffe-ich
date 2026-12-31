package de.bergform.app.data

import android.content.ContentResolver
import android.net.Uri
import com.garmin.fit.Decode
import com.garmin.fit.Fit
import com.garmin.fit.Mesg
import com.garmin.fit.MesgListener
import java.io.InputStream
import java.util.Date

/** Reads FIT activity files locally with Garmin's FIT SDK. */
object FitImporter {
    private const val FIT_EPOCH_OFFSET_SECONDS = 631_065_600L
    private const val SEMICIRCLES_TO_DEGREES = 180.0 / 2_147_483_648.0

    fun parse(resolver: ContentResolver, uri: Uri, displayName: String): Ride {
        val messages = mutableListOf<Mesg>()
        val decoder = Decode()
        decoder.addListener(object : MesgListener {
            override fun onMesg(mesg: Mesg) {
                messages += mesg
            }
        })

        val input: InputStream = resolver.openInputStream(uri)
            ?: throw IllegalArgumentException("Die ausgewählte Datei konnte nicht geöffnet werden.")
        input.use { stream ->
            try {
                decoder.read(stream)
            } catch (error: Exception) {
                throw IllegalArgumentException("Die FIT-Datei ist beschädigt oder wird nicht unterstützt.", error)
            }
        }
        if (messages.isEmpty()) throw IllegalArgumentException("Die Datei enthält keine lesbaren FIT-Datensätze.")

        val records = messages.filter { it.num == 20 } // global message Record
        val session = messages.lastOrNull { it.num == 18 } // global message Session
        val activity = messages.lastOrNull { it.num == 34 } // global message Activity
        if (records.isEmpty() && session == null) {
            throw IllegalArgumentException("Keine Aktivitätsdaten gefunden. Ist dies eine FIT-Aktivitätsdatei?")
        }

        fun floatField(message: Mesg?, field: Int): Double? {
            if (message == null) return null
            return runCatching {
                message.getFieldFloatValue(field, 0, Fit.SUBFIELD_INDEX_MAIN_FIELD)?.toDouble()
            }.getOrNull()?.takeIf { it.isFinite() }
        }

        fun intField(message: Mesg?, field: Int): Double? {
            if (message == null) return null
            return runCatching {
                message.getFieldIntegerValue(field, 0, Fit.SUBFIELD_INDEX_MAIN_FIELD)?.toDouble()
            }.getOrNull()?.takeIf { it.isFinite() }
        }

        fun fitDate(message: Mesg?, field: Int = 253): Date? {
            if (message == null) return null
            val seconds = runCatching {
                message.getFieldLongValue(field, 0, Fit.SUBFIELD_INDEX_MAIN_FIELD)
            }.getOrNull()?.takeIf { it >= 0L } ?: return null
            // FIT timestamps are seconds since 1989-12-31 00:00:00 UTC.
            return Date((seconds + FIT_EPOCH_OFFSET_SECONDS) * 1000L)
        }

        // The Session.start_time field (2) is preferable to the first Record timestamp.
        val recordTimes = records.mapNotNull { fitDate(it) }
        val start = fitDate(session, 2)
            ?: recordTimes.minOrNull()
            ?: fitDate(activity)
            ?: throw IllegalArgumentException("Die FIT-Datei enthält keinen auslesbaren Startzeitpunkt.")

        val samples = records.mapNotNull { message ->
            val sampleTime = fitDate(message) ?: return@mapNotNull null
            val rawLatitude = intField(message, 0)?.takeUnless { it == 2_147_483_647.0 }
            val rawLongitude = intField(message, 1)?.takeUnless { it == 2_147_483_647.0 }
            val latitude = rawLatitude?.times(SEMICIRCLES_TO_DEGREES)
            val longitude = rawLongitude?.times(SEMICIRCLES_TO_DEGREES)
            val sample = RideSample(
                secondsFromStart = ((sampleTime.time - start.time).coerceAtLeast(0L)) / 1000.0,
                latitude = latitude?.takeIf { it in -90.0..90.0 },
                longitude = longitude?.takeIf { it in -180.0..180.0 },
                altitudeMeters = floatField(message, 78) ?: floatField(message, 2),
                heartRateBpm = intField(message, 3),
                cadenceRpm = intField(message, 4),
                speedMps = floatField(message, 73) ?: floatField(message, 6),
                powerWatts = intField(message, 7)
            )
            if (listOf(
                    sample.latitude, sample.longitude, sample.altitudeMeters, sample.speedMps,
                    sample.powerWatts, sample.cadenceRpm, sample.heartRateBpm
                ).all { it == null }
            ) null else sample
        }.sortedBy { it.secondsFromStart }

        val route = samples.mapNotNull { sample ->
            val latitude = sample.latitude ?: return@mapNotNull null
            val longitude = sample.longitude ?: return@mapNotNull null
            TrackPoint(latitude, longitude, sample.altitudeMeters, sample.secondsFromStart)
        }

        val elapsed = floatField(session, 7)?.takeIf { it > 0.0 }
            ?: recordTimes.maxOrNull()?.let { (it.time - start.time).coerceAtLeast(0L) / 1000.0 }?.takeIf { it > 0.0 }
        val moving = floatField(session, 8)?.takeIf { it > 0.0 }
        val distance = floatField(session, 9)?.takeIf { it > 0.0 }
            ?: records.mapNotNull { floatField(it, 5) }.maxOrNull()?.takeIf { it > 0.0 }
        val reportedAscent = intField(session, 22)?.takeIf { it > 0.0 }
        var previousAltitude: Double? = null
        var estimatedAscent = 0.0
        samples.forEach { sample ->
            val altitude = sample.altitudeMeters
            if (altitude != null) {
                previousAltitude?.let { previous ->
                    if (altitude - previous > 1.0) estimatedAscent += altitude - previous
                }
                previousAltitude = altitude
            }
        }
        val ascent = reportedAscent ?: estimatedAscent.takeIf { it > 0.0 }
        val speeds = samples.mapNotNull { it.speedMps }.filter { it >= 0.0 }
        val powers = samples.mapNotNull { it.powerWatts }.filter { it >= 0.0 }
        val cadences = samples.mapNotNull { it.cadenceRpm }.filter { it >= 0.0 }
        val heartRates = samples.mapNotNull { it.heartRateBpm }.filter { it > 0.0 }

        val avgSpeed = floatField(session, 14)?.takeIf { it > 0.0 }
            ?: when {
                distance != null && moving != null && moving > 0.0 -> distance / moving
                distance != null && elapsed != null && elapsed > 0.0 -> distance / elapsed
                else -> speeds.takeIf { it.isNotEmpty() }?.average()
            }

        return Ride(
            source = "FIT · $displayName",
            sourceId = "fit:$uri",
            startEpochMs = start.time,
            durationSeconds = elapsed,
            movingSeconds = moving,
            distanceMeters = distance,
            ascentMeters = ascent,
            ascentEstimated = reportedAscent == null && ascent != null,
            avgSpeedMps = avgSpeed,
            maxSpeedMps = floatField(session, 15)?.takeIf { it > 0.0 } ?: speeds.maxOrNull(),
            avgPowerWatts = intField(session, 20)?.takeIf { it >= 0.0 } ?: powers.takeIf { it.isNotEmpty() }?.average(),
            maxPowerWatts = intField(session, 21)?.takeIf { it >= 0.0 } ?: powers.maxOrNull(),
            avgCadenceRpm = intField(session, 18)?.takeIf { it >= 0.0 } ?: cadences.takeIf { it.isNotEmpty() }?.average(),
            maxCadenceRpm = intField(session, 19)?.takeIf { it >= 0.0 } ?: cadences.maxOrNull(),
            avgHeartRateBpm = intField(session, 16)?.takeIf { it > 0.0 } ?: heartRates.takeIf { it.isNotEmpty() }?.average(),
            maxHeartRateBpm = intField(session, 17)?.takeIf { it > 0.0 } ?: heartRates.maxOrNull(),
            route = route,
            samples = samples
        )
    }
}
