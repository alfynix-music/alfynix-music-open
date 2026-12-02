begin;
create table public.likes (
  owner uuid not null default auth.uid() references auth.users on delete cascade,
  song_id text not null, song jsonb not null, created_at timestamptz default now(),
  primary key(owner,song_id)
);
create table public.playlists (
  id uuid primary key default gen_random_uuid(), owner uuid not null default auth.uid() references auth.users on delete cascade,
  name text not null check(length(trim(name)) between 1 and 100), created_at timestamptz default now()
);
create table public.playlist_tracks (
  playlist_id uuid not null references public.playlists on delete cascade, song_id text not null,
  song jsonb not null, position double precision not null, primary key(playlist_id,song_id)
);
create table public.listens (
  id uuid primary key default gen_random_uuid(), owner uuid not null default auth.uid() references auth.users on delete cascade,
  song_id text not null, song jsonb not null, kind text not null check(kind in ('play','skip')),
  created_at timestamptz not null default now()
);
create index listens_date on public.listens(created_at);
create index listens_user_date on public.listens(owner,created_at desc);
alter table public.likes enable row level security;
alter table public.playlists enable row level security;
alter table public.playlist_tracks enable row level security;
alter table public.listens enable row level security;
create policy own_likes on public.likes for all to authenticated using(owner=(select auth.uid())) with check(owner=(select auth.uid()));
create policy own_lists on public.playlists for all to authenticated using(owner=(select auth.uid())) with check(owner=(select auth.uid()));
create policy own_tracks on public.playlist_tracks for all to authenticated using(exists(select 1 from public.playlists p where p.id=playlist_id and p.owner=(select auth.uid()))) with check(exists(select 1 from public.playlists p where p.id=playlist_id and p.owner=(select auth.uid())));
create policy own_events on public.listens for all to authenticated using(owner=(select auth.uid())) with check(owner=(select auth.uid()));
revoke all on public.likes,public.playlists,public.playlist_tracks,public.listens from public,anon,authenticated;
grant select,insert,update,delete on public.likes,public.playlists,public.playlist_tracks to authenticated;
grant select,insert on public.listens to authenticated;
create function public.trending_today() returns table(song_id text) language sql stable security definer set search_path='' as $$
  select l.song_id from public.listens l where l.kind='play' and l.created_at > now()-interval '24 hours'
  group by l.song_id having count(distinct l.owner)>=3 order by count(distinct l.owner) desc,l.song_id limit 12
$$;
revoke all on function public.trending_today() from public;
grant execute on function public.trending_today() to authenticated,anon;
commit;
