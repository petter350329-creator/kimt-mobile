package kr.re.kimt.mobile

// ================================================================
//  CtVideo — CT 조작 교육용 화면 녹화 보관 · 와이파이 자동 올리기 (2026-12-16)
//
//  · 녹화(폰 기본 카메라의 동영상 촬영) 또는 폰에 있는 영상 고르기 →
//    앱 전용 폴더(files/ct_videos)에 <id>.mp4 + <id>.json(정보) 로 보관
//  · WorkManager 가 '와이파이(데이터 요금 없는 망)'일 때만 PC 로 올린다.
//    4MB 조각씩 /api/m/ctvideo/chunk, 끊기면 PC 가 받은 데부터 이어서.
//    다 올라가면 폰의 영상 파일은 지운다(용량) — 정보(.json)만 목록용으로 남김.
//  · 테두리 찾기·각도 보정은 PC(mod_ctvideo)가 한다 (구글 문서 스캐너는 사진 전용)
// ================================================================

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit

object CtVideo {
    private const val CHUNK = 4 * 1024 * 1024
    private val lock = Any()

    fun dir(ctx: Context): File = File(ctx.filesDir, "ct_videos").apply { mkdirs() }

    /** 새 녹화용 빈 파일 (id, 파일) */
    fun newFile(ctx: Context): Pair<String, File> {
        val id = UUID.randomUUID().toString().replace("-", "").substring(0, 20)
        return id to File(dir(ctx), "$id.mp4")
    }

    /** 녹화·복사가 끝난 파일을 보내기 목록에 올리고 올리기 예약 */
    fun add(ctx: Context, id: String, file: File, note: String) {
        val m = JSONObject()
            .put("id", id).put("file", file.name).put("note", note.take(40))
            .put("size", file.length()).put("sent", 0L).put("state", "wait")
            .put("created", SimpleDateFormat("MM/dd HH:mm", Locale.KOREA).format(Date()))
        write(ctx, m)
        kick(ctx)
    }

    fun kick(ctx: Context) {
        val req = OneTimeWorkRequestBuilder<CtUploadWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(ctx).enqueueUniqueWork("ctvideo", ExistingWorkPolicy.APPEND_OR_REPLACE, req)
    }

    private fun metaFile(ctx: Context, id: String) = File(dir(ctx), "$id.json")

    fun write(ctx: Context, m: JSONObject) = synchronized(lock) {
        val f = metaFile(ctx, m.getString("id"))
        val tmp = File(f.path + ".tmp")
        tmp.writeText(m.toString(), Charsets.UTF_8)
        tmp.renameTo(f)
    }

    fun all(ctx: Context): List<JSONObject> = synchronized(lock) {
        (dir(ctx).listFiles { f -> f.name.endsWith(".json") } ?: emptyArray())
            .mapNotNull { try { JSONObject(it.readText(Charsets.UTF_8)) } catch (e: Exception) { null } }
            .sortedByDescending { it.optString("created") + it.optString("id") }
    }

    /** 화면(app.js)에 보여줄 목록 — 최근 20개 */
    fun queueJson(ctx: Context): String {
        val a = JSONArray()
        all(ctx).take(20).forEach { a.put(it) }
        return a.toString()
    }

    fun pending(ctx: Context): List<JSONObject> = all(ctx).filter { it.optString("state") != "done" }.reversed()

    /** 한 편 올리기. true = 다 올라감, false = 나중에 다시 (망 끊김·중단) */
    fun upload(ctx: Context, m: JSONObject, server: String, token: String, stopped: () -> Boolean): Boolean {
        val id = m.getString("id")
        val f = File(dir(ctx), m.getString("file"))
        if (!f.exists() || f.length() == 0L) {
            m.put("state", "fail").put("msg", "폰에 영상 파일이 없어요")
            write(ctx, m); return true
        }
        val size = f.length()
        val begin = postJson("$server/api/m/ctvideo/begin", token, JSONObject()
            .put("id", id).put("size", size).put("name", f.name).put("note", m.optString("note"))
            .put("recorded", m.optString("created")))
        if (!begin.optBoolean("ok")) {
            m.put("msg", begin.optString("message", "PC 가 받지 않아요")); write(ctx, m); return false
        }
        var have = begin.optLong("have", 0)
        m.put("state", "up").put("sent", have).put("msg", ""); write(ctx, m)
        if (!begin.optBoolean("done")) {
            val buf = ByteArray(CHUNK)
            var miss = 0
            RandomAccessFile(f, "r").use { raf ->
                while (have < size) {
                    if (stopped()) { m.put("state", "wait"); write(ctx, m); return false }
                    raf.seek(have)
                    val n = raf.read(buf, 0, minOf(CHUNK.toLong(), size - have).toInt())
                    if (n <= 0) break
                    val url = "$server/api/m/ctvideo/chunk?id=" + URLEncoder.encode(id, "UTF-8") + "&offset=$have"
                    val r = postBytes(url, token, buf, n)
                    if (r.optBoolean("ok")) {
                        have = r.optLong("have", have + n)
                    } else if (r.has("have") && ++miss < 5) {
                        have = r.optLong("have")      // PC 가 받은 데부터 다시
                    } else {
                        m.put("state", "wait").put("msg", r.optString("message", "끊겼어요")); write(ctx, m); return false
                    }
                    m.put("sent", have); write(ctx, m)
                }
            }
            val fin = postJson("$server/api/m/ctvideo/finish", token, JSONObject().put("id", id))
            if (!fin.optBoolean("ok")) {
                m.put("state", "wait").put("msg", fin.optString("message", "마무리 실패")); write(ctx, m); return false
            }
        }
        m.put("state", "done").put("sent", size).put("msg", ""); write(ctx, m)
        f.delete()
        return true
    }

    private fun open(url: String, token: String, type: String): HttpURLConnection {
        val c = URL(url).openConnection() as HttpURLConnection
        c.requestMethod = "POST"
        c.connectTimeout = 15000
        c.readTimeout = 120000
        c.doOutput = true
        c.setRequestProperty("Content-Type", type)
        c.setRequestProperty("X-KIMT-Token", token)
        return c
    }

    private fun read(c: HttpURLConnection): JSONObject {
        val s = if (c.responseCode in 200..299) c.inputStream else (c.errorStream ?: c.inputStream)
        val t = s.bufferedReader(Charsets.UTF_8).use { it.readText() }
        return try { JSONObject(t) } catch (e: Exception) { JSONObject().put("ok", false).put("message", "HTTP ${c.responseCode}") }
    }

    private fun postJson(url: String, token: String, body: JSONObject): JSONObject {
        val c = open(url, token, "application/json; charset=utf-8")
        try {
            c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            return read(c)
        } finally { c.disconnect() }
    }

    private fun postBytes(url: String, token: String, buf: ByteArray, n: Int): JSONObject {
        val c = open(url, token, "application/octet-stream")
        try {
            c.setFixedLengthStreamingMode(n)
            c.outputStream.use { it.write(buf, 0, n) }
            return read(c)
        } finally { c.disconnect() }
    }
}

/** 와이파이일 때 WorkManager 가 부른다. 와이파이가 끊기면 isStopped → 다음에 이어서 */
class CtUploadWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {
    override fun doWork(): Result {
        val prefs = applicationContext.getSharedPreferences("kimt", Context.MODE_PRIVATE)
        val server = prefs.getString("server", "") ?: ""
        val token = prefs.getString("token", "") ?: ""
        if (server.isEmpty() || token.isEmpty()) return Result.retry()
        var again = false
        for (m in CtVideo.pending(applicationContext)) {
            if (isStopped) return Result.retry()
            if (m.optString("state") == "fail") continue
            try {
                if (!CtVideo.upload(applicationContext, m, server, token) { isStopped }) again = true
            } catch (e: Exception) {
                m.put("state", "wait").put("msg", "PC 연결 안 됨: ${e.message}")
                CtVideo.write(applicationContext, m)
                again = true
            }
        }
        return if (again) Result.retry() else Result.success()
    }
}
