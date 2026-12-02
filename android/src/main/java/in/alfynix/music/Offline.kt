package `in`.alfynix.music

import android.net.Uri
import androidx.compose.runtime.*
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray

object Offline {
    var songs by mutableStateOf(emptyList<Song>())
        private set

    private val lock = Mutex()

    private fun file(id: String): File {
        require(id.matches(Regex("[A-Za-z0-9_-]{1,90}")))
        return File(Store.ctx.filesDir, "audio/$id.m4a")
    }

    fun init() {
        songs =
            JSONArray(Store.prefs.getString("downloads", "[]")).objects().map(Song::saved).filter {
                file(it.id).isFile
            }
    }

    fun local(s: Song): Song? {
        if (songs.none { it.id == s.id }) return null
        val f = file(s.id)
        return if (f.isFile)
            s.copy(
                urls =
                    mapOf(
                        Store.prefs.getInt("download-rate-${s.id}", 320) to
                            Uri.fromFile(f).toString()
                    )
            )
        else null
    }

    suspend fun change(s: Song, remove: Boolean) =
        lock.withLock {
            val out = file(s.id)
            if (remove) {
                out.delete()
                songs = songs.filterNot { it.id == s.id }
            } else if (local(s) == null) {
                val full = Catalog.resolve(s)
                val url =
                    full.stream(Store.prefs.getInt("quality", 320))
                        ?: error("No download available.")
                if (url.startsWith("file:")) {
                    withContext(Dispatchers.IO) {
                        out.parentFile?.mkdirs()
                        File(requireNotNull(Uri.parse(url).path)).copyTo(out, overwrite = true)
                    }
                } else {
                    require(url.startsWith("https://"))
                    withContext(Dispatchers.IO) {
                        out.parentFile?.mkdirs()
                        val temp = File.createTempFile("track-", ".part", out.parentFile)
                        val c = URL(url).openConnection() as HttpURLConnection
                        try {
                            c.connectTimeout = 10000
                            c.readTimeout = 30000
                            check(c.responseCode == 200)
                            val bytes =
                                c.inputStream.use { input ->
                                    temp.outputStream().use { input.copyTo(it) }
                                }
                            check(
                                bytes > 0 &&
                                    (c.contentLengthLong <= 0 || c.contentLengthLong == bytes)
                            )
                            ensureActive()
                            check(temp.renameTo(out))
                        } finally {
                            c.disconnect()
                            temp.delete()
                        }
                    }
                }
                Store.prefs
                    .edit()
                    .putInt(
                        "download-rate-${s.id}",
                        full.urls.entries.first { it.value == url }.key,
                    )
                    .apply()
                songs = listOf(full.copy(urls = emptyMap())) + songs.filterNot { it.id == s.id }
            }
            Store.prefs
                .edit()
                .putString("downloads", JSONArray(songs.map { it.json() }).toString())
                .apply()
        }
}
