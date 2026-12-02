// Metadata and audio share a transaction; a failed download never appears as playable.
import { snapshot } from "./recordings.js";
let opening;
function database() {
  if (!opening)
    opening = new Promise((resolve, reject) => {
      const req = indexedDB.open("alfynix-offline", 1);
      req.onupgradeneeded = () => {
        req.result.createObjectStore("tracks", { keyPath: "id" });
        req.result.createObjectStore("audio");
      };
      req.onsuccess = () => resolve(req.result);
      req.onerror = () => reject(req.error);
    }).catch((e) => {
      opening = null;
      throw e;
    });
  return opening;
}
async function read(store, id) {
  const db = await database();
  return new Promise((resolve, reject) => {
    const table = db.transaction(store).objectStore(store);
    const req = id === undefined ? table.getAll() : table.get(id);
    req.onsuccess = () => resolve(req.result);
    req.onerror = () => reject(req.error);
  });
}
export const downloaded = () => read("tracks");
export const offlineAudio = (id) => read("audio", id);
export async function changeDownload(song, link) {
  let blob;
  if (link) {
    const response = await fetch(link.url, {
      signal: AbortSignal.timeout(120000),
    });
    if (response.status !== 200) throw Error("Full audio file unavailable.");
    blob = await response.blob();
    if (!blob.size) throw Error("Download is empty.");
  }
  const db = await database();
  await new Promise((resolve, reject) => {
    const tx = db.transaction(["tracks", "audio"], "readwrite"),
      tracks = tx.objectStore("tracks"),
      audio = tx.objectStore("audio");
    if (link) {
      tracks.put({ ...snapshot(song), rate: link.rate });
      audio.put(blob, song.id);
    } else {
      tracks.delete(song.id);
      audio.delete(song.id);
    }
    tx.oncomplete = resolve;
    tx.onabort = () => reject(tx.error || Error("Could not save audio."));
  });
}
