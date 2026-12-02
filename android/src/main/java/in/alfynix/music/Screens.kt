package `in`.alfynix.music

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.media3.common.Player
import coil.compose.AsyncImage
import java.time.LocalDate
import kotlin.math.roundToInt
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.json.JSONArray

private val ink = Color(0xff201f24)
private val coral = Color(0xffc82750)
private val muted = Color(0xff685f69)
private val panel = Color(0xfff6f4f6)
private val soft = RoundedCornerShape(20.dp)
private val gap = Arrangement.spacedBy(12.dp)

private typealias Play = (List<Song>, Int) -> Unit

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MusicApp(player: Player?, login: () -> Unit) {
    var tab by rememberSaveable { mutableStateOf("Home") }
    var expanded by rememberSaveable { mutableStateOf(false) }
    var selected by remember { mutableStateOf<Song?>(null) }
    var picking by remember { mutableStateOf(false) }
    var createFor by remember { mutableStateOf<Song?>(null) }
    var showQueue by remember { mutableStateOf(false) }
    var timerMenu by remember { mutableStateOf(false) }
    var lyricSong by remember { mutableStateOf<Song?>(null) }
    var repeat by remember { mutableIntStateOf(Store.prefs.getInt("repeat", 0)) }
    var detail by remember { mutableStateOf<CatalogCard?>(null) }
    var queueRevision by remember { mutableIntStateOf(0) }
    val context = androidx.compose.ui.platform.LocalContext.current
    fun share(kind: String, id: String) {
        if (BuildConfig.WEB_PLAYER_URL.isBlank()) {
            Store.notice = "Set WEB_PLAYER_URL in your build to enable shared links."
            return
        }
        val send =
            android.content
                .Intent(android.content.Intent.ACTION_SEND)
                .setType("text/plain")
                .putExtra(
                    android.content.Intent.EXTRA_TEXT,
                    "${BuildConfig.WEB_PLAYER_URL.trimEnd('/')}/app/?$kind=${enc(id)}",
                )
        context.startActivity(android.content.Intent.createChooser(send, "Share music"))
    }
    var current by remember { mutableStateOf<Song?>(null) }
    var playing by remember { mutableStateOf(false) }
    var buffering by remember { mutableStateOf(false) }
    var opening by remember { mutableStateOf<Song?>(null) }
    val recommendations by PlaybackService.moreLikeThis.collectAsState()
    var waitingNext by remember(current?.id) { mutableStateOf(false) }
    var job by remember { mutableStateOf<Job?>(null) }
    val scope = rememberCoroutineScope()
    val host = remember { SnackbarHostState() }
    val task: (suspend () -> Unit) -> Unit = { action ->
        scope.launch {
            try {
                action()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Store.notice = e.message ?: "Please try again."
            }
        }
    }
    val more: (Song) -> Unit = {
        picking = false
        selected = it
    }
    DisposableEffect(player) {
        fun update() {
            current = player?.currentMediaItem?.song()
            playing = player?.isPlaying == true
            buffering = player?.playbackState == Player.STATE_BUFFERING
        }
        val listener =
            object : Player.Listener {
                override fun onEvents(p: Player, events: Player.Events) {
                    update()
                    if (
                        events.contains(Player.EVENT_TIMELINE_CHANGED) ||
                            events.contains(Player.EVENT_MEDIA_ITEM_TRANSITION)
                    )
                        queueRevision++
                }
            }
        player?.addListener(listener)
        update()
        onDispose { player?.removeListener(listener) }
    }
    LaunchedEffect(Store.notice) {
        if (Store.notice.isNotEmpty()) {
            val message = Store.notice
            Store.notice = ""
            scope.launch { host.showSnackbar(message) }
        }
    }
    val play: Play = { songs, index ->
        if (player == null) Store.notice = "Connecting player…"
        else {
            job?.cancel()
            opening = songs[index]
            job =
                scope.launch {
                    try {
                        val rate = Store.prefs.getInt("quality", 320)
                        val first = Catalog.resolve(songs[index])
                        val url = first.stream(rate) ?: error("No playable audio available.")
                        ensureActive()
                        val remaining = distinctTracks(songs.drop(index + 1), listOf(first))
                        val ready = remaining.takeWhile { it.stream(rate) != null }
                        player.setMediaItems(
                            listOf(first.item(url)) + ready.map { s -> s.item(s.stream(rate)!!) }
                        )
                        player.prepare()
                        player.play()
                        opening = null
                        for (s in remaining.drop(ready.size)) {
                            val full = runCatching { Catalog.resolve(s) }.getOrNull()
                            ensureActive()
                            full?.stream(rate)?.let { player.addMediaItem(full.item(it)) }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        opening = null
                        Store.notice = e.message ?: "Playback unavailable."
                    }
                }
        }
    }
    fun toggle() {
        val p = player ?: return
        if (p.playbackState == Player.STATE_IDLE && p.currentMediaItem != null) {
            p.prepare()
            p.play()
        } else if (p.playWhenReady) p.pause() else p.play()
    }
    fun next() {
        val p = player ?: return
        val seed = p.currentMediaItem?.song() ?: return
        fun advanceQueue(): Boolean {
            for (i in p.currentMediaItemIndex + 1 until p.mediaItemCount) {
                val candidate = p.getMediaItemAt(i).song()
                if (candidate.id != seed.id && candidate.recordingKey() != seed.recordingKey()) {
                    p.seekToDefaultPosition(i)
                    p.play()
                    return true
                }
            }
            return false
        }
        if (waitingNext || advanceQueue()) return
        waitingNext = true
        task {
            try {
                val found =
                    withTimeoutOrNull(20000) {
                            PlaybackService.moreLikeThis.first { it.seed == seed.id && !it.loading }
                        }
                        ?.tracks
                        .orEmpty()
                if (p.currentMediaItem?.mediaId != seed.id || advanceQueue()) return@task
                if (found.isEmpty())
                    Store.notice = "No different track is ready. Choose a song from Search."
                else play(found, 0)
            } finally {
                waitingNext = false
            }
        }
    }
    BackHandler(expanded || detail != null || tab != "Home") {
        if (expanded) expanded = false else if (detail != null) detail = null else tab = "Home"
    }
    MaterialTheme(
        colorScheme =
            lightColorScheme(
                primary = coral,
                onPrimary = Color.White,
                surface = Color.White,
                background = Color.White,
                onBackground = ink,
                onSurface = ink,
                primaryContainer = Color(0xffffe7eb),
                surfaceContainer = panel,
                secondary = coral,
                onSurfaceVariant = muted,
            )
    ) {
        Surface(Modifier.fillMaxSize(), color = Color.White) {
            Box(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
                Column(Modifier.fillMaxSize()) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = gap,
                    ) {
                        Image(painterResource(R.drawable.icon), null, Modifier.size(32.dp))
                        Text("Alfynix Music", Modifier.weight(1f), fontWeight = FontWeight.Bold)
                        IconButton({
                            detail = null
                            tab = "Settings"
                        }) {
                            Icon(Icons.Default.Settings, "Settings")
                        }
                    }
                    Box(Modifier.fillMaxWidth().weight(1f)) {
                        val card = detail
                        if (card != null)
                            key(card.kind, card.id) {
                                CatalogPage(
                                    card,
                                    play,
                                    more,
                                    { detail = null },
                                    { detail = it },
                                    { share(card.kind, card.id) },
                                    task,
                                )
                            }
                        else
                            when (tab) {
                                "Home" -> Home(play, more)
                                "Search" -> Search(play, more) { detail = it }
                                "Library" -> LibraryScreen(play, more, task) { detail = it }
                                else -> Settings(login, task)
                            }
                    }
                    (opening ?: current)?.let { s ->
                        Row(
                            Modifier.padding(horizontal = 10.dp)
                                .fillMaxWidth()
                                .shadow(3.dp, soft)
                                .clip(soft)
                                .background(Color(0xfffffafb))
                                .border(1.dp, Color(0xfff0e7eb), soft)
                                .clickable { expanded = true }
                                .padding(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = gap,
                        ) {
                            Cover(s, Modifier.size(43.dp).clip(RoundedCornerShape(8.dp)))
                            Column(Modifier.weight(1f)) {
                                Text(
                                    s.name,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    fontWeight = FontWeight.Bold,
                                )
                                Text(
                                    if (opening != null || buffering) "Loading audio…"
                                    else s.artist,
                                    color = muted,
                                    fontSize = 12.sp,
                                    maxLines = 1,
                                )
                            }
                            TextButton({ task { Store.like(s) } }) {
                                Text(
                                    if (Store.collection.likes.any { it.id == s.id }) "♥" else "♡",
                                    fontSize = 23.sp,
                                )
                            }
                            PlayButton(playing, ::toggle)
                        }
                    }
                    NavigationBar(
                        containerColor = Color.White,
                        windowInsets = WindowInsets(0, 0, 0, 0),
                    ) {
                        listOf(
                                "Home" to Icons.Default.Home,
                                "Search" to Icons.Default.Search,
                                "Library" to Icons.Default.Favorite,
                            )
                            .forEach { (name, icon) ->
                                NavigationBarItem(
                                    tab == name,
                                    {
                                        detail = null
                                        tab = name
                                    },
                                    icon = { Icon(icon, null) },
                                    label = { Text(name) },
                                    colors =
                                        NavigationBarItemDefaults.colors(
                                            indicatorColor = Color(0xffffedf0),
                                            selectedIconColor = coral,
                                            selectedTextColor = coral,
                                        ),
                                )
                            }
                    }
                }
                AnimatedVisibility(expanded && current != null) {
                    current?.let { s ->
                        Box(Modifier.fillMaxSize().background(Color.White)) {
                            Cover(s, Modifier.fillMaxSize().blur(60.dp).alpha(.10f))
                            Column(
                                Modifier.fillMaxSize()
                                    .verticalScroll(rememberScrollState())
                                    .padding(22.dp),
                                verticalArrangement = gap,
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    IconButton({ expanded = false }) {
                                        Icon(Icons.Default.KeyboardArrowDown, "Collapse")
                                    }
                                    Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                                        Label("Now playing")
                                    }
                                    IconButton({ more(s) }) {
                                        Icon(Icons.Default.MoreVert, "Song options")
                                    }
                                }
                                BoxWithConstraints(
                                    Modifier.fillMaxWidth(),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Cover(
                                        s,
                                        Modifier.size(
                                                minOf(
                                                    maxWidth * .84f,
                                                    LocalConfiguration.current.screenHeightDp.dp *
                                                        .33f,
                                                    340.dp,
                                                )
                                            )
                                            .shadow(8.dp, soft)
                                            .clip(soft),
                                    )
                                }
                                Heading(s.name)
                                Text(s.artist, color = muted)
                                var position by remember(s.id) { mutableFloatStateOf(0f) }
                                var dragging by remember { mutableStateOf(false) }
                                LaunchedEffect(player, s.id, dragging) {
                                    if (!dragging)
                                        while (isActive) {
                                            position = (player?.currentPosition ?: 0).toFloat()
                                            delay(350)
                                        }
                                }
                                val duration = (player?.duration ?: 0L).coerceAtLeast(1).toFloat()
                                Slider(
                                    position.coerceIn(0f, duration),
                                    {
                                        dragging = true
                                        position = it
                                    },
                                    valueRange = 0f..duration,
                                    onValueChangeFinished = {
                                        player?.seekTo(position.toLong())
                                        dragging = false
                                    },
                                )
                                Row(
                                    Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(clock(position), color = muted)
                                    Text(clock(duration), color = muted)
                                }
                                Row(
                                    Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceEvenly,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    TransportButton(
                                        "Previous",
                                        false,
                                        {
                                            if ((player?.currentPosition ?: 0) > 3000)
                                                player?.seekTo(0)
                                            else player?.seekToPrevious()
                                        },
                                    )
                                    TransportButton(
                                        if (playing) "Pause" else "Play",
                                        true,
                                        ::toggle,
                                    )
                                    TransportButton("Next", false, ::next, !waitingNext)
                                }
                                Row(
                                    Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceEvenly,
                                ) {
                                    TextButton({
                                        repeat = (repeat + 1) % 3
                                        player?.repeatMode = repeat
                                        Store.prefs.edit().putInt("repeat", repeat).apply()
                                    }) {
                                        Text("Repeat · " + listOf("Off", "One", "All")[repeat])
                                    }
                                    TextButton({ timerMenu = true }) { Text("Timer") }
                                    TextButton({
                                        player?.let { p ->
                                            val first = p.currentMediaItemIndex + 1
                                            for (i in p.mediaItemCount - 1 downTo first + 1) p
                                                .moveMediaItem(
                                                    kotlin.random.Random.nextInt(first, i + 1),
                                                    i,
                                                )
                                        }
                                    }) {
                                        Text("Shuffle next")
                                    }
                                }
                                if (waitingNext) Text("Finding your next track…", color = muted)
                                HorizontalDivider(color = Color(0xffe9e5e8))
                                if (
                                    recommendations.seed == s.id &&
                                        recommendations.tracks.isNotEmpty()
                                ) {
                                    Shelf("More like this", recommendations.tracks, play, more)
                                } else {
                                    Heading("More like this")
                                    Text(
                                        if (recommendations.loading || recommendations.seed != s.id)
                                            "Finding similar songs…"
                                        else "No fresh matches for this track.",
                                        color = muted,
                                    )
                                }
                                Row(
                                    Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceEvenly,
                                ) {
                                    TextButton({ task { Store.like(s) } }) {
                                        Text(
                                            if (Store.collection.likes.any { it.id == s.id })
                                                "♥  Liked"
                                            else "♡  Like"
                                        )
                                    }
                                    TextButton({ showQueue = true }) { Text("Up next") }
                                }
                            }
                        }
                    }
                }
                SnackbarHost(host, Modifier.align(Alignment.BottomCenter))
            }
        }
        if (timerMenu)
            ModalBottomSheet(onDismissRequest = { timerMenu = false }) {
                Column(Modifier.padding(20.dp)) {
                    Heading("Sleep timer")
                    val left = Store.prefs.getLong("sleep-until", 0) - System.currentTimeMillis()
                    Text(
                        if (left > 0) "Pauses in ${(left+59999)/60000} min" else "Off",
                        color = muted,
                    )
                    listOf(15, 30, 45, 60, 0).forEach { mins ->
                        TextButton({
                            Store.prefs
                                .edit()
                                .putLong(
                                    "sleep-until",
                                    if (mins == 0) 0 else System.currentTimeMillis() + mins * 60000L,
                                )
                                .apply()
                            timerMenu = false
                        }) {
                            Text(if (mins == 0) "Turn off" else "$mins minutes")
                        }
                    }
                }
            }
        lyricSong?.let { s ->
            ModalBottomSheet(onDismissRequest = { lyricSong = null }) {
                var text by remember(s.id) { mutableStateOf("Looking up lyrics…") }
                LaunchedEffect(s.id) {
                    text =
                        runCatching { Catalog.lyrics(s) }
                            .getOrDefault("Lyrics unavailable for this recording.")
                }
                Column(
                    Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(20.dp),
                    verticalArrangement = gap,
                ) {
                    Label("Lyrics · LRCLIB")
                    Heading(s.name)
                    Text(text, fontSize = 19.sp, lineHeight = 31.sp)
                }
            }
        }
        selected?.let { s ->
            ModalBottomSheet(onDismissRequest = { selected = null }, containerColor = panel) {
                Column(
                    Modifier.fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 22.dp),
                    verticalArrangement = gap,
                ) {
                    Heading(if (picking) "Save to playlist" else s.name)
                    if (picking) {
                        Store.collection.lists.forEach { l ->
                            TextButton({
                                selected = null
                                task { Store.editTrack(l.id, s, "add") }
                            }) {
                                Text(l.name)
                            }
                        }
                        TextButton({
                            selected = null
                            createFor = s
                        }) {
                            Text("+ New playlist")
                        }
                    } else {
                        TextButton({
                            selected = null
                            share("song", s.id)
                        }) {
                            Text("Share song")
                        }
                        if (s.artistId.isNotBlank())
                            TextButton({
                                selected = null
                                expanded = false
                                detail =
                                    CatalogCard(
                                        "artists",
                                        s.artistId,
                                        s.artist.substringBefore(','),
                                        "",
                                        "Artist",
                                    )
                            }) {
                                Text("Go to artist")
                            }
                        if (s.albumId.isNotBlank())
                            TextButton({
                                selected = null
                                expanded = false
                                detail = CatalogCard("albums", s.albumId, s.album, s.art, s.artist)
                            }) {
                                Text("Go to album")
                            }
                        TextButton({
                            selected = null
                            lyricSong = s
                        }) {
                            Text("Lyrics")
                        }
                        val downloaded = Offline.songs.any { it.id == s.id }
                        TextButton({
                            selected = null
                            task {
                                Offline.change(s, downloaded)
                                Store.notice =
                                    if (downloaded) "Download removed" else "Available offline"
                            }
                        }) {
                            Text(if (downloaded) "Remove download" else "Download for offline")
                        }
                        TextButton({
                            selected = null
                            task { Store.like(s) }
                        }) {
                            Text(
                                if (Store.collection.likes.any { it.id == s.id })
                                    "Remove from Liked Songs"
                                else "♡   Like song"
                            )
                        }
                        TextButton({ picking = true }) { Text("Save to playlist") }
                        TextButton({
                            selected = null
                            task {
                                val full = Catalog.resolve(s)
                                val uri =
                                    full.stream(Store.prefs.getInt("quality", 320))
                                        ?: error("Audio unavailable.")
                                if (player?.currentMediaItem == null) play(listOf(full), 0)
                                else player.addMediaItem(full.item(uri))
                            }
                        }) {
                            Text("Add to queue")
                        }
                        TextButton({
                            selected = null
                            task {
                                val full = Catalog.resolve(s)
                                val url =
                                    full.stream(Store.prefs.getInt("quality", 320))
                                        ?: error("Audio unavailable.")
                                if (player?.currentMediaItem == null) play(listOf(full), 0)
                                else
                                    player.addMediaItem(
                                        player.currentMediaItemIndex + 1,
                                        full.item(url),
                                    )
                            }
                        }) {
                            Text("Play next")
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                }
            }
        }
        createFor?.let { s ->
            NameDialog("", { createFor = null }) { name ->
                createFor = null
                task { Store.editTrack(Store.list(name), s, "add") }
            }
        }
        if (showQueue)
            ModalBottomSheet(onDismissRequest = { showQueue = false }) {
                key(queueRevision) {
                    LazyColumn(Modifier.fillMaxWidth().padding(16.dp)) {
                        item { Heading("Up next") }
                        player?.let { p ->
                            items((p.currentMediaItemIndex + 1 until p.mediaItemCount).toList()) { i
                                ->
                                val s = p.getMediaItemAt(i).song()
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    TextButton(
                                        {
                                            p.seekToDefaultPosition(i)
                                            p.play()
                                            showQueue = false
                                        },
                                        Modifier.weight(1f),
                                    ) {
                                        Text(s.name)
                                    }
                                    if (i > p.currentMediaItemIndex + 1)
                                        TextButton({ p.moveMediaItem(i, i - 1) }) { Text("↑") }
                                    TextButton({ p.removeMediaItem(i) }) { Text("Remove") }
                                }
                            }
                        }
                    }
                }
            }
    }
}

private fun clock(ms: Float): String {
    val sec = ms.toInt() / 1000
    return "%d:%02d".format(sec / 60, sec % 60)
}

@Composable
private fun TransportButton(
    label: String,
    large: Boolean,
    click: () -> Unit,
    enabled: Boolean = true,
) {
    IconButton(
        click,
        Modifier.size(if (large) 62.dp else 50.dp).semantics { contentDescription = label },
        enabled = enabled,
    ) {
        Canvas(Modifier.size(if (large) 36.dp else 27.dp)) {
            val w = size.width
            val h = size.height
            val color = if (enabled) ink else muted
            fun triangle(left: Float, right: Float) {
                drawPath(
                    Path().apply {
                        moveTo(w * left, h * .13f)
                        lineTo(w * right, h * .5f)
                        lineTo(w * left, h * .87f)
                        close()
                    },
                    color,
                )
            }
            when (label) {
                "Play" -> triangle(.2f, .86f)
                "Pause" -> {
                    for (x in listOf(.18f, .61f)) drawRect(
                        color,
                        Offset(w * x, h * .14f),
                        Size(w * .22f, h * .72f),
                    )
                }
                "Next" -> {
                    triangle(.06f, .52f)
                    triangle(.49f, .95f)
                }
                else -> {
                    triangle(.94f, .48f)
                    triangle(.51f, .05f)
                }
            }
        }
    }
}

@Composable
private fun PlayButton(playing: Boolean, click: () -> Unit) {
    IconButton(click) { Text(if (playing) "Ⅱ" else "▶", fontSize = 22.sp) }
}

@Composable
private fun Label(text: String) {
    Text(
        text.uppercase(),
        color = coral,
        fontSize = 11.sp,
        letterSpacing = 2.sp,
        fontWeight = FontWeight.Bold,
    )
}

@Composable
private fun Heading(text: String) {
    Text(text, fontSize = 26.sp, fontWeight = FontWeight.Bold, letterSpacing = (-1).sp)
}

@Composable
private fun Cover(song: Song?, modifier: Modifier = Modifier) {
    AsyncImage(
        model = song?.art,
        contentDescription = null,
        modifier = modifier,
        contentScale = ContentScale.Crop,
        placeholder = painterResource(R.drawable.icon),
        error = painterResource(R.drawable.icon),
    )
}

@Composable
private fun Track(s: Song, onTap: () -> Unit, onMore: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onTap).padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = gap,
    ) {
        Cover(s, Modifier.size(49.dp).clip(RoundedCornerShape(10.dp)))
        Column(Modifier.weight(1f)) {
            Text(
                s.name,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                s.artist,
                color = muted,
                fontSize = 13.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        IconButton(onMore) { Icon(Icons.Default.MoreVert, "Song options") }
    }
}

@Composable
private fun Shelf(title: String, songs: List<Song>, play: Play, more: (Song) -> Unit) {
    if (songs.isEmpty()) return
    Heading(title)
    LazyRow(horizontalArrangement = gap) {
        itemsIndexed(songs, key = { _, s -> s.id }) { i, s ->
            Column(Modifier.width(149.dp).clickable { play(songs, i) }) {
                Box {
                    Cover(s, Modifier.size(149.dp).clip(soft))
                    IconButton(
                        { more(s) },
                        Modifier.align(Alignment.TopEnd)
                            .padding(4.dp)
                            .size(34.dp)
                            .background(Color.Black.copy(alpha = .55f), CircleShape),
                    ) {
                        Icon(
                            Icons.Default.MoreVert,
                            "Song options",
                            tint = Color.White,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    s.name,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    s.artist,
                    color = muted,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

private data class HomeKey(
    val date: LocalDate,
    val account: String,
    val likes: List<String>,
    val listens: List<Pair<String, String>>,
)

private var lastMix: Pair<HomeKey, List<Song>>? = null

@Composable
private fun Home(play: Play, more: (Song) -> Unit) {
    val lib = Store.collection
    val seed = lib.history.firstOrNull { it.kind == "play" }?.song ?: lib.likes.firstOrNull()
    val date = LocalDate.now()
    val key =
        HomeKey(
            date,
            Store.email,
            lib.likes.map { it.id },
            lib.history.take(30).map { it.song.id to it.kind },
        )
    var songs by
        remember(key) { mutableStateOf(lastMix?.takeIf { it.first == key }?.second.orEmpty()) }
    var trends by remember { mutableStateOf(emptyList<Song>()) }
    var failure by remember { mutableStateOf("") }
    var attempt by remember { mutableIntStateOf(0) }
    LaunchedEffect(key, attempt) {
        failure = ""
        if (songs.isNotEmpty() && attempt == 0) return@LaunchedEffect
        try {
            val pool = if (seed == null) Catalog.browse() else Catalog.related(seed.id)
            val fresh = distinctTracks(pool, Store.recentPicks())
            songs = rank(fresh.ifEmpty { pool }, lib, date.dayOfYear + attempt).take(18)
            Store.issued(songs)
            if (songs.isNotEmpty()) lastMix = key to songs
            if (songs.isEmpty()) failure = "No recommendations available yet."
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failure = "Could not load recommendations."
        }
    }
    LaunchedEffect(date) { trends = runCatching { Catalog.trends() }.getOrDefault(emptyList()) }
    Column(
        Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 20.dp),
        verticalArrangement = gap,
    ) {
        Label("Listen now")
        Text(
            "Home",
            fontSize = 38.sp,
            lineHeight = 42.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = (-1.5).sp,
        )
        if (songs.isEmpty() && failure.isEmpty()) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (songs.isNotEmpty()) TextButton({ attempt++ }) { Text("New picks ↻") }
        if (failure.isNotEmpty()) TextButton({ attempt++ }) { Text("$failure  Retry") }
        Shelf(if (seed == null) "Start listening" else "Made for you", songs.take(8), play, more)
        Shelf(
            "Recently played",
            lib.history.filter { it.kind == "play" }.map { it.song }.distinctBy { it.id }.take(10),
            play,
            more,
        )
        Shelf(
            if (trends.isEmpty()) "Discover" else "Trending today",
            if (trends.isEmpty()) songs.drop(8)
            else distinctTracks(trends, songs + lib.history.map { it.song }),
            play,
            more,
        )
        Spacer(Modifier.height(18.dp))
    }
}

private val queryCache = android.util.LruCache<String, List<Song>>(40)

@Composable
private fun Search(play: Play, more: (Song) -> Unit, open: (CatalogCard) -> Unit) {
    var query by rememberSaveable { mutableStateOf("") }
    val q = query.trim().lowercase()
    var results by remember { mutableStateOf(emptyList<Song>()) }
    var kind by rememberSaveable { mutableStateOf("songs") }
    var cards by remember { mutableStateOf(emptyList<CatalogCard>()) }
    var status by remember { mutableStateOf("") }
    var recents by remember {
        mutableStateOf(
            JSONArray(Store.prefs.getString("queries", "[]")).let { a ->
                (0 until a.length()).map(a::getString)
            }
        )
    }
    LaunchedEffect(q, kind) {
        if (kind != "songs") {
            results = emptyList()
            cards = emptyList()
            status = ""
            if (q.isNotBlank()) {
                delay(175)
                status = "Searching…"
                try {
                    cards = Catalog.cards(kind, q)
                    status = if (cards.isEmpty()) "No matches." else ""
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    status = "Search unavailable."
                }
            }
            return@LaunchedEffect
        }
        val cached = queryCache.get(q)
        results =
            cached
                ?: if (q.isBlank()) emptyList()
                else
                    queryCache
                        .snapshot()
                        .values
                        .flatten()
                        .distinctBy { it.id }
                        .filter { (it.name + " " + it.artist).contains(q, true) }
                        .take(12)
        status = if (cached != null && cached.isEmpty()) "No songs found." else ""
        if (q.isBlank() || cached != null) return@LaunchedEffect
        status = "Searching…"
        delay(175)
        try {
            val found = distinctTracks(Catalog.search(q))
            ensureActive()
            queryCache.put(q, found)
            results = found
            status = if (found.isEmpty()) "No songs found." else ""
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            status = "Search unavailable. Try again."
        }
    }
    Column(Modifier.padding(horizontal = 20.dp), verticalArrangement = gap) {
        Label("Explore")
        Heading("Search")
        OutlinedTextField(
            query,
            { query = it },
            Modifier.fillMaxWidth(),
            singleLine = true,
            shape = soft,
            placeholder = { Text("Songs, artists, albums, playlists") },
            leadingIcon = { Icon(Icons.Default.Search, null) },
        )
        Row(
            Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            for (type in listOf("songs", "artists", "albums", "playlists")) FilterChip(
                kind == type,
                { kind = type },
                label = { Text(type.replaceFirstChar { it.uppercase() }) },
            )
        }
        LazyColumn {
            if (kind != "songs") items(cards) { card -> CatalogRow(card) { open(card) } }
            if (q.isBlank())
                item {
                    Heading("Browse music")
                    listOf("Instrumental" to "Electronic", "Prelude" to "Chill").forEach {
                        (left, right) ->
                        Row(
                            Modifier.fillMaxWidth().padding(vertical = 6.dp),
                            horizontalArrangement = gap,
                        ) {
                            Tile(left, "Explore →", { query = left }, Modifier.weight(1f))
                            Tile(right, "Explore →", { query = right }, Modifier.weight(1f))
                        }
                    }
                    if (recents.isNotEmpty()) Label("Recent searches")
                }
            items(recents.filter { it.startsWith(q, true) }.take(4)) { term ->
                TextButton({ query = term }) { Text("↺   $term") }
            }
            if (status.isNotEmpty()) item { Text(status, color = muted) }
            itemsIndexed(results) { i, s ->
                Track(
                    s,
                    {
                        recents =
                            (listOf(query.trim()) +
                                    recents.filterNot { it.equals(query.trim(), true) })
                                .take(10)
                        Store.prefs
                            .edit()
                            .putString("queries", JSONArray(recents).toString())
                            .apply()
                        play(results, i)
                    },
                    { more(s) },
                )
            }
        }
    }
}

@Composable
private fun Tile(title: String, sub: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Column(
        modifier
            .clip(soft)
            .background(panel)
            .border(1.dp, Color(0xffece8eb), soft)
            .clickable(onClick = onClick)
            .padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Text(title, fontSize = 19.sp, fontWeight = FontWeight.Bold)
        Text(sub, color = muted, fontSize = 13.sp)
    }
}

@Composable
private fun LibraryScreen(
    play: Play,
    more: (Song) -> Unit,
    task: (suspend () -> Unit) -> Unit,
    open: (CatalogCard) -> Unit,
) {
    val lib = Store.collection
    var section by rememberSaveable { mutableStateOf("") }
    var naming by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    val list = lib.lists.find { it.id == section }
    val context = androidx.compose.ui.platform.LocalContext.current
    BackHandler(section.isNotEmpty()) { section = "" }
    Column(
        Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 20.dp),
        verticalArrangement = gap,
    ) {
        Label("Your collection")
        if (section.isEmpty()) {
            Heading("Library")
            Tile(
                "♥   Liked Songs",
                "${lib.likes.size} saved tracks",
                { section = "likes" },
                Modifier.fillMaxWidth(),
            )
            Heading("Your playlists")
            Tile(
                "+   Create playlist",
                "Make a home for your favourites",
                { naming = true },
                Modifier.fillMaxWidth(),
            )
            lib.lists.chunked(2).forEach { pair ->
                Row(horizontalArrangement = gap) {
                    pair.forEach { l ->
                        Column(Modifier.weight(1f).clickable { section = l.id }) {
                            Cover(
                                l.tracks.firstOrNull(),
                                Modifier.fillMaxWidth().aspectRatio(1f).clip(soft),
                            )
                            Text(l.name, fontWeight = FontWeight.Bold)
                            Text("${l.tracks.size} tracks", color = muted)
                        }
                    }
                    if (pair.size == 1) Spacer(Modifier.weight(1f))
                }
            }
            Shelf("Recently saved", lib.likes.take(8), play, more)
            Tile(
                "Downloads",
                "${Offline.songs.size} available offline",
                { section = "downloads" },
                Modifier.fillMaxWidth(),
            )
            Tile(
                "Listening history",
                "Your recently played songs",
                { section = "history" },
                Modifier.fillMaxWidth(),
            )
            if (lib.catalog.isNotEmpty()) {
                Heading("Saved music")
                lib.catalog.forEach { card -> CatalogRow(card) { open(card) } }
            }
        } else {
            TextButton({ section = "" }) { Text("‹ Library") }
            Heading(
                list?.name
                    ?: when (section) {
                        "history" -> "Listening history"
                        "downloads" -> "Downloads"
                        else -> "Liked Songs"
                    }
            )
            if (list != null) TextButton({ naming = true }) { Text("Rename playlist") }
            if (list != null) TextButton({ deleting = true }) { Text("Delete playlist") }
            if (list != null && list.tracks.isNotEmpty())
                TextButton({
                    if (BuildConfig.WEB_PLAYER_URL.isBlank()) {
                        Store.notice = "Set WEB_PLAYER_URL in your build to enable shared links."
                        return@TextButton
                    }
                    val url =
                        "${BuildConfig.WEB_PLAYER_URL.trimEnd('/')}/app/#list=${enc(list.name)}&tracks=" +
                            list.tracks.joinToString(",") { enc(it.id) }
                    context.startActivity(
                        android.content.Intent.createChooser(
                            android.content
                                .Intent(android.content.Intent.ACTION_SEND)
                                .setType("text/plain")
                                .putExtra(android.content.Intent.EXTRA_TEXT, url),
                            "Share playlist",
                        )
                    )
                }) {
                    Text("Share playlist")
                }
            val tracks =
                list?.tracks
                    ?: if (section == "history")
                        distinctTracks(lib.history.filter { it.kind == "play" }.map { it.song })
                    else if (section == "downloads") Offline.songs else lib.likes
            if (tracks.isNotEmpty())
                Row {
                    TextButton({ play(tracks, 0) }) { Text("Play") }
                    TextButton({ play(tracks.shuffled(), 0) }) { Text("Shuffle") }
                }
            if (tracks.isEmpty()) Text("Use the song menu to save music here.", color = muted)
            tracks.forEachIndexed { i, s ->
                Track(s, { play(tracks, i) }, { more(s) })
                if (list != null)
                    Row {
                        if (i > 0)
                            TextButton({ task { Store.editTrack(list.id, s, "up") } }) {
                                Text("Move up")
                            }
                        TextButton({ task { Store.editTrack(list.id, s, "remove") } }) {
                            Text("Remove")
                        }
                    }
            }
        }
    }
    if (naming)
        NameDialog(list?.name.orEmpty(), { naming = false }) { name ->
            naming = false
            task { Store.list(name, list?.id) }
        }
    if (deleting && list != null)
        AlertDialog(
            onDismissRequest = { deleting = false },
            title = { Text("Delete ${list.name}?") },
            text = { Text("Your liked songs stay in your library.") },
            confirmButton = {
                TextButton({
                    deleting = false
                    task {
                        Store.deleteList(list.id)
                        section = ""
                    }
                }) {
                    Text("Delete")
                }
            },
            dismissButton = { TextButton({ deleting = false }) { Text("Cancel") } },
        )
}

@Composable
private fun CatalogRow(c: CatalogCard, open: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = open).padding(vertical = 6.dp),
        horizontalArrangement = gap,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Cover(
            Song(c.id, c.name, "", c.art),
            Modifier.size(55.dp)
                .clip(if (c.kind == "artists") CircleShape else RoundedCornerShape(10.dp)),
        )
        Column {
            Text(c.name, fontWeight = FontWeight.SemiBold)
            Text(c.note.ifBlank { c.kind.dropLast(1) }, color = muted, fontSize = 13.sp)
        }
    }
}

@Composable
private fun CatalogPage(
    c: CatalogCard,
    play: Play,
    more: (Song) -> Unit,
    back: () -> Unit,
    open: (CatalogCard) -> Unit,
    share: () -> Unit,
    task: (suspend () -> Unit) -> Unit,
) {
    var tracks by remember { mutableStateOf(emptyList<Song>()) }
    var albums by remember { mutableStateOf(emptyList<CatalogCard>()) }
    var page by remember { mutableIntStateOf(1) }
    var loading by remember { mutableStateOf(true) }
    var morePages by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var retry by remember { mutableIntStateOf(0) }
    LaunchedEffect(c, page, retry) {
        loading = true
        error = ""
        try {
            val found = Catalog.tracks(c, page)
            val merged = distinctTracks(tracks + found)
            morePages = c.kind != "albums" && merged.size > tracks.size
            tracks = merged
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = "Could not load tracks."
        } finally {
            loading = false
        }
    }
    LaunchedEffect(c) {
        if (c.kind == "artists")
            albums = runCatching { Catalog.releases(c.id) }.getOrDefault(emptyList())
    }
    val saved = Store.collection.catalog.any { it.kind == c.kind && it.id == c.id }
    LazyColumn(
        Modifier.fillMaxSize().padding(horizontal = 20.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item { TextButton(back) { Text("‹ Back") } }
        item {
            Column(
                Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = gap,
            ) {
                Cover(
                    Song(c.id, c.name, "", c.art),
                    Modifier.size(160.dp).clip(if (c.kind == "artists") CircleShape else soft),
                )
                Label(c.kind.dropLast(1))
                Heading(c.name)
                Row {
                    TextButton({ task { Store.bookmark(c) } }) {
                        Text(
                            if (saved) "Saved ✓" else if (c.kind == "artists") "Follow" else "Save"
                        )
                    }
                    TextButton(share) { Text("Share") }
                }
                if (tracks.isNotEmpty())
                    Row {
                        Button({ play(tracks, 0) }) { Text("Play") }
                        TextButton({ play(tracks.shuffled(), 0) }) { Text("Shuffle") }
                    }
            }
        }
        if (albums.isNotEmpty())
            item {
                Heading("Albums")
                LazyRow(horizontalArrangement = gap) {
                    items(albums) { a ->
                        Column(Modifier.width(116.dp).clickable { open(a) }) {
                            Cover(Song(a.id, a.name, "", a.art), Modifier.size(116.dp).clip(soft))
                            Text(a.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        itemsIndexed(tracks) { i, s -> Track(s, { play(tracks, i) }, { more(s) }) }
        item {
            when {
                loading -> LinearProgressIndicator()
                error.isNotBlank() -> TextButton({ retry++ }) { Text("$error Retry") }
                morePages -> TextButton({ page++ }) { Text("More songs") }
                tracks.isEmpty() -> Text("No tracks available.")
            }
        }
    }
}

@Composable
private fun NameDialog(initial: String, close: () -> Unit, submit: (String) -> Unit) {
    var text by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = close,
        title = { Text("Playlist name") },
        text = { OutlinedTextField(text, { text = it.take(100) }, singleLine = true) },
        confirmButton = {
            TextButton({ submit(text.trim()) }, enabled = text.isNotBlank()) { Text("Save") }
        },
        dismissButton = { TextButton(close) { Text("Cancel") } },
    )
}

@Composable
private fun Settings(login: () -> Unit, task: (suspend () -> Unit) -> Unit) {
    var sub by rememberSaveable { mutableStateOf("") }
    BackHandler(sub.isNotEmpty()) { sub = "" }
    Column(
        Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 20.dp),
        verticalArrangement = gap,
    ) {
        Label("Sound studio")
        Heading(sub.ifEmpty { "Settings" })
        if (sub.isNotEmpty()) TextButton({ sub = "" }) { Text("‹ Settings") }
        when (sub) {
            "Equalizer" -> {
                var gains by remember {
                    mutableStateOf(frequencies.indices.map { Store.prefs.getInt("eq$it", 0) })
                }
                Row(
                    Modifier.fillMaxWidth().clip(soft).background(panel).padding(vertical = 16.dp),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                ) {
                    frequencies.forEachIndexed { i, f ->
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(if (f >= 1000) "${f/1000}k" else "$f", fontSize = 12.sp)
                            Box(
                                Modifier.width(36.dp).height(150.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Slider(
                                    gains[i].toFloat(),
                                    { v ->
                                        gains =
                                            gains.toMutableList().also { it[i] = v.roundToInt() }
                                        Store.prefs.edit().putInt("eq$i", gains[i]).apply()
                                    },
                                    Modifier.wrapContentWidth(unbounded = true)
                                        .width(144.dp)
                                        .rotate(-90f),
                                    valueRange = -12f..12f,
                                )
                            }
                            Text("${gains[i]} dB", fontSize = 11.sp)
                        }
                    }
                }
                TextButton({
                    gains = List(6) { 0 }
                    Store.prefs.edit().apply { repeat(6) { putInt("eq$it", 0) } }.apply()
                }) {
                    Text("Reset to flat")
                }
            }
            "Volume Booster" -> {
                var boost by remember { mutableIntStateOf(Store.prefs.getInt("boost", 100)) }
                Text("$boost%", fontSize = 52.sp, color = coral)
                Slider(
                    boost.toFloat(),
                    {
                        boost = it.roundToInt()
                        Store.prefs.edit().putInt("boost", boost).apply()
                    },
                    valueRange = 100f..200f,
                )
                Text(
                    "Boost is applied to the audio before it reaches your speaker. Loud peaks are limited to avoid clipping.",
                    color = muted,
                )
            }
            "Sound quality" -> {
                var rate by remember { mutableIntStateOf(Store.prefs.getInt("quality", 320)) }
                for ((value, title) in
                    listOf(
                        320 to "Lossless",
                        160 to "Super High",
                        96 to "High",
                        48 to "Data Saver",
                    )) {
                    Tile(
                        title,
                        if (rate == value) "Selected" else "Tap to select",
                        {
                            rate = value
                            Store.prefs.edit().putInt("quality", value).apply()
                        },
                        Modifier.fillMaxWidth(),
                    )
                }
                Text(
                    "Highest preset uses the best available compressed stream. Applies to newly queued tracks.",
                    color = muted,
                )
            }
            else -> {
                if (syncEnabled)
                    Tile(
                        Store.email.ifBlank { "Guest listener" },
                        if (Store.email.isEmpty()) "Continue with Google →" else "Sign out",
                        { if (Store.email.isEmpty()) login() else task { Store.logout() } },
                        Modifier.fillMaxWidth(),
                    )
                else Text("Guest library · stored on this device", color = muted)
                val uriHandler = androidx.compose.ui.platform.LocalUriHandler.current
                Tile(
                    "About Alfynix Music",
                    "Developed by Alfaaz Ahad · @alfaazahad",
                    { uriHandler.openUri("https://www.instagram.com/alfaazahad/") },
                    Modifier.fillMaxWidth(),
                )
                var profileRevision by remember { mutableIntStateOf(0) }
                val neutral =
                    remember(profileRevision, sub) {
                        Store.prefs.getInt("boost", 100) == 100 &&
                            frequencies.indices.all { Store.prefs.getInt("eq$it", 0) == 0 }
                    }
                Column(
                    Modifier.fillMaxWidth().clip(soft).background(Color(0xfffff1f3)).padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Label("Playback signal")
                    Heading(if (neutral) "Original stereo" else "Tuned sound")
                    Text(
                        if (neutral) "Flat EQ · unity gain · original dynamics"
                        else "EQ headroom and peak protection active",
                        color = muted,
                    )
                    if (!neutral)
                        TextButton({
                            Store.prefs
                                .edit()
                                .apply {
                                    putInt("boost", 100)
                                    frequencies.indices.forEach { putInt("eq$it", 0) }
                                }
                                .apply()
                            profileRevision++
                        }) {
                            Text("Restore original sound")
                        }
                }
                Row(horizontalArrangement = gap) {
                    Tile("Equalizer", "6-band tone", { sub = "Equalizer" }, Modifier.weight(1f))
                    Tile(
                        "Booster",
                        "Volume control",
                        { sub = "Volume Booster" },
                        Modifier.weight(1f),
                    )
                }
                Tile(
                    "Sound quality",
                    mapOf(320 to "Lossless", 160 to "Super High", 96 to "High", 48 to "Data Saver")[
                            Store.prefs.getInt("quality", 320)]
                        .orEmpty(),
                    { sub = "Sound quality" },
                    Modifier.fillMaxWidth(),
                )
                var auto by remember { mutableStateOf(Store.prefs.getBoolean("autoplay", true)) }
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Personalized autoplay")
                    Switch(
                        auto,
                        {
                            auto = it
                            Store.prefs.edit().putBoolean("autoplay", it).apply()
                        },
                    )
                }
            }
        }
    }
}
