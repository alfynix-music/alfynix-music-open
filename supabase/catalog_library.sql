begin;
create table if not exists public.saved_catalog (
 owner uuid not null default auth.uid() references auth.users on delete cascade,
 kind text not null check(kind in ('albums','artists','playlists')),
 catalog_id text not null,
 card jsonb not null,
 created_at timestamptz not null default now(),
 primary key(owner,kind,catalog_id)
);
alter table public.saved_catalog enable row level security;
drop policy if exists own_catalog on public.saved_catalog;
create policy own_catalog on public.saved_catalog for all to authenticated
using(owner=(select auth.uid())) with check(owner=(select auth.uid()));
revoke all on public.saved_catalog from public,anon,authenticated;
grant select,insert,update,delete on public.saved_catalog to authenticated;
commit;
