import test from "node:test";
import assert from "node:assert/strict";
import { distinctTracks, rank } from "../src/recommendations.js";
import { audioKey, distinctPicks, snapshot } from "../src/recordings.js";
import {
  DiscoveryMemory,
  MixBuilder,
  mixSeeds,
  selectMix,
} from "../src/discovery.js";
const song = (id, name, artist, url) => ({
  id,
  name,
  artist,
  links: [{ url }],
});
const seed = song("a", "Believer", "Imagine Dragons", "stream-a");
const alias = song("b", "BELIEVER (Remastered)", "Imagine Dragons", "stream-b");
const mirror = song("c", "Bonus track", "Other", "stream-a");
const birds = song("d", "Birds", "Imagine Dragons, Elisa", "stream-d");
test("Next skips duplicate IDs, remasters and relabelled audio", () => {
  assert.deepEqual(
    distinctTracks([seed, alias, mirror, birds, birds], [seed]),
    [birds],
  );
  assert.deepEqual(distinctTracks([seed, alias, mirror], [seed]), []);
});
test("rank removes saved, skipped and played recordings and recognizes shared artists", () => {
  const unrelated = song("e", "Track E", "Other", "stream-e");
  const skip = song("f", "Track F", "Other", "stream-f");
  assert.deepEqual(
    rank(
      [alias, mirror, birds, unrelated, skip],
      [seed],
      [{ song: skip, kind: "skip" }],
      "today",
      seed,
    ),
    [birds, unrelated],
  );
});

test("single/album releases with reordered or missing credits collapse, including legacy snapshots", () => {
  const single = song(
    "single",
    "Apna Bana Le (From “Bhediya”)",
    "Amitabh Bhattacharya, Sachin-Jigar, Arijit Singh",
    "single-link",
  );
  const album = song(
    "album",
    "Apna Bana Le",
    "Arijit Singh, Sachin-Jigar",
    "album-link",
  );
  const remaster = song(
    "new",
    "APNA BANA LE – Remastered 2025",
    "Sachin-Jigar",
    "remaster-link",
  );
  assert.deepEqual(distinctTracks([single, album, remaster]), [single]);
  assert.deepEqual(distinctTracks([album, remaster], [snapshot(single)]), []);
});

test("a late bridging release excludes an earlier alias, even across quality, host and signed URL changes", () => {
  const hash = "0bce5cd9981bd1240a3204b567c89def";
  const original = song(
    "1",
    "Original",
    "Arijit",
    `https://audio.example/a/${hash}.m4a`,
  );
  const reissue = song(
    "2",
    "Changed title",
    "Various artists",
    `https://audio.example/b/${hash}.m4a`,
  );
  original.audioKey=hash;
  reissue.audioKey=hash;
  const bridge = { ...reissue, artist: "Singer", name: "Other name" };
  const alternate = song("3", "Other name", "Singer", "other-stream");
  assert.equal(reissue.audioKey, snapshot(original).audioKey);
  assert.deepEqual(
    distinctTracks([alternate, bridge, reissue], [snapshot(original)]),
    [],
  );
});

test("one title per discovery surface, while different singers remain independently searchable", () => {
  const cover = song("cover", "Believer (Acoustic)", "Singer B", "cover-url");
  assert.deepEqual(distinctTracks([seed, cover]), [seed, cover]);
  assert.deepEqual(distinctPicks([seed, cover, birds]), [seed, birds]);
  assert.deepEqual(distinctPicks([cover, birds], [seed]), [birds]);
});

const blank = () => ({ likes: [], history: [], lists: [] });
function storage() {
  const values = new Map();
  return {
    getItem: (k) => values.get(k) || null,
    setItem: (k, v) => values.set(k, v),
  };
}
test("issued picks survive reopening; expiry, explicit hiding and accounts have separate scopes", () => {
  const disk = storage(),
    now = Date.now(),
    hour = 3600000;
  const a = new DiscoveryMemory("a", disk);
  a.mark("shown", [seed], now - 47 * hour);
  a.mark("started", [birds], now - 72 * hour);
  a.mark("hidden", [mirror], now - 100 * hour);
  const reopened = new DiscoveryMemory("a", disk);
  assert.equal(reopened.nextRound("radio"), 0);
  assert.equal(a.nextRound("radio"), 1);
  assert.equal(reopened.entries("shown", now + 2 * hour).length, 0);
  assert.deepEqual(distinctTracks([alias, birds], reopened.blocked()), []);
  assert.equal(new DiscoveryMemory("b", disk).blocked().length, 0);
  reopened.unhide(mirror);
  assert.equal(a.songs("hidden").length, 0);
});

test("Home, Discover, successive radio batches and queued songs share one no-repeat budget", () => {
  const pool = Array.from({ length: 65 }, (_, n) => ({
    ...song(String(n), "Track " + n, "Artist " + (n % 9), "url-" + n),
    albumId: "album-" + (n % 10),
  }));
  const library = blank();
  library.lists = [{ tracks: [{ song: pool[63] }] }];
  library.history = [{ song: pool[62], kind: "skip" }];
  const batches = [
    { source: "related", tracks: pool },
    { source: "community", tracks: [pool[64]] },
  ];
  const memory = new DiscoveryMemory("test", storage());
  const excluded = [pool[61]];
  for (const [i, surface] of ["home", "radio", "radio", "home"].entries()) {
    const mix = selectMix(batches, {
      library,
      seed,
      round: i,
      date: "2026-12-01",
      surface,
      excluded: [...excluded, ...memory.blocked()],
    });
    const allocated = [...mix.picks, ...mix.discover];
    assert.equal(allocated.length, surface === "home" ? 13 : 8);
    assert.equal(
      distinctPicks(allocated, [
        ...excluded,
        ...memory.blocked(),
        pool[62],
        pool[63],
      ]).length,
      allocated.length,
    );
    memory.mark("shown", allocated);
  }
});

test("broaden a depleted artist pool instead of recycling; one failed source is not fatal", async () => {
  const fresh = song("fresh", "Something new", "Singer C", "fresh-url");
  const pages = [];
  const api = {
    search: async () => [alias],
    related: async () => [alias],
    neighbors: async () => {
      throw Error("unavailable");
    },
    artist: async (_, p) => {
      pages.push(p);
      return p > 1 ? [fresh] : [alias];
    },
  };
  const builder = new MixBuilder(api),
    library = blank();
  library.likes = [seed];
  const options = {
    library,
    seed,
    anchors: mixSeeds(library),
    round: 0,
    date: "2026-12-01",
    surface: "radio",
    blocked: () => [],
    active: () => true,
  };
  assert.deepEqual((await builder.build(options)).picks, [fresh]);
  assert.deepEqual(pages, [1, 3]);
  assert.deepEqual(
    (await builder.build({ ...options, blocked: () => [fresh] })).picks,
    [],
  );
  assert.equal(await builder.build({ ...options, active: () => false }), null);
});

test("radio leads with distinct artwork before other tracks from the same album", () => {
  const source = { ...seed, art: "cover-a" };
  const sibling = { ...birds, art: "cover-a" };
  const different = {
    ...song("x", "A different song", "Other", "stream-x"),
    art: "cover-b",
  };
  const picks = rank([sibling, different], [seed], [], "today", source);
  assert.deepEqual(picks, [different, sibling]);
});

test("aggregate listener matches contribute playable candidates; missing population doesn't invent tracks", () => {
  const library = blank();
  const groups = [
    { source: "community", tracks: [birds] },
    { source: "related", tracks: [alias] },
  ];
  const opts = {
    library,
    seed,
    round: 0,
    date: "2026-12-01",
    surface: "radio",
    excluded: [],
  };
  assert.deepEqual(selectMix(groups, opts).picks, [birds]);
  assert.deepEqual(selectMix(groups.slice(1), opts).picks, []);
});
