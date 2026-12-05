package com.bigsend.app.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [TransferEntity::class, ChunkRow::class, PairingRow::class],
    version = 4,
    exportSchema = true
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun transfers(): TransferDao
    abstract fun chunkRows(): ChunkRowDao
    abstract fun pairingRows(): PairingRowDao
    /** The shared engine talks to chunk and pairing storage through plain interfaces; these wrap the Room DAOs. */
    fun chunks(): ChunkDao = RoomChunkDao(chunkRows())
    fun pairingCodes(): PairingCodeDao = RoomPairingDao(pairingRows())

    companion object {
        @Volatile private var instance: AppDatabase? = null
        fun get(context: Context): AppDatabase = instance ?: synchronized(this) {
            instance ?: open(context.applicationContext).also { instance = it }
        }

        private fun build(app: Context) = Room.databaseBuilder(app, AppDatabase::class.java, "bigsend.db")
            .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4)
            .fallbackToDestructiveMigration(true)
            .build()

        /** Opens the database now. If an older copy can't be upgraded (or is damaged) the transfer history is reset instead of the app crashing on start. */
        private fun open(app: Context): AppDatabase {
            val first = build(app)
            return try { first.openHelper.writableDatabase; first } catch (e: Exception) {
                runCatching { first.close() }
                app.deleteDatabase("bigsend.db"); build(app)
            }
        }

        /** Phase 5C: progress of the verifying / restoring phase. */
        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE transfers ADD COLUMN phasePct INTEGER NOT NULL DEFAULT -1")
            }
        }

        /** Phase 5: compression plan/result, link type, measured speed, JPEG XL payload description. */
        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE transfers ADD COLUMN estWireBytes INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE transfers ADD COLUMN compressionNote TEXT")
                db.execSQL("ALTER TABLE transfers ADD COLUMN linkType TEXT")
                db.execSQL("ALTER TABLE transfers ADD COLUMN speedMBps REAL NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE transfers ADD COLUMN payloadSize INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE transfers ADD COLUMN payloadSha256 TEXT")
            }
        }

        /** Phase 2: store the hash algorithm name next to every hash. */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE chunks ADD COLUMN hashAlgo TEXT NOT NULL DEFAULT 'SHA-256'")
                db.execSQL("ALTER TABLE transfers ADD COLUMN fileHashAlgo TEXT NOT NULL DEFAULT 'SHA-256'")
            }
        }
    }
}
