package com.example

import com.example.data.CsvExporter
import com.example.analysis.TripFuelSummary
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

class OdometerCsvTest {
    @Test fun `endpoint scan uses valid RX odometer rows in chronological order`() {
        val file = File.createTempFile("odo-test", ".csv")
        try {
            file.writeText(CsvExporter.TRANSACTIONS_HEADER + "\n" + listOf(
                "s,2026-09-30T10:02:00Z,0,RX,7E8,01A6,,01,A6,odo,,1020.2,km,OK,",
                "s,2026-09-30T10:01:00Z,0,RX,7E8,01A6,,01,01A6,odo,,1000.0,km,OK,",
                "s,2026-09-30T10:03:00Z,0,TX,7E8,01A6,,01,A6,odo,,9999,km,OK,",
                "s,2026-09-30T10:04:00Z,0,RX,7E8,01A6,,01,A6,odo,,9999,km,ERROR,"
            ).joinToString("\n"))
            val points = CsvExporter.readOdometerEndpoints(file)
            val result = TripFuelSummary.summarize(points)
            assertEquals(1000.0, result.startOdometerKm!!, 0.001)
            assertEquals(1020.2, result.endOdometerKm!!, 0.001)
        } finally { file.delete() }
    }
}
