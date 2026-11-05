package com.fuji.xiaoji.location

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.location.Location
import java.io.File

data class PendingLocation(
    val id: Long,
    val capturedAtMillis: Long,
    val latitude: Double,
    val longitude: Double,
    val speedMps: Float?,
)

/** 待上传队列。请在工作线程使用；只有服务端确认后才删除对应记录。 */
class PendingLocationStore(context: Context) : SQLiteOpenHelper(
    context.applicationContext, File(context.noBackupFilesDir, "pending_locations.db").absolutePath, null, 1,
) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE samples (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                captured_at_ms INTEGER NOT NULL,
                latitude REAL NOT NULL,
                longitude REAL NOT NULL,
                speed_mps REAL
            )
        """.trimIndent())
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        error("未知的定位数据库升级路径：$oldVersion → $newVersion")
    }

    internal fun append(fix: Location) {
        val values = ContentValues().apply {
            put("captured_at_ms", fix.time)
            put("latitude", fix.latitude)
            put("longitude", fix.longitude)
            if (fix.hasSpeed() && fix.speed.isFinite() && fix.speed >= 0f) put("speed_mps", fix.speed)
        }
        writableDatabase.insertOrThrow("samples", null, values)
    }

    fun readPending(limit: Int = 100): List<PendingLocation> {
        require(limit in 1..500)
        return readableDatabase.rawQuery(
            "SELECT id, captured_at_ms, latitude, longitude, speed_mps FROM samples ORDER BY id LIMIT ?",
            arrayOf(limit.toString()),
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(PendingLocation(
                    cursor.getLong(0), cursor.getLong(1), cursor.getDouble(2), cursor.getDouble(3),
                    if (cursor.isNull(4)) null else cursor.getFloat(4),
                ))
            }
        }
    }

    fun acknowledge(ids: Collection<Long>) {
        if (ids.isEmpty()) return
        require(ids.size <= 500)
        val placeholders = ids.joinToString(",") { "?" }
        writableDatabase.delete("samples", "id IN ($placeholders)", ids.map { it.toString() }.toTypedArray())
    }
}
