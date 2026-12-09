package com.example.analysis

import com.example.backup.AppDataSnapshot
import com.example.data.TripUserOverride
import com.example.data.TripUserOverrideStore
import org.junit.Assert.*
import org.junit.Test

class EngineRefinementAnalyzerTest {

    @Test
    fun smoothSportHoldRunScoresHigherThanLuggedHighBoostRun() {
        val baseTs = 1_765_000_000_000L

        // Smooth trip (mirrors Kylaq Run 2026-12-09 15:59): ~1,950 RPM city hold, ~31 Nm torque,
        // almost zero turbo boost (98 kPa MAP), warm 100°C coolant, tight ±4 RPM idle, +6.2% LTFT
        val smoothSamples = buildList {
            for (i in 0 until 60) {
                val ts = baseTs + i * 1000L
                val isIdle = i < 15
                add(TripFuelSummary.SamplePoint("010D", ts, if (isIdle) 0.0 else 28.0))
                add(TripFuelSummary.SamplePoint("010C", ts, if (isIdle) 760.0 + (i % 3) * 2.0 else 1980.0))
                add(TripFuelSummary.SamplePoint("0162", ts, if (isIdle) 8.0 else 18.0)) // ~31.5 Nm
                add(TripFuelSummary.SamplePoint("010B", ts, if (isIdle) 34.0 else 96.0)) // off boost
                add(TripFuelSummary.SamplePoint("0105", ts, 100.0))
                add(TripFuelSummary.SamplePoint("0107", ts, 6.2))
            }
        }
        val smoothSummary = TripFuelSummary.Summary(
            fuelLiters = 2.97,
            distanceKm = 31.4,
            kmPerLiter = 10.57,
            durationSeconds = 5529L,
            averageSpeedKmh = 20.44,
            movingAverageSpeedKmh = 22.0,
            maxSpeedKmh = 70.0,
            coastSeconds = 319.0,
            idleSeconds = 185.0,
            speedHistogram = emptyList(),
            sampleCount = smoothSamples.size,
            hasSpeedSeries = true,
            hasFuelSeries = true,
            torqueReferenceNm = 175.0
        )

        // Coarse peer trip: heavy low-RPM lugging at 1,240 RPM under 90 Nm torque & 135 kPa boost,
        // noisy ±22 RPM idle, cold start, +10.5% LTFT
        val coarseSamples = buildList {
            for (i in 0 until 60) {
                val ts = baseTs - 86_400_000L + i * 1000L
                val isIdle = i < 15
                add(TripFuelSummary.SamplePoint("010D", ts, if (isIdle) 0.0 else 24.0))
                add(TripFuelSummary.SamplePoint("010C", ts, if (isIdle) (if (i % 2 == 0) 735.0 else 785.0) else 1240.0))
                add(TripFuelSummary.SamplePoint("0162", ts, if (isIdle) 14.0 else 52.0)) // ~91 Nm lugging
                add(TripFuelSummary.SamplePoint("010B", ts, if (isIdle) 42.0 else 135.0)) // heavy boost
                add(TripFuelSummary.SamplePoint("0105", ts, if (i < 30) 68.0 else 92.0))
                add(TripFuelSummary.SamplePoint("0107", ts, 10.5))
            }
        }
        val coarseSummary = smoothSummary.copy(distanceKm = 30.0, fuelLiters = 3.1)

        val peerProfile = EngineRefinementAnalyzer.buildProfile(
            tripId = "peer_coarse_01",
            startTimestampMs = baseTs - 86_400_000L,
            samples = coarseSamples,
            fuelSummary = coarseSummary,
            driverRating = 2,
            driverTags = listOf("3-Cyl Drone", "Low-RPM Lugging")
        )

        val currentProfile = EngineRefinementAnalyzer.buildProfile(
            tripId = "17b8210d",
            startTimestampMs = baseTs,
            samples = smoothSamples,
            fuelSummary = smoothSummary,
            driverRating = 5,
            driverTags = listOf("Smooth Engine", "Less Cabin Sound"),
            driverNote = "Engine felt much refined, less sound into cab",
            fuelBatchLabel = "Petrol Pump Regular Petrol"
        )

        assertTrue("Smooth run must avoid low-RPM lugging", (currentProfile.lowRpmLuggingPct ?: 100.0) < 2.0)
        assertTrue("Coarse run must expose heavy low-RPM lugging", (peerProfile.lowRpmLuggingPct ?: 0.0) > 60.0)
        assertTrue(currentProfile.ecuRefinementScore > peerProfile.ecuRefinementScore + 15)

        val cmp = EngineRefinementAnalyzer.compare(currentProfile, listOf(peerProfile))
        assertEquals(1, cmp.peerCount)
        assertTrue(cmp.deltaScore!! > 15.0)
        assertTrue(cmp.deltaLuggingPct!! < -50.0)
        assertTrue(cmp.deltaBoostPct!! < -50.0)
        assertTrue(cmp.headlineVerdict.contains("More Refined & Quieter"))
        assertNotNull(cmp.driverCorrelationNote)
        assertTrue(cmp.driverCorrelationNote!!.contains("5★"))
    }

    @Test
    fun tripUserOverrideCodecPersistsDriverRatingTagsNoteAndSnapshotsStore() {
        val original = TripUserOverride(
            tripId = "17b8210d",
            driveMode = "SPORT (S)",
            engineSmoothnessRating = 5,
            engineFeelTags = listOf("Smooth Engine", "Less Cabin Sound"),
            engineFeelNote = "Very smooth and quiet in cabin"
        )
        val encoded = TripUserOverrideStore.encode(original)
        val decoded = TripUserOverrideStore.decode("17b8210d", encoded)

        assertEquals(5, decoded.engineSmoothnessRating)
        assertEquals(listOf("Smooth Engine", "Less Cabin Sound"), decoded.engineFeelTags)
        assertEquals("Very smooth and quiet in cabin", decoded.engineFeelNote)
        assertEquals("SPORT (S)", decoded.driveMode)

        assertTrue(
            "trip_user_overrides must be backed up in AppDataSnapshot.PREF_STORES",
            AppDataSnapshot.PREF_STORES.contains("trip_user_overrides")
        )
    }
}
