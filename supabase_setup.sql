-- ============================================================================
-- oT gram - Hardened Supabase License Schema (P0 Security Fix 1.1)
-- Run in Supabase -> SQL Editor -> New Query -> Run
-- ============================================================================

create table if not exists public.app_licenses (
  token text primary key,
  duration_hours integer not null default 720,
  label text default '',
  device_id text unique,
  device_name text default '',
  activated_at timestamptz,
  expires_at timestamptz,
  last_checked_at timestamptz,
  is_revoked boolean not null default false,
  reset_requested boolean not null default false,
  created_at timestamptz not null default now()
);

-- Enable Row Level Security
alter table public.app_licenses enable row level security;

-- Drop any legacy permissive policies
drop policy if exists "Allow anon full access for app_licenses" on public.app_licenses;
drop policy if exists "Deny all anon access" on public.app_licenses;

-- Explicit Deny-All policy for anon & authenticated roles (returns 401/403 on direct queries)
create policy "Deny all anon access"
on public.app_licenses
for all
to anon, authenticated
using (false)
with check (false);

revoke all on table public.app_licenses from anon, authenticated;
grant all on table public.app_licenses to service_role;
