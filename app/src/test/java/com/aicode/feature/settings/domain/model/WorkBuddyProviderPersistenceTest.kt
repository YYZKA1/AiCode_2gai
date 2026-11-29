package com.aicode.feature.settings.domain.model

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.aicode.feature.agent.data.local.database.AgentDatabase
import com.aicode.feature.agent.domain.provider.workbuddy.WorkBuddyRegion
import com.aicode.feature.settings.data.local.entity.AIProviderEntity
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WorkBuddyProviderPersistenceTest {

    @Test
    fun workBuddyType_roomRoundTripKeepsSchema63AndEmptyApiKey() = runTest {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = Room.inMemoryDatabaseBuilder(context, AgentDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val entity = AIProviderEntity(
                id = "workbuddy",
                name = "WorkBuddy",
                type = ProviderType.WORKBUDDY.name,
                apiKey = "",
                baseUrl = WorkBuddyRegion.CN.baseUrl,
                defaultModel = "model-a"
            )

            db.aiProviderDao().insertProvider(entity)
            val restored = db.aiProviderDao().getProviderById("workbuddy")

            assertEquals(63, AgentDatabase.SCHEMA_VERSION)
            assertEquals(ProviderType.WORKBUDDY, ProviderType.valueOf(restored?.type.orEmpty()))
            assertEquals("", restored?.apiKey)
        } finally {
            db.close()
        }
    }

    @Test
    fun workBuddyConfig_usesSessionInsteadOfTraditionalApiKey() {
        val config = AIProviderConfig(
            id = "workbuddy",
            name = "WorkBuddy",
            type = ProviderType.WORKBUDDY,
            apiKey = "",
            baseUrl = WorkBuddyRegion.CN.baseUrl,
            defaultModel = "model-a"
        )

        assertFalse(config.requiresApiKey)
        assertTrue(config.hasUsableApiKey)
        assertEquals("", config.firstUsableApiKey)
        assertEquals("v2/chat/completions", defaultProviderApiPath(ProviderType.WORKBUDDY))
    }
}
