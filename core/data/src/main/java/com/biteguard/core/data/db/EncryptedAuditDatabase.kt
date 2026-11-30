package com.biteguard.core.data.db

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import com.biteguard.core.data.BuildConfig
import com.biteguard.core.model.AuditVerdict
import com.biteguard.core.model.FlaggedIngredient
import com.biteguard.core.model.SafetyLevel
import com.biteguard.core.model.Severity
import com.biteguard.core.model.TelemetryEvent
import com.biteguard.core.model.UserFeedback
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import net.zetetic.database.sqlcipher.SQLiteDatabase
import java.io.File
import java.security.InvalidKeyException
import java.security.KeyStore
import java.security.SecureRandom
import java.security.UnrecoverableKeyException
import java.time.Instant
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * FR-05 & FR-06: On-device Encrypted Audit Log & Telemetry Database contract.
 */
interface AuditLogDataSource {
    val historyFlow: Flow<List<AuditVerdict>>
    val telemetryQueueFlow: Flow<List<TelemetryEvent>>

    suspend fun insertVerdict(verdict: AuditVerdict)
    suspend fun updateVerdictFeedback(verdictId: String, feedback: UserFeedback)
    suspend fun clearHistory()
    suspend fun deleteVerdicts(ids: List<String>)
    suspend fun enqueueTelemetry(event: TelemetryEvent)
    suspend fun markTelemetrySynced(ids: List<String>)
}

/**
 * Observable security lifecycle state of the encrypted audit database.
 */
sealed interface DatabaseSecurityState {
    data object Uninitialized : DatabaseSecurityState
    data object EncryptedReady : DatabaseSecurityState
    data class ResetAfterKeyLoss(val reason: String) : DatabaseSecurityState
    data class LockedError(val message: String) : DatabaseSecurityState
}

/**
 * Thrown when Android Keystore experiences a temporary failure (e.g., TEE busy, binder timeout).
 * Callers must NEVER overwrite the stored passphrase or delete the database on this error.
 */
class TransientKeystoreException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/**
 * Thrown when the hardware-backed master key is cryptographically lost or permanently invalidated
 * (e.g., `AEADBadTagException`, `KeyPermanentlyInvalidatedException`, or restored prefs without key).
 */
class PermanentKeystoreInvalidationException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/**
 * Fail-closed exception thrown when the encrypted database cannot be opened securely.
 */
class EncryptedDatabaseException(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

@Serializable
internal data class SerializableFlaggedIngredient(
    val name: String,
    val riskReason: String,
    val severity: String
)

/**
 * Internal seam for Keystore-backed passphrase management so transient vs. permanent Keystore
 * failures and passphrase zeroing can be verified deterministically in JVM unit tests.
 */
internal interface DatabaseKeyManager {
    fun getOrCreatePassphrase(): ByteArray
    fun rotatePassphrase(): ByteArray
}

internal class AndroidKeystoreDatabaseKeyManager(
    private val context: Context
) : DatabaseKeyManager {

    private val prefs by lazy {
        context.getSharedPreferences(KEYSTORE_PREFS_NAME, Context.MODE_PRIVATE)
    }

    override fun getOrCreatePassphrase(): ByteArray {
        val keyStore = loadAndroidKeyStore()
        val existingCiphertext = prefs.getString(KEY_ENC_PASSPHRASE, null)
        val existingIv = prefs.getString(KEY_ENC_IV, null)
        val hasStoredPassphrase = existingCiphertext != null && existingIv != null

        val aliasExists = try {
            keyStore.containsAlias(MASTER_KEY_ALIAS)
        } catch (t: Throwable) {
            throw TransientKeystoreException("Failed to query AndroidKeyStore alias", t)
        }

        if (hasStoredPassphrase && !aliasExists) {
            throw PermanentKeystoreInvalidationException(
                "Encrypted passphrase exists in SharedPreferences, but AndroidKeyStore master key is missing."
            )
        }

        val secretKey = if (aliasExists) {
            getMasterKey(keyStore)
        } else {
            generateMasterKey()
        }

        if (!hasStoredPassphrase) {
            return generateAndStoreNewPassphrase(secretKey)
        }

        return try {
            val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
            val ivBytes = Base64.decode(existingIv, Base64.NO_WRAP)
            cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(GCM_TAG_BITS, ivBytes))
            cipher.doFinal(Base64.decode(existingCiphertext, Base64.NO_WRAP))
        } catch (e: AEADBadTagException) {
            throw PermanentKeystoreInvalidationException("Stored DB passphrase failed GCM authentication tag check", e)
        } catch (e: KeyPermanentlyInvalidatedException) {
            throw PermanentKeystoreInvalidationException("AndroidKeyStore master key was permanently invalidated", e)
        } catch (e: InvalidKeyException) {
            throw PermanentKeystoreInvalidationException("AndroidKeyStore master key is no longer valid", e)
        } catch (e: IllegalArgumentException) {
            throw PermanentKeystoreInvalidationException("Stored DB passphrase encoding is corrupted", e)
        } catch (t: Throwable) {
            throw TransientKeystoreException("Transient AndroidKeyStore decryption failure", t)
        }
    }

    override fun rotatePassphrase(): ByteArray {
        val keyStore = loadAndroidKeyStore()
        runCatching {
            if (keyStore.containsAlias(MASTER_KEY_ALIAS)) {
                keyStore.deleteEntry(MASTER_KEY_ALIAS)
            }
        }
        val freshKey = generateMasterKey()
        return generateAndStoreNewPassphrase(freshKey)
    }

    private fun loadAndroidKeyStore(): KeyStore = try {
        KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
    } catch (t: Throwable) {
        throw TransientKeystoreException("Unable to load AndroidKeyStore", t)
    }

    private fun getMasterKey(keyStore: KeyStore): SecretKey = try {
        (keyStore.getKey(MASTER_KEY_ALIAS, null) as? SecretKey)
            ?: throw PermanentKeystoreInvalidationException("AndroidKeyStore entry is null or not a SecretKey")
    } catch (e: UnrecoverableKeyException) {
        throw PermanentKeystoreInvalidationException("AndroidKeyStore master key is unrecoverable", e)
    } catch (e: PermanentKeystoreInvalidationException) {
        throw e
    } catch (t: Throwable) {
        throw TransientKeystoreException("Transient failure retrieving AndroidKeyStore master key", t)
    }

    private fun generateMasterKey(): SecretKey = try {
        val keyGenerator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES,
            ANDROID_KEYSTORE
        )
        keyGenerator.init(
            KeyGenParameterSpec.Builder(
                MASTER_KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        keyGenerator.generateKey()
    } catch (t: Throwable) {
        throw TransientKeystoreException("Failed to generate AndroidKeyStore master key", t)
    }

    private fun generateAndStoreNewPassphrase(secretKey: SecretKey): ByteArray {
        val rawPassphrase = ByteArray(32).also { SecureRandom().nextBytes(it) }
        try {
            val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, secretKey)
            val encrypted = cipher.doFinal(rawPassphrase)
            val saved = prefs.edit()
                .putString(KEY_ENC_PASSPHRASE, Base64.encodeToString(encrypted, Base64.NO_WRAP))
                .putString(KEY_ENC_IV, Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
                .commit()
            if (!saved) {
                rawPassphrase.fill(0)
                throw TransientKeystoreException("Failed to persist encrypted database passphrase")
            }
            return rawPassphrase
        } catch (e: TransientKeystoreException) {
            throw e
        } catch (t: Throwable) {
            rawPassphrase.fill(0)
            throw TransientKeystoreException("Failed to wrap database passphrase with AndroidKeyStore", t)
        }
    }

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val KEYSTORE_PREFS_NAME = "biteguard_keystore_prefs"
        const val MASTER_KEY_ALIAS = "biteguard_db_master_key"
        const val KEY_ENC_PASSPHRASE = "enc_db_passphrase"
        const val KEY_ENC_IV = "enc_db_iv"
        const val AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding"
        const val GCM_TAG_BITS = 128
    }
}

internal interface EncryptedDbHandle {
    fun execSQL(sql: String)
    fun insertReplace(table: String, values: ContentValues)
    fun update(table: String, values: ContentValues, whereClause: String, whereArgs: Array<String>)
    fun delete(table: String, whereClause: String?, whereArgs: Array<String>?)
    fun rawQuery(sql: String): Cursor?
    fun beginTransaction()
    fun setTransactionSuccessful()
    fun endTransaction()
}

private class SqlCipherDbHandle(
    private val db: SQLiteDatabase
) : EncryptedDbHandle {
    override fun execSQL(sql: String) = db.execSQL(sql)
    override fun insertReplace(table: String, values: ContentValues) {
        db.insertWithOnConflict(table, null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }
    override fun update(table: String, values: ContentValues, whereClause: String, whereArgs: Array<String>) {
        db.update(table, values, whereClause, whereArgs)
    }
    override fun delete(table: String, whereClause: String?, whereArgs: Array<String>?) {
        db.delete(table, whereClause, whereArgs)
    }
    override fun rawQuery(sql: String): Cursor? = db.rawQuery(sql, null)
    override fun beginTransaction() = db.beginTransaction()
    override fun setTransactionSuccessful() = db.setTransactionSuccessful()
    override fun endTransaction() = db.endTransaction()
}

internal interface SqlCipherDriver {
    fun loadNativeLibrary()
    fun openOrCreate(dbFile: File, passphrase: ByteArray): EncryptedDbHandle
}

internal object DefaultSqlCipherDriver : SqlCipherDriver {
    override fun loadNativeLibrary() {
        System.loadLibrary("sqlcipher")
    }

    override fun openOrCreate(dbFile: File, passphrase: ByteArray): EncryptedDbHandle {
        val db = SQLiteDatabase.openOrCreateDatabase(
            dbFile.absolutePath,
            passphrase,
            null,
            null
        )
        return SqlCipherDbHandle(db)
    }
}

/**
 * FR-05 & FR-06: Fail-Closed On-Device Encrypted Audit Log & Telemetry Database.
 *
 * Security guarantees:
 * 1. Uses SQLCipher 256-bit AES exclusively — never silently downgrades to plaintext SQLite.
 * 2. Distinguishes transient Keystore failures (retries without touching keys/DB) from
 *    permanent key loss (intentionally deletes unreadable DB + rotates key into a fresh encrypted DB).
 * 3. Wipes raw passphrase `ByteArray`s from RAM immediately (`passphrase.fill(0)`) after opening SQLCipher.
 * 4. Serializes DB initialization and mutations with a coroutine [Mutex] and atomic SQL transactions.
 */
class EncryptedAuditDatabase internal constructor(
    private val dbFileProvider: () -> File,
    private val keyManager: DatabaseKeyManager,
    private val sqlCipherDriver: SqlCipherDriver = DefaultSqlCipherDriver,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val transientRetryDelaysMs: List<Long> = listOf(150L, 300L)
) : AuditLogDataSource {

    constructor(
        context: Context,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO
    ) : this(
        dbFileProvider = { context.getDatabasePath(ENCRYPTED_DB_NAME) },
        keyManager = AndroidKeystoreDatabaseKeyManager(context),
        sqlCipherDriver = DefaultSqlCipherDriver,
        ioDispatcher = ioDispatcher
    )

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val dbMutex = Mutex()
    private var cipherDb: EncryptedDbHandle? = null

    private val _securityState = MutableStateFlow<DatabaseSecurityState>(DatabaseSecurityState.Uninitialized)
    val securityStateFlow: StateFlow<DatabaseSecurityState> = _securityState.asStateFlow()

    private val _historyState = MutableStateFlow<List<AuditVerdict>>(emptyList())
    override val historyFlow: Flow<List<AuditVerdict>> = _historyState
        .onStart { ensureInitialized() }

    private val _telemetryState = MutableStateFlow<List<TelemetryEvent>>(emptyList())
    override val telemetryQueueFlow: Flow<List<TelemetryEvent>> = _telemetryState
        .onStart { ensureInitialized() }

    internal suspend fun ensureInitialized(): EncryptedDbHandle = withContext(ioDispatcher) {
        cipherDb?.let { return@withContext it }

        dbMutex.withLock {
            cipherDb?.let { return@withLock it }

            // Fail loudly if native libsqlcipher.so cannot be loaded — never downgrade to plaintext.
            try {
                sqlCipherDriver.loadNativeLibrary()
            } catch (e: UnsatisfiedLinkError) {
                val msg = "SQLCipher native library failed to load; refusing plaintext fallback."
                logError(msg, e)
                _securityState.value = DatabaseSecurityState.LockedError(msg)
                throw EncryptedDatabaseException(msg, e)
            }

            val dbFile = dbFileProvider()
            dbFile.parentFile?.mkdirs()

            val db = openEncryptedWithSafeRecovery(dbFile)
            db.execSQL(CREATE_AUDIT_TABLE_SQL)
            db.execSQL(CREATE_TELEMETRY_TABLE_SQL)
            cipherDb = db

            if (_securityState.value !is DatabaseSecurityState.ResetAfterKeyLoss) {
                _securityState.value = DatabaseSecurityState.EncryptedReady
            }
            refreshHistoryCacheLocked(db)
            refreshTelemetryCacheLocked(db)
            db
        }
    }

    private suspend fun openEncryptedWithSafeRecovery(dbFile: File): EncryptedDbHandle {
        val totalAttempts = transientRetryDelaysMs.size + 1
        var lastTransient: TransientKeystoreException? = null

        for (attempt in 0 until totalAttempts) {
            try {
                val passphrase = keyManager.getOrCreatePassphrase()
                return openAndWipePassphrase(dbFile, passphrase)
            } catch (transient: TransientKeystoreException) {
                lastTransient = transient
                logWarn("Transient Keystore error on attempt ${attempt + 1}/$totalAttempts: ${transient.message}")
                if (attempt < transientRetryDelaysMs.size) {
                    delay(transientRetryDelaysMs[attempt])
                }
            } catch (permanent: PermanentKeystoreInvalidationException) {
                logError("Permanent Keystore invalidation detected; resetting unreadable encrypted DB.", permanent)
                return recoverFromPermanentKeyLoss(dbFile, permanent.message ?: "Master key invalidated")
            } catch (t: Throwable) {
                // Do not delete user data or downgrade on unexpected errors; fail closed.
                val msg = "Unable to open encrypted SQLCipher database: ${t.message}"
                logError(msg, t)
                _securityState.value = DatabaseSecurityState.LockedError(msg)
                throw EncryptedDatabaseException(msg, t)
            }
        }

        val msg = "Encrypted database temporarily locked after $totalAttempts Keystore attempts."
        logError(msg, lastTransient)
        _securityState.value = DatabaseSecurityState.LockedError(msg)
        throw EncryptedDatabaseException(msg, lastTransient)
    }

    private fun recoverFromPermanentKeyLoss(dbFile: File, reason: String): EncryptedDbHandle {
        deleteDatabaseAndSidecars(dbFile)
        val freshPassphrase = try {
            keyManager.rotatePassphrase()
        } catch (t: Throwable) {
            val msg = "Failed to rotate encryption key after permanent key loss."
            logError(msg, t)
            _securityState.value = DatabaseSecurityState.LockedError(msg)
            throw EncryptedDatabaseException(msg, t)
        }

        val db = try {
            openAndWipePassphrase(dbFile, freshPassphrase)
        } catch (t: Throwable) {
            val msg = "Failed to open fresh encrypted SQLCipher database after key rotation."
            logError(msg, t)
            _securityState.value = DatabaseSecurityState.LockedError(msg)
            throw EncryptedDatabaseException(msg, t)
        }

        _securityState.value = DatabaseSecurityState.ResetAfterKeyLoss(reason)
        return db
    }

    private fun openAndWipePassphrase(dbFile: File, passphrase: ByteArray): EncryptedDbHandle {
        return try {
            sqlCipherDriver.openOrCreate(dbFile, passphrase)
        } finally {
            passphrase.fill(0)
        }
    }

    private fun deleteDatabaseAndSidecars(dbFile: File) {
        val files = listOf(
            dbFile,
            File("${dbFile.path}-journal"),
            File("${dbFile.path}-wal"),
            File("${dbFile.path}-shm")
        )
        files.forEach { file ->
            if (file.exists()) {
                file.delete()
            }
        }
    }

    override suspend fun insertVerdict(verdict: AuditVerdict) = withContext(ioDispatcher) {
        val db = ensureInitialized()
        dbMutex.withLock {
            val flagsJson = json.encodeToString(
                verdict.flaggedIngredients.map {
                    SerializableFlaggedIngredient(it.name, it.riskReason, it.severity.name)
                }
            )
            val values = ContentValues().apply {
                put("id", verdict.id)
                put("safety_level", verdict.safetyLevel.name)
                put("summary", verdict.summary)
                put("flagged_json", flagsJson)
                put("raw_text", verdict.rawExtractedText)
                put("timestamp_ms", verdict.timestamp.toEpochMilli())
                put("is_offline", if (verdict.isOfflineFallback) 1 else 0)
                put("product_name", verdict.productName)
                put("thumbnail_blob", verdict.snapshotThumbnailBytes)
                put("ttft_ms", verdict.ttftMs)
                put("total_duration_ms", verdict.totalStreamDurationMs)
                put("user_feedback", verdict.userFeedback?.name)
            }

            db.insertReplace("audit_verdicts", values)
            refreshHistoryCacheLocked(db)
        }
    }

    override suspend fun updateVerdictFeedback(verdictId: String, feedback: UserFeedback) =
        withContext(ioDispatcher) {
            val db = ensureInitialized()
            dbMutex.withLock {
                val values = ContentValues().apply {
                    put("user_feedback", feedback.name)
                }
                db.update("audit_verdicts", values, "id = ?", arrayOf(verdictId))
                refreshHistoryCacheLocked(db)
            }
        }

    override suspend fun clearHistory() = withContext(ioDispatcher) {
        val db = ensureInitialized()
        dbMutex.withLock {
            db.delete("audit_verdicts", null, null)
            refreshHistoryCacheLocked(db)
        }
    }

    override suspend fun deleteVerdicts(ids: List<String>) = withContext(ioDispatcher) {
        if (ids.isEmpty()) return@withContext
        val db = ensureInitialized()
        dbMutex.withLock {
            db.beginTransaction()
            try {
                ids.chunked(SQLITE_MAX_BIND_ARGS).forEach { batch ->
                    val inClause = batch.joinToString(",") { "?" }
                    db.delete("audit_verdicts", "id IN ($inClause)", batch.toTypedArray())
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            refreshHistoryCacheLocked(db)
        }
    }

    override suspend fun enqueueTelemetry(event: TelemetryEvent) = withContext(ioDispatcher) {
        val db = ensureInitialized()
        dbMutex.withLock {
            val values = ContentValues().apply {
                put("id", event.id)
                put("prompt_execution_id", event.promptExecutionId)
                put("ttft_ms", event.ttftMs)
                put("total_duration_ms", event.totalStreamDurationMs)
                put("rating", event.rating.name)
                put("is_offline", if (event.isOfflineFallback) 1 else 0)
                put("timestamp_ms", event.timestamp.toEpochMilli())
                put("synced", if (event.synced) 1 else 0)
            }
            db.insertReplace("telemetry_events", values)
            refreshTelemetryCacheLocked(db)
        }
    }

    override suspend fun markTelemetrySynced(ids: List<String>) = withContext(ioDispatcher) {
        if (ids.isEmpty()) return@withContext
        val db = ensureInitialized()
        dbMutex.withLock {
            val values = ContentValues().apply { put("synced", 1) }
            db.beginTransaction()
            try {
                ids.chunked(SQLITE_MAX_BIND_ARGS).forEach { batch ->
                    val inClause = batch.joinToString(",") { "?" }
                    db.update("telemetry_events", values, "id IN ($inClause)", batch.toTypedArray())
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            refreshTelemetryCacheLocked(db)
        }
    }

    private fun refreshHistoryCacheLocked(db: EncryptedDbHandle) {
        val loadedVerdicts = mutableListOf<AuditVerdict>()
        val cursor = db.rawQuery("SELECT * FROM audit_verdicts ORDER BY timestamp_ms DESC")

        cursor?.use { c ->
            val idIdx = c.getColumnIndexOrThrow("id")
            val safetyIdx = c.getColumnIndexOrThrow("safety_level")
            val summaryIdx = c.getColumnIndexOrThrow("summary")
            val flagsIdx = c.getColumnIndexOrThrow("flagged_json")
            val rawIdx = c.getColumnIndexOrThrow("raw_text")
            val tsIdx = c.getColumnIndexOrThrow("timestamp_ms")
            val offlineIdx = c.getColumnIndexOrThrow("is_offline")
            val prodIdx = c.getColumnIndexOrThrow("product_name")
            val thumbIdx = c.getColumnIndexOrThrow("thumbnail_blob")
            val ttftIdx = c.getColumnIndexOrThrow("ttft_ms")
            val durIdx = c.getColumnIndexOrThrow("total_duration_ms")
            val fbIdx = c.getColumnIndexOrThrow("user_feedback")

            while (c.moveToNext()) {
                val flagsJsonStr = c.getString(flagsIdx) ?: "[]"
                val parsedFlags = runCatching {
                    json.decodeFromString<List<SerializableFlaggedIngredient>>(flagsJsonStr).map {
                        FlaggedIngredient(
                            name = it.name,
                            riskReason = it.riskReason,
                            severity = runCatching { Severity.valueOf(it.severity) }.getOrDefault(Severity.MEDIUM)
                        )
                    }
                }.getOrDefault(emptyList())

                val feedbackName = if (c.isNull(fbIdx)) null else c.getString(fbIdx)
                val feedback = feedbackName?.let { name ->
                    runCatching { UserFeedback.valueOf(name) }.getOrNull()
                }

                loadedVerdicts.add(
                    AuditVerdict(
                        id = c.getString(idIdx),
                        safetyLevel = runCatching { SafetyLevel.valueOf(c.getString(safetyIdx)) }
                            .getOrDefault(SafetyLevel.CAUTION),
                        summary = c.getString(summaryIdx) ?: "",
                        flaggedIngredients = parsedFlags,
                        rawExtractedText = c.getString(rawIdx) ?: "",
                        timestamp = Instant.ofEpochMilli(c.getLong(tsIdx)),
                        isOfflineFallback = c.getInt(offlineIdx) == 1,
                        productName = c.getString(prodIdx) ?: "Scanned Label",
                        snapshotThumbnailBytes = if (c.isNull(thumbIdx)) null else c.getBlob(thumbIdx),
                        ttftMs = c.getLong(ttftIdx),
                        totalStreamDurationMs = c.getLong(durIdx),
                        userFeedback = feedback
                    )
                )
            }
        }
        _historyState.value = loadedVerdicts
    }

    private fun refreshTelemetryCacheLocked(db: EncryptedDbHandle) {
        val loadedTelemetry = mutableListOf<TelemetryEvent>()
        val tCursor = db.rawQuery("SELECT * FROM telemetry_events ORDER BY timestamp_ms DESC")
        tCursor?.use { c ->
            val idIdx = c.getColumnIndexOrThrow("id")
            val promptIdx = c.getColumnIndexOrThrow("prompt_execution_id")
            val ttftIdx = c.getColumnIndexOrThrow("ttft_ms")
            val durIdx = c.getColumnIndexOrThrow("total_duration_ms")
            val ratingIdx = c.getColumnIndexOrThrow("rating")
            val offIdx = c.getColumnIndexOrThrow("is_offline")
            val tsIdx = c.getColumnIndexOrThrow("timestamp_ms")
            val syncIdx = c.getColumnIndexOrThrow("synced")

            while (c.moveToNext()) {
                loadedTelemetry.add(
                    TelemetryEvent(
                        id = c.getString(idIdx),
                        promptExecutionId = c.getString(promptIdx),
                        ttftMs = c.getLong(ttftIdx),
                        totalStreamDurationMs = c.getLong(durIdx),
                        rating = runCatching { UserFeedback.valueOf(c.getString(ratingIdx)) }
                            .getOrDefault(UserFeedback.THUMBS_UP),
                        isOfflineFallback = c.getInt(offIdx) == 1,
                        timestamp = Instant.ofEpochMilli(c.getLong(tsIdx)),
                        synced = c.getInt(syncIdx) == 1
                    )
                )
            }
        }
        _telemetryState.value = loadedTelemetry
    }

    companion object {
        private const val TAG = "BiteGuardAI_EncryptedDB"
        private const val ENCRYPTED_DB_NAME = "biteguard_encrypted_audit.db"
        private const val SQLITE_MAX_BIND_ARGS = 500

        private fun logWarn(message: String) {
            if (BuildConfig.DEBUG) {
                runCatching { Log.w(TAG, message) }
            }
        }

        private fun logError(message: String, throwable: Throwable? = null) {
            runCatching {
                if (throwable != null) Log.e(TAG, message, throwable) else Log.e(TAG, message)
            }
        }

        private const val CREATE_AUDIT_TABLE_SQL = """
            CREATE TABLE IF NOT EXISTS audit_verdicts (
                id TEXT PRIMARY KEY NOT NULL,
                safety_level TEXT NOT NULL,
                summary TEXT NOT NULL,
                flagged_json TEXT NOT NULL,
                raw_text TEXT NOT NULL,
                timestamp_ms INTEGER NOT NULL,
                is_offline INTEGER NOT NULL DEFAULT 0,
                product_name TEXT NOT NULL,
                thumbnail_blob BLOB,
                ttft_ms INTEGER NOT NULL DEFAULT 0,
                total_duration_ms INTEGER NOT NULL DEFAULT 0,
                user_feedback TEXT
            );
        """

        private const val CREATE_TELEMETRY_TABLE_SQL = """
            CREATE TABLE IF NOT EXISTS telemetry_events (
                id TEXT PRIMARY KEY NOT NULL,
                prompt_execution_id TEXT NOT NULL,
                ttft_ms INTEGER NOT NULL,
                total_duration_ms INTEGER NOT NULL,
                rating TEXT NOT NULL,
                is_offline INTEGER NOT NULL DEFAULT 0,
                timestamp_ms INTEGER NOT NULL,
                synced INTEGER NOT NULL DEFAULT 0
            );
        """
    }
}

/**
 * In-memory AuditLogDataSource for deterministic unit testing (NFR-T6).
 */
class InMemoryAuditLogDataSource(
    initialVerdicts: List<AuditVerdict> = emptyList()
) : AuditLogDataSource {
    private val _history = MutableStateFlow(initialVerdicts)
    private val _telemetry = MutableStateFlow<List<TelemetryEvent>>(emptyList())

    override val historyFlow: Flow<List<AuditVerdict>> = _history.asStateFlow()
    override val telemetryQueueFlow: Flow<List<TelemetryEvent>> = _telemetry.asStateFlow()

    override suspend fun insertVerdict(verdict: AuditVerdict) {
        _history.value = listOf(verdict) + _history.value.filterNot { it.id == verdict.id }
    }

    override suspend fun updateVerdictFeedback(verdictId: String, feedback: UserFeedback) {
        _history.value = _history.value.map {
            if (it.id == verdictId) it.copy(userFeedback = feedback) else it
        }
    }

    override suspend fun clearHistory() {
        _history.value = emptyList()
    }

    override suspend fun deleteVerdicts(ids: List<String>) {
        val idSet = ids.toSet()
        _history.value = _history.value.filterNot { it.id in idSet }
    }

    override suspend fun enqueueTelemetry(event: TelemetryEvent) {
        _telemetry.value = listOf(event) + _telemetry.value
    }

    override suspend fun markTelemetrySynced(ids: List<String>) {
        _telemetry.value = _telemetry.value.map {
            if (it.id in ids) it.copy(synced = true) else it
        }
    }
}
