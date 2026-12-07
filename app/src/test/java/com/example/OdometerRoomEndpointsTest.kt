package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.db.AppDatabase
import com.example.data.db.entities.TelemetrySampleEntity
import com.example.data.db.entities.TripEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OdometerRoomEndpointsTest {
    @Test fun `endpoints use database values without reading whole trip`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).build()
        try {
            db.tripDao().insertTrip(TripEntity(id = "trip", title = "trip", startTimeUtc = "2026-12-06T16:19:00Z"))
            val dao = db.telemetrySampleDao()
            fun sample(t: Long, pid: String, value: Double?) = TelemetrySampleEntity(
                tripId = "trip", timestamp = t, timestampUtc = "", ecuCanId = "7E8", pid = pid,
                parameterName = "", rawHex = "", numericValue = value, displayValue = "", unit = "km"
            )
            dao.insertSamples(listOf(sample(2, "A6", 7169.8), sample(1, "01A6", 7153.0),
                sample(3, "010D", 100.0), sample(4, "A6", null)))
            assertEquals(7153.0, dao.firstOdometerForTrip("trip")!!.numericValue!!, 0.001)
            assertEquals(7169.8, dao.lastOdometerForTrip("trip")!!.numericValue!!, 0.001)
            assertNull(dao.firstOdometerForTrip("unknown"))
        } finally { db.close() }
    }
}
