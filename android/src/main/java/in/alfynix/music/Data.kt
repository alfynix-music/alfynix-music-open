package `in`.alfynix.music

import android.content.Context
import android.net.Uri
import android.util.Base64
import androidx.compose.runtime.*
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.*

private val PROJECT = BuildConfig.SUPABASE_URL.trimEnd('/')
private val KEY = BuildConfig.SUPABASE_PUBLISHABLE_KEY
val syncEnabled
    get() = PROJECT.isNotBlank() && KEY.isNotBlank()

fun JSONArray.objects() = (0 until length()).mapNotNull { optJSONObject(it) }

fun obj(vararg fields: Pair<String, Any?>) =
    JSONObject().apply { fields.forEach { put(it.first, it.second) } }

fun enc(s: String): String = Uri.encode(s)

private suspend fun http(
    url: String,
    method: String = "GET",
    body: Any? = null,
    headers: Map<String, String> = emptyMap(),
): String =
    withContext(Dispatchers.IO) {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.requestMethod = method
            c.connectTimeout = 10000
            c.readTimeout = 15000
            headers.forEach { (key, value) -> c.setRequestProperty(key, value) }
            if (body != null) {
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                c.outputStream.use { it.write(body.toString().toByteArray()) }
            }
            if (c.responseCode !in 200..299)
                throw IllegalStateException("Request failed (${c.responseCode}). Try again.")
            c.inputStream.bufferedReader().use { it.readText() }
        } finally {
            c.disconnect()
        }
    }

data class Song(
    val id: String,
    val name: String,
    val artist: String,
    val art: String,
    val urls: Map<Int, String> = emptyMap(),
    val artistId: String = "",
    val albumId: String = "",
    val album: String = "",
) {
    fun json() =
        obj(
            "id" to id,
            "name" to name,
            "artist" to artist,
            "art" to art,
            "artistId" to artistId,
            "albumId" to albumId,
            "album" to album,
        )

    fun stream(rate: Int) =
        urls.filterKeys { it <= rate }.maxByOrNull { it.key }?.value
            ?: urls.minByOrNull { it.key }?.value

    companion object {
        fun saved(o: JSONObject) =
            Song(
                o.getString("id"),
                o.optString("name"),
                o.optString("artist"),
                o.optString("art"),
                artistId = o.optString("artistId"),
                albumId = o.optString("albumId"),
                album = o.optString("album"),
            )
    }
}

data class CatalogCard(
    val kind: String,
    val id: String,
    val name: String,
    val art: String,
    val note: String,
) {
    fun json() = obj("kind" to kind, "id" to id, "name" to name, "art" to art, "note" to note)

    companion object {
        fun saved(o: JSONObject) =
            CatalogCard(
                o.getString("kind"),
                o.getString("id"),
                o.getString("name"),
                o.optString("art"),
                o.optString("note"),
            )
    }
}

object Catalog {
    private data class Entry(val song: Song, val tags: List<String>)

    private val loading = Mutex()
    private var entries: List<Entry>? = null

    private suspend fun all(): List<Entry> =
        loading.withLock {
            entries
                ?: withContext(Dispatchers.IO) {
                        val remote = BuildConfig.CATALOG_URL
                        val manifest =
                            if (remote.isBlank())
                                Store.ctx.assets.open("catalog.json").bufferedReader().use {
                                    it.readText()
                                }
                            else {
                                require(remote.startsWith("https://")) {
                                    "Catalog URL must use HTTPS."
                                }
                                http(remote)
                            }
                        fun locate(path: String): String {
                            if (remote.isNotBlank())
                                return URL(URL(remote), path).toString().also {
                                    require(it.startsWith("https://"))
                                }
                            require(path.matches(Regex("[A-Za-z0-9_-]+\\.(png|m4a)")))
                            val dir =
                                java.io
                                    .File(Store.ctx.filesDir, "demo-${BuildConfig.VERSION_CODE}")
                                    .apply { mkdirs() }
                            val file = java.io.File(dir, path)
                            if (!file.exists()) {
                                val temp = java.io.File.createTempFile("demo-", ".part", dir)
                                try {
                                    Store.ctx.assets.open(path).use { input ->
                                        temp.outputStream().use { output -> input.copyTo(output) }
                                    }
                                    check(temp.renameTo(file))
                                } finally {
                                    temp.delete()
                                }
                            }
                            return Uri.fromFile(file).toString()
                        }
                        JSONObject(manifest).getJSONArray("songs").objects().map { raw ->
                            val song =
                                Song.saved(raw)
                                    .copy(
                                        art = locate(raw.getString("art")),
                                        urls =
                                            raw.getJSONArray("links").objects().associate {
                                                it.getInt("rate") to locate(it.getString("url"))
                                            },
                                    )
                            val tags = raw.getJSONArray("tags")
                            Entry(song, (0 until tags.length()).map(tags::getString))
                        }
                    }
                    .also { entries = it }
        }

    suspend fun lyrics(s: Song): String {
        val result =
            JSONObject(
                http(
                    "https://lrclib.net/api/get?track_name=${enc(s.name)}&artist_name=${enc(s.artist.substringBefore(',').trim())}"
                )
            )
        return if (result.optBoolean("instrumental")) "Instrumental"
        else
            result.optString("plainLyrics").takeUnless { it == "null" || it.isBlank() }
                ?: "Lyrics unavailable."
    }

    suspend fun cards(kind: String, q: String): List<CatalogCard> =
        all()
            .flatMap { (s, tags) ->
                when (kind) {
                    "artists" -> listOf(CatalogCard(kind, s.artistId, s.artist, s.art, "Artist"))
                    "albums" -> listOf(CatalogCard(kind, s.albumId, s.album, s.art, s.artist))
                    else -> tags.map { CatalogCard(kind, it, it, s.art, "Collection") }
                }
            }
            .distinctBy { it.id }
            .filter { "${it.name} ${it.note}".contains(q, true) }

    suspend fun tracks(card: CatalogCard, page: Int): List<Song> {
        return all()
            .filter { (s, tags) ->
                when (card.kind) {
                    "artists" -> s.artistId == card.id
                    "albums" -> s.albumId == card.id
                    else -> card.id in tags
                }
            }
            .map { it.song }
            .let { if (card.kind == "albums") it else it.drop((page - 1) * 25).take(25) }
    }

    suspend fun releases(id: String) =
        all()
            .map { it.song }
            .filter { it.artistId == id }
            .distinctBy { it.albumId }
            .map { CatalogCard("albums", it.albumId, it.album, it.art, it.artist) }

    suspend fun browse() = all().map { it.song }

    suspend fun search(q: String, page: Int = 1) =
        all()
            .filter { (s, tags) ->
                "${s.name} ${s.artist} ${s.album} ${tags.joinToString(" ")}".contains(q, true)
            }
            .map { it.song }
            .drop((page - 1) * 25)
            .take(25)

    suspend fun related(id: String): List<Song> {
        val songs = all()
        val seed = songs.firstOrNull { it.song.id == id } ?: return emptyList()
        return songs
            .filter { it.song.id != id }
            .sortedByDescending { entry -> entry.tags.count { it in seed.tags } }
            .map { it.song }
    }

    suspend fun resolve(s: Song): Song {
        if (Store.initialized)
            Offline.local(s)?.let {
                return it
            }
        if (s.urls.isNotEmpty()) return s
        return all().firstOrNull { it.song.id == s.id }?.song ?: error("Track not in this catalog.")
    }

    suspend fun trends(): List<Song> {
        if (!syncEnabled) return emptyList()
        val ids =
            JSONArray(http("$PROJECT/rest/v1/rpc/trending_today", headers = mapOf("apikey" to KEY)))
                .objects()
                .take(6)
        return coroutineScope {
            ids.map { async { resolve(Song(it.getString("song_id"), "", "", "")) } }.awaitAll()
        }
    }
}

data class Played(val song: Song, val kind: String)

data class MixList(val id: String, val name: String, val tracks: List<Song>)

data class Collection(
    val likes: List<Song> = emptyList(),
    val lists: List<MixList> = emptyList(),
    val history: List<Played> = emptyList(),
    val catalog: List<CatalogCard> = emptyList(),
) {
    fun json() =
        obj(
            "likes" to JSONArray(likes.map { it.json() }),
            "catalog" to JSONArray(catalog.map { it.json() }),
            "lists" to
                JSONArray(
                    lists.map { l ->
                        obj(
                            "id" to l.id,
                            "name" to l.name,
                            "tracks" to JSONArray(l.tracks.map { obj("song" to it.json()) }),
                        )
                    }
                ),
            "history" to JSONArray(history.map { obj("song" to it.song.json(), "kind" to it.kind) }),
        )

    companion object {
        fun read(o: JSONObject) =
            Collection(
                o.optJSONArray("likes")?.objects().orEmpty().map(Song::saved),
                o.optJSONArray("lists")?.objects().orEmpty().map {
                    MixList(
                        it.getString("id"),
                        it.getString("name"),
                        it.getJSONArray("tracks").objects().map { t ->
                            Song.saved(t.getJSONObject("song"))
                        },
                    )
                },
                o.optJSONArray("history")?.objects().orEmpty().map {
                    Played(Song.saved(it.getJSONObject("song")), it.getString("kind"))
                },
                o.optJSONArray("catalog")?.objects().orEmpty().map(CatalogCard::saved),
            )
    }
}

object Store {
    lateinit var ctx: Context
    val prefs
        get() = ctx.getSharedPreferences("native-music", Context.MODE_PRIVATE)

    private val lock = Mutex()
    var collection by mutableStateOf(Collection())
        private set

    var email by mutableStateOf("")
        private set

    var initialized = false
        private set

    var notice by mutableStateOf("")
    private val session
        get() = JSONObject(prefs.getString("session", "{}")!!)

    fun init(context: Context) {
        if (initialized) return
        ctx = context.applicationContext
        initialized = true
        Offline.init()
        restore()
    }

    private fun restore() {
        email = session.optJSONObject("user")?.optString("email").orEmpty()
        collection = Collection.read(JSONObject(prefs.getString(localKey(), "{}")!!))
    }

    private fun localKey() =
        "library-" + (session.optJSONObject("user")?.optString("id") ?: "guest")

    fun recentPicks(): List<Song> =
        JSONArray(prefs.getString(localKey() + "-picks", "[]"))
            .objects()
            .filter { System.currentTimeMillis() - it.optLong("at") < 48 * 3600000L }
            .map(Song::saved)

    fun issued(songs: List<Song>) {
        val key = localKey() + "-picks"
        val entries =
            songs.map { it.json().put("at", System.currentTimeMillis()) } +
                JSONArray(prefs.getString(key, "[]")).objects()
        prefs
            .edit()
            .putString(
                key,
                JSONArray(entries.distinctBy { it.getString("id") }.take(250)).toString(),
            )
            .apply()
    }

    fun migrate(guest: String?, settings: String?) {
        if (!guest.isNullOrBlank() && !prefs.contains("library-guest"))
            prefs
                .edit()
                .putString("library-guest", Collection.read(JSONObject(guest)).json().toString())
                .apply()
        if (settings != null) {
            val o = JSONObject(settings)
            val e = prefs.edit()
            for (key in listOf("quality", "boost")) if (o.has(key) && !prefs.contains(key))
                e.putInt(key, o.getInt(key))
            if (o.has("autoplay") && !prefs.contains("autoplay"))
                e.putBoolean("autoplay", o.getBoolean("autoplay"))
            o.optJSONArray("eq")?.let {
                for (i in 0 until minOf(it.length(), 6)) if (!prefs.contains("eq$i"))
                    e.putInt("eq$i", it.optInt(i))
            }
            e.apply()
        }
        restore()
    }

    private fun store(c: Collection) {
        collection = c
        prefs.edit().putString(localKey(), c.json().toString()).apply()
    }

    private fun base64(bytes: ByteArray) =
        Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

    fun loginUrl(): Uri {
        val verifier = base64(ByteArray(40).also { SecureRandom().nextBytes(it) })
        prefs.edit().putString("pkce", verifier).apply()
        return Uri.parse("$PROJECT/auth/v1/authorize")
            .buildUpon()
            .appendQueryParameter("provider", "google")
            .appendQueryParameter(
                "redirect_to",
                BuildConfig.APPLICATION_ID + ".auth://login/callback",
            )
            .appendQueryParameter("code_challenge_method", "s256")
            .appendQueryParameter(
                "code_challenge",
                base64(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray())),
            )
            .build()
    }

    private fun saveSession(s: JSONObject) {
        prefs.edit().putString("session", s.toString()).apply()
    }

    suspend fun login(code: String) =
        lock.withLock {
            val verifier = prefs.getString("pkce", null) ?: error("Start Google sign-in again.")
            val s =
                JSONObject(
                    http(
                        "$PROJECT/auth/v1/token?grant_type=pkce",
                        "POST",
                        obj("auth_code" to code, "code_verifier" to verifier),
                        mapOf("apikey" to KEY),
                    )
                )
            saveSession(s)
            prefs.edit().remove("pkce").apply()
            restore()
            loadRemote()
        }

    suspend fun logout() =
        lock.withLock {
            prefs.edit().remove("session").apply()
            restore()
        }

    private suspend fun rest(path: String, method: String = "GET", body: Any? = null): String {
        var s = session
        if (s.optLong("expires_at") <= System.currentTimeMillis() / 1000 + 60) {
            s =
                JSONObject(
                    http(
                        "$PROJECT/auth/v1/token?grant_type=refresh_token",
                        "POST",
                        obj("refresh_token" to s.getString("refresh_token")),
                        mapOf("apikey" to KEY),
                    )
                )
            saveSession(s)
        }
        return http(
            "$PROJECT/rest/v1/$path",
            method,
            body,
            mapOf(
                "apikey" to KEY,
                "Authorization" to "Bearer ${s.getString("access_token")}",
                "Prefer" to "resolution=merge-duplicates",
            ),
        )
    }

    private suspend fun loadRemote() {
        val likes =
            JSONArray(rest("likes?select=song&order=created_at.desc")).objects().map {
                Song.saved(it.getJSONObject("song"))
            }
        val lists =
            JSONArray(
                    rest("playlists?select=id,name,playlist_tracks(song,position)&order=created_at")
                )
                .objects()
                .map { l ->
                    MixList(
                        l.getString("id"),
                        l.getString("name"),
                        l.getJSONArray("playlist_tracks")
                            .objects()
                            .sortedBy { it.optDouble("position") }
                            .map { Song.saved(it.getJSONObject("song")) },
                    )
                }
        val history =
            JSONArray(rest("listens?select=song,kind&order=created_at.desc&limit=100"))
                .objects()
                .map { Played(Song.saved(it.getJSONObject("song")), it.getString("kind")) }
        val catalog =
            JSONArray(rest("saved_catalog?select=card&order=created_at.desc")).objects().map {
                CatalogCard.saved(it.getJSONObject("card"))
            }
        store(Collection(likes, lists, history, catalog))
    }

    suspend fun bookmark(c: CatalogCard) =
        lock.withLock {
            val restOf = collection.catalog.filterNot { it.id == c.id && it.kind == c.kind }
            val adding = restOf.size == collection.catalog.size
            if (email.isNotEmpty()) {
                if (adding)
                    rest(
                        "saved_catalog",
                        "POST",
                        obj("kind" to c.kind, "catalog_id" to c.id, "card" to c.json()),
                    )
                else
                    rest(
                        "saved_catalog?catalog_id=eq.${enc(c.id)}&kind=eq.${enc(c.kind)}",
                        "DELETE",
                    )
            }
            store(collection.copy(catalog = if (adding) listOf(c) + restOf else restOf))
        }

    suspend fun deleteList(id: String) =
        lock.withLock {
            if (email.isNotEmpty()) rest("playlists?id=eq.${enc(id)}", "DELETE")
            store(collection.copy(lists = collection.lists.filterNot { it.id == id }))
        }

    suspend fun sync() = lock.withLock { if (email.isNotEmpty()) loadRemote() }

    suspend fun like(s: Song) =
        lock.withLock {
            val exists = collection.likes.any { it.id == s.id }
            if (email.isNotEmpty()) {
                if (exists) rest("likes?song_id=eq.${enc(s.id)}", "DELETE")
                else rest("likes", "POST", obj("song_id" to s.id, "song" to s.json()))
            }
            store(
                collection.copy(
                    likes =
                        if (exists) collection.likes.filter { it.id != s.id }
                        else listOf(s) + collection.likes
                )
            )
        }

    suspend fun list(name: String, id: String? = null) =
        lock.withLock {
            val key = id ?: UUID.randomUUID().toString()
            require(name.trim().length in 1..100)
            if (email.isNotEmpty())
                rest(
                    if (id == null) "playlists" else "playlists?id=eq.$id",
                    if (id == null) "POST" else "PATCH",
                    if (id == null) obj("id" to key, "name" to name) else obj("name" to name),
                )
            store(
                collection.copy(
                    lists =
                        if (id == null) collection.lists + MixList(key, name, emptyList())
                        else collection.lists.map { if (it.id == id) it.copy(name = name) else it }
                )
            )
            key
        }

    suspend fun editTrack(id: String, s: Song, action: String) =
        lock.withLock {
            val list = collection.lists.first { it.id == id }
            val tracks = list.tracks.toMutableList()
            val index = tracks.indexOfFirst { it.id == s.id }
            when (action) {
                "add" -> {
                    if (index >= 0) return@withLock
                    tracks.add(s)
                }
                "remove" -> {
                    if (index < 0) return@withLock
                    tracks.removeAt(index)
                }
                "up" -> {
                    if (index <= 0) return@withLock
                    tracks.add(index - 1, tracks.removeAt(index))
                }
            }
            if (email.isNotEmpty()) {
                if (action == "remove")
                    rest("playlist_tracks?playlist_id=eq.$id&song_id=eq.${enc(s.id)}", "DELETE")
                else
                    rest(
                        "playlist_tracks",
                        "POST",
                        JSONArray(
                            tracks.mapIndexed { i, t ->
                                obj(
                                    "playlist_id" to id,
                                    "song_id" to t.id,
                                    "position" to i,
                                    "song" to t.json(),
                                )
                            }
                        ),
                    )
            }
            store(
                collection.copy(
                    lists =
                        collection.lists.map { if (it.id == id) it.copy(tracks = tracks) else it }
                )
            )
        }

    suspend fun record(s: Song, kind: String) =
        lock.withLock {
            if (email.isNotEmpty())
                rest("listens", "POST", obj("song_id" to s.id, "song" to s.json(), "kind" to kind))
            store(
                collection.copy(history = (listOf(Played(s, kind)) + collection.history).take(100))
            )
        }
}

private val titleSuffix =
    Regex(
        """\s*[(\[].*?[)\]]|(?i)\s+[-–]\s+(?:remaster|from |original|single version|album version).*"""
    )
private val separators = Regex("""[^\p{L}\p{M}\p{N}]+""")

private fun clean(s: String) = s.lowercase(java.util.Locale.ROOT).replace(separators, " ").trim()

private fun Song.artists() = artist.split(',', '&').map(::clean).filter(String::isNotBlank)

fun Song.recordingKey() =
    clean(name.replace(titleSuffix, "")).ifBlank { clean(name) } +
        "|" +
        artists().firstOrNull().orEmpty()

fun distinctTracks(songs: List<Song>, excluded: List<Song> = emptyList()): List<Song> {
    val ids = excluded.mapTo(mutableSetOf()) { it.id }
    fun credits(s: Song) = s.artists().map { clean(s.name.replace(titleSuffix, "")) + "|" + it }
    val keys = excluded.flatMap(::credits).toMutableSet()
    val streams = excluded.flatMap { it.urls.values }.toMutableSet()
    return songs.filter {
        val fresh =
            it.id !in ids &&
                credits(it).none(keys::contains) &&
                it.urls.values.none(streams::contains)
        if (fresh) {
            ids.add(it.id)
            keys.addAll(credits(it))
            streams.addAll(it.urls.values)
        }
        fresh
    }
}

fun rank(songs: List<Song>, lib: Collection, seed: Int, playing: Song? = null): List<Song> {
    val weights = mutableMapOf<String, Int>()
    fun add(s: Song, n: Int) {
        for (a in s.artists()) weights[a] = (weights[a] ?: 0) + n
    }
    for (s in lib.likes) add(s, 3)
    playing?.let { add(it, 2) }
    for ((i, e) in lib.history.withIndex()) add(
        e.song,
        if (e.kind == "play") (if (i < 12) 2 else 1) else -4,
    )
    val ordered =
        distinctTracks(songs, lib.history.map { it.song } + lib.likes).sortedByDescending {
            it.artists()
                .map { a -> weights[a] ?: 0 }
                .average()
                .let { v -> if (v.isNaN()) 0.0 else v } +
                (it.id + seed).hashCode().toUInt().toDouble() / UInt.MAX_VALUE.toDouble()
        }
    // Spread a long run of one artist across the shelf without dropping playable songs.
    val front = mutableListOf<Song>()
    val deferred = mutableListOf<Song>()
    for (s in ordered) if (
        front.takeLast(2).count { it.artists().firstOrNull() == s.artists().firstOrNull() } >= 2
    )
        deferred.add(s)
    else front.add(s)
    return front + deferred
}
