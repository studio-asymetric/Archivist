package app.archivist

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.net.Uri
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow

enum class Status { PLANNED, ENCODING, REVIEW, REJECTED, PAUSED, SKIPPED, REPLACING, DONE, RESTORED, RESTORING }

data class Item(
    val id: Long = 0,
    val uri: Uri,
    val name: String,
    val size: Long,
    val modified: Long,
    val durationMs: Long,
    val width: Int,
    val height: Int,
    val fps: Float,
    val status: Status = Status.PLANNED,
    val output: String? = null,
    val outputSize: Long = 0,
    val note: String? = null,
    val backup: Uri? = null,
    val originalHash: String? = null,
    val newHash: String? = null,
    val replacedAt: Long = 0,
    /** Settings for this video only, see [Spec.encode]. Null follows the app's settings. */
    val spec: String? = null,
    /** "Compress now" rather than tonight. */
    val urgent: Boolean = false,
    /** Order in the queue. */
    val position: Long = 0,
    /** Predicted size in bytes, as "low-high". */
    val predicted: String? = null,
    /** When the app last finished trying to compress it. 0 if never, or before this was recorded. */
    val compressedAt: Long = 0,
)

/** One row per video the app has ever picked up. It is also the journal for safe replacement. */
class Store private constructor(private val app: Context) : SQLiteOpenHelper(app, "archivist.db", null, 3) {
    /** Bumped on every change so screens can reload. */
    val changes = MutableStateFlow(0)

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE items (id INTEGER PRIMARY KEY AUTOINCREMENT, uri TEXT UNIQUE NOT NULL,
            name TEXT, size INTEGER, modified INTEGER, duration INTEGER, width INTEGER, height INTEGER,
            fps REAL, status TEXT, output TEXT, output_size INTEGER, note TEXT, backup TEXT,
            original_hash TEXT, new_hash TEXT, replaced_at INTEGER)""",
        )
        onUpgrade(db, 1, 3)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            for (column in listOf("spec TEXT", "urgent INTEGER DEFAULT 0", "position INTEGER DEFAULT 0", "predicted TEXT")) {
                db.execSQL("ALTER TABLE items ADD COLUMN $column")
            }
        }
        if (oldVersion < 3) {
            db.execSQL("ALTER TABLE items ADD COLUMN compressed_at INTEGER DEFAULT 0")
            // The closest thing known about earlier ones: when they were replaced, or when the
            // smaller copy that still waits was written.
            db.execSQL("UPDATE items SET compressed_at = replaced_at WHERE replaced_at > 0")
            db.query("items", arrayOf("id", "output"), "output IS NOT NULL AND compressed_at = 0", null, null, null, null).use {
                while (it.moveToNext()) {
                    val written = File(it.getString(1)).lastModified()
                    if (written > 0) db.execSQL("UPDATE items SET compressed_at = $written WHERE id = ${it.getLong(0)}")
                }
            }
        }
    }

    /** Adds a video once. Videos already known (done, refused, skipped) are not added again. */
    fun addIfNew(item: Item) {
        writableDatabase.insertWithOnConflict("items", null, values(item), SQLiteDatabase.CONFLICT_IGNORE)
        changes.value++
    }

    fun byId(id: Long): Item? = readableDatabase.query("items", null, "id = ?", arrayOf("$id"), null, null, null)
        .use { if (it.moveToFirst()) read(it) else null }

    fun byUri(uri: Uri): Item? = readableDatabase.query("items", null, "uri = ?", arrayOf("$uri"), null, null, null)
        .use { if (it.moveToFirst()) read(it) else null }

    fun save(item: Item) {
        writableDatabase.update("items", values(item), "id = ?", arrayOf(item.id.toString()))
        changes.value++
        Notifications.tidy(app)
    }

    fun delete(item: Item) {
        writableDatabase.delete("items", "id = ?", arrayOf(item.id.toString()))
        changes.value++
        Notifications.tidy(app)
    }

    fun get(vararg status: Status): List<Item> {
        val marks = status.joinToString(",") { "?" }
        return readableDatabase.query(
            "items", null, "status IN ($marks)", status.map { it.name }.toTypedArray(), null, null, "position, id",
        ).use { c -> buildList { while (c.moveToNext()) add(read(c)) } }
    }

    private fun values(i: Item) = ContentValues().apply {
        put("uri", i.uri.toString()); put("name", i.name); put("size", i.size); put("modified", i.modified)
        put("duration", i.durationMs); put("width", i.width); put("height", i.height); put("fps", i.fps)
        put("status", i.status.name); put("output", i.output); put("output_size", i.outputSize)
        put("note", i.note); put("backup", i.backup?.toString()); put("original_hash", i.originalHash)
        put("new_hash", i.newHash); put("replaced_at", i.replacedAt); put("spec", i.spec)
        put("urgent", if (i.urgent) 1 else 0); put("position", i.position); put("predicted", i.predicted)
        put("compressed_at", i.compressedAt)
    }

    private fun read(c: Cursor): Item {
        fun s(n: String) = c.getString(c.getColumnIndexOrThrow(n))
        fun l(n: String) = c.getLong(c.getColumnIndexOrThrow(n))
        return Item(
            id = l("id"), uri = Uri.parse(s("uri")), name = s("name"), size = l("size"),
            modified = l("modified"), durationMs = l("duration"), width = l("width").toInt(),
            height = l("height").toInt(), fps = c.getFloat(c.getColumnIndexOrThrow("fps")),
            status = Status.valueOf(s("status")), output = s("output"), outputSize = l("output_size"),
            note = s("note"), backup = s("backup")?.let(Uri::parse), originalHash = s("original_hash"),
            newHash = s("new_hash"), replacedAt = l("replaced_at"), spec = s("spec"), urgent = l("urgent") == 1L,
            position = l("position"), predicted = s("predicted"), compressedAt = l("compressed_at"),
        )
    }

    companion object {
        @Volatile private var instance: Store? = null
        fun get(context: Context) = instance ?: synchronized(this) {
            instance ?: Store(context.applicationContext).also { instance = it }
        }
    }
}
