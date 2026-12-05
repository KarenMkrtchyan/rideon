-- Carpools, their members, join requests, and notifications (used by ApiServlet).
-- Run this once in Supabase: SQL Editor -> New query -> paste -> Run.
-- Run it after users_table.sql (these tables point to the users table).
--
-- ApiServlet saves every change here right away, and loads it all back when Tomcat starts.
-- Deleting a user (Authentication -> Users) deletes their carpools, memberships, requests,
-- and notifications too.

-- One row per carpool (the Carpools table in the design doc).
create table if not exists carpools (
    ride_id           uuid primary key,
    creator_id        uuid not null references users (user_id) on delete cascade,
    pickup_name       text not null,               -- also the shared meeting spot
    pickup_lat        double precision not null,
    pickup_lng        double precision not null,
    destination_name  text not null,
    destination_lat   double precision not null,
    destination_lng   double precision not null,
    departure_time    timestamptz not null,
    estimated_minutes int,                         -- optional
    capacity          int not null check (capacity between 2 and 6),   -- creator included
    seats_available   int not null check (seats_available >= 0),
    status            text not null check (status in ('open', 'full', 'cancelled')),
    created_at        timestamptz not null default now()
);

-- Who is in each carpool, the creator included (the Carpool members table in the design doc).
create table if not exists carpool_members (
    ride_id   uuid not null references carpools (ride_id) on delete cascade,
    user_id   uuid not null references users (user_id) on delete cascade,
    role      text not null check (role in ('creator', 'rider')),
    joined_at timestamptz not null default now(),
    primary key (ride_id, user_id)
);

-- Requests to join a carpool and where they ended up.
create table if not exists join_requests (
    request_id   uuid primary key,
    ride_id      uuid not null references carpools (ride_id) on delete cascade,
    requester_id uuid not null references users (user_id) on delete cascade,
    status       text not null check (status in ('pending', 'accepted', 'declined', 'withdrawn')),
    created_at   timestamptz not null default now()
);
create index if not exists join_requests_ride_idx on join_requests (ride_id);
create index if not exists join_requests_status_idx on join_requests (status);

-- The bell in the navigation bar (new requests, accepted/declined, edited/cancelled carpools).
create table if not exists notifications (
    notification_id uuid primary key,
    user_id         uuid not null references users (user_id) on delete cascade,
    text            text not null,
    created_at      timestamptz not null default now(),
    is_read         boolean not null default false
);
create index if not exists notifications_user_idx on notifications (user_id, created_at);

-- Same as users and messages: block Supabase's public web API; the Java backend
-- connects as the database owner, so it still has access.
alter table carpools enable row level security;
alter table carpool_members enable row level security;
alter table join_requests enable row level security;
alter table notifications enable row level security;
