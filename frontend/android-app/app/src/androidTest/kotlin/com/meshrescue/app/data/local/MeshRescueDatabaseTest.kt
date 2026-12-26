package com.meshrescue.app.data.local

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.meshrescue.app.data.local.dao.EmergencyDao
import com.meshrescue.app.data.local.database.MeshRescueDatabase
import com.meshrescue.app.data.local.entity.EmergencyEntity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MeshRescueDatabaseTest {
  private lateinit var database: MeshRescueDatabase
  private lateinit var dao: EmergencyDao

  @Before
  fun setUp() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    database =
      Room
        .inMemoryDatabaseBuilder(context, MeshRescueDatabase::class.java)
        .allowMainThreadQueries()
        .build()
    dao = database.emergencyDao()
  }

  @After
  fun tearDown() {
    database.close()
  }

  @Test
  fun insertObserveUpdateDelete_worksWithRoomSqlite() = runTest {
    val first =
      EmergencyEntity(
        id = "id-1",
        category = "RESCUE",
        severity = "CRITICAL",
        affectedPeople = 2,
        locationNote = "North Pier",
        details = "Trapped on rooftop",
        status = "SAVED_LOCALLY",
        createdAtEpochMs = 1000L,
        updatedAtEpochMs = 1000L,
      )
    val second =
      first.copy(
        id = "id-2",
        category = "MEDICAL",
        createdAtEpochMs = 2000L,
        updatedAtEpochMs = 2000L,
      )

    dao.insert(first)
    dao.insert(second)

    val list = dao.observeAll().first()
    assertEquals(listOf("id-2", "id-1"), list.map { it.id })

    val updated = first.copy(status = "RESOLVED", updatedAtEpochMs = 3000L)
    assertEquals(1, dao.update(updated))
    assertEquals("RESOLVED", dao.getById("id-1")?.status)

    assertEquals(1, dao.deleteById("id-1"))
    assertNull(dao.getById("id-1"))
  }
}
