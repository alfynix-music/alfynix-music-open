import {
  artistNames,
  distinctTracks,
  sameRecording,
  snapshot,
} from "./recordings.js";
import { leadCredit, rank, taste, tasteArtists } from "./recommendations.js";

const DAY = 86400000;
const retention = {
  shown: { age: 2 * DAY, limit: 450 },
  started: { age: 7 * DAY, limit: 160 },
  hidden: { age: Infinity, limit: 1000 },
};

// Shown recommendations and started songs are different signals: a card the
// listener didn't play should rotate out, not teach us they dislike its artist.
export class DiscoveryMemory {
  constructor(owner, storage) {
    this.key = "alfynix-discovery:1:" + (owner || "guest");
    this.storage = storage;
    this.fallback = {};
  }
  read() {
    try {
      return JSON.parse(this.storage?.getItem(this.key)) || this.fallback;
    } catch {
      return this.fallback;
    }
  }
  save(state) {
    this.fallback = state;
    try {
      this.storage?.setItem(this.key, JSON.stringify(state));
    } catch {
      this.storage = null;
    }
  }
  entries(kind, now = Date.now(), state = this.read()) {
    return (state[kind] || []).filter(
      (e) => e.song?.id && now - e.at < retention[kind].age,
    );
  }
  songs(kind) {
    return this.entries(kind).map((e) => e.song);
  }
  blocked() {
    const state = this.read(),
      now = Date.now();
    return Object.keys(retention).flatMap((kind) =>
      this.entries(kind, now, state).map((e) => e.song),
    );
  }
  mark(kind, tracks, now = Date.now()) {
    if (!tracks.length) return;
    const state = this.read();
    const incoming = distinctTracks(tracks).map((song) => ({
      song: snapshot(song),
      at: now,
    }));
    const all = [...incoming, ...this.entries(kind, now, state)];
    const keep = new Set(
      distinctTracks(all.map((e) => e.song)).slice(0, retention[kind].limit),
    );
    state[kind] = all.filter((e) => keep.has(e.song));
    this.save(state);
  }
  unhide(song) {
    const state = this.read();
    state.hidden = this.entries("hidden", Date.now(), state).filter(
      (e) => !sameRecording(e.song, song),
    );
    this.save(state);
  }
  nextRound(surface) {
    const state = this.read();
    const round = Number(state[surface]) || 0;
    state[surface] = round + 1;
    this.save(state);
    return round;
  }
}

const starterQueries = [
  "Indie India",
  "Punjabi hits",
  "English pop",
  "Tamil hits",
  "Acoustic Hindi",
  "R&B hits",
  "Telugu hits",
  "Bollywood dance",
];
function savedTracks(library) {
  return distinctTracks(
    library.lists.flatMap((list) => list.tracks.map((t) => t.song)),
  );
}
export function mixSeeds(library, hidden = []) {
  const saved = savedTracks(library);
  const skips = library.history
    .slice(0, 12)
    .filter((e) => e.kind === "skip")
    .map((e) => e.song);
  const songs = distinctTracks(
    [
      ...library.history.filter((e) => e.kind === "play").map((e) => e.song),
      ...library.likes,
      ...saved,
    ],
    [...hidden, ...skips],
  );
  if (!songs.length) return [];
  const profile = taste(
    library.likes,
    library.history,
    saved,
    null,
    Date.now(),
  );
  const strength = (s) =>
    Math.max(0, ...tasteArtists(s).map((a) => profile.artist.get(a) || 0));
  // Anchor on the latest positive listen; pull the other pools from durable
  // favorites, not just the next few songs from the same listening session.
  const ordered = [
    songs[0],
    ...songs.slice(1).sort((a, b) => strength(b) - strength(a)),
  ];
  const artists = new Set();
  return ordered
    .filter((s) => {
      const artist = leadCredit(s).name.toLowerCase();
      if (!artist || artists.has(artist)) return false;
      artists.add(artist);
      return true;
    })
    .slice(0, 8);
}

export function selectMix(
  batches,
  { library, seed, round, date, surface, excluded },
) {
  const personalPriority = new Map(),
    discoveryPriority = new Map();
  const sources = {
    related: 3,
    artist: 2,
    taste: 2,
    community: 4,
    explore: 0.5,
  };
  const candidates = [];
  for (const { source, tracks } of batches) {
    const withinSource = new Set();
    for (const [index, s] of tracks.entries()) {
      if (!s?.links?.length || withinSource.has(s.id)) continue;
      withinSource.add(s.id);
      candidates.push(s);
      const order = 1 / (1 + index / 8);
      personalPriority.set(
        s.id,
        Math.min(
          6,
          (personalPriority.get(s.id) || 0) + sources[source] + order,
        ),
      );
      discoveryPriority.set(
        s.id,
        Math.max(
          discoveryPriority.get(s.id) || 0,
          source === "explore" ? 3 + order : order,
        ),
      );
    }
  }
  const options = {
    saved: savedTracks(library),
    excluded,
    priority: personalPriority,
    limit: surface === "home" ? 7 : 8,
  };
  const salt = `${date}/${surface}/${round}/${seed?.id || ""}`;
  const picks = rank(
    candidates,
    library.likes,
    library.history,
    salt,
    seed,
    options,
  );
  const discover =
    surface !== "home"
      ? []
      : rank(candidates, library.likes, library.history, salt, seed, {
          ...options,
          limit: 6,
          explore: true,
          excluded: [...excluded, ...picks],
          priority: discoveryPriority,
        });
  return { picks, discover };
}

// Fetch several genuinely different candidate pools. Search pages start at
// one on this provider (zero repeats page one). Broaden only when necessary.
export class MixBuilder {
  constructor(api) {
    this.api = api;
    this.cache = new Map();
  }
  cached(key, load) {
    const hit = this.cache.get(key);
    if (hit && hit.until > Date.now()) return hit.promise;
    const entry = { until: Date.now() + 5 * 60 * 1000, promise: load() };
    this.cache.set(key, entry);
    entry.promise.catch(() => {
      if (this.cache.get(key) === entry) this.cache.delete(key);
    });
    if (this.cache.size > 80) this.cache.delete(this.cache.keys().next().value);
    return entry.promise;
  }
  async build({
    library,
    seed,
    anchors,
    round,
    date,
    surface,
    blocked,
    active,
  }) {
    const page = 1 + (round % 5);
    const day = Math.floor(Date.parse(date + "T12:00:00Z") / DAY) || 0;
    const topic = (i) =>
      starterQueries[(day + round + i) % starterQueries.length];
    const altSeeds = anchors.filter((s) => !sameRecording(s, seed));
    const alternate = altSeeds[round % Math.max(1, altSeeds.length)];
    const query = (q, p) =>
      this.cached(`q:${q}:${p}`, () => this.api.search(q, p));
    const near = (s) => this.cached("r:" + s.id, () => this.api.related(s.id));
    const byArtist = (credit, p) =>
      this.cached(`a:${credit.id || credit.name}:${p}`, () =>
        this.api.artist(credit, p),
      );
    const language =
      seed?.language || anchors.find((s) => s.language)?.language;
    const explore = language
      ? `${language} ${["hits", "indie", "love songs", "dance"][round % 4]}`
      : topic(3);
    const waves = seed
      ? [
          ["related", near(seed)],
          ["artist", byArtist(leadCredit(seed, round), page)],
          ["explore", query(explore, page)],
        ]
      : [
          ["artist", query(topic(0), page)],
          ["explore", query(topic(2), page)],
          ["explore", query(topic(4), page)],
        ];
    if (alternate) waves.push(["taste", near(alternate)]);
    if (seed)
      waves.push([
        "community",
        this.cached("listeners:" + seed.id, () => this.api.neighbors(seed.id)),
      ]);
    const batches = [];
    const goal = surface === "home" ? 13 : 8;
    let reachable = false;
    async function collect(requests) {
      let finish,
        timer,
        accepting = true;
      const enough = new Promise((resolve) => {
        finish = resolve;
      });
      const all = Promise.allSettled(
        requests.map(async ([source, task]) => {
          const tracks = await task;
          if (!accepting || !active()) return;
          if (source !== "community" || tracks.length) reachable = true;
          batches.push({ source, tracks });
          // Leave a short window for corroborating pools. One stalled optional
          // source must not hold up a full radio queue until its network timeout.
          if (!timer && tracks.length) {
            const slate = select();
            if (slate.picks.length + slate.discover.length >= goal)
              timer = setTimeout(finish, 650);
          }
        }),
      );
      await Promise.race([all, enough]);
      accepting = false;
      clearTimeout(timer);
    }
    const select = () =>
      selectMix(batches, {
        library,
        seed,
        round,
        date,
        surface,
        excluded: blocked(),
      });
    await collect(waves);
    if (!active()) return null;
    let slate = select();
    if (slate.picks.length + slate.discover.length < goal) {
      const other = batches
        .flatMap((b) => b.tracks)
        .find(
          (s) =>
            s.id !== seed?.id &&
            (!seed || artistNames(s)[0] !== artistNames(seed)[0]),
        );
      const deeper = [["explore", query(explore, page + 2)]];
      if (other) deeper.push(["related", near(other)]);
      if (seed || alternate)
        deeper.push([
          "artist",
          byArtist(leadCredit(alternate || seed, round + 1), page + 2),
        ]);
      else deeper.push(["taste", query(topic(6), page + 1)]);
      await collect(deeper);
      if (!active()) return null;
      slate = select();
    }
    if (!reachable) throw Error("The music catalog is unavailable. Try again.");
    return slate;
  }
}
