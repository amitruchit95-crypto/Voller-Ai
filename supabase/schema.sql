-- ============================================================================
-- VOLLER+ AI — Supabase PostgreSQL Schema, Storage & Row Level Security (RLS)
-- Run this script in your Supabase Dashboard -> SQL Editor.
-- Safe to run multiple times (idempotent).
-- ============================================================================

create extension if not exists pgcrypto;

-- 1. USER PROFILES
create table if not exists public.profiles (
    id uuid primary key references auth.users(id) on delete cascade,
    email text,
    display_name text not null default 'User' check (char_length(display_name) between 1 and 80),
    photo_url text,
    voice_id text not null default 'nova' check (voice_id in ('nova', 'aria', 'clara', 'orion', 'atlas')),
    speech_rate double precision not null default 1.0 check (speech_rate between 0.5 and 2.0),
    language text not null default 'auto' check (language in ('auto', 'en', 'hi', 'gu', 'es', 'fr')),
    theme_mode text not null default 'system' check (theme_mode in ('system', 'light', 'dark')),
    reasoning_mode text not null default 'balanced' check (reasoning_mode in ('balanced', 'deep')),
    auto_scroll boolean not null default true,
    save_history boolean not null default true,
    created_at timestamptz not null default now(),
    updated_at timestamptz not null default now()
);

-- 2. PROJECTS
create table if not exists public.projects (
    id uuid primary key default gen_random_uuid(),
    user_id uuid not null references auth.users(id) on delete cascade,
    name text not null check (char_length(name) between 1 and 80),
    description text not null default '' check (char_length(description) <= 300),
    instructions text not null default '' check (char_length(instructions) <= 2000),
    created_at timestamptz not null default now(),
    updated_at timestamptz not null default now()
);

create index if not exists idx_projects_user_updated on public.projects(user_id, updated_at desc);

-- 3. CONVERSATIONS
create table if not exists public.conversations (
    id uuid primary key default gen_random_uuid(),
    user_id uuid not null references auth.users(id) on delete cascade,
    project_id uuid references public.projects(id) on delete set null,
    title text not null default 'New Chat' check (char_length(title) between 1 and 120),
    last_message_preview text not null default '' check (char_length(last_message_preview) <= 300),
    message_count bigint not null default 0 check (message_count between 0 and 10000),
    created_at timestamptz not null default now(),
    updated_at timestamptz not null default now()
);

create index if not exists idx_conversations_user_updated on public.conversations(user_id, updated_at desc);

-- 4. MESSAGES
create table if not exists public.messages (
    id uuid primary key default gen_random_uuid(),
    conversation_id uuid not null references public.conversations(id) on delete cascade,
    user_id uuid not null references auth.users(id) on delete cascade,
    role text not null check (role in ('user', 'model')),
    content text not null default '' check (char_length(content) <= 65000),
    sequence bigint not null default 0 check (sequence between 0 and 100000),
    attachment_name text check (attachment_name is null or char_length(attachment_name) <= 200),
    attachment_type text check (attachment_type is null or attachment_type in ('document', 'image', 'video', 'generated_image')),
    attachment_id text check (attachment_id is null or char_length(attachment_id) <= 160),
    created_at timestamptz not null default now(),
    updated_at timestamptz not null default now()
);

create index if not exists idx_messages_conv_seq on public.messages(conversation_id, sequence asc);
create index if not exists idx_messages_user on public.messages(user_id);

-- 5. LIBRARY ITEMS (Uploaded documents, images, reels & AI generated images)
create table if not exists public.library_items (
    id uuid primary key default gen_random_uuid(),
    user_id uuid not null references auth.users(id) on delete cascade,
    file_name text not null check (char_length(file_name) between 1 and 200),
    mime_type text not null check (char_length(mime_type) between 1 and 120),
    category text not null check (category in ('document', 'image', 'video')),
    size_bytes bigint not null default 0 check (size_bytes between 0 and 52428800),
    extracted_summary text not null default '' check (char_length(extracted_summary) <= 4000),
    storage_path text check (storage_path is null or char_length(storage_path) <= 400),
    local_vault_key text check (local_vault_key is null or char_length(local_vault_key) <= 160),
    conversation_id uuid references public.conversations(id) on delete set null,
    created_at timestamptz not null default now(),
    updated_at timestamptz not null default now()
);

create index if not exists idx_library_user_created on public.library_items(user_id, created_at desc);

-- 6. SCHEDULED AI TASKS
create table if not exists public.scheduled_tasks (
    id uuid primary key default gen_random_uuid(),
    user_id uuid not null references auth.users(id) on delete cascade,
    title text not null check (char_length(title) between 1 and 100),
    prompt text not null check (char_length(prompt) between 1 and 2000),
    schedule_label text not null check (char_length(schedule_label) between 1 and 80),
    cadence text not null default 'daily' check (cadence in ('once', 'daily', 'weekly')),
    next_run_at_millis bigint not null default 0 check (next_run_at_millis >= 0),
    enabled boolean not null default true,
    last_run_summary text check (last_run_summary is null or char_length(last_run_summary) <= 4000),
    created_at timestamptz not null default now(),
    updated_at timestamptz not null default now()
);

create index if not exists idx_scheduled_user_created on public.scheduled_tasks(user_id, created_at desc);

-- ============================================================================
-- UPDATED_AT & AUTO-PROFILE TRIGGERS
-- ============================================================================

create or replace function public.set_updated_at()
returns trigger
language plpgsql
as $$
begin
    new.updated_at = now();
    return new;
end;
$$;

drop trigger if exists trg_profiles_updated_at on public.profiles;
create trigger trg_profiles_updated_at before update on public.profiles
for each row execute function public.set_updated_at();

drop trigger if exists trg_projects_updated_at on public.projects;
create trigger trg_projects_updated_at before update on public.projects
for each row execute function public.set_updated_at();

drop trigger if exists trg_conversations_updated_at on public.conversations;
create trigger trg_conversations_updated_at before update on public.conversations
for each row execute function public.set_updated_at();

drop trigger if exists trg_messages_updated_at on public.messages;
create trigger trg_messages_updated_at before update on public.messages
for each row execute function public.set_updated_at();

drop trigger if exists trg_library_updated_at on public.library_items;
create trigger trg_library_updated_at before update on public.library_items
for each row execute function public.set_updated_at();

drop trigger if exists trg_scheduled_updated_at on public.scheduled_tasks;
create trigger trg_scheduled_updated_at before update on public.scheduled_tasks
for each row execute function public.set_updated_at();

-- Automatically create a profile row when a new auth user signs up
create or replace function public.handle_new_user()
returns trigger
language plpgsql
security definer
set search_path = public
as $$
begin
    insert into public.profiles (id, email, display_name, photo_url)
    values (
        new.id,
        new.email,
        coalesce(
            nullif(trim(new.raw_user_meta_data ->> 'full_name'), ''),
            nullif(trim(new.raw_user_meta_data ->> 'name'), ''),
            split_part(coalesce(new.email, 'User'), '@', 1),
            'User'
        ),
        new.raw_user_meta_data ->> 'avatar_url'
    )
    on conflict (id) do update set
        email = excluded.email,
        updated_at = now();
    return new;
end;
$$;

drop trigger if exists on_auth_user_created on auth.users;
create trigger on_auth_user_created
    after insert on auth.users
    for each row execute function public.handle_new_user();

-- ============================================================================
-- SECURE SELF-SERVICE ACCOUNT DELETION RPC (no service_role key on client)
-- ============================================================================

create or replace function public.delete_own_account()
returns void
language plpgsql
security definer
set search_path = public, auth
as $$
declare
    current_uid uuid := auth.uid();
begin
    if current_uid is null then
        raise exception 'Not authenticated';
    end if;
    delete from auth.users where id = current_uid;
end;
$$;

revoke all on function public.delete_own_account() from public;
grant execute on function public.delete_own_account() to authenticated;

-- ============================================================================
-- STRICT ROW LEVEL SECURITY (RLS) POLICIES — EVERY USER ACCESSES ONLY OWN DATA
-- ============================================================================

alter table public.profiles enable row level security;
alter table public.projects enable row level security;
alter table public.conversations enable row level security;
alter table public.messages enable row level security;
alter table public.library_items enable row level security;
alter table public.scheduled_tasks enable row level security;

-- Profiles
drop policy if exists "profiles_select_own" on public.profiles;
create policy "profiles_select_own" on public.profiles for select using (auth.uid() = id);
drop policy if exists "profiles_insert_own" on public.profiles;
create policy "profiles_insert_own" on public.profiles for insert with check (auth.uid() = id);
drop policy if exists "profiles_update_own" on public.profiles;
create policy "profiles_update_own" on public.profiles for update using (auth.uid() = id) with check (auth.uid() = id);
drop policy if exists "profiles_delete_own" on public.profiles;
create policy "profiles_delete_own" on public.profiles for delete using (auth.uid() = id);

-- Projects
drop policy if exists "projects_select_own" on public.projects;
create policy "projects_select_own" on public.projects for select using (auth.uid() = user_id);
drop policy if exists "projects_insert_own" on public.projects;
create policy "projects_insert_own" on public.projects for insert with check (auth.uid() = user_id);
drop policy if exists "projects_update_own" on public.projects;
create policy "projects_update_own" on public.projects for update using (auth.uid() = user_id) with check (auth.uid() = user_id);
drop policy if exists "projects_delete_own" on public.projects;
create policy "projects_delete_own" on public.projects for delete using (auth.uid() = user_id);

-- Conversations
drop policy if exists "conversations_select_own" on public.conversations;
create policy "conversations_select_own" on public.conversations for select using (auth.uid() = user_id);
drop policy if exists "conversations_insert_own" on public.conversations;
create policy "conversations_insert_own" on public.conversations for insert with check (auth.uid() = user_id);
drop policy if exists "conversations_update_own" on public.conversations;
create policy "conversations_update_own" on public.conversations for update using (auth.uid() = user_id) with check (auth.uid() = user_id);
drop policy if exists "conversations_delete_own" on public.conversations;
create policy "conversations_delete_own" on public.conversations for delete using (auth.uid() = user_id);

-- Messages (also verify parent conversation belongs to auth.uid())
drop policy if exists "messages_select_own" on public.messages;
create policy "messages_select_own" on public.messages for select using (auth.uid() = user_id);
drop policy if exists "messages_insert_own" on public.messages;
create policy "messages_insert_own" on public.messages for insert with check (
    auth.uid() = user_id
    and exists (
        select 1 from public.conversations c
        where c.id = conversation_id and c.user_id = auth.uid()
    )
);
drop policy if exists "messages_update_own" on public.messages;
create policy "messages_update_own" on public.messages for update using (auth.uid() = user_id) with check (auth.uid() = user_id);
drop policy if exists "messages_delete_own" on public.messages;
create policy "messages_delete_own" on public.messages for delete using (auth.uid() = user_id);

-- Library items
drop policy if exists "library_select_own" on public.library_items;
create policy "library_select_own" on public.library_items for select using (auth.uid() = user_id);
drop policy if exists "library_insert_own" on public.library_items;
create policy "library_insert_own" on public.library_items for insert with check (auth.uid() = user_id);
drop policy if exists "library_update_own" on public.library_items;
create policy "library_update_own" on public.library_items for update using (auth.uid() = user_id) with check (auth.uid() = user_id);
drop policy if exists "library_delete_own" on public.library_items;
create policy "library_delete_own" on public.library_items for delete using (auth.uid() = user_id);

-- Scheduled tasks
drop policy if exists "scheduled_select_own" on public.scheduled_tasks;
create policy "scheduled_select_own" on public.scheduled_tasks for select using (auth.uid() = user_id);
drop policy if exists "scheduled_insert_own" on public.scheduled_tasks;
create policy "scheduled_insert_own" on public.scheduled_tasks for insert with check (auth.uid() = user_id);
drop policy if exists "scheduled_update_own" on public.scheduled_tasks;
create policy "scheduled_update_own" on public.scheduled_tasks for update using (auth.uid() = user_id) with check (auth.uid() = user_id);
drop policy if exists "scheduled_delete_own" on public.scheduled_tasks;
create policy "scheduled_delete_own" on public.scheduled_tasks for delete using (auth.uid() = user_id);

-- ============================================================================
-- PRIVATE SUPABASE STORAGE BUCKET & STRICT OWNER-ONLY POLICIES
-- ============================================================================

insert into storage.buckets (id, name, public, file_size_limit, allowed_mime_types)
values (
    'voller-media',
    'voller-media',
    false,
    52428800,
    array[
        'image/jpeg', 'image/png', 'image/webp',
        'application/pdf', 'text/plain',
        'application/msword',
        'application/vnd.openxmlformats-officedocument.wordprocessingml.document',
        'video/mp4', 'video/quicktime', 'video/webm'
    ]
)
on conflict (id) do nothing;

drop policy if exists "voller_media_select_own" on storage.objects;
create policy "voller_media_select_own" on storage.objects for select
using (bucket_id = 'voller-media' and auth.uid()::text = (storage.foldername(name))[1]);

drop policy if exists "voller_media_insert_own" on storage.objects;
create policy "voller_media_insert_own" on storage.objects for insert
with check (bucket_id = 'voller-media' and auth.uid()::text = (storage.foldername(name))[1]);

drop policy if exists "voller_media_update_own" on storage.objects;
create policy "voller_media_update_own" on storage.objects for update
using (bucket_id = 'voller-media' and auth.uid()::text = (storage.foldername(name))[1]);

drop policy if exists "voller_media_delete_own" on storage.objects;
create policy "voller_media_delete_own" on storage.objects for delete
using (bucket_id = 'voller-media' and auth.uid()::text = (storage.foldername(name))[1]);
