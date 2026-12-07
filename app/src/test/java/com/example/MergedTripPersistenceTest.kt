package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.db.AppDatabase
import com.example.data.db.entities.TripEntity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MergedTripPersistenceTest {
    @Test fun `children remain queryable but are excluded from main history and restored on unlink`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).build()
        try {
            val dao = db.tripDao()
            listOf("a", "b", "merged").forEach {
                dao.insertTrip(TripEntity(id = it, title = it, startTimeUtc = "2026-09-30T10:00:00Z"))
            }
            assertEquals(2, dao.linkChildren(listOf("a", "b"), "merged"))
            assertEquals(listOf("merged"), dao.getAllTrips().map { it.id })
            assertEquals(setOf("a", "b"), dao.getChildrenFlow("merged").first().map { it.id }.toSet())
            assertEquals("merged", dao.getTripById("a")?.mergedIntoId)
            assertEquals(0, dao.releaseChild("wrong-parent", "a"))
            assertEquals(1, dao.releaseChild("merged", "a"))
            assertNull(dao.getTripById("a")?.mergedIntoId)
            assertEquals("merged", dao.getTripById("b")?.mergedIntoId)
            dao.releaseChildren("merged")
            dao.deleteTripById("merged")
            assertEquals(setOf("a", "b"), dao.getAllTrips().map { it.id }.toSet())
            assertNull(dao.getTripById("a")?.mergedIntoId)
        } finally { db.close() }
    }
}
