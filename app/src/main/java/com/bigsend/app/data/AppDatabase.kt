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
            instance ?: Room.databaseBuilder(context.applicationContext, AppDatabase::class.java, "bigsend.db")
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4)
                .build().also { instance = it }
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
