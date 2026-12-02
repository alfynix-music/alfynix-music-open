import { createClient } from "@supabase/supabase-js";
import { snapshot } from "./catalog";
const project = import.meta.env.VITE_SUPABASE_URL?.replace(/\/$/, "");
const publicKey = import.meta.env.VITE_SUPABASE_PUBLISHABLE_KEY;
export const cloud =
  project && publicKey
    ? createClient(project, publicKey, {
        auth: { flowType: "pkce", detectSessionInUrl: false },
      })
    : null;
export async function signIn() {
  const response = await fetch(project + "/auth/v1/settings", {
    headers: { apikey: publicKey },
    signal: AbortSignal.timeout(10000),
  });
  if (!response.ok) throw Error("Sign-in service unavailable. Try again.");
  if (!(await response.json()).external?.google)
    throw Error(
      "Google sign-in is awaiting activation. You can listen as a guest.",
    );
  const redirectTo = location.origin + "/app/";
  const { data, error } = await cloud.auth.signInWithOAuth({
    provider: "google",
    options: { redirectTo, skipBrowserRedirect: true },
  });
  if (error) throw error;
  location.assign(data.url);
}
export async function callback(code) {
  const { error } = await cloud.auth.exchangeCodeForSession(code);
  if (error) throw error;
}
const blank = () => ({ likes: [], lists: [], history: [], catalog: [] });
export function readLocal(key, fallback) {
  try {
    return JSON.parse(localStorage.getItem(key)) ?? fallback;
  } catch {
    return fallback;
  }
}
async function checked(query) {
  const { data, error } = await query;
  if (error) throw error;
  return data;
}
export class Library {
  constructor(user) {
    this.user = user;
    this.storageKey = user ? "account-library:" + user.id : "guest-library";
    this.data = Object.assign(blank(), readLocal(this.storageKey, null));
    this.syncError = false;
  }
  async load() {
    if (!this.user) return;
    const [likes, lists, history, catalog] = await Promise.all([
      checked(
        cloud
          .from("likes")
          .select("song")
          .order("created_at", { ascending: false }),
      ),
      checked(
        cloud
          .from("playlists")
          .select("id,name,playlist_tracks(song,position)")
          .order("created_at"),
      ),
      checked(
        cloud
          .from("listens")
          .select("id,song,kind,created_at,completed")
          .order("created_at", { ascending: false })
          .limit(100),
      ),
      checked(
        cloud
          .from("saved_catalog")
          .select("card")
          .order("created_at", { ascending: false }),
      ),
    ]);
    this.data = {
      catalog: catalog.map((x) => x.card),
      likes: likes.map((x) => x.song),
      lists: lists.map((x) => ({
        id: x.id,
        name: x.name,
        tracks: x.playlist_tracks.sort((a, b) => a.position - b.position),
      })),
      history: history.map((e) => ({
        id: e.id,
        song: e.song,
        kind: e.kind,
        at: Date.parse(e.created_at),
        completed: e.completed,
      })),
    };
    this.save();
  }
  async bookmark(card) {
    const others = this.data.catalog.filter(
      (c) => c.kind !== card.kind || c.id !== card.id,
    );
    const add = others.length === this.data.catalog.length;
    if (this.user)
      await checked(
        add
          ? cloud.from("saved_catalog").upsert({
              owner: this.user.id,
              kind: card.kind,
              catalog_id: card.id,
              card,
            })
          : cloud
              .from("saved_catalog")
              .delete()
              .eq("kind", card.kind)
              .eq("catalog_id", card.id),
      );
    this.data.catalog = add ? [card, ...others] : others;
    this.save();
  }
  async deleteList(id) {
    if (this.user) await checked(cloud.from("playlists").delete().eq("id", id));
    this.data.lists = this.data.lists.filter((l) => l.id !== id);
    this.save();
  }
  save() {
    try {
      localStorage.setItem(this.storageKey, JSON.stringify(this.data));
    } catch (error) {
      // Sync already committed the mutation; failing to cache it is harmless.
      if (!this.user) throw error;
    }
  }
  async like(track) {
    const s = snapshot(track),
      exists = this.data.likes.some((x) => x.id === s.id);
    if (this.user)
      await checked(
        exists
          ? cloud.from("likes").delete().eq("song_id", s.id)
          : cloud
              .from("likes")
              .upsert({ owner: this.user.id, song_id: s.id, song: s }),
      );
    this.data.likes = this.data.likes.filter((x) => x.id !== s.id);
    if (!exists) this.data.likes.unshift(s);
    this.save();
  }
  async create(name) {
    const id = crypto.randomUUID();
    if (this.user) await checked(cloud.from("playlists").insert({ id, name }));
    const list = { id, name, tracks: [] };
    this.data.lists.push(list);
    this.save();
    return list;
  }
  async rename(list, name) {
    if (this.user)
      await checked(cloud.from("playlists").update({ name }).eq("id", list.id));
    list.name = name;
    this.save();
  }
  async track(list, s, position) {
    if (this.user) {
      const table = cloud.from("playlist_tracks");
      await checked(
        position == null
          ? table.delete().eq("playlist_id", list.id).eq("song_id", s.id)
          : table.upsert({
              playlist_id: list.id,
              song_id: s.id,
              song: snapshot(s),
              position,
            }),
      );
    }
    list.tracks = list.tracks.filter((t) => t.song.id !== s.id);
    if (position != null) list.tracks.push({ song: snapshot(s), position });
    list.tracks.sort((a, b) => a.position - b.position);
    this.save();
  }
  async event(track, kind, completed = false) {
    const song = snapshot(track);
    const event = {
      id: crypto.randomUUID(),
      song,
      kind,
      completed,
      at: Date.now(),
    };
    if (this.user)
      await checked(
        cloud
          .from("listens")
          .insert({ id: event.id, song, song_id: song.id, kind, completed }),
      );
    this.data.history.unshift(event);
    this.data.history.length = Math.min(100, this.data.history.length);
    this.save();
    return event;
  }
  async finish(event) {
    if (!event || event.completed) return;
    if (this.user)
      await checked(
        cloud.from("listens").update({ completed: true }).eq("id", event.id),
      );
    event.completed = true;
    this.save();
  }
}
