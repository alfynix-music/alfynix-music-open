import {
  artistNames,
  baseTitle,
  distinctTracks,
  normalizeName,
} from "./recordings.js";
export { distinctTracks } from "./recordings.js";

const DAY = 86400000;
export function tasteArtists(song) {
  const singers = song.credits?.filter((c) => c.vocal);
  return singers?.length
    ? singers.map((c) => normalizeName(c.name))
    : artistNames(song);
}
export function leadCredit(song, offset = 0) {
  const singers = song.credits?.filter((c) => c.vocal);
  const list = singers?.length ? singers : song.credits;
  return list?.length
    ? list[offset % list.length]
    : { name: song.artist?.split(",")[0]?.trim() || "" };
}
function jitter(key) {
  let h = 2166136261;
  for (const c of key) h = Math.imul(h ^ c.charCodeAt(0), 16777619);
  return (h >>> 0) / 2 ** 32;
}
export function taste(likes, history, saved, playing, now) {
  const artist = new Map(),
    language = new Map();
  function add(s, weight) {
    const names = tasteArtists(s);
    for (const a of names)
      artist.set(a, (artist.get(a) || 0) + weight / Math.sqrt(names.length));
    if (s.language)
      language.set(
        s.language,
        (language.get(s.language) || 0) + (weight < 0 ? weight * 0.2 : weight),
      );
  }
  likes.forEach((s) => add(s, 4));
  saved.slice(0, 150).forEach((s) => add(s, 2));
  // Half life of two weeks. Older Android/guest events without a timestamp
  // retain their original newest-first ordering rather than becoming invalid.
  history.slice(0, 100).forEach((e, i) => {
    const decay =
      e.at > 0
        ? Math.pow(0.5, Math.max(0, now - e.at) / (14 * DAY))
        : 1 / (1 + i / 16);
    add(e.song, (e.kind === "skip" ? -6 : e.completed ? 4 : 2) * decay);
  });
  if (playing) add(playing, 3);
  return { artist, language };
}
export function rank(
  songs,
  likes,
  history,
  seed,
  playing = null,
  options = {},
) {
  const {
    saved = [],
    excluded = [],
    priority = new Map(),
    explore = false,
    limit = 16,
    now = Date.now(),
  } = options;
  const profile = taste(likes, history, saved, playing, now);
  const omit = [
    ...excluded,
    ...likes,
    ...saved,
    ...history.map((e) => e.song),
    ...(playing ? [playing] : []),
  ];
  const titles = new Set(omit.map(baseTitle).filter(Boolean));
  const candidates = distinctTracks(songs, omit).filter(
    (s) => !titles.has(baseTitle(s)),
  );
  const scored = candidates.map((song) => {
    const names = tasteArtists(song);
    const affinity =
      names.reduce((s, a) => s + (profile.artist.get(a) || 0), 0) /
      Math.max(1, names.length);
    const language = profile.language.get(song.language) || 0;
    const familiar = 5 * Math.tanh(affinity / 6);
    const score =
      (priority.get(song.id) || 0) +
      (explore && familiar > 0 ? familiar * 0.15 : familiar) +
      (explore && !names.some((a) => profile.artist.has(a)) ? 1.7 : 0) +
      1.4 * Math.tanh(language / 10) +
      jitter(seed + song.id);
    return {
      song,
      names,
      score,
      title: baseTitle(song),
      cover: song.art || song.albumId,
    };
  });
  const chosen = [],
    counts = new Map(),
    covers = new Set([playing?.art || playing?.albumId].filter(Boolean));
  while (chosen.length < limit && scored.length) {
    // A phone shows only a few covers at once. Different songs on the seed
    // album are valid, but shouldn't make the first screen look like copies.
    const varyCovers =
      chosen.length < 3 && scored.some((s) => s.cover && !covers.has(s.cover));
    let best = 0,
      high = -Infinity;
    for (let i = 0; i < scored.length; i++) {
      const { cover, names, score } = scored[i];
      if (varyCovers && cover && covers.has(cover)) continue;
      const frequency = Math.max(0, ...names.map((n) => counts.get(n) || 0));
      const consecutive =
        chosen.length && names.some((n) => chosen.at(-1).names.includes(n));
      const adjusted =
        score -
        frequency * 1.8 -
        (consecutive ? 2.5 : 0) -
        (covers.has(cover) ? 1.5 : 0);
      if (adjusted > high) {
        high = adjusted;
        best = i;
      }
    }
    const [pick] = scored.splice(best, 1);
    chosen.push(pick);
    if (pick.title) {
      for (let i = scored.length - 1; i >= 0; i--)
        if (scored[i].title === pick.title) scored.splice(i, 1);
    }
    for (const n of pick.names) counts.set(n, (counts.get(n) || 0) + 1);
    if (pick.cover) covers.add(pick.cover);
  }
  return chosen.map((p) => p.song);
}
