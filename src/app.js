import "./player.css";
import {
  searchSongs,
  browseCatalog,
  artistSongs,
  searchCollections,
  collectionPage,
  releases,
  sharedCard,
  cachedSong,
  details,
  related,
  dayKey,
  snapshot,
  secureURL,
} from "./catalog";
import { distinctPicks, distinctTracks, sameRecording } from "./recordings.js";
import { DiscoveryMemory, MixBuilder, mixSeeds } from "./discovery.js";
import { leadCredit } from "./recommendations.js";
import { Library, cloud, signIn, callback, readLocal } from "./library";
import { Sound, bands, isIOS } from "./audio";
import { downloaded, offlineAudio, changeDownload } from "./downloads";
let downloads = [],
  objectURL = null;
const downloadsReady = downloaded()
  .then((items) => (downloads = items))
  .catch(() => {});
function savedFile(id) {
  return downloads.find((s) => s.id === id);
}
function bestLink(song) {
  return song.links?.find((l) => l.rate <= prefs.quality) || song.links?.at(-1);
}

const $ = (selector) => document.querySelector(selector);
const view = $("#view"),
  media = $("#audio"),
  sheet = $("#sheet"),
  content = $("#sheetContent");
const prefs = Object.assign(
  { quality: 320, boost: 100, eq: [0, 0, 0, 0, 0, 0], autoplay: true },
  readLocal("sound", {}),
);
const sound = new Sound(media, prefs);
let repeatCycle = [],
  sleepDeadline = Number(sessionStorage.getItem("sleep-until")) || 0,
  sleepTimeout;
function sleepCheck() {
  clearTimeout(sleepTimeout);
  if (sleepDeadline && Date.now() >= sleepDeadline) {
    media.pause();
    sleepDeadline = 0;
    sessionStorage.removeItem("sleep-until");
    notice("Sleep timer ended");
  }
  if (sleepDeadline)
    sleepTimeout = setTimeout(
      sleepCheck,
      Math.max(1, sleepDeadline - Date.now()),
    );
  $("#sleepBtn").textContent = sleepDeadline ? "Timer on" : "Sleep timer";
}
$("#sleepBtn").onclick = () => {
  showSheet("Sleep timer");
  if (sleepDeadline)
    content.append(
      el(
        "p",
        `Pauses in ${Math.max(1, Math.ceil((sleepDeadline - Date.now()) / 60000))} minutes`,
      ),
    );
  for (const n of [15, 30, 45, 60, 0])
    content.append(
      btn(
        n ? `${n} minutes` : "Turn off",
        () => {
          sleepDeadline = n ? Date.now() + 60000 * n : 0;
          sessionStorage.setItem("sleep-until", String(sleepDeadline));
          sleepCheck();
          sheet.close();
        },
        "item",
      ),
    );
};
function repeatLabel() {
  $("#repeatBtn").textContent = "Repeat · " + (prefs.repeat || "Off");
}
$("#repeatBtn").onclick = () => {
  prefs.repeat = { Off: "One", One: "All", All: "Off" }[prefs.repeat || "Off"];
  repeatLabel();
  savePrefs();
  if (prefs.repeat === "All" && !repeatCycle.length && current)
    repeatCycle = [current, ...manualQueue, ...queue];
};
async function shareMusic(kind, id, title) {
  const link = new URL("/app/", location.origin);
  if (kind === "shared") {
    link.hash = new URLSearchParams({ list: title, tracks: id }).toString();
  } else link.searchParams.set(kind, id);
  if (navigator.share) {
    try {
      await navigator.share({ title, url: link.href });
    } catch (e) {
      if (e.name !== "AbortError") throw e;
    }
  } else {
    await navigator.clipboard.writeText(link.href);
    notice("Link copied");
  }
}
function listenerMemory(id) {
  let storage = null;
  try {
    storage = window.localStorage;
  } catch {}
  return new DiscoveryMemory(id || "guest", storage);
}
let discovery = listenerMemory("guest");
const mixer = new MixBuilder({
  search: browseCatalog,
  related,
  artist: artistSongs,
  async neighbors(id) {
    if (!cloud) return [];
    const { data, error } = await cloud
      .rpc("listener_neighbors", { seed_id: id })
      .abortSignal(AbortSignal.timeout(3500));
    if (error) return [];
    const results = await Promise.allSettled(
      (data || []).slice(0, 4).map((row) => details(row.song_id)),
    );
    return results.flatMap((r) => (r.status === "fulfilled" ? [r.value] : []));
  },
});
let suggestions = null,
  manualQueue = [],
  radio = false,
  origin = "Alfynix Music";
let library = new Library(null),
  page = "Home",
  current = null,
  queue = [],
  past = [],
  recent = [],
  listenSaved = false;
let playVersion = 0,
  renderVersion = 0,
  libraryVersion = 0,
  noticeTimer,
  searchQuery = "";
let openList = null,
  daily = null,
  advancing = false,
  refreshAttempt = false;
let searchKind = "songs",
  catalogDetail = null;
const mixContexts = new Set([
  "For you",
  "Start listening",
  "Made for you",
  "Discover",
  "Trending today",
]);
let curatedQueue = false;
let sourceVersion = -1,
  resumeAt = 0,
  sessionLoaded = false,
  lastSave = 0,
  listenEvent = null;

function discoveryExclusions() {
  return [
    ...discovery.blocked(),
    ...recent,
    ...(current ? [current] : []),
    ...manualQueue,
    ...queue,
    ...(daily?.picks || []),
    ...(daily?.discover || []),
    ...(daily?.chart || []),
    ...(suggestions?.tracks || []),
  ];
}
function exposeSuggestions() {
  if (
    suggestions?.tracks.length &&
    !suggestions.shown &&
    !$("#full").hidden &&
    !document.hidden
  ) {
    discovery.mark("shown", suggestions.tracks);
    suggestions.shown = true;
  }
}
function drawSuggestions() {
  const region = $("#suggestions"),
    entry = suggestions;
  region.replaceChildren();
  const heading = sectionHeading(
    "More like this",
    entry?.pending
      ? null
      : btn("New picks", () => prepareSuggestions(true).ready, "textAction"),
  );
  region.append(heading);
  if (entry?.tracks.length) {
    region.append(
      el("p", `Song radio · Inspired by ${current.name}`, "shelfNote"),
    );
    albumStrip(region, entry.tracks, "Song radio");
    exposeSuggestions();
  } else
    region.append(
      el(
        "p",
        entry?.pending
          ? "Tuning your station…"
          : entry?.error ||
              "You're caught up. Get new picks to explore further.",
        "shelfNote",
      ),
    );
  if (sheet.open && sheet.dataset.view === "queue") drawQueue();
}
function prepareSuggestions(refresh = false) {
  if (!current) return null;
  if (!refresh && suggestions?.version === playVersion) return suggestions;
  if (refresh && suggestions?.tracks.length)
    discovery.mark("shown", suggestions.tracks);
  const entry = {
    version: playVersion,
    pending: true,
    shown: false,
    tracks: [],
  };
  suggestions = entry;
  drawSuggestions();
  const active = () => suggestions === entry && playVersion === entry.version;
  entry.ready = mixer
    .build({
      surface: "radio",
      seed: current,
      anchors: mixSeeds(library.data, discovery.songs("hidden")),
      library: library.data,
      date: dayKey(),
      round: discovery.nextRound("radio"),
      blocked: discoveryExclusions,
      active,
    })
    .then((slate) => {
      if (active() && slate)
        entry.tracks = distinctPicks(slate.picks, discoveryExclusions());
    })
    .catch((e) => {
      entry.error = e.message;
    })
    .finally(() => {
      entry.pending = false;
      if (active()) drawSuggestions();
    });
  return entry;
}
function el(tag, text, cls) {
  const node = document.createElement(tag);
  if (text != null) node.textContent = text;
  if (cls) node.className = cls;
  return node;
}
function notice(message) {
  $("#notice").textContent = message;
  clearTimeout(noticeTimer);
  noticeTimer = setTimeout(() => ($("#notice").textContent = ""), 4500);
}
function safe(fn) {
  return async (...args) => {
    try {
      await fn(...args);
    } catch (e) {
      notice(e.message || "Something went wrong. Try again.");
    }
  };
}
function btn(text, action, cls) {
  const node = el("button", text, cls);
  node.onclick = safe(async () => {
    node.disabled = true;
    try {
      await action();
    } finally {
      node.disabled = false;
    }
  });
  return node;
}
function art(s) {
  return secureURL(s?.art) || "/icon-512.png";
}
function img(s) {
  const n = el("img");
  n.src = art(s);
  n.alt = "";
  n.loading = "lazy";
  n.addEventListener(
    "error",
    () => {
      n.src = "/icon-512.png";
    },
    { once: true },
  );
  return n;
}
function icon(name) {
  const svg = document.createElementNS("http://www.w3.org/2000/svg", "svg");
  svg.setAttribute("viewBox", "0 0 24 24");
  svg.setAttribute("aria-hidden", "true");
  svg.classList.add("icon");
  const use = document.createElementNS(svg.namespaceURI, "use");
  use.setAttribute("href", "#i-" + name);
  svg.append(use);
  return svg;
}
function iconButton(label, name, action) {
  const b = btn("", action, "iconButton");
  b.setAttribute("aria-label", label);
  b.append(icon(name));
  return b;
}
function showSheet(title) {
  sheet.dataset.view = "";
  content.replaceChildren(el("h2", title));
  if (!sheet.open) sheet.showModal();
}
$("#closeSheet").onclick = () => sheet.close();
function savePrefs() {
  sound.update();
  try {
    localStorage.setItem("sound", JSON.stringify(prefs));
  } catch {
    notice("Settings will apply for this session.");
  }
}
function likes(s) {
  return library.data.likes.some((x) => x.id === s?.id);
}
function syncLike() {
  document.querySelectorAll("[data-like]").forEach((b) => {
    b.replaceChildren(icon(likes(current) ? "heart-fill" : "heart"));
    b.classList.toggle("liked", likes(current));
    b.setAttribute("aria-pressed", String(likes(current)));
  });
}
async function toggleLike(s) {
  await library.like(s);
  syncLike();
  if (likes(s) && suggestions?.tracks.length) {
    suggestions.tracks = distinctPicks(suggestions.tracks, [s]);
    drawSuggestions();
  }
  await render();
}
function row(s, tracks, index, source = page) {
  const item = el("div", null, "row"),
    play = btn("", () => startQueue(tracks, index, source), "track"),
    label = el("span");
  label.append(el("b", s.name), el("small", s.artist));
  play.append(img(s), label);
  const heart = iconButton(
    "Like " + s.name,
    likes(s) ? "heart-fill" : "heart",
    () => toggleLike(s),
  );
  heart.classList.toggle("liked", likes(s));
  heart.setAttribute("aria-pressed", String(likes(s)));
  const more = iconButton("Options for " + s.name, "more", () => options(s));
  item.append(play, heart, more);
  return item;
}
function rows(container, tracks, empty = "Nothing here yet.", source = page) {
  if (!tracks.length) container.append(el("p", empty));
  tracks.forEach((s, i) => container.append(row(s, tracks, i, source)));
}
function sectionHeading(title, action) {
  const header = el("div", null, "sectionHeading");
  header.append(el("h2", title));
  if (action) header.append(action);
  return header;
}
function albumStrip(container, tracks, source) {
  const strip = el("div", null, "shelf");
  tracks.forEach((s, i) => {
    const tile = el("article", null, "album"),
      play = btn("", () => startQueue(tracks, i, source), "albumPlay");
    tile.dataset.track = s.id;
    play.append(img(s), el("b", s.name), el("small", s.artist));
    const menu = iconButton("Options for " + s.name, "more", () => options(s));
    menu.classList.add("albumMenu");
    tile.append(play, menu);
    strip.append(tile);
  });
  container.append(strip);
}
function shelf(title, tracks, container = view, note = "") {
  if (!tracks.length) return;
  container.append(sectionHeading(title));
  if (note) container.append(el("p", note, "shelfNote"));
  albumStrip(container, tracks, title);
}
function warm(songs) {
  if (navigator.connection?.saveData) return;
  for (const s of songs.slice(0, 2))
    if (!cachedSong(s.id)) details(s.id).catch(() => {});
}
function actionRow(label, name, fn) {
  const b = btn("", fn, "item actionRow");
  b.append(icon(name), el("span", label));
  return b;
}
function addToQueue(s, next) {
  sheet.close();
  if (!current) return startQueue([s], 0, "Your queue");
  if (sameRecording(s, current)) {
    notice("This track is already playing");
    return;
  }
  const existing = manualQueue.findIndex((t) => sameRecording(t, s));
  if (existing !== -1 && !next) {
    notice("Already in your queue");
    return;
  }
  manualQueue = distinctTracks(manualQueue, [s]);
  queue = distinctTracks(queue, [s]);
  if (next) manualQueue.unshift(s);
  else manualQueue.push(s);
  // A recommendation moved into the queue must not also appear in Radio.
  if (suggestions) {
    suggestions.tracks = distinctTracks(suggestions.tracks, [s]);
    drawSuggestions();
  }
  syncQueue();
  persistSession();
  notice(next ? "Playing next" : "Added to your queue");
}
function options(s) {
  showSheet(s.name);
  content.prepend(img(s));
  content.append(
    actionRow("Play next", "next", () => addToQueue(s, true)),
    actionRow("Add to queue", "queue", () => addToQueue(s, false)),
    actionRow("Start song radio", "radio", () => {
      sheet.close();
      return startQueue([s], 0, "Song radio");
    }),
    btn("Save to playlist", () => pickList(s), "item"),
    btn(
      likes(s) ? "Remove from Liked Songs" : "Like song",
      async () => {
        await toggleLike(s);
        sheet.close();
      },
      "item",
    ),
    actionRow("Not for me · hide from picks", "hide", async () => {
      discovery.mark("hidden", [s]);
      sheet.close();
      if (suggestions) {
        suggestions.tracks = distinctTracks(suggestions.tracks, [s]);
        drawSuggestions();
      }
      if (curatedQueue) queue = distinctTracks(queue, [s]);
      syncQueue();
      persistSession();
      await render();
      notice("Hidden from recommendations on this device");
    }),
  );
  const credit = leadCredit(s);
  const file = savedFile(s.id);
  if (window.indexedDB)
    content.append(
      btn(
        file ? "Remove download" : "Download for offline",
        async () => {
          const full = file ? s : cachedSong(s.id) || (await details(s.id));
          const link = file ? null : bestLink(full);
          if (!file && !link)
            throw Error("This track has no download available.");
          await changeDownload(full, link);
          downloads = await downloaded();
          sheet.close();
          await render();
          notice(
            file ? "Download removed" : "Available offline on this device",
          );
        },
        "item",
      ),
    );
  content.append(
    actionRow("Share song", "album", () => shareMusic("song", s.id, s.name)),
    actionRow("Lyrics", "album", async () => {
      showSheet("Lyrics");
      sheet.dataset.view = "lyrics:" + s.id;
      content.append(el("p", "Looking up lyrics…"));
      const q = new URLSearchParams({
        artist_name: credit.name || s.artist,
        track_name: s.name,
      });
      const response = await fetch("https://lrclib.net/api/get?" + q, {
        signal: AbortSignal.timeout(9000),
      });
      if (sheet.dataset.view !== "lyrics:" + s.id) return;
      const result = response.ok ? await response.json() : {};
      content.replaceChildren(
        el("h2", s.name),
        el("small", "Lyrics · LRCLIB"),
        el(
          "p",
          result.plainLyrics ||
            (result.instrumental
              ? "Instrumental"
              : "Lyrics unavailable for this recording."),
          "lyricText",
        ),
      );
    }),
  );
  if (credit.id)
    content.append(
      actionRow("Artist · " + credit.name, "radio", () =>
        openCollection({
          kind: "artists",
          id: credit.id,
          name: credit.name,
          note: "Artist",
          art: "",
        }),
      ),
    );
  if (s.albumId)
    content.append(
      actionRow("Album · " + s.album, "album", () =>
        openCollection({
          kind: "albums",
          id: s.albumId,
          name: s.album || s.name,
          note: s.artist,
          art: s.art,
        }),
      ),
    );
}
function nameForm(label, initial, submit) {
  const form = el("form", null, "bar"),
    input = el("input");
  input.type = "text";
  input.placeholder = label;
  input.setAttribute("aria-label", label);
  input.value = initial;
  input.required = true;
  input.maxLength = 100;
  const send = el("button", "Save");
  send.type = "submit";
  form.append(input, send);
  form.onsubmit = (e) => {
    e.preventDefault();
    if (!input.value.trim() || send.disabled) return;
    send.disabled = true;
    safe(async () => {
      try {
        await submit(input.value.trim());
      } finally {
        send.disabled = false;
      }
    })();
  };
  content.append(form);
}
function pickList(s) {
  showSheet("Save to playlist");
  const add = async (list) => {
    if (!list.tracks.some((t) => t.song.id === s.id))
      await library.track(list, s, Date.now());
    sheet.close();
    if (suggestions?.tracks.length) {
      suggestions.tracks = distinctPicks(suggestions.tracks, [s]);
      drawSuggestions();
    }
    notice("Saved to " + list.name);
    await render();
  };
  for (const list of library.data.lists)
    content.append(btn(list.name, () => add(list), "item"));
  nameForm("New playlist name", "", async (name) =>
    add(await library.create(name)),
  );
}
function updateTime() {
  const format = (n) =>
    `${Math.floor(n / 60)}:${String(Math.floor(n % 60)).padStart(2, "0")}`;
  const bound = sourceVersion === playVersion;
  const duration =
    bound && Number.isFinite(media.duration)
      ? media.duration
      : Number(current?.duration) || 0;
  const elapsed = bound ? media.currentTime || 0 : resumeAt;
  $("#duration").textContent = format(duration);
  $("#elapsed").textContent = format(elapsed);
  $("#seek").value = duration ? (100 * elapsed) / duration : 0;
}
function persistSession() {
  if (!current || !sessionLoaded) return;
  lastSave = Date.now();
  try {
    localStorage.setItem(
      discovery.key + ":session",
      JSON.stringify({
        song: snapshot(current),
        position:
          sourceVersion === playVersion
            ? media.currentTime || resumeAt
            : resumeAt,
        queue: queue.map(snapshot),
        manual: manualQueue.map(snapshot),
        origin,
        radio,
        curatedQueue,
        repeatCycle: repeatCycle.map(snapshot),
      }),
    );
  } catch {
    /* Storage quota or private browsing must not interrupt audio. */
  }
}
function restoreSession() {
  const saved = readLocal(discovery.key + ":session", null);
  if (!saved?.song?.id) return;
  current = saved.song;
  resumeAt = Math.max(0, Number(saved.position) || 0);
  origin = saved.origin || "Library";
  // Preserve the queue when resuming a session created by the retired Home card.
  if (origin === "Daily Mix" && saved.curatedQueue !== false)
    origin = "Start listening";
  radio = !!saved.radio;
  curatedQueue = saved.curatedQueue ?? mixContexts.has(origin);
  repeatCycle = saved.repeatCycle || [];
  manualQueue = distinctTracks(saved.manual || [], [current]);
  queue = distinctTracks(saved.queue || [], [current, ...manualQueue]);
  decorate();
  updateTime();
  playing();
  warm([current, ...manualQueue.slice(0, 1)]);
}
function syncQueue() {
  const count = manualQueue.length + queue.length;
  $("#queueLabel").textContent = count ? `Up next · ${count}` : "Up next";
  $("#nowContext").textContent = origin;
  if (sheet.open && sheet.dataset.view === "queue") drawQueue();
}
function decorate() {
  $("#mini").hidden = false;
  $("#miniTitle").textContent = $("#title").textContent = current.name;
  $("#miniArtist").textContent = $("#artist").textContent = current.artist;
  $("#miniArt").src = $("#cover").src = art(current);
  const wash = $("#wash"),
    layer = el("i");
  layer.style.backgroundImage = `url(${JSON.stringify(art(current))})`;
  layer.style.opacity = "0";
  wash.append(layer);
  requestAnimationFrame(() =>
    requestAnimationFrame(() => (layer.style.opacity = "1")),
  );
  setTimeout(() => {
    while (wash.firstChild && wash.firstChild !== layer && layer.isConnected)
      wash.firstChild.remove();
  }, 720);
  syncLike();
  syncQueue();
  if ("mediaSession" in navigator && typeof MediaMetadata !== "undefined")
    navigator.mediaSession.metadata = new MediaMetadata({
      title: current.name,
      artist: current.artist,
      artwork: [{ src: art(current) }],
    });
}
async function play(s, remember = true, userChoice = true, position = 0) {
  if (
    userChoice &&
    current &&
    !sameRecording(current, s) &&
    sourceVersion === playVersion &&
    !listenSaved &&
    heardSeconds() > 0
  ) {
    safe(() => library.event(current, "skip"))();
  }
  const version = ++playVersion;
  sourceVersion = -1;
  resumeAt = position;
  listenEvent = null;
  refreshAttempt = false;
  media.pause();
  if (remember && current && !sameRecording(current, s))
    past = [...past.slice(-49), current];
  current = s;
  $("#suggestions").replaceChildren(
    el("h2", "More like this"),
    el("p", "Finding similar songs…"),
  );
  listenSaved = false;
  decorate();
  updateTime();
  $("#miniArtist").textContent = "Loading audio…";
  performance.mark("track-tap");
  const contextReady = sound.ready();
  try {
    const file = savedFile(s.id);
    const blob =
      file &&
      (file.rate === prefs.quality ||
        !navigator.onLine ||
        origin === "Downloads")
        ? await offlineAudio(s.id)
        : null;
    const full = blob
      ? s
      : cachedSong(s.id) || (s.links?.length ? s : await details(s.id));
    if (version !== playVersion) return;
    if (objectURL) URL.revokeObjectURL(objectURL);
    objectURL = blob ? URL.createObjectURL(blob) : null;
    const link = blob ? { url: objectURL } : bestLink(full);
    if (!link) throw Error("No playable audio for this song.");
    current = full;
    sourceVersion = version;
    media.src = link.url;
    performance.mark("track-source");
    await Promise.all([contextReady, media.play()]);
    if (version === playVersion) {
      discovery.mark("started", [full]);
      recent = distinctTracks([full, ...recent]).slice(0, 40);
      persistSession();
      warm([...manualQueue, ...queue].slice(0, 1));
      prepareSuggestions();
    }
  } catch (error) {
    if (version === playVersion) {
      $("#miniArtist").textContent = "Tap play to retry";
      throw error;
    }
  }
}
async function startQueue(tracks, index, source = "Library") {
  if (source === "Search") rememberQuery();
  radio = source === "Song radio";
  curatedQueue = mixContexts.has(source);
  origin = source;
  manualQueue = distinctTracks(manualQueue, [tracks[index]]);
  queue =
    radio || source === "Search"
      ? []
      : distinctTracks(tracks.slice(index + 1), [
          tracks[index],
          ...manualQueue,
          ...(curatedQueue ? recent : []),
        ]);
  repeatCycle = distinctTracks([tracks[index], ...manualQueue, ...queue]);
  await play(tracks[index]);
}
async function advance(skipped) {
  if (advancing || !current) return;
  advancing = true;
  try {
    const version = playVersion;
    queue = distinctTracks(
      queue.map((s) => cachedSong(s.id) || s),
      [current, ...(curatedQueue ? recent : []), ...manualQueue],
    );
    let s;
    while ((manualQueue.length || queue.length) && !s) {
      const manual = manualQueue.length > 0;
      const list = manual ? manualQueue : queue;
      const candidate = list[0];
      let full;
      try {
        full =
          savedFile(candidate.id) ||
          cachedSong(candidate.id) ||
          (candidate.links?.length ? candidate : await details(candidate.id));
      } catch (e) {
        // Leave the queue intact on a connectivity failure so Next can retry.
        if (version === playVersion) throw e;
        return;
      }
      if (version !== playVersion) return;
      if (
        list !== (manual ? manualQueue : queue) ||
        list[0] !== candidate ||
        (!manual && manualQueue.length)
      )
        continue;
      list.shift();
      [s] = distinctTracks(
        full.links?.length || savedFile(full.id) ? [full] : [],
        manual || !curatedQueue ? [current] : [current, ...recent],
      );
    }
    if (!s && prefs.repeat === "All" && repeatCycle.length) {
      [s, ...queue] = repeatCycle;
      curatedQueue = false;
      // A repeat cycle intentionally revisits these recordings.
      recent = [];
    }
    if (!s && (skipped || radio || prefs.autoplay)) {
      const entry = prepareSuggestions();
      if (!entry.tracks.length) await entry.ready;
      if (version !== playVersion) return;
      if (!skipped && !prefs.autoplay && !radio) return;
      if (entry !== suggestions) return;
      if (manualQueue.length) {
        s = manualQueue.shift();
      } else {
        s = distinctPicks(entry.tracks, recent)[0];
        if (s) origin = "Song radio";
      }
    }
    if (s) await play(s, true, skipped);
    else {
      syncQueue();
      persistSession();
      notice("End of queue · no new tracks ready");
    }
  } finally {
    advancing = false;
  }
}
async function resumePlayback() {
  if (!current) return;
  if (media.paused) {
    if (sourceVersion !== playVersion || !media.currentSrc || media.error)
      return play(current, false, false, resumeAt);
    await Promise.all([sound.ready(), media.play()]);
  }
}
function toggle() {
  if (media.paused) return resumePlayback();
  media.pause();
}
async function previous() {
  if (
    (sourceVersion === playVersion ? media.currentTime : resumeAt) > 3 ||
    !past.length
  ) {
    if (sourceVersion === playVersion) media.currentTime = 0;
    resumeAt = 0;
    updateTime();
    persistSession();
    return;
  }
  manualQueue = [current, ...distinctTracks(manualQueue, [current])];
  await play(past.pop(), false);
}
function heardSeconds() {
  let seconds = 0;
  for (let i = 0; i < media.played.length; i++)
    seconds += media.played.end(i) - media.played.start(i);
  return seconds;
}
function recordPlay(ended = false) {
  if (
    sourceVersion !== playVersion ||
    !current ||
    !Number.isFinite(media.duration) ||
    media.duration <= 0
  )
    return;
  const seconds = heardSeconds();
  if (seconds < Math.min(30, media.duration * 0.65)) return;
  const libraryAtPlay = library;
  const completed = ended && seconds >= media.duration * 0.85;
  if (!listenSaved) {
    listenSaved = true;
    listenEvent = libraryAtPlay.event(current, "play", completed).catch((e) => {
      notice(e.message);
      return null;
    });
  } else if (completed && listenEvent) {
    const event = listenEvent;
    listenEvent = null;
    safe(async () => libraryAtPlay.finish(await event))();
  }
}
media.ontimeupdate = () => {
  if (sleepDeadline && Date.now() >= sleepDeadline) sleepCheck();
  updateTime();
  recordPlay();
  if (current && !media.paused && Date.now() - lastSave > 12000)
    persistSession();
};
media.onended = safe(async () => {
  if (sourceVersion !== playVersion) return;
  recordPlay(true);
  if (sleepDeadline && Date.now() >= sleepDeadline) {
    sleepCheck();
    return;
  }
  if (prefs.repeat === "One") {
    await play(current, false, false);
    return;
  }
  await advance(false);
});
media.onerror = safe(async () => {
  if (sourceVersion !== playVersion || !current || !media.getAttribute("src"))
    return;
  if (refreshAttempt) {
    notice("This stream could not play. Try another song.");
    return;
  }
  refreshAttempt = true;
  const version = playVersion,
    s = await details(current.id, true);
  if (version !== playVersion) return;
  const link = s.links.find((v) => v.rate <= prefs.quality) || s.links.at(-1);
  if (!link) throw Error("Audio unavailable.");
  media.src = link.url;
  await media.play();
});
function playing() {
  if ("mediaSession" in navigator)
    navigator.mediaSession.playbackState = media.paused ? "paused" : "playing";
  document.querySelectorAll("[data-toggle]").forEach((b) => {
    b.replaceChildren(icon(media.paused ? "play" : "pause"));
    b.setAttribute("aria-label", media.paused ? "Play" : "Pause");
  });
}
media.onplay = playing;
media.onpause = () => {
  playing();
  if (sourceVersion === playVersion) persistSession();
};
function lockScreenPosition() {
  if (
    !navigator.mediaSession?.setPositionState ||
    sourceVersion !== playVersion ||
    !Number.isFinite(media.duration) ||
    media.duration <= 0
  )
    return;
  try {
    navigator.mediaSession.setPositionState({
      duration: media.duration,
      playbackRate: media.playbackRate,
      position: Math.min(media.duration, Math.max(0, media.currentTime)),
    });
  } catch {}
}
media.onseeked = () => {
  lockScreenPosition();
  persistSession();
};
media.onplaying = () => {
  if (!current) return;
  lockScreenPosition();
  $("#miniArtist").textContent = current.artist;
  if (performance.getEntriesByName("track-tap").length)
    performance.measure("tap-to-playing", "track-tap");
};
media.onwaiting = () => {
  if (current && !media.paused) $("#miniArtist").textContent = "Buffering…";
};
media.onloadedmetadata = () => {
  if (sourceVersion !== playVersion) return;
  if (resumeAt > 0 && Number.isFinite(media.duration)) {
    media.currentTime = resumeAt < media.duration - 1 ? resumeAt : 0;
    resumeAt = 0;
  }
  updateTime();
};
$("#seek").oninput = (e) => {
  if (sourceVersion === playVersion && Number.isFinite(media.duration))
    media.currentTime = (media.duration * Number(e.target.value)) / 100;
  else if (current?.duration) {
    resumeAt = (current.duration * Number(e.target.value)) / 100;
    updateTime();
    persistSession();
  }
};
document
  .querySelectorAll("[data-toggle]")
  .forEach((b) => (b.onclick = safe(toggle)));
document
  .querySelectorAll("[data-like]")
  .forEach((b) => (b.onclick = safe(() => current && toggleLike(current))));
$("#next").onclick = safe(() => advance(true));
$("#previous").onclick = safe(previous);
function fullPlayer(open) {
  function display() {
    $("#full").hidden = !open;
    document.body.classList.toggle("playingView", open);
    for (const node of [view, $("header"), $("footer")]) node.inert = open;
    if (open) {
      prepareSuggestions();
      exposeSuggestions();
      $("#collapse").focus({ preventScroll: true });
    } else $("#expand").focus({ preventScroll: true });
  }
  const mini = $("#miniArt"),
    cover = $("#cover");
  if (
    isIOS ||
    !document.startViewTransition ||
    matchMedia("(prefers-reduced-motion: reduce)").matches
  ) {
    display();
    return;
  }
  const from = open ? mini : cover,
    to = open ? cover : mini;
  from.style.viewTransitionName = "record-cover";
  const transition = document.startViewTransition(() => {
    from.style.viewTransitionName = "";
    display();
    to.style.viewTransitionName = "record-cover";
  });
  transition.finished.finally(() => {
    to.style.viewTransitionName = "";
  });
}
$("#expand").onclick = () => fullPlayer(true);
$("#collapse").onclick = () => fullPlayer(false);
let touchStart = null;
$("#full").addEventListener(
  "touchstart",
  (e) => {
    touchStart = e.target.closest(".playerTop,#cover")
      ? [e.touches[0].clientX, e.touches[0].clientY]
      : null;
  },
  { passive: true },
);
$("#full").addEventListener(
  "touchend",
  (e) => {
    if (
      touchStart &&
      e.changedTouches[0].clientY - touchStart[1] > 100 &&
      Math.abs(e.changedTouches[0].clientX - touchStart[0]) < 60 &&
      $("#full").scrollTop === 0
    )
      fullPlayer(false);
  },
  { passive: true },
);
$("#options").onclick = () => options(current);
function shuffle(items) {
  const result = items.slice();
  for (let i = result.length - 1; i > 0; i--) {
    const j = Math.floor(Math.random() * (i + 1));
    [result[i], result[j]] = [result[j], result[i]];
  }
  return result;
}
function drawQueue() {
  content.replaceChildren(
    el("small", "PLAYBACK", "eyebrow"),
    el("h2", "Up next"),
  );
  function group(title, list, manual) {
    if (!list.length) return;
    const shuffleButton =
      !manual && list.length > 1
        ? btn(
            "Shuffle",
            () => {
              queue = shuffle(queue);
              syncQueue();
              persistSession();
            },
            "textAction",
          )
        : null;
    content.append(sectionHeading(title, shuffleButton));
    list.forEach((s, i) => {
      const item = el("div", null, "row queueRow"),
        text = el("span");
      text.append(el("b", s.name), el("small", s.artist));
      const pick = btn(
        "",
        () => {
          sheet.close();
          list.splice(0, i + 1);
          if (!manual) manualQueue = [];
          return play(s);
        },
        "track",
      );
      pick.append(img(s), text);
      item.append(pick);
      if (i > 0 || (!manual && manualQueue.length))
        item.append(
          iconButton("Play " + s.name + " next", "up", () => {
            list.splice(i, 1);
            manualQueue.unshift(s);
            syncQueue();
            persistSession();
          }),
        );
      item.append(
        iconButton("Remove " + s.name + " from queue", "remove", () => {
          list.splice(i, 1);
          syncQueue();
          persistSession();
        }),
      );
      content.append(item);
    });
  }
  group("Added by you", manualQueue, true);
  group("Coming up", queue, false);
  if (!manualQueue.length && !queue.length)
    content.append(
      el("p", "Your queue is clear. Use a song’s menu to add it here."),
    );
  if (radio || prefs.autoplay) {
    const next = distinctTracks(suggestions?.tracks || [], [
      ...manualQueue,
      ...queue,
      ...recent,
    ])[0];
    content.append(
      el("small", "AUTOPLAY", "eyebrow"),
      el(
        "p",
        next
          ? `Next from radio: ${next.name} · ${next.artist}`
          : "Fresh radio picks follow the queue.",
      ),
    );
  }
}
$("#queueBtn").onclick = () => {
  showSheet("Up next");
  sheet.dataset.view = "queue";
  drawQueue();
};
document.addEventListener("keydown", (e) => {
  if (e.key === "Escape" && !sheet.open && !$("#full").hidden)
    fullPlayer(false);
});
if ("mediaSession" in navigator)
  for (const [key, fn] of Object.entries({
    play: resumePlayback,
    pause: () => media.pause(),
    nexttrack: () => advance(true),
    previoustrack: previous,
    seekto: ({ seekTime }) => {
      if (
        sourceVersion === playVersion &&
        Number.isFinite(seekTime) &&
        Number.isFinite(media.duration)
      )
        media.currentTime = Math.min(media.duration, Math.max(0, seekTime));
    },
  })) {
    try {
      navigator.mediaSession.setActionHandler(key, safe(fn));
    } catch {}
  }

async function home(version) {
  const key = "mix:" + (library.user?.id || "guest"),
    date = dayKey();
  const { likes, history, lists } = library.data,
    hidden = discovery.songs("hidden");
  const anchors = mixSeeds(library.data, hidden),
    seed = anchors[0] || null;
  const taste = JSON.stringify([
    likes.map((s) => s.id),
    lists.map((l) => l.tracks.map((t) => t.song.id)),
    history.slice(0, 30).map((e) => [e.kind, e.song.id, !!e.completed]),
    hidden.map((s) => s.id),
    discovery.songs("started")[0]?.id,
  ]);
  const active = () => version === renderVersion;
  if (!daily || daily.date !== date || daily.taste !== taste) {
    let slate,
      offline = false;
    const round = discovery.nextRound("home");
    try {
      slate = await mixer.build({
        surface: "home",
        seed,
        anchors,
        library: library.data,
        date,
        round,
        blocked: discoveryExclusions,
        active,
      });
    } catch (error) {
      if (!active()) return;
      const saved = readLocal(key, null);
      if (!saved?.songs?.length) throw error;
      const survivors = distinctTracks(saved.songs, [
        ...hidden,
        ...recent,
        ...history.map((e) => e.song),
      ]);
      slate = { picks: survivors.slice(0, 7), discover: survivors.slice(7) };
      offline = true;
    }
    if (!active() || !slate) return;
    const blocked = offline ? [] : discoveryExclusions();
    const picks = distinctPicks(slate.picks, blocked);
    const discover = distinctPicks(slate.discover, [...blocked, ...picks]);
    daily = { date, taste, picks, discover, offline, chart: null };
    const allocated = [...picks, ...discover];
    if (!offline && allocated.length) {
      discovery.mark("shown", allocated);
      try {
        localStorage.setItem(
          key,
          JSON.stringify({ date, songs: allocated.map(snapshot) }),
        );
      } catch {}
    }
  }
  if (!active()) return;
  view.querySelector(".mixLoading")?.remove();
  const title = seed ? "Made for you" : "Start listening";
  view.append(
    sectionHeading(
      title,
      btn(
        "New picks",
        () => {
          daily = null;
          return render();
        },
        "textAction",
      ),
    ),
  );
  if (daily.picks.length) {
    if (daily.offline)
      view.append(el("p", "Previously saved picks", "shelfNote"));
    else if (seed)
      view.append(
        el("p", `Picked from your taste · ${seed.name}`, "shelfNote"),
      );
    albumStrip(view, daily.picks, title);
    warm(daily.picks);
  } else {
    const catalog = await browseCatalog();
    if (!active()) return;
    view.append(
      el(
        "p",
        "You've heard these picks. Browse the catalog to play a favourite again.",
        "shelfNote",
      ),
    );
    albumStrip(view, distinctTracks(catalog, hidden).slice(0, 12), "Catalog");
  }
  const recentSongs = distinctTracks(
    history.filter((e) => e.kind === "play").map((e) => e.song),
  ).slice(0, 6);
  shelf("Recently played", recentSongs);
  shelf("Discover", daily.discover, view, "A different corner of the catalog");
  if (!cloud) daily.chart = [];
  if (daily.chart === null) {
    const cachedChart = readLocal("daily-chart", null);
    let trending = cachedChart?.date === date ? cachedChart.songs : null;
    if (!trending) {
      const { data, error } = await cloud
        .rpc("trending_today")
        .abortSignal(AbortSignal.timeout(4500));
      if (!active()) return;
      const trend = await Promise.allSettled(
        (data || []).slice(0, 6).map((t) => details(t.song_id)),
      );
      if (!active()) return;
      trending = trend
        .filter((t) => t.status === "fulfilled")
        .map((t) => t.value);
      if (!error && trend.length === trending.length)
        try {
          localStorage.setItem(
            "daily-chart",
            JSON.stringify({ date, songs: trending.map(snapshot) }),
          );
        } catch {}
    }
    daily.chart = distinctPicks(trending, [
      ...discoveryExclusions(),
      ...recentSongs,
      ...likes,
    ]);
    discovery.mark("shown", daily.chart);
  }
  shelf("Trending today", daily.chart);
}
const searchCache = new Map();
function recentQueries() {
  return readLocal(
    discovery.key + ":queries",
    library.user ? [] : readLocal("recent-searches", []),
  );
}
function rememberQuery() {
  if (!searchQuery) return;
  try {
    localStorage.setItem(
      discovery.key + ":queries",
      JSON.stringify(
        [
          searchQuery,
          ...recentQueries().filter(
            (q) => q.toLowerCase() !== searchQuery.toLowerCase(),
          ),
        ].slice(0, 10),
      ),
    );
  } catch {
    /* Search playback also works when Safari storage is full. */
  }
}
function searchPage() {
  const form = el("form", null, "bar"),
    input = el("input"),
    output = el("section");
  input.type = "search";
  input.placeholder = "Songs, artists, albums, playlists";
  input.enterKeyHint = "search";
  input.autocomplete = "off";
  input.setAttribute("aria-label", "Search music");
  input.value = searchQuery;
  const submit = el("button", "Search");
  form.append(input, submit);
  const filters = el("div", null, "filters");
  for (const kind of ["songs", "artists", "albums", "playlists"]) {
    const b = btn(kind[0].toUpperCase() + kind.slice(1), () => {
      searchKind = kind;
      update(true);
    });
    b.dataset.kind = kind;
    filters.append(b);
  }
  view.append(form, filters, output);
  function drawResults(found) {
    if (searchKind === "songs") {
      rows(output, found, "No songs found.", "Search");
      return;
    }
    if (!found.length) {
      output.append(el("p", "No " + searchKind + " found."));
      return;
    }
    const grid = el("div", null, "catalogGrid");
    for (const card of found) {
      const b = btn(
        "",
        () => {
          rememberQuery();
          return openCollection(card);
        },
        "collection",
      );
      const cover = img(card);
      if (card.kind === "artists") cover.className = "artistPortrait";
      b.append(cover, el("b", card.name), el("small", card.note));
      grid.append(b);
    }
    output.append(grid);
  }
  let generation = 0,
    timer;
  function update(immediate) {
    const q = input.value.trim();
    const gen = ++generation;
    clearTimeout(timer);
    searchQuery = q;
    const kind = searchKind,
      cacheKey = kind + ":" + q.toLowerCase();
    filters
      .querySelectorAll("button")
      .forEach((b) =>
        b.setAttribute("aria-pressed", String(b.dataset.kind === kind)),
      );
    const recents = recentQueries();
    const showRecent = () => {
      for (const term of recents
        .filter((v) => v.toLowerCase().startsWith(q.toLowerCase()))
        .slice(0, 5)) {
        output.append(
          btn(
            term,
            () => {
              input.value = term;
              update(true);
            },
            "item",
          ),
        );
      }
    };
    output.replaceChildren();
    showRecent();
    if (!q) {
      const browse = el("div", null, "browseGrid");
      ["Instrumental", "Electronic", "Prelude", "Chill"].forEach((term, i) =>
        browse.append(
          btn(
            term,
            () => {
              input.value = term;
              update(true);
            },
            "genre genre" + i,
          ),
        ),
      );
      output.append(el("h2", "Browse music"), browse);
      return;
    }
    const cached = searchCache.get(cacheKey);
    const local =
      cached ||
      (kind === "songs"
        ? distinctTracks(
            [...searchCache]
              .filter(([key]) => key.startsWith("songs:"))
              .flatMap(([, found]) => found)
              .filter((s) =>
                (s.name + " " + s.artist)
                  .toLowerCase()
                  .includes(q.toLowerCase()),
              ),
          ).slice(0, 10)
        : []);
    if (local.length || cached) drawResults(local);
    else output.append(el("p", "Searching…"));
    if (cached) return;
    timer = setTimeout(
      () => {
        if (!form.isConnected) return;
        safe(async () => {
          try {
            const found =
              kind === "songs"
                ? distinctTracks(await searchSongs(q))
                : await searchCollections(kind, q);
            if (gen !== generation || !form.isConnected) return;
            searchQuery = q;
            searchCache.set(cacheKey, found);
            if (searchCache.size > 40)
              searchCache.delete(searchCache.keys().next().value);
            output.replaceChildren();
            drawResults(found);
          } catch (e) {
            if (gen === generation) output.textContent = e.message;
          }
        })();
      },
      immediate ? 0 : 175,
    );
  }
  input.oninput = () => update(false);
  form.onsubmit = (e) => {
    e.preventDefault();
    update(true);
  };
  update(true);
}
function playControls(tracks, source) {
  const controls = el("div", null, "collectionControls");
  controls.append(
    actionRow("Play", "play", () => startQueue(tracks, 0, source)),
    actionRow("Shuffle", "shuffle", () =>
      startQueue(shuffle(tracks), 0, source),
    ),
  );
  return controls;
}
async function loadCollection(detail) {
  if (detail.loading) return;
  detail.loading = true;
  detail.error = "";
  if (page === "Collection") await render();
  try {
    const result = await collectionPage(detail.card, detail.page + 1);
    if (catalogDetail !== detail) return;
    const ids = new Set(detail.ids);
    for (const s of result.songs) ids.add(s.id);
    detail.more = result.hasMore && ids.size > detail.ids.size;
    detail.ids = ids;
    detail.tracks = distinctTracks([...detail.tracks, ...result.songs]);
    detail.page++;
    detail.total = result.total;
  } catch (e) {
    detail.error = e.message;
  } finally {
    detail.loading = false;
    if (catalogDetail === detail && page === "Collection") await render();
  }
}
function openCollection(card) {
  sheet.close();
  if (!$("#full").hidden) fullPlayer(false);
  const back = page === "Collection" ? catalogDetail?.back || "Search" : page;
  catalogDetail = {
    card,
    back,
    page: 0,
    ids: new Set(),
    tracks: [],
    more: true,
    loading: false,
    error: "",
    total: card.count || 0,
  };
  page = "Collection";
  window.scrollTo(0, 0);
  return loadCollection(catalogDetail);
}
function collectionView() {
  const detail = catalogDetail,
    card = detail.card;
  const back = btn("‹ " + detail.back, () => go(detail.back), "textAction");
  const hero = el("section", null, "catalogHero");
  const image = img(card.art ? card : detail.tracks[0]);
  if (card.kind === "artists") image.className = "artistPortrait";
  hero.append(
    image,
    el(
      "small",
      card.kind === "shared"
        ? "SHARED PLAYLIST"
        : card.kind.slice(0, -1).toUpperCase(),
      "eyebrow",
    ),
    el("h1", card.name),
    el("p", card.note),
  );
  view.replaceChildren(back, hero);
  const saved = library.data.catalog.some(
    (c) => c.kind === card.kind && c.id === card.id,
  );
  const actions = el("div", null, "collectionControls");
  if (card.kind === "shared") {
    actions.append(
      btn("Share playlist", () =>
        shareMusic("shared", card.ids.join(","), card.name),
      ),
    );
  } else
    actions.append(
      btn(
        saved
          ? "Saved ✓"
          : card.kind === "artists"
            ? "Follow artist"
            : "Save to library",
        async () => {
          await library.bookmark(card);
          await render();
        },
      ),
      btn("Share", () => shareMusic(card.kind, card.id, card.name)),
    );
  view.append(actions);
  if (card.kind === "artists") {
    const albums = el("section");
    view.append(albums);
    detail.releases ??= releases(card.id).catch(() => []);
    detail.releases.then((found) => {
      if (!albums.isConnected || !found.length) return;
      albums.append(el("h2", "Albums"));
      const strip = el("div", null, "shelf");
      for (const a of found) {
        const b = btn("", () => openCollection(a), "albumPlay");
        b.append(img(a), el("b", a.name));
        strip.append(b);
      }
      albums.append(strip);
    });
  }
  if (detail.tracks.length) {
    view.append(
      playControls(detail.tracks, card.name),
      el("h2", card.kind === "artists" ? "Top songs" : "Tracks"),
    );
    if (detail.total > detail.tracks.length)
      view.append(
        el(
          "p",
          `${detail.tracks.length} tracks loaded · ${detail.total} in the catalog`,
          "shelfNote",
        ),
      );
    rows(view, detail.tracks, "", card.name);
    warm(detail.tracks);
  }
  if (detail.loading) view.append(el("p", "Loading tracks…"));
  else if (detail.error)
    view.append(
      el("p", detail.error),
      btn("Retry", () => loadCollection(detail)),
    );
  else if (detail.more)
    view.append(btn("More tracks", () => loadCollection(detail), "item"));
  else if (!detail.tracks.length)
    view.append(el("p", "No tracks available in this collection."));
}
function libraryPage() {
  if (openList === "downloads") {
    view.append(
      btn("‹ Library", () => {
        openList = null;
        return render();
      }),
      el("h2", "Downloads"),
    );
    if (downloads.length) view.append(playControls(downloads, "Downloads"));
    rows(
      view,
      downloads,
      "Download a song from its menu to listen offline.",
      "Downloads",
    );
    return;
  }
  if (openList === "history") {
    view.append(
      btn("‹ Library", () => {
        openList = null;
        return render();
      }),
      el("h2", "Listening history"),
    );
    rows(
      view,
      distinctTracks(
        library.data.history
          .filter((e) => e.kind === "play")
          .map((e) => e.song),
      ),
      "Played songs appear here.",
      "History",
    );
    return;
  }
  if (openList === "favorites") {
    view.append(
      btn("‹ Collection", () => {
        openList = null;
        return render();
      }),
      el("h2", "Liked Songs"),
    );
    if (library.data.likes.length)
      view.append(playControls(library.data.likes, "Liked Songs"));
    rows(
      view,
      library.data.likes,
      "Tap ♡ on a song to start your collection.",
      "Liked Songs",
    );
    warm(library.data.likes);
    return;
  }
  const list = library.data.lists.find((x) => x.id === openList);
  if (list) {
    warm(list.tracks.map((t) => t.song));
    view.append(
      btn("‹ All playlists", () => {
        openList = null;
        return render();
      }),
      el("h2", list.name),
      btn("Rename", () => {
        showSheet("Rename playlist");
        nameForm("Playlist name", list.name, async (n) => {
          await library.rename(list, n);
          sheet.close();
          await render();
        });
      }),
    );
    const tracks = list.tracks.map((t) => t.song);
    if (tracks.length)
      view.append(
        btn("Share playlist", () =>
          shareMusic("shared", tracks.map((s) => s.id).join(","), list.name),
        ),
      );
    view.append(
      btn("Delete playlist", () => {
        showSheet("Delete " + list.name + "?");
        content.append(
          el("p", "Your liked songs will stay in your library."),
          btn("Delete playlist", async () => {
            await library.deleteList(list.id);
            openList = null;
            sheet.close();
            await render();
          }),
          btn("Cancel", () => sheet.close()),
        );
      }),
    );
    if (tracks.length) view.append(playControls(tracks, list.name));
    list.tracks.forEach(({ song }, i) => {
      const item = row(song, tracks, i, list.name);
      if (i > 0)
        item.append(
          btn("↑", async () => {
            const tracks = list.tracks;
            await library.track(
              list,
              song,
              i === 1
                ? tracks[0].position - 1024
                : (tracks[i - 2].position + tracks[i - 1].position) / 2,
            );
            await render();
          }),
        );
      item.append(
        btn("−", async () => {
          await library.track(list, song, null);
          await render();
        }),
      );
      view.append(item);
    });
    if (!list.tracks.length)
      view.append(el("p", "Use ⋯ on a song to add it here."));
    return;
  }
  const shortcuts = el("div", null, "libraryShortcuts");
  shortcuts.append(
    btn("Listening history", () => {
      openList = "history";
      return render();
    }),
    btn("Downloads", () => {
      openList = "downloads";
      return render();
    }),
  );
  view.append(shortcuts);
  if (library.data.catalog.length) {
    view.append(el("h2", "Saved music"));
    const grid = el("div", null, "catalogGrid");
    for (const c of library.data.catalog) {
      const b = btn("", () => openCollection(c), "collection");
      b.append(img(c), el("b", c.name), el("small", c.kind.slice(0, -1)));
      grid.append(b);
    }
    view.append(grid);
  }
  const favorites = btn(
    "",
    () => {
      openList = "favorites";
      return render();
    },
    "favorites",
  );
  favorites.append(
    el("small", "YOUR COLLECTION", "eyebrow"),
    el("strong", "Liked Songs"),
    el("span", `${library.data.likes.length} tracks   →`),
  );
  view.append(favorites, el("h2", "Your playlists"));
  const grid = el("div", null, "collectionGrid");
  const create = btn(
    "",
    () => {
      showSheet("Create playlist");
      nameForm("Playlist name", "", async (n) => {
        await library.create(n);
        sheet.close();
        await render();
      });
    },
    "collection newList",
  );
  create.append(
    el("span", "+", "coverPlaceholder"),
    el("b", "Create playlist"),
    el("small", "Start a collection"),
  );
  grid.append(create);
  library.data.lists.forEach((l) => {
    const card = btn(
      "",
      () => {
        openList = l.id;
        return render();
      },
      "collection",
    );
    card.append(
      l.tracks.length
        ? img(l.tracks[0].song)
        : el("span", "♫", "coverPlaceholder"),
      el("b", l.name),
      el("small", l.tracks.length + " tracks"),
    );
    grid.append(card);
  });
  view.append(grid);
  shelf("Recently saved", library.data.likes.slice(0, 8));
}
function slider(parent, label, value, min, max, onChange, unit) {
  const wrap = el("label"),
    name = el("span", label),
    input = el("input"),
    out = el("output", value + unit);
  input.type = "range";
  input.min = min;
  input.max = max;
  input.value = value;
  input.oninput = () => {
    const n = Number(input.value);
    out.textContent = n + unit;
    onChange(n);
    savePrefs();
  };
  wrap.append(name, input, out);
  parent.append(wrap);
}
function settings() {
  const profile = el("section", null, "profilePanel");
  profile.append(
    el("small", "LISTENER PROFILE", "eyebrow"),
    el("strong", library.user ? "Your account" : "Guest listener"),
  );
  if (library.user)
    profile.append(
      el("p", library.user.email),
      btn("Sign out", async () => {
        const { error } = await cloud.auth.signOut();
        if (error) throw error;
      }),
    );
  else if (cloud)
    profile.append(
      btn("Continue with Google", signIn, "item"),
      el(
        "p",
        "Guest library stays on this device. Sign in for a synced library.",
      ),
    );
  if (!cloud)
    profile.append(el("p", "Guest listening · saved on this device."));
  const studio = el("div", null, "studioGrid");
  for (const [title, icon, sub] of [
    ["Equalizer", "▂▆▄▇", "6-band tone control"],
    ["Volume Booster", "◉", prefs.boost + "% · peak protected"],
  ]) {
    const card = btn("", () => go(title), "studio");
    card.append(el("i", icon), el("b", title), el("small", sub));
    studio.append(card);
  }
  view.append(profile, el("h2", "Sound studio"));
  const credit = el("a", "Developed by Alfaaz Ahad · @alfaazahad", "item");
  credit.href = "https://www.instagram.com/alfaazahad/";
  view.append(credit);
  const neutral =
    sound.direct || (prefs.boost === 100 && prefs.eq.every((v) => v === 0));
  const signal = el("section", null, "signalPanel");
  signal.append(
    el("small", "PLAYBACK SIGNAL", "eyebrow"),
    el("h2", neutral ? "Original stereo" : "Tuned sound"),
    el(
      "p",
      neutral
        ? "Flat EQ · unity gain · original dynamics"
        : "EQ headroom and peak protection active",
    ),
  );
  if (!neutral)
    signal.append(
      btn(
        "Restore original sound",
        () => {
          prefs.boost = 100;
          prefs.eq = bands.map(() => 0);
          savePrefs();
          return render();
        },
        "textAction",
      ),
    );
  view.append(signal);
  if (isIOS) {
    view.append(
      el(
        "p",
        sound.direct
          ? "Background playback is on. EQ and Volume Booster are bypassed so music can continue when you lock your iPhone."
          : "Foreground effects are on. iOS may pause audio when you lock your iPhone.",
      ),
      btn(
        sound.direct
          ? "Switch to EQ & Booster"
          : "Switch to background playback",
        () => {
          showSheet("Switch playback mode?");
          content.append(
            el("p", "This restarts the player and stops the current song."),
            btn(
              "Switch and restart",
              () => {
                prefs.iosForegroundEffects = sound.direct;
                savePrefs();
                location.reload();
              },
              "item",
            ),
          );
        },
        "item",
      ),
    );
  }
  if (!sound.direct) view.append(studio);
  view.append(el("h2", "Playback"));
  const label = el("label", "Sound quality  "),
    select = el("select");
  for (const [v, t] of [
    [320, "Lossless"],
    [160, "Super High"],
    [96, "High"],
    [48, "Data Saver"],
  ])
    select.add(new Option(t, v, false, v === prefs.quality));
  select.onchange = () => {
    prefs.quality = Number(select.value);
    savePrefs();
    notice("Applies from the next track");
  };
  label.append(select);
  label.className = "preference";
  view.append(
    label,
    el(
      "p",
      "Highest available stream up to the selected preset. Audio is compressed.",
    ),
  );
  const auto = el("label", "Personalized autoplay  "),
    check = el("input");
  check.type = "checkbox";
  check.checked = prefs.autoplay;
  check.onchange = () => {
    prefs.autoplay = check.checked;
    if (!check.checked) radio = false;
    savePrefs();
    persistSession();
    if (current) prepareSuggestions();
  };
  auto.append(check);
  auto.className = "preference";
  view.append(auto);
  const hidden = discovery.songs("hidden");
  if (hidden.length)
    view.append(
      btn(
        `Hidden from recommendations · ${hidden.length}`,
        () => {
          showSheet("Hidden on this device");
          for (const s of hidden)
            content.append(
              actionRow(`Allow ${s.name} · ${s.artist}`, "add", async () => {
                discovery.unhide(s);
                sheet.close();
                daily = null;
                await render();
                notice("Allowed in future picks");
              }),
            );
        },
        "item",
      ),
    );
  if (library.syncError)
    view.append(btn("Retry library sync", () => account(library.user), "item"));
}
async function render() {
  const version = ++renderVersion;
  view.replaceChildren(
    el(
      "small",
      {
        Home: "LISTEN NOW",
        Library: "YOUR SPACE",
        Settings: "PREFERENCES",
        Search: "EXPLORE",
      }[page] || "SOUND STUDIO",
      "eyebrow",
    ),
    el("h1", page),
  );
  document.querySelectorAll("[data-page]").forEach((b) => {
    b.classList.toggle("active", b.dataset.page === page);
    if (b.dataset.page === page) b.setAttribute("aria-current", "page");
    else b.removeAttribute("aria-current");
  });
  if (page === "Home") {
    const loading = el("p", "Finding your music…", "mixLoading");
    view.append(loading);
    try {
      await home(version);
    } catch (e) {
      if (version === renderVersion)
        view.append(el("p", e.message), btn("Retry", render));
    } finally {
      loading.remove();
    }
  }
  if (page === "Search") searchPage();
  if (page === "Collection" && catalogDetail) collectionView();
  if (page === "Library") libraryPage();
  if (page === "Settings") settings();
  if (page === "Equalizer" || page === "Volume Booster") {
    view.append(btn("‹ Settings", () => go("Settings")));
    const box = el("div", null, "sliders card");
    view.append(box);
    if (page === "Equalizer") {
      box.classList.add("eqRack");
      bands.forEach((f, i) =>
        slider(
          box,
          f >= 1000 ? f / 1000 + " kHz" : f + " Hz",
          prefs.eq[i],
          -12,
          12,
          (v) => (prefs.eq[i] = v),
          " dB",
        ),
      );
      view.append(
        btn("Reset to flat", () => {
          prefs.eq = bands.map(() => 0);
          savePrefs();
          return render();
        }),
      );
    } else {
      box.classList.add("boostDial");
      slider(
        box,
        "Boost",
        prefs.boost,
        100,
        200,
        (v) => (prefs.boost = v),
        "%",
      );
      view.append(
        el(
          "p",
          "Peak protection stays on. Actual loudness depends on the track and your speakers.",
        ),
      );
    }
  }
}
function go(p) {
  page = p;
  openList = null;
  window.scrollTo(0, 0);
  return render();
}
document
  .querySelectorAll("[data-page]")
  .forEach((b) => (b.onclick = safe(() => go(b.dataset.page))));
$("#settings").onclick = safe(() => go("Settings"));
async function account(user) {
  const version = ++libraryVersion,
    candidate = new Library(user);
  try {
    await candidate.load();
  } catch {
    candidate.syncError = true;
  }
  if (version !== libraryVersion) return;
  if (library.user?.id !== candidate.user?.id) {
    persistSession();
    sessionLoaded = false;
    playVersion++;
    sourceVersion = -1;
    media.pause();
    media.removeAttribute("src");
    media.load();
    if (!$("#full").hidden) fullPlayer(false);
    sheet.close();
    $("#mini").hidden = true;
    suggestions = null;
    current = null;
    recent = [];
    queue = [];
    manualQueue = [];
    past = [];
    resumeAt = 0;
    listenEvent = null;
    mixer.cache.clear();
    searchCache.clear();
    searchQuery = "";
    searchKind = "songs";
    catalogDetail = null;
    if (page === "Collection") page = "Search";
    discovery = listenerMemory(candidate.user?.id);
  }
  library = candidate;
  if (candidate.syncError)
    notice("Cloud library unavailable. Showing this device’s copy.");
  if (!sessionLoaded) {
    sessionLoaded = true;
    restoreSession();
  } else if (current && !media.paused) prepareSuggestions();
  daily = null;
  openList = null;
  syncLike();
  await render();
}
window.alfynixLogin = safe(callback);
window.alfynixBack = () => {
  if (sheet.open) sheet.close();
  else if (!$("#full").hidden) fullPlayer(false);
  else if (page !== "Home") go("Home");
  else return false;
  return true;
};
async function init() {
  await downloadsReady;
  const params = new URLSearchParams(location.search);
  if (params.has("code") || params.has("error")) {
    history.replaceState(null, "", location.pathname);
    if (params.has("code")) await safe(callback)(params.get("code"));
    else notice(params.get("error_description") || "Sign-in cancelled.");
  }
  const auth = await cloud?.auth.getSession();
  const initial = account(auth?.data.session?.user || null);
  cloud?.auth.onAuthStateChange((event, session) => {
    if (
      event === "SIGNED_OUT" ||
      (event === "SIGNED_IN" && session?.user.id !== library.user?.id)
    )
      setTimeout(
        safe(() => account(session?.user || null)),
        0,
      );
  });
  window.AlfynixAndroid?.initialized();
  document.addEventListener("visibilitychange", () => {
    sleepCheck();
    if (document.hidden) persistSession();
    else exposeSuggestions();
    if (!document.hidden && page === "Home" && daily?.date !== dayKey())
      safe(render)();
  });
  window.addEventListener("pagehide", persistSession);
  if (
    "serviceWorker" in navigator &&
    !window.AlfynixAndroid &&
    import.meta.env.PROD
  )
    navigator.serviceWorker.register("/sw.js").catch(() => {});
  await initial;
  const fragment = new URLSearchParams(location.hash.slice(1));
  if (fragment.has("tracks")) {
    const ids = [
      ...new Set(
        fragment
          .get("tracks")
          .split(",")
          .filter((id) => /^[\w-]{1,90}$/.test(id)),
      ),
    ];
    if (ids.length) {
      await openCollection({
        kind: "shared",
        id: "shared",
        ids,
        count: ids.length,
        name: fragment.get("list")?.slice(0, 100) || "Shared playlist",
        note: "Playlist shared with you",
        art: "",
      });
      return;
    }
  }
  for (const kind of ["song", "artists", "albums", "playlists"]) {
    const id = params.get(kind);
    if (!id || !/^[\w-]{1,90}$/.test(id)) continue;
    if (kind === "song") {
      const s = await details(id);
      showSheet(s.name);
      content.append(
        img(s),
        el("p", s.artist),
        btn("Play song", () => {
          sheet.close();
          return startQueue([s], 0, "Shared song");
        }),
      );
    } else await openCollection(await sharedCard(kind, id));
    break;
  }
}
for (const b of document.querySelectorAll("[data-icon]"))
  b.prepend(icon(b.dataset.icon));
playing();
syncLike();
safe(init)();
repeatLabel();
sleepCheck();
setTimeout(() => {
  $("#splash").classList.add("dismissing");
  setTimeout(() => $("#splash")?.remove(), 300);
}, 650);
