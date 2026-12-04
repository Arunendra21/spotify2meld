package app.spotify2meld

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import app.spotify2meld.core.MatchResult
import org.json.JSONArray

/** Remembers every match on the phone, so a stopped transfer resumes without searching again. */
class MatchCache(ctx: Context) : SQLiteOpenHelper(ctx, "matches.db", null, 1) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE matches (key TEXT PRIMARY KEY, options TEXT NOT NULL, updated INTEGER NOT NULL)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {}

    @Synchronized
    fun get(key: String): MatchResult? =
        readableDatabase.rawQuery("SELECT options FROM matches WHERE key=?", arrayOf(key)).use { c ->
            if (c.moveToFirst()) MatchResult.fromJson(JSONArray(c.getString(0))) else null
        }

    @Synchronized
    fun put(key: String, r: MatchResult) {
        writableDatabase.insertWithOnConflict("matches", null, ContentValues().apply {
            put("key", key); put("options", r.toJson().toString()); put("updated", System.currentTimeMillis())
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    @Synchronized
    fun clear() = writableDatabase.delete("matches", null, null)
}
