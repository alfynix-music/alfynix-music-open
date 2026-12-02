import { snapshot } from "./recordings.js";

const manifest = new URL(
  import.meta.env.VITE_CATALOG_URL || "/demo/catalog.json",
  location.origin,
);
let loading;
let catalog = [];

export function secureURL(value) {
  if (!value) return "";
  try {
    const u = new URL(value, manifest);
    return u.protocol === "https:" ||
      (u.protocol === "http:" && u.origin === location.origin)
      ? u.href
      : "";
  } catch {
    return "";
  }
}
function load() {
  if (!loading)
    loading = fetch(manifest, { signal: AbortSignal.timeout(12000) })
      .then(async (response) => {
        if (!response.ok) throw Error("Could not load the catalog.");
        const { songs } = await response.json();
        catalog = songs
          .map((s) => ({
            ...s,
            art: secureURL(s.art),
            credits: [{ id: s.artistId, name: s.artist, vocal: true }],
            links: s.links
              .map((l) => ({ rate: l.rate, url: secureURL(l.url) }))
              .filter((l) => l.url)
              .sort((a, b) => b.rate - a.rate),
          }))
          .filter((s) => s.links.length);
        return catalog;
      })
      .catch((error) => {
        loading = null;
        throw error;
      });
  return loading;
}
export function cachedSong(id) {
  return catalog.find((s) => s.id === id);
}
export async function details(id) {
  await load();
  const s = cachedSong(id);
  if (!s) throw Error("Track not in this catalog.");
  return s;
}
export async function searchSongs(query, page = 1) {
  const needle = query.trim().toLowerCase();
  const found = (await load()).filter((s) =>
    `${s.name} ${s.artist} ${s.album} ${s.tags.join(" ")}`
      .toLowerCase()
      .includes(needle),
  );
  return found.slice((page - 1) * 25, page * 25);
}
export async function browseCatalog() {
  return load();
}
export async function related(id) {
  const seed = await details(id);
  const score = (s) =>
    s.tags.filter((t) => seed.tags.includes(t)).length +
    (s.artistId === seed.artistId ? 2 : 0);
  return catalog.filter((s) => s.id !== id).sort((a, b) => score(b) - score(a));
}
export async function artistSongs(credit) {
  return (await load()).filter(
    (s) => s.artistId === credit.id || s.artist === credit.name,
  );
}
function cards(songs, kind) {
  const artist = kind === "artists",
    playlists = kind === "playlists";
  const groups = new Map();
  for (const s of songs) {
    const ids = playlists ? s.tags : [artist ? s.artistId : s.albumId];
    for (const id of ids) {
      if (!groups.has(id))
        groups.set(id, {
          kind,
          id,
          name: playlists ? id : artist ? s.artist : s.album,
          art: s.art,
          note: artist ? "Artist" : playlists ? "Collection" : s.artist,
          count: 0,
        });
      groups.get(id).count++;
    }
  }
  return [...groups.values()];
}
export async function searchCollections(kind, q) {
  const needle = q.toLowerCase();
  return cards(await load(), kind).filter((c) =>
    (c.name + " " + c.note).toLowerCase().includes(needle),
  );
}
export async function sharedCard(kind, id) {
  const card = cards(await load(), kind).find((c) => c.id === id);
  if (!card) throw Error("Collection not in this catalog.");
  return card;
}
export async function collectionPage(card, page) {
  const all = await load();
  const tracks =
    card.kind === "shared"
      ? card.ids.map(cachedSong).filter(Boolean)
      : all.filter((s) =>
          card.kind === "artists"
            ? s.artistId === card.id
            : card.kind === "albums"
              ? s.albumId === card.id
              : s.tags.includes(card.id),
        );
  return {
    songs: tracks.slice((page - 1) * 25, page * 25),
    total: tracks.length,
    hasMore: page * 25 < tracks.length,
  };
}
export async function releases(id) {
  return cards(
    (await load()).filter((s) => s.artistId === id),
    "albums",
  );
}
export { snapshot };
export function dayKey() {
  const d = new Date();
  return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, "0")}-${String(d.getDate()).padStart(2, "0")}`;
}
