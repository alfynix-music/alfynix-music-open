// Provider IDs identify releases. A single recording can have several release
// IDs, artist credit orders, CDN hosts, signed URLs and bitrate variants.
export const normalizeName = (value) =>
  String(value || "")
    .normalize("NFKC")
    .toLowerCase()
    .replace(/[^\p{L}\p{M}\p{N}]+/gu, " ")
    .trim();

export function artistNames(song) {
  const names = song.credits?.length
    ? song.credits.map((c) => c.name)
    : String(song.artist || "").split(/,|\s+&\s+|\s+(?:feat\.?|ft\.)\s+/i);
  return [
    ...new Set(
      names
        .map(normalizeName)
        .filter(
          (name) =>
            name && name !== "unknown artist" && name !== "various artists",
        ),
    ),
  ];
}

export function audioKey(url) {
  // Query parameters can identify different recordings. Keep the full URL;
  // catalogs can supply an explicit audioKey when several renditions match.
  return url || undefined;
}

export function snapshot(s) {
  const { id, name, artist, art, credits, language, album, albumId, duration } =
    s;
  return {
    id,
    name,
    artist,
    art,
    credits,
    language,
    album,
    albumId,
    duration,
    audioKey: s.audioKey || audioKey(s.links?.[0]?.url),
  };
}

export function baseTitle(s) {
  return (
    normalizeName(
      String(s.name || "")
        .replace(
          /\s*[(\[]\s*(?:from\b|feat\b|ft\b|with\b|[^)\]]*(?:remaster|mix\b|version\b|edition\b|edit\b|acoustic|karaoke|instrumental|lo-?fi|reprise|live\b|original soundtrack|sped up|slowed|reverb|dolby|eclipsa))[^)\]]*[)\]]/gi,
          "",
        )
        .replace(
          /\s+[-–—]\s+(?:from\b|remaster|acoustic|karaoke|instrumental|lo-?fi|live\b|reprise|slowed|sped up|.*\b(?:version|mix|edit|edition)\b).*$/i,
          "",
        )
        .replace(
          /\s*\|\s*(?:coke studio|mtv unplugged|official (?:audio|video)|lyric video)\b.*$/i,
          "",
        )
        .replace(
          /\s+(?:(?:feat|ft)\.\s+.*|eclipsa audio|dolby atmos|acoustic|unplugged|instrumental|karaoke|reprise|lo[- ]?fi(?: flip)?|sped up|slowed(?: and reverb)?)$/i,
          "",
        ),
    ) || normalizeName(s.name)
  );
}

function recordingKeys(s) {
  const keys = [];
  if (s.id) keys.push("id:" + s.id);
  const title = baseTitle(s);
  if (title) {
    for (const artist of artistNames(s)) keys.push(`title:${title}|${artist}`);
    for (const credit of s.credits || [])
      if (credit.id) keys.push(`credit:${title}|${credit.id}`);
    if (s.albumId && s.duration)
      keys.push(`album:${title}|${s.albumId}|${s.duration}`);
  }
  if (s.audioKey) keys.push("audio:" + s.audioKey);
  for (const { url } of s.links || []) {
    if (!url) continue;
    const key = audioKey(url);
    keys.push(key ? "audio:" + key : "url:" + url);
  }
  return keys;
}

export function sameRecording(a, b) {
  if (!a || !b) return false;
  const keys = new Set(recordingKeys(a));
  return recordingKeys(b).some((k) => keys.has(k));
}

export function distinctTracks(tracks, excluded = []) {
  // Join aliases before choosing representatives. A release that matches A
  // by credit and B by stream must suppress B even when it arrives after B.
  const all = [...excluded, ...tracks],
    parent = all.map((_, i) => i);
  const byKey = new Map();
  function root(i) {
    while (parent[i] !== i) {
      parent[i] = parent[parent[i]];
      i = parent[i];
    }
    return i;
  }
  all.forEach((s, i) => {
    for (const key of recordingKeys(s)) {
      const match = byKey.get(key);
      if (match === undefined) byKey.set(key, i);
      else parent[root(i)] = root(match);
    }
  });
  const used = new Set(excluded.map((_, i) => root(i)));
  return tracks.filter((_, i) => {
    const group = root(i + excluded.length);
    if (used.has(group)) return false;
    used.add(group);
    return true;
  });
}

// Two unrelated artists can have a song with the same title. Both remain
// searchable and saveable; discovery should still spend that slot on variety.
export function distinctPicks(tracks, excluded = []) {
  const titles = new Set(excluded.map(baseTitle).filter(Boolean));
  return distinctTracks(tracks, excluded).filter((s) => {
    const title = baseTitle(s);
    if (title && titles.has(title)) return false;
    if (title) titles.add(title);
    return true;
  });
}
