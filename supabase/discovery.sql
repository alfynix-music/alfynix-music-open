begin;
alter table public.listens add column if not exists completed boolean not null default false;
grant update (completed) on public.listens to authenticated;

-- Return track IDs, never listeners or individual histories. One listener can
-- contribute at most one vote per recording, even if they replay it all day.
create index if not exists listens_recording_date on public.listens(song_id,created_at desc) where kind='play';
create or replace function public.listener_neighbors(seed_id text)
returns table(song_id text) language sql stable security definer set search_path='' as $$
  with cohort as (
    select l.owner, max(l.created_at) as heard
    from public.listens l
    where length(seed_id) between 1 and 80 and l.song_id=seed_id and l.kind='play'
      and l.created_at >= now()-interval '60 days'
      and l.owner is distinct from (select auth.uid())
    group by l.owner order by heard desc limit 200
  ), neighbours as (
    select c.owner, p.song_id from cohort c
    cross join lateral (
      select l.song_id from public.listens l
      where l.owner=c.owner and l.kind='play' and l.song_id<>seed_id
        and l.created_at between c.heard-interval '7 days' and c.heard+interval '7 days'
      order by l.created_at desc limit 60
    ) p
  )
  select n.song_id from neighbours n group by n.song_id
  having count(distinct n.owner)>=3
  order by count(distinct n.owner) desc,n.song_id limit 6
$$;
revoke all on function public.listener_neighbors(text) from public;
grant execute on function public.listener_neighbors(text) to anon,authenticated;
commit;
