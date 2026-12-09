package com.example.analysis

import com.example.backup.AppDataSnapshot
import com.example.data.BunkNozzleStore
import com.example.data.FuelLogCodec
import com.example.data.RefuelBunkRecord
import com.example.data.db.entities.RefuelEventEntity
import org.junit.Assert.*
import org.junit.Test

class AutoCutOverfillAuditorTest {

    @Test
    fun detectsPostAutoCutTopOffIntoFillerNeckAndProtectsTankCalibration() {
        // Clean Kylaq auto-cutoff fill (37.6% -> 93.7% = 56.1% rise, 28.25 L -> 50.36 L implied)
        val cleanFill = RefuelBunkRecord(
            idMs = 1_700_000_000_000L,
            timestampUtc = "2026-09-17T12:05:06Z",
            stationName = "HPCL HiTech City",
            nozzleId = "Nozzle #2",
            autoCutPercent = 93.7,
            startLevelPercent = 37.6,
            pumpLitres = 28.25,
            floatDeltaLitres = 28.05,
            odometerKm = 3525.8
        )
        // Attendant kept squeezing after 93.7% auto-cutoff to round off rupees: 33.20 L vs ~29.56 L expected (+3.64 L)
        val toppedOffFill = RefuelBunkRecord(
            idMs = 1_700_500_000_000L,
            timestampUtc = "2026-10-15T09:15:00Z",
            stationName = "IOCL Gachibowli",
            nozzleId = "Nozzle #1",
            autoCutPercent = 93.7,
            startLevelPercent = 35.0,
            pumpLitres = 33.20,
            floatDeltaLitres = 29.35,
            odometerKm = 4010.0
        )

        val audited = AutoCutOverfillAuditor.auditAll(
            fuelEntries = emptyList(),
            bunkRecords = listOf(cleanFill, toppedOffFill)
        )
        assertEquals(2, audited.size)

        val topOffAudit = audited.first { it.idMs == toppedOffFill.idMs }
        val cleanAudit = audited.first { it.idMs == cleanFill.idMs }

        assertFalse(cleanAudit.isSuspectedOverfill)
        assertFalse(cleanAudit.needsUserConfirmation)

        assertTrue(topOffAudit.isSuspectedOverfill)
        assertTrue(topOffAudit.needsUserConfirmation)
        assertTrue(topOffAudit.reason.contains("past auto-cutoff"))

        // Unconfirmed suspected overfill must not inflate calibrated tank capacity to ~56.5 L
        val cleanCapBeforeAnswer = AutoCutOverfillAuditor.recomputeCleanTankCapacityL(
            fuelEntries = emptyList(),
            bunkRecords = listOf(cleanFill, toppedOffFill)
        )
        assertEquals(28.25 / 0.561, cleanCapBeforeAnswer, 0.05)
        assertEquals(28.25 / 0.561, BunkNozzleStore.calibratedTankCapacityOrNull(listOf(cleanFill, toppedOffFill))!!, 0.05)

        // Owner answers YES (operator overfilled past auto-cutoff) -> classified, no longer prompts, still excluded
        val confirmedYes = toppedOffFill.copy(overfilledAfterAutoCut = true)
        val afterYes = AutoCutOverfillAuditor.auditAll(emptyList(), listOf(cleanFill, confirmedYes))
            .first { it.idMs == toppedOffFill.idMs }
        assertEquals(AutoCutOverfillAuditor.CutoffClassification.OVERFILLED_AFTER_AUTO_CUT, afterYes.classification)
        assertFalse(afterYes.needsUserConfirmation)
        assertEquals(
            28.25 / 0.561,
            AutoCutOverfillAuditor.recomputeCleanTankCapacityL(emptyList(), listOf(cleanFill, confirmedYes)),
            0.05
        )

        // Owner answers NO (genuinely stopped at auto-cutoff) -> classified AUTO_CUTOFF and included in calibration
        val confirmedNo = toppedOffFill.copy(overfilledAfterAutoCut = false)
        val afterNo = AutoCutOverfillAuditor.auditAll(emptyList(), listOf(cleanFill, confirmedNo))
            .first { it.idMs == toppedOffFill.idMs }
        assertEquals(AutoCutOverfillAuditor.CutoffClassification.AUTO_CUTOFF, afterNo.classification)
        assertFalse(afterNo.needsUserConfirmation)
        val expectedMedian = ((28.25 / 0.561) + (33.20 / 0.587)) / 2.0
        assertEquals(
            expectedMedian,
            AutoCutOverfillAuditor.recomputeCleanTankCapacityL(emptyList(), listOf(cleanFill, confirmedNo)),
            0.05
        )
    }

    @Test
    fun detectsPastFuelEntryOverfillViaRoomRefuelEventAndNoLevelLargeFill() {
        // Past FuelEntry paired with a Room RefuelEventEntity (no BunkNozzleRecord yet)
        val pastEntryWithEvent = FuelLogCodec.FuelEntry(
            idMs = 1_699_000_000_000L,
            dateUtc = "2026-09-01T10:00:00Z",
            liters = 36.50, // 25.9% -> 93.7% = 67.8% (~33.9 L expected) -> +2.6 L excess
            pricePerL = 109.0,
            odometerKm = 3100.0,
            station = "BPCL Madhapur",
            grade = FuelLogCodec.GRADE_X95,
            note = ""
        )
        val roomEvent = RefuelEventEntity(
            idMs = 1_699_000_100_000L,
            tsStartMs = 1_699_000_050_000L,
            tsEndMs = 1_699_000_100_000L,
            levelBeforePct = 25.9,
            levelAfterPct = 93.7,
            odoKm = 3101.2,
            estLitres = 33.9,
            betweenSessions = 1,
            calibratedPumpL = 36.50,
            capacityL = 50.0
        )

        // Older FuelEntry with no OBD level stamp at all, 47.2 L on 50 L tank
        val bigHistoricalFill = FuelLogCodec.FuelEntry(
            idMs = 1_698_000_000_000L,
            dateUtc = "2026-08-10T08:00:00Z",
            liters = 47.20,
            pricePerL = 108.0,
            odometerKm = 2600.0,
            station = "Shell Kondapur",
            grade = FuelLogCodec.GRADE_X95,
            note = ""
        )
        val routineFillNoLevels = FuelLogCodec.FuelEntry(
            idMs = 1_697_000_000_000L,
            dateUtc = "2026-07-25T08:00:00Z",
            liters = 32.00,
            pricePerL = 108.0,
            odometerKm = 2150.0,
            station = "Shell Kondapur",
            grade = FuelLogCodec.GRADE_X95,
            note = ""
        )

        val audited = AutoCutOverfillAuditor.auditAll(
            fuelEntries = listOf(pastEntryWithEvent, bigHistoricalFill, routineFillNoLevels),
            bunkRecords = emptyList(),
            refuelEvents = listOf(roomEvent)
        )

        assertTrue(audited.first { it.idMs == pastEntryWithEvent.idMs }.needsUserConfirmation)
        assertTrue(audited.first { it.idMs == bigHistoricalFill.idMs }.needsUserConfirmation)
        assertFalse(audited.first { it.idMs == routineFillNoLevels.idMs }.needsUserConfirmation)
    }

    @Test
    fun fuelLogCodecAndCsvRoundTripPreserveOverfillFlagAndLegacyCompatibility() {
        val yesEntry = FuelLogCodec.FuelEntry(
            idMs = 101L,
            dateUtc = "2026-11-01T10:00:00Z",
            liters = 41.2,
            pricePerL = 108.5,
            odometerKm = 4500.0,
            station = "IOCL",
            grade = FuelLogCodec.GRADE_X95,
            note = "rounded to ₹4500",
            overfilledAfterAutoCut = true
        )
        val noEntry = yesEntry.copy(idMs = 102L, overfilledAfterAutoCut = false)
        val unknownEntry = yesEntry.copy(idMs = 103L, overfilledAfterAutoCut = null)

        assertEquals(true, FuelLogCodec.decode(FuelLogCodec.encode(yesEntry))!!.overfilledAfterAutoCut)
        assertEquals(false, FuelLogCodec.decode(FuelLogCodec.encode(noEntry))!!.overfilledAfterAutoCut)
        assertNull(FuelLogCodec.decode(FuelLogCodec.encode(unknownEntry))!!.overfilledAfterAutoCut)

        // Legacy 10-field f2 line without additive or overfill fields decodes with null
        val legacyF2 = "f2|100|2026-09-01T00:00:00Z|30.0000|108.0000|3000.0000|HPCL|X95|ok|0"
        val decodedLegacy = FuelLogCodec.decode(legacyF2)
        assertNotNull(decodedLegacy)
        assertNull(decodedLegacy!!.overfilledAfterAutoCut)

        // CSV roundtrip preserves true / false / null
        val csv = FuelLogCodec.toCsv(listOf(yesEntry, noEntry, unknownEntry))
        val parsedCsv = FuelLogCodec.fromCsv(csv)
        assertEquals(3, parsedCsv.size)
        assertEquals(true, parsedCsv.first { it.idMs == 101L }.overfilledAfterAutoCut)
        assertEquals(false, parsedCsv.first { it.idMs == 102L }.overfilledAfterAutoCut)
        assertNull(parsedCsv.first { it.idMs == 103L }.overfilledAfterAutoCut)

        // Snapshot store list covers bunk_nozzle_store so overfill flags survive backup/restore
        assertTrue(AppDataSnapshot.PREF_STORES.contains("bunk_nozzle_store"))
    }

    @Test
    fun respectsDistinctStationCutoffThresholdsWhileCatchingSameNozzleOvershoot() {
        val iocl937 = RefuelBunkRecord(
            idMs = 1L,
            stationName = "IOCL Gachibowli",
            nozzleId = "Nozzle #1",
            autoCutPercent = 93.7,
            startLevelPercent = 37.6,
            pumpLitres = 28.25,
            floatDeltaLitres = 28.05,
            overfilledAfterAutoCut = false
        )
        // HPCL Nozzle #2 naturally cuts higher at 98.5% with linear litres (38.2 L for 75.5% rise) -> NOT overfill
        val hpcl985Linear = RefuelBunkRecord(
            idMs = 2L,
            stationName = "HPCL HiTech City",
            nozzleId = "Nozzle #2",
            autoCutPercent = 98.5,
            startLevelPercent = 23.0,
            pumpLitres = 38.20,
            floatDeltaLitres = 37.75
        )
        val crossAudit = AutoCutOverfillAuditor.auditAll(emptyList(), listOf(iocl937, hpcl985Linear))
        assertFalse(crossAudit.first { it.idMs == 2L }.isSuspectedOverfill)

        // SameIOCL Nozzle #1 later pushed to 98.0% (+4.3% above its own confirmed 93.7% cutoff) -> suspected overfill
        val ioclOvershot = RefuelBunkRecord(
            idMs = 3L,
            stationName = "IOCL Gachibowli",
            nozzleId = "Nozzle #1",
            autoCutPercent = 98.0,
            startLevelPercent = 38.0,
            pumpLitres = 30.80,
            floatDeltaLitres = 30.00
        )
        val sameNozzleAudit = AutoCutOverfillAuditor.auditAll(emptyList(), listOf(iocl937, ioclOvershot))
        assertTrue(sameNozzleAudit.first { it.idMs == 3L }.isSuspectedOverfill)
    }

    @Test
    fun manualReceiptWithBlankObdLevelsDoesNotPoisonTankCapacityTo37Point5L() {
        // Regression for owner screenshot 2026-12-09: logging a 37.5 L receipt when OBD pre/post
        // levels were left blank historically defaulted start=0.0, autoCut=100.0 -> 37.5 / 1.0 = 37.5 L!
        val syntheticZeroToHundred = RefuelBunkRecord(
            idMs = 1_765_100_000_000L,
            stationName = "Petrol Pump",
            nozzleId = "Nozzle #1",
            fuelGrade = "Regular",
            startLevelPercent = 0.0,
            autoCutPercent = 100.0,
            pumpLitres = 37.5,
            floatDeltaLitres = 50.0
        )
        assertFalse(syntheticZeroToHundred.hasMeasuredObdSweep)
        assertNull(BunkNozzleStore.calibratedTankCapacityOrNull(listOf(syntheticZeroToHundred)))
        assertEquals(
            50.0,
            AutoCutOverfillAuditor.recomputeCleanTankCapacityL(
                fuelEntries = emptyList(),
                bunkRecords = listOf(syntheticZeroToHundred),
                defaultCapacityL = 50.0
            ),
            0.001
        )
    }
}
