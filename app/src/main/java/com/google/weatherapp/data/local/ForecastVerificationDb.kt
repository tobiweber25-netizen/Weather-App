package com.google.weatherapp.data.local

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.google.weatherapp.data.repository.WeatherConsensus
import java.time.Instant
import java.util.Locale
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.round

data class ModelSkillStats(
    val modelId: String,
    val leadBucketHours: Int,
    val ewmaMaeC: Double,
    val ewmaBiasC: Double,
    val ewmaBrier: Double,
    val sampleCount: Int
)

data class AdaptiveModelAdjustments(
    val weightMultipliers: Map<String, Double> = emptyMap(),
    val tempBiasC: Map<String, Double> = emptyMap()
)

/**
 * Pure JVM-testable verification math for coarsened location tiles, EWMA error tracking,
 * Bayesian shrinkage toward priors, and normalized softmax consensus weighting.
 */
object VerificationMath {

    private val LEAD_BUCKETS = intArrayOf(6, 24, 48, 72)

    fun tileCenterFor(latitude: Double, longitude: Double): Pair<Double, Double> {
        val cLat = (round(latitude * 4.0) / 4.0).coerceIn(-89.75, 89.75)
        val cLon = (round(longitude * 4.0) / 4.0).coerceIn(-180.0, 180.0)
        return cLat to cLon
    }

    fun tileKeyFor(latitude: Double, longitude: Double): String {
        val (cLat, cLon) = tileCenterFor(latitude, longitude)
        return String.format(Locale.US, "%.2f,%.2f", cLat, cLon)
    }

    fun leadBucketFor(leadHours: Int): Int =
        LEAD_BUCKETS.minByOrNull { abs(it - leadHours) } ?: 24

    fun updateEwma(previous: Double, sample: Double, sampleCount: Int, alpha: Double = 0.15): Double {
        if (sampleCount <= 0) return sample
        return previous * (1.0 - alpha) + sample * alpha
    }

    /**
     * Signed temperature correction bias (`obs - forecast`) shrunk smoothly toward 0.0
     * with sample count and clamped strictly to `[-2.5, +2.5]` °C.
     */
    fun shrunkBiasC(ewmaBiasC: Double, sampleCount: Int, priorWeight: Double = 6.0): Double {
        if (sampleCount <= 0 || !ewmaBiasC.isFinite()) return 0.0
        val shrinkage = sampleCount.toDouble() / (sampleCount + priorWeight)
        return (ewmaBiasC * shrinkage).coerceIn(-2.5, 2.5)
    }

    /**
     * Converts per-model Bayesian-shrunk MAE into softmax multipliers centered around `1.0`
     * and clamped strictly to `[0.45, 1.85]` so one lucky sample never dominates.
     */
    fun computeAdaptiveMultipliers(
        statsByModel: Map<String, ModelSkillStats>,
        priorMaeC: Double = 1.8,
        priorWeight: Double = 6.0,
        temperature: Double = 0.8
    ): Map<String, Double> {
        if (statsByModel.isEmpty()) return emptyMap()
        val rawScores = LinkedHashMap<String, Double>(statsByModel.size)
        for ((modelId, st) in statsByModel) {
            if (st.sampleCount <= 0) continue
            val shrunkMae = (st.sampleCount * st.ewmaMaeC + priorWeight * priorMaeC) /
                (st.sampleCount + priorWeight)
            rawScores[modelId] = exp(-shrunkMae / temperature)
        }
        if (rawScores.isEmpty()) return emptyMap()
        val meanScore = rawScores.values.average().coerceAtLeast(1e-6)
        return rawScores.mapValues { (_, score) ->
            (score / meanScore).coerceIn(0.45, 1.85)
        }
    }
}

/**
 * 100% on-device forecast verification database (~150 KB cap, 45-day TTL, coarsened ~25 km tiles).
 * Logs consensus model predictions and grades them opportunistically when refreshes revisit the tile
 * or when unmetered charging METAR verification runs.
 */
class ForecastVerificationDb(context: Context) : SQLiteOpenHelper(
    context.applicationContext,
    DB_NAME,
    null,
    DB_VERSION
) {
    private val dbLock = Any()

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS forecast_snapshots (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                tile_key TEXT NOT NULL,
                tile_lat REAL NOT NULL,
                tile_lon REAL NOT NULL,
                model_id TEXT NOT NULL,
                lead_bucket_h INTEGER NOT NULL,
                issued_epoch_ms INTEGER NOT NULL,
                valid_epoch_ms INTEGER NOT NULL,
                pred_temp_c REAL NOT NULL,
                pred_pop REAL NOT NULL,
                graded INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS idx_snapshots_lookup ON forecast_snapshots (tile_key, valid_epoch_ms, graded)"
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS model_skill_stats (
                tile_key TEXT NOT NULL,
                model_id TEXT NOT NULL,
                lead_bucket_h INTEGER NOT NULL,
                ewma_mae_c REAL NOT NULL,
                ewma_bias_c REAL NOT NULL,
                ewma_brier REAL NOT NULL,
                sample_count INTEGER NOT NULL,
                updated_epoch_ms INTEGER NOT NULL,
                PRIMARY KEY (tile_key, model_id, lead_bucket_h)
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    internal fun logConsensusSnapshots(
        latitude: Double,
        longitude: Double,
        consensus: WeatherConsensus.MultiModelConsensusData?,
        nowEpochMs: Long = System.currentTimeMillis()
    ) {
        if (consensus == null || consensus.hourlyByTime.isEmpty()) return
        val (tileLat, tileLon) = VerificationMath.tileCenterFor(latitude, longitude)
        val tileKey = VerificationMath.tileKeyFor(latitude, longitude)
        val buckets = intArrayOf(6, 24, 48, 72)

        synchronized(dbLock) {
            try {
                val db = writableDatabase
                db.beginTransaction()
                try {
                    pruneLocked(db, nowEpochMs)
                    for ((isoTime, slot) in consensus.hourlyByTime) {
                        val validMs = parseHourIsoMs(isoTime) ?: continue
                        val leadHours = ((validMs - nowEpochMs) / 3_600_000.0).toInt()
                        val bucket = buckets.firstOrNull { abs(leadHours - it) <= 1 } ?: continue

                        for ((modelId, predTemp) in slot.tempsByModel) {
                            if (!predTemp.isFinite()) continue
                            val recentExists = db.rawQuery(
                                """
                                SELECT 1 FROM forecast_snapshots
                                WHERE tile_key = ? AND model_id = ? AND lead_bucket_h = ? AND issued_epoch_ms >= ?
                                LIMIT 1
                                """.trimIndent(),
                                arrayOf(tileKey, modelId, bucket.toString(), (nowEpochMs - MIN_LOG_SPACING_MS).toString())
                            ).use { c -> c.moveToFirst() }
                            if (recentExists) continue

                            val popProb = ((slot.popByModel[modelId] ?: 0).coerceIn(0, 100)) / 100.0
                            val cv = ContentValues().apply {
                                put("tile_key", tileKey)
                                put("tile_lat", tileLat)
                                put("tile_lon", tileLon)
                                put("model_id", modelId)
                                put("lead_bucket_h", bucket)
                                put("issued_epoch_ms", nowEpochMs)
                                put("valid_epoch_ms", validMs)
                                put("pred_temp_c", predTemp)
                                put("pred_pop", popProb)
                                put("graded", 0)
                            }
                            db.insert("forecast_snapshots", null, cv)
                        }
                    }
                    capSnapshotsLocked(db)
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
            } catch (_: Exception) {
                // Best-effort telemetry DB
            }
        }
    }

    fun gradeWithObservation(
        latitude: Double,
        longitude: Double,
        observedTempC: Double,
        observedRaining: Boolean,
        nowEpochMs: Long = System.currentTimeMillis()
    ): Int {
        if (!observedTempC.isFinite()) return 0
        val tileKey = VerificationMath.tileKeyFor(latitude, longitude)
        val minValid = nowEpochMs - GRADE_WINDOW_MS
        val maxValid = nowEpochMs + GRADE_WINDOW_MS
        val obsWet = if (observedRaining) 1.0 else 0.0
        var gradedCount = 0

        synchronized(dbLock) {
            try {
                val db = writableDatabase
                db.beginTransaction()
                try {
                    val dueRows = ArrayList<DueSnapshot>()
                    db.rawQuery(
                        """
                        SELECT id, model_id, lead_bucket_h, pred_temp_c, pred_pop
                        FROM forecast_snapshots
                        WHERE tile_key = ? AND graded = 0 AND valid_epoch_ms BETWEEN ? AND ?
                        LIMIT 64
                        """.trimIndent(),
                        arrayOf(tileKey, minValid.toString(), maxValid.toString())
                    ).use { c ->
                        while (c.moveToNext()) {
                            dueRows.add(
                                DueSnapshot(
                                    id = c.getLong(0),
                                    modelId = c.getString(1),
                                    leadBucket = c.getInt(2),
                                    predTemp = c.getDouble(3),
                                    predPop = c.getDouble(4)
                                )
                            )
                        }
                    }

                    for (row in dueRows) {
                        val signedErr = observedTempC - row.predTemp
                        val absErr = abs(signedErr)
                        val brierErr = (row.predPop - obsWet) * (row.predPop - obsWet)

                        val existing = readStatsLocked(db, tileKey, row.modelId, row.leadBucket)
                        val nextCount = (existing?.sampleCount ?: 0) + 1
                        val nextMae = VerificationMath.updateEwma(
                            existing?.ewmaMaeC ?: absErr,
                            absErr,
                            existing?.sampleCount ?: 0
                        )
                        val nextBias = VerificationMath.updateEwma(
                            existing?.ewmaBiasC ?: signedErr,
                            signedErr,
                            existing?.sampleCount ?: 0
                        )
                        val nextBrier = VerificationMath.updateEwma(
                            existing?.ewmaBrier ?: brierErr,
                            brierErr,
                            existing?.sampleCount ?: 0
                        )

                        val statCv = ContentValues().apply {
                            put("tile_key", tileKey)
                            put("model_id", row.modelId)
                            put("lead_bucket_h", row.leadBucket)
                            put("ewma_mae_c", nextMae)
                            put("ewma_bias_c", nextBias)
                            put("ewma_brier", nextBrier)
                            put("sample_count", nextCount)
                            put("updated_epoch_ms", nowEpochMs)
                        }
                        db.insertWithOnConflict("model_skill_stats", null, statCv, SQLiteDatabase.CONFLICT_REPLACE)

                        val upd = ContentValues().apply { put("graded", 1) }
                        db.update("forecast_snapshots", upd, "id = ?", arrayOf(row.id.toString()))
                        gradedCount++
                    }

                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
            } catch (_: Exception) {
                return 0
            }
        }
        return gradedCount
    }

    fun getAdaptiveAdjustments(
        latitude: Double,
        longitude: Double,
        leadHours: Int
    ): AdaptiveModelAdjustments {
        val tileKey = VerificationMath.tileKeyFor(latitude, longitude)
        val bucket = VerificationMath.leadBucketFor(leadHours)
        synchronized(dbLock) {
            return try {
                val db = readableDatabase
                val stats = LinkedHashMap<String, ModelSkillStats>()
                db.rawQuery(
                    """
                    SELECT model_id, ewma_mae_c, ewma_bias_c, ewma_brier, sample_count
                    FROM model_skill_stats
                    WHERE tile_key = ? AND lead_bucket_h = ?
                    """.trimIndent(),
                    arrayOf(tileKey, bucket.toString())
                ).use { c ->
                    while (c.moveToNext()) {
                        val modelId = c.getString(0)
                        stats[modelId] = ModelSkillStats(
                            modelId = modelId,
                            leadBucketHours = bucket,
                            ewmaMaeC = c.getDouble(1),
                            ewmaBiasC = c.getDouble(2),
                            ewmaBrier = c.getDouble(3),
                            sampleCount = c.getInt(4)
                        )
                    }
                }
                if (stats.isEmpty()) return AdaptiveModelAdjustments()
                val multipliers = VerificationMath.computeAdaptiveMultipliers(stats)
                val biases = stats.mapValues { (_, st) ->
                    VerificationMath.shrunkBiasC(st.ewmaBiasC, st.sampleCount)
                }
                AdaptiveModelAdjustments(weightMultipliers = multipliers, tempBiasC = biases)
            } catch (_: Exception) {
                AdaptiveModelAdjustments()
            }
        }
    }

    fun getPendingTilesForMetar(
        nowEpochMs: Long = System.currentTimeMillis(),
        limit: Int = 5
    ): List<Pair<Double, Double>> {
        val minValid = nowEpochMs - GRADE_WINDOW_MS
        val maxValid = nowEpochMs + GRADE_WINDOW_MS
        synchronized(dbLock) {
            return try {
                val db = readableDatabase
                val tiles = ArrayList<Pair<Double, Double>>(limit)
                db.rawQuery(
                    """
                    SELECT DISTINCT tile_lat, tile_lon
                    FROM forecast_snapshots
                    WHERE graded = 0 AND valid_epoch_ms BETWEEN ? AND ?
                    LIMIT ?
                    """.trimIndent(),
                    arrayOf(minValid.toString(), maxValid.toString(), limit.toString())
                ).use { c ->
                    while (c.moveToNext()) {
                        tiles.add(c.getDouble(0) to c.getDouble(1))
                    }
                }
                tiles
            } catch (_: Exception) {
                emptyList()
            }
        }
    }

    private fun readStatsLocked(
        db: SQLiteDatabase,
        tileKey: String,
        modelId: String,
        leadBucket: Int
    ): ModelSkillStats? {
        return db.rawQuery(
            """
            SELECT ewma_mae_c, ewma_bias_c, ewma_brier, sample_count
            FROM model_skill_stats
            WHERE tile_key = ? AND model_id = ? AND lead_bucket_h = ?
            """.trimIndent(),
            arrayOf(tileKey, modelId, leadBucket.toString())
        ).use { c ->
            if (!c.moveToFirst()) null
            else ModelSkillStats(
                modelId = modelId,
                leadBucketHours = leadBucket,
                ewmaMaeC = c.getDouble(0),
                ewmaBiasC = c.getDouble(1),
                ewmaBrier = c.getDouble(2),
                sampleCount = c.getInt(3)
            )
        }
    }

    private fun pruneLocked(db: SQLiteDatabase, nowEpochMs: Long) {
        val cutoff = (nowEpochMs - TTL_MS).toString()
        db.delete("forecast_snapshots", "issued_epoch_ms < ?", arrayOf(cutoff))
        db.delete("model_skill_stats", "updated_epoch_ms < ?", arrayOf(cutoff))
    }

    private fun capSnapshotsLocked(db: SQLiteDatabase) {
        db.execSQL(
            """
            DELETE FROM forecast_snapshots
            WHERE id NOT IN (
                SELECT id FROM forecast_snapshots ORDER BY id DESC LIMIT $MAX_SNAPSHOT_ROWS
            )
            """.trimIndent()
        )
    }

    private fun parseHourIsoMs(raw: String): Long? {
        return try {
            val normalized = when {
                raw.endsWith("Z") -> raw
                raw.length == 16 -> "${raw}:00Z"
                raw.length == 19 -> "${raw}Z"
                else -> "${raw}Z"
            }
            Instant.parse(normalized).toEpochMilli()
        } catch (_: Exception) {
            null
        }
    }

    private data class DueSnapshot(
        val id: Long,
        val modelId: String,
        val leadBucket: Int,
        val predTemp: Double,
        val predPop: Double
    )

    companion object {
        private const val DB_NAME = "almanac_verification.db"
        private const val DB_VERSION = 1
        private const val TTL_MS = 45L * 24L * 60L * 60L * 1000L
        private const val GRADE_WINDOW_MS = 90L * 60L * 1000L
        private const val MIN_LOG_SPACING_MS = 3L * 60L * 60L * 1000L
        private const val MAX_SNAPSHOT_ROWS = 1200
    }
}
