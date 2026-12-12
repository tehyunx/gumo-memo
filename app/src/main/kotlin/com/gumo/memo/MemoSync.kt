package com.gumo.memo

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.os.Build
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.UUID

/**
 * 기기 간 메모 동기화 — 서버 mono-sync-server 의 memo 모음(미국 서버, Caddy /mono/c/memo/).
 * 내용(제목·본문·종이·글자 크기·접힘·만든/고친 시각)·태그(이름·색)·사진(sha256 파일)을 맞춘다.
 * 바뀐 것 판정은 「마지막으로 맞춘 내용 지문(sync_hash)」과 비교 — 저장 경로(앱·HTTP·Provider)를 건드리지 않는다.
 */
object MemoSync {
    private const val TAG = "MemoSync"
    private val lock = Any()
    @Volatile private var running = false

    /** 백그라운드에서 한 번. 다른 기기에서 받아 바뀐 메모가 있으면 onApplied(개수)를 (작업 스레드에서) 부른다. */
    fun kick(ctx: Context, onApplied: ((Int) -> Unit)? = null) {
        if (running) return
        running = true
        val app = ctx.applicationContext
        Thread({
            var n = 0
            try { synchronized(lock) { n = syncOnce(app) } }
            catch (t: Throwable) { Log.w(TAG, "sync failed: $t") }
            finally { running = false }
            if (n > 0) onApplied?.invoke(n)
        }, "MemoSync").start()
    }

    private fun db(ctx: Context): SQLiteDatabase = DatabaseHelper(ctx).writableDatabase

    fun syncOnce(ctx: Context): Int {
        val prefs = ctx.getSharedPreferences("memo_sync", Context.MODE_PRIVATE)
        val db = db(ctx)
        // 1) 올릴 것: uuid 없는 메모엔 uuid 부여, 지문이 바뀐 메모, 지운 메모
        db.rawQuery("SELECT id FROM notes WHERE uuid IS NULL", null).use { c ->
            while (c.moveToNext()) db.execSQL("UPDATE notes SET uuid=? WHERE id=?", arrayOf(UUID.randomUUID().toString(), c.getLong(0)))
        }
        val changes = JSONArray()
        val blobs = HashMap<String, File>()
        db.rawQuery("SELECT id, uuid, sync_rev, sync_hash FROM notes", null).use { c ->
            while (c.moveToNext()) {
                val p = payload(ctx, db, c.getLong(0), blobs)
                if (hash(p) != c.getString(3)) {
                    changes.put(JSONObject(p.toString()).put("uuid", c.getString(1)).put("base_rev", c.getLong(2)))
                }
            }
        }
        val sentDeletes = ArrayList<String>()
        db.rawQuery("SELECT uuid, rev FROM sync_deleted", null).use { c ->
            while (c.moveToNext()) {
                sentDeletes.add(c.getString(0))
                changes.put(JSONObject().put("uuid", c.getString(0)).put("base_rev", c.getLong(1)).put("deleted", true))
            }
        }
        // 2) 사진 먼저: 서버에 없는 파일만 올린다
        val needed = HashSet<String>()
        for (i in 0 until changes.length()) changes.getJSONObject(i).optJSONArray("images")?.let { a ->
            for (j in 0 until a.length()) needed.add(a.getString(j))
        }
        if (needed.isNotEmpty()) {
            val miss = call("POST", "/blobs/missing", JSONObject().put("hashes", JSONArray(needed.toList())).toString().toByteArray())
            val m = JSONObject(String(miss)).getJSONArray("missing")
            for (j in 0 until m.length()) blobs[m.getString(j)]?.let { call("PUT", "/blob/${m.getString(j)}", it.readBytes()) }
        }
        // 3) 주고받기
        val req = JSONObject().put("device", Build.MODEL).put("since", prefs.getLong("since", 0)).put("changes", changes)
        val resp = JSONObject(String(call("POST", "/c/memo/sync", req.toString().toByteArray())))
        for (u in sentDeletes) db.delete("sync_deleted", "uuid=?", arrayOf(u))
        // 4) 받은 것 적용
        var applied = 0
        val got = resp.getJSONArray("changes")
        for (i in 0 until got.length()) {
            val g = got.getJSONObject(i)
            val u = g.getString("uuid")
            val id = db.rawQuery("SELECT id FROM notes WHERE uuid=?", arrayOf(u)).use { if (it.moveToFirst()) it.getLong(0) else -1L }
            if (g.optBoolean("deleted")) {
                if (id > 0) { db.delete("notes", "id=?", arrayOf(id.toString())); applied++ }
                continue
            }
            val before = if (id > 0) hash(payload(ctx, db, id, null)) else ""
            val p = JSONObject(g.toString()).apply { remove("uuid"); remove("rev"); remove("deleted") }
            if (hash(p) != before) {
                val nid = write(ctx, db, id, u, p)
                applied++
                db.execSQL("UPDATE notes SET sync_rev=?, sync_hash=? WHERE id=?", arrayOf(g.getLong("rev"), hash(payload(ctx, db, nid, null)), nid))
            } else {
                db.execSQL("UPDATE notes SET sync_rev=?, sync_hash=? WHERE id=?", arrayOf(g.getLong("rev"), before, id))
            }
        }
        prefs.edit().putLong("since", resp.getLong("seq")).putLong("last", System.currentTimeMillis())
            .putInt("conflicts", prefs.getInt("conflicts", 0) + resp.optInt("conflicts")).apply()
        return applied
    }

    /** 메모 하나의 동기화 내용. 키 순서 고정(지문 계산용). */
    private fun payload(ctx: Context, db: SQLiteDatabase, id: Long, blobs: HashMap<String, File>?): JSONObject {
        val o = JSONObject()
        db.rawQuery("SELECT title, content, paper_style, font_size, is_folded, created_at, updated_at FROM notes WHERE id=?", arrayOf(id.toString())).use { c ->
            if (!c.moveToFirst()) return o
            o.put("title", c.getString(0) ?: "").put("content", c.getString(1) ?: "").put("paper_style", c.getString(2) ?: "lined")
                .put("font_size", c.getInt(3)).put("is_folded", c.getInt(4)).put("created_at", c.getLong(5)).put("updated_at", c.getLong(6))
        }
        val tags = JSONArray()
        db.rawQuery("SELECT t.name, t.color FROM tags t JOIN note_tags nt ON t.id=nt.tag_id WHERE nt.note_id=? ORDER BY t.name", arrayOf(id.toString())).use { c ->
            while (c.moveToNext()) tags.put(JSONObject().put("name", c.getString(0)).put("color", c.getString(1) ?: "#888888"))
        }
        o.put("tags", tags)
        val imgs = JSONArray()
        db.rawQuery("SELECT id, file_path, sha FROM images WHERE note_id=? ORDER BY created_at, id", arrayOf(id.toString())).use { c ->
            while (c.moveToNext()) {
                val f = File(c.getString(1))
                if (!f.exists()) continue
                val sha = c.getString(2) ?: sha256(f).also { db.execSQL("UPDATE images SET sha=? WHERE id=?", arrayOf(it, c.getLong(0))) }
                imgs.put(sha)
                blobs?.put(sha, f)
            }
        }
        o.put("images", imgs)
        return norm(o)
    }

    /** 받은 내용을 메모에 쓴다(없으면 새로). 메모 id 반환. */
    private fun write(ctx: Context, db: SQLiteDatabase, id: Long, u: String, p: JSONObject): Long {
        val cv = ContentValues().apply {
            put("title", p.optString("title")); put("content", p.optString("content"))
            put("paper_style", p.optString("paper_style", "lined")); put("font_size", p.optInt("font_size", 16))
            put("is_folded", p.optInt("is_folded")); put("created_at", p.optLong("created_at", System.currentTimeMillis()))
            put("updated_at", p.optLong("updated_at", System.currentTimeMillis())); put("uuid", u)
        }
        val nid = if (id > 0) { db.update("notes", cv, "id=?", arrayOf(id.toString())); id } else db.insert("notes", null, cv)
        db.delete("note_tags", "note_id=?", arrayOf(nid.toString()))
        val tags = p.optJSONArray("tags") ?: JSONArray()
        for (i in 0 until tags.length()) {
            val t = tags.getJSONObject(i)
            val name = t.getString("name")
            db.insertWithOnConflict("tags", null, ContentValues().apply { put("name", name); put("color", t.optString("color", "#888888")) }, SQLiteDatabase.CONFLICT_IGNORE)
            val tid = db.rawQuery("SELECT id FROM tags WHERE name=?", arrayOf(name)).use { it.moveToFirst(); it.getLong(0) }
            db.insertWithOnConflict("note_tags", null, ContentValues().apply { put("note_id", nid); put("tag_id", tid) }, SQLiteDatabase.CONFLICT_IGNORE)
        }
        val imgs = p.optJSONArray("images") ?: JSONArray()
        val dir = File(ctx.filesDir, "images").apply { mkdirs() }
        val paths = (0 until imgs.length()).map { i ->
            val sha = imgs.getString(i)
            sha to (db.rawQuery("SELECT file_path FROM images WHERE sha=?", arrayOf(sha)).use { c ->
                var found: String? = null
                while (found == null && c.moveToNext()) if (File(c.getString(0)).exists()) found = c.getString(0)
                found
            } ?: File(dir, "s_$sha.jpg").let { f ->
                if (!f.exists()) {
                    val tmp = File(dir, "s_$sha.part")
                    tmp.writeBytes(call("GET", "/blob/$sha", null))
                    if (sha256(tmp) != sha) { tmp.delete(); throw IllegalStateException("사진 지문 불일치 $sha") }
                    tmp.renameTo(f)
                }
                f.absolutePath
            })
        }
        db.delete("images", "note_id=?", arrayOf(nid.toString()))
        paths.forEachIndexed { i, (sha, path) ->
            db.insert("images", null, ContentValues().apply {
                put("note_id", nid); put("file_path", path); put("created_at", p.optLong("created_at") + i); put("sha", sha)
            })
        }
        return nid
    }

    /** 키 순서·기본값을 고정한 형태(서버는 키를 이름순으로 돌려주므로 지문 전에 맞춘다). */
    private fun norm(p: JSONObject): JSONObject {
        val t = p.optJSONArray("tags") ?: JSONArray()
        val tags = (0 until t.length()).map { t.getJSONObject(it) }.sortedBy { it.optString("name") }
            .map { JSONObject().put("name", it.optString("name")).put("color", it.optString("color", "#888888")) }
        return JSONObject().put("title", p.optString("title")).put("content", p.optString("content"))
            .put("paper_style", p.optString("paper_style", "lined")).put("font_size", p.optInt("font_size", 16))
            .put("is_folded", p.optInt("is_folded")).put("created_at", p.optLong("created_at")).put("updated_at", p.optLong("updated_at"))
            .put("tags", JSONArray(tags)).put("images", p.optJSONArray("images") ?: JSONArray())
    }

    private fun hash(o: JSONObject): String =
        MessageDigest.getInstance("SHA-1").digest(norm(o).toString().toByteArray()).joinToString("") { "%02x".format(it) }

    private fun sha256(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { s -> val b = ByteArray(65536); while (true) { val r = s.read(b); if (r <= 0) break; md.update(b, 0, r) } }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun call(method: String, path: String, body: ByteArray?): ByteArray {
        val h = URL(BuildConfig.SYNC_URL + path).openConnection() as HttpURLConnection
        h.connectTimeout = 8000; h.readTimeout = 60000; h.requestMethod = method
        h.setRequestProperty("Authorization", "Bearer " + BuildConfig.SYNC_TOKEN)
        if (body != null) {
            h.doOutput = true
            h.setRequestProperty("Content-Type", if (path.startsWith("/blob/")) "application/octet-stream" else "application/json; charset=utf-8")
            h.outputStream.use { it.write(body) }
        }
        val code = h.responseCode
        if (code != 200) throw IllegalStateException("$method $path → $code")
        return h.inputStream.use { it.readBytes() }
    }
}
