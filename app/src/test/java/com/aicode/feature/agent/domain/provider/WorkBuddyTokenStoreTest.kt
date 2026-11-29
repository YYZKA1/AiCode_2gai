package com.aicode.feature.agent.domain.provider.workbuddy

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.aicode.core.security.KeystoreCipher
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import java.io.File
import java.util.Base64
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WorkBuddyTokenStoreTest {

    private val context: Context
        get() = ApplicationProvider.getApplicationContext()
    private val directory: File
        get() = File(context.filesDir, "workbuddy_sessions")

    @Before
    fun setUp() {
        directory.deleteRecursively()
        mockkObject(KeystoreCipher)
        every { KeystoreCipher.encryptString(any()) } answers {
            "AICODEENC1:" + Base64.getEncoder().encodeToString(firstArg<String>().toByteArray())
        }
        every { KeystoreCipher.isEncryptedString(any()) } answers {
            firstArg<String?>()?.startsWith("AICODEENC1:") == true
        }
        every { KeystoreCipher.decryptString(any()) } answers {
            String(Base64.getDecoder().decode(firstArg<String>().removePrefix("AICODEENC1:")))
        }
    }

    @After
    fun tearDown() {
        unmockkObject(KeystoreCipher)
        directory.deleteRecursively()
    }

    @Test
    fun session_roundTripAcrossInstances_doesNotWritePlaintext() = runTest {
        val providerId = "roundtrip"
        val session = session()
        WorkBuddyTokenStore(context).write(providerId, session)

        val file = directory.listFiles().orEmpty().single { it.extension == "json" }
        val raw = file.readText()
        assertTrue(raw.startsWith("AICODEENC1:"))
        assertFalse(raw.contains("access-token"))
        assertFalse(raw.contains("refresh-token"))

        val reopened = WorkBuddyTokenStore(context).read(providerId)
        assertEquals(session, reopened)
    }

    @Test
    fun plaintextFile_isTreatedAsLoggedOut() = runTest {
        val providerId = "corrupt"
        WorkBuddyTokenStore(context).write(providerId, session())
        val file = directory.listFiles().orEmpty().single { it.extension == "json" }
        file.writeText("""{"accessToken":"plaintext","refreshToken":"plaintext"}""")

        assertNull(WorkBuddyTokenStore(context).read(providerId))
    }

    @Test
    fun clear_deletesSessionAndTemporaryFiles() = runTest {
        val providerId = "clear"
        val store = WorkBuddyTokenStore(context)
        store.write(providerId, session())
        val file = directory.listFiles().orEmpty().single { it.extension == "json" }
        val temp = File(directory, "${file.name}.tmp")
        temp.writeText("temporary")

        store.clear(providerId)

        assertFalse(file.exists())
        assertFalse(temp.exists())
        assertNull(store.read(providerId))
    }

    private fun session() = WorkBuddySession(
        accessToken = "access-token",
        refreshToken = "refresh-token",
        expiresAt = 1234567890,
        domain = "example.com",
        uid = "uid",
        nickname = "Tester",
        region = WorkBuddyRegion.CN
    )
}
