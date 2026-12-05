-- Profiles for RideOn accounts (used by User.java).
-- Run this once in Supabase: SQL Editor -> New query -> paste -> Run.
-- Run it before messages_table.sql, which references this table.
--
-- Passwords are NOT stored here. Supabase Auth (the auth.users table) holds the email,
-- the password, and whether the email is verified. This table holds everything else,
-- and its user_id is the same id as the account in auth.users.

create table if not exists users (
    user_id               uuid primary key references auth.users (id) on delete cascade,
    username              text not null,
    email                 text not null unique,
    first_name            text not null,
    last_name             text not null,
    failed_login_attempts int    not null default 0,
    lockout_until         bigint not null default 0,   -- epoch millis; 0 = not locked
    created_at            timestamptz not null default now()
);

-- User.java checks usernames case-insensitively, so enforce it the same way.
-- Keep the email constraint's default name (users_email_key): User.register looks for
-- "email" in the error to tell a duplicate email from a duplicate username.
create unique index if not exists users_username_lower_idx on users (lower(username));

-- Turn on row level security with no policies: Supabase's public web API can't read
-- anyone's profile. The Java backend connects as the database owner, so it still can.
alter table users enable row level security;
