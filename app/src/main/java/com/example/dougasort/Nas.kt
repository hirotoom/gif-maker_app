package com.example.dougasort

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** One video waiting to be sent to the NAS. [size] is MediaStore's size when it was queued. */
data class QueuedUpload(
    val id: Long,
    val name: String,
    val size: Long,
    val dateAdded: Long,
    val tags: List<String>,
)

/**
 * Settings, the upload queue and the record of what has already arrived. Kept in files rather than
 * WorkManager input data, which is limited to 10KB and a selection can be thousands of videos.
 */
object NasStore {
    private const val PREFS = "nas"
    private const val QUEUE = "nas_queue.json"

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /**
     * Server address, e.g. https://pc-name.tailnet.ts.net. An address saved on the phone wins;
     * otherwise the one set at build time (nas.url in local.properties) is used.
     */
    fun server(ctx: Context): String =
        prefs(ctx).getString("server", "").orEmpty().ifEmpty { BuildConfig.NAS_URL }

    fun setServer(ctx: Context, value: String) {
        prefs(ctx).edit().putString("server", value.trim().trimEnd('/')).apply()
    }

    fun message(ctx: Context): String = prefs(ctx).getString("message", "") ?: ""

    fun setMessage(ctx: Context, value: String) {
        prefs(ctx).edit().putString("message", value).apply()
    }

    private fun key(id: Long, size: Long) = "$id:$size"

    @Synchronized
    fun markSent(ctx: Context, item: QueuedUpload) {
        val sent = prefs(ctx).getStringSet("sent", emptySet()).orEmpty() + key(item.id, item.size)
        prefs(ctx).edit().putStringSet("sent", sent).commit()
    }

    /** Videos in [videos] that the NAS has confirmed. A changed size means it is no longer the same. */
    fun sentAmong(ctx: Context, videos: List<VideoItem>): List<VideoItem> {
        val sent = prefs(ctx).getStringSet("sent", emptySet()).orEmpty()
        return videos.filter { key(it.id, it.size) in sent }
    }

    @Synchronized
    fun queue(ctx: Context): List<QueuedUpload> {
        val file = File(ctx.filesDir, QUEUE)
        if (!file.exists()) return emptyList()
        return runCatching {
            val array = JSONArray(file.readText())
            (0 until array.length()).map { i ->
                val o = array.getJSONObject(i)
                val tags = o.getJSONArray("tags")
                QueuedUpload(
                    id = o.getLong("id"),
                    name = o.getString("name"),
                    size = o.getLong("size"),
                    dateAdded = o.getLong("dateAdded"),
                    tags = (0 until tags.length()).map { tags.getString(it) },
                )
            }
        }.getOrDefault(emptyList())
    }

    @Synchronized
    private fun save(ctx: Context, items: List<QueuedUpload>) {
        val array = JSONArray()
        for (item in items) {
            array.put(
                JSONObject()
                    .put("id", item.id)
                    .put("name", item.name)
                    .put("size", item.size)
                    .put("dateAdded", item.dateAdded)
                    .put("tags", JSONArray(item.tags)),
            )
        }
        val temp = File(ctx.filesDir, "$QUEUE.tmp")
        temp.writeText(array.toString())
        temp.renameTo(File(ctx.filesDir, QUEUE))
    }

    @Synchronized
    fun enqueue(ctx: Context, items: List<QueuedUpload>) {
        val ids = items.mapTo(HashSet()) { it.id }
        save(ctx, queue(ctx).filterNot { it.id in ids } + items)
    }

    @Synchronized
    fun remove(ctx: Context, id: Long) = save(ctx, queue(ctx).filterNot { it.id == id })

    @Synchronized
    fun clearQueue(ctx: Context) = save(ctx, emptyList())
}

class NasException(val status: Int, message: String) : IOException(message)

/** The upload API of MyCloud: start → append (chunks) → finish. It can only add files. */
class NasClient(private val server: String) {

    fun start(item: QueuedUpload, size: Long, sha256: String): JSONObject {
        val body = JSONObject()
            .put("name", item.name)
            .put("size", size)
            .put("sha256", sha256)
            .put("modified", item.dateAdded)
            .put("tags", JSONArray(item.tags))
            .toString()
            .toByteArray()
        return call("POST", "/api/upload/start", body, body.size, mapOf("Content-Type" to "application/json"))
    }

    fun append(id: String, offset: Long, buffer: ByteArray, length: Int): Long =
        call("PUT", "/api/upload/$id", buffer, length, mapOf("X-Offset" to offset.toString()))
            .getLong("offset")

    fun finish(id: String): JSONObject = call("POST", "/api/upload/$id/finish", ByteArray(0), 0, emptyMap())

    private fun call(
        method: String,
        path: String,
        body: ByteArray,
        length: Int,
        headers: Map<String, String>,
    ): JSONObject {
        val connection = URL(server + path).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = method
            connection.connectTimeout = 20_000
            // finish re-reads the whole file on the PC to verify it, which takes a while for big videos.
            connection.readTimeout = 10 * 60_000
            connection.instanceFollowRedirects = false
            // Required by the server: a web page from another site cannot add this header.
            connection.setRequestProperty("X-MyCloud-App", "DougaSort")
            headers.forEach { (name, value) -> connection.setRequestProperty(name, value) }
            connection.doOutput = true
            connection.setFixedLengthStreamingMode(length)
            connection.outputStream.use { it.write(body, 0, length) }
            val status = connection.responseCode
            val stream = if (status < 400) connection.inputStream else connection.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (status != 200) {
                val reason = runCatching { JSONObject(text).getString("error") }.getOrNull()
                throw NasException(status, reason ?: "サーバーの応答: $status")
            }
            return JSONObject(text)
        } finally {
            connection.disconnect()
        }
    }
}
