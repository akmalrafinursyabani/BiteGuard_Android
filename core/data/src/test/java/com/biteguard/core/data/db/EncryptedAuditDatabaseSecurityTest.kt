package com.biteguard.core.data.db

import android.content.ContentValues
import android.database.Cursor
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class EncryptedAuditDatabaseSecurityTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class NoOpDbHandle : EncryptedDbHandle {
        val executedSql = mutableListOf<String>()
        override fun execSQL(sql: String) { executedSql.add(sql) }
        override fun insertReplace(table: String, values: ContentValues) = Unit
        override fun update(table: String, values: ContentValues, whereClause: String, whereArgs: Array<String>) = Unit
        override fun delete(table: String, whereClause: String?, whereArgs: Array<String>?) = Unit
        override fun rawQuery(sql: String): Cursor? = null
        override fun beginTransaction() = Unit
        override fun setTransactionSuccessful() = Unit
        override fun endTransaction() = Unit
    }

    private class FakeSqlCipherDriver(
        private val failNativeLoad: Boolean = false
    ) : SqlCipherDriver {
        var openCount = 0
        var lastOpenedKeyCopy: ByteArray? = null
        val handle = NoOpDbHandle()

        override fun loadNativeLibrary() {
            if (failNativeLoad) throw UnsatisfiedLinkError("libsqlcipher.so missing")
        }

        override fun openOrCreate(dbFile: File, passphrase: ByteArray): EncryptedDbHandle {
            openCount++
            lastOpenedKeyCopy = passphrase.copyOf()
            dbFile.writeText("encrypted-placeholder")
            return handle
        }
    }

    @Test
    fun `normal open zeros raw passphrase bytes immediately after SQLCipher opens`() = runTest {
        val rawPassphrase = ByteArray(32) { (it + 1).toByte() }
        val expectedSnapshot = rawPassphrase.copyOf()
        val keyManager = object : DatabaseKeyManager {
            override fun getOrCreatePassphrase(): ByteArray = rawPassphrase
            override fun rotatePassphrase(): ByteArray = error("should not rotate")
        }
        val driver = FakeSqlCipherDriver()
        val dbFile = File(tempFolder.root, "biteguard_encrypted_audit.db")

        val db = EncryptedAuditDatabase(
            dbFileProvider = { dbFile },
            keyManager = keyManager,
            sqlCipherDriver = driver,
            ioDispatcher = UnconfinedTestDispatcher(testScheduler),
            transientRetryDelaysMs = listOf(0L, 0L)
        )

        db.ensureInitialized()

        assertEquals(DatabaseSecurityState.EncryptedReady, db.securityStateFlow.value)
        assertEquals(1, driver.openCount)
        assertTrue(expectedSnapshot.contentEquals(driver.lastOpenedKeyCopy))
        // Raw passphrase array must be wiped to all zeros in memory
        assertTrue(rawPassphrase.all { it == 0.toByte() })
    }

    @Test
    fun `transient Keystore error retries and recovers without rotating key or deleting DB`() = runTest {
        val dbFile = File(tempFolder.root, "biteguard_encrypted_audit.db").apply {
            writeText("existing-encrypted-db")
        }
        val rawPassphrase = ByteArray(32) { 0x42 }
        var attempts = 0
        var rotateCalled = false
        val keyManager = object : DatabaseKeyManager {
            override fun getOrCreatePassphrase(): ByteArray {
                attempts++
                if (attempts == 1) {
                    throw TransientKeystoreException("Keystore binder temporarily busy")
                }
                return rawPassphrase
            }

            override fun rotatePassphrase(): ByteArray {
                rotateCalled = true
                error("must not rotate on transient error")
            }
        }
        val driver = FakeSqlCipherDriver()

        val db = EncryptedAuditDatabase(
            dbFileProvider = { dbFile },
            keyManager = keyManager,
            sqlCipherDriver = driver,
            ioDispatcher = UnconfinedTestDispatcher(testScheduler),
            transientRetryDelaysMs = listOf(10L, 20L)
        )

        db.ensureInitialized()

        assertEquals(2, attempts)
        assertFalse(rotateCalled)
        assertEquals(DatabaseSecurityState.EncryptedReady, db.securityStateFlow.value)
        assertTrue(rawPassphrase.all { it == 0.toByte() })
    }

    @Test
    fun `persistent transient Keystore failure fails closed without deleting DB or rotating key`() = runTest {
        val dbFile = File(tempFolder.root, "biteguard_encrypted_audit.db").apply {
            writeText("precious-user-history")
        }
        var attempts = 0
        var rotateCalled = false
        val keyManager = object : DatabaseKeyManager {
            override fun getOrCreatePassphrase(): ByteArray {
                attempts++
                throw TransientKeystoreException("TEE unavailable")
            }

            override fun rotatePassphrase(): ByteArray {
                rotateCalled = true
                return ByteArray(32)
            }
        }
        val driver = FakeSqlCipherDriver()

        val db = EncryptedAuditDatabase(
            dbFileProvider = { dbFile },
            keyManager = keyManager,
            sqlCipherDriver = driver,
            ioDispatcher = UnconfinedTestDispatcher(testScheduler),
            transientRetryDelaysMs = listOf(5L, 5L)
        )

        try {
            db.ensureInitialized()
            fail("Expected EncryptedDatabaseException on exhausted transient retries")
        } catch (_: EncryptedDatabaseException) {
            // Expected fail-closed behavior
        }

        assertEquals(3, attempts)
        assertFalse(rotateCalled)
        assertEquals(0, driver.openCount)
        assertTrue(dbFile.exists())
        assertEquals("precious-user-history", dbFile.readText())
        assertTrue(db.securityStateFlow.value is DatabaseSecurityState.LockedError)
    }

    @Test
    fun `permanent Keystore invalidation deletes unreadable DB sidecars, rotates key, and opens fresh encrypted DB`() = runTest {
        val dbFile = File(tempFolder.root, "biteguard_encrypted_audit.db").apply { writeText("unreadable") }
        val walFile = File("${dbFile.path}-wal").apply { writeText("wal") }
        val shmFile = File("${dbFile.path}-shm").apply { writeText("shm") }
        val journalFile = File("${dbFile.path}-journal").apply { writeText("journal") }

        val rotatedPassphrase = ByteArray(32) { 0x7F }
        var rotateCalled = false
        val keyManager = object : DatabaseKeyManager {
            override fun getOrCreatePassphrase(): ByteArray {
                throw PermanentKeystoreInvalidationException("AEADBadTagException: key lost")
            }

            override fun rotatePassphrase(): ByteArray {
                rotateCalled = true
                return rotatedPassphrase
            }
        }
        val driver = FakeSqlCipherDriver()

        val db = EncryptedAuditDatabase(
            dbFileProvider = { dbFile },
            keyManager = keyManager,
            sqlCipherDriver = driver,
            ioDispatcher = UnconfinedTestDispatcher(testScheduler),
            transientRetryDelaysMs = listOf(0L)
        )

        db.ensureInitialized()

        assertTrue(rotateCalled)
        assertEquals(1, driver.openCount)
        assertFalse(walFile.exists())
        assertFalse(shmFile.exists())
        assertFalse(journalFile.exists())
        assertTrue(rotatedPassphrase.all { it == 0.toByte() })
        assertTrue(db.securityStateFlow.value is DatabaseSecurityState.ResetAfterKeyLoss)
    }

    @Test
    fun `missing SQLCipher native library fails closed and never falls back to plaintext`() = runTest {
        val dbFile = File(tempFolder.root, "biteguard_encrypted_audit.db")
        val keyManager = object : DatabaseKeyManager {
            override fun getOrCreatePassphrase(): ByteArray = error("should not be reached")
            override fun rotatePassphrase(): ByteArray = error("should not be reached")
        }
        val driver = FakeSqlCipherDriver(failNativeLoad = true)

        val db = EncryptedAuditDatabase(
            dbFileProvider = { dbFile },
            keyManager = keyManager,
            sqlCipherDriver = driver,
            ioDispatcher = UnconfinedTestDispatcher(testScheduler)
        )

        try {
            db.ensureInitialized()
            fail("Expected EncryptedDatabaseException when libsqlcipher.so fails to load")
        } catch (_: EncryptedDatabaseException) {
            // Expected fail-closed behavior
        }

        assertEquals(0, driver.openCount)
        assertFalse(File(tempFolder.root, "biteguard_local_audit.db").exists())
        assertTrue(db.securityStateFlow.value is DatabaseSecurityState.LockedError)
    }
}
