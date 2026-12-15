-- Run in Supabase -> SQL Editor -> New Query -> Run
create table if not exists public.app_licenses (
  token text primary key,
  duration_hours integer not null default 720,
  label text default '',
  device_id text unique,
  device_name text default '',
  activated_at timestamptz,
  expires_at timestamptz,
  is_revoked boolean not null default false,
  created_at timestamptz not null default now()
);

alter table public.app_licenses enable row level security;

drop policy if exists "Allow anon full access for app_licenses" on public.app_licenses;
create policy "Allow anon full access for app_licenses"
on public.app_licenses
for all
using (true)
with check (true);
