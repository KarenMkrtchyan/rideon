-- Messages table for the carpool group chats (used by Message.java).
-- Run this once in Supabase: SQL Editor -> New query -> paste -> Run.
-- It needs the users table from User.java to exist first.

create table if not exists messages (
    message_id  uuid primary key,
    ride_id     uuid not null,          -- which carpool's chatroom the message belongs to
    sender_id   uuid not null references users (user_id) on delete cascade,
    text        text not null check (char_length(text) between 1 and 1000),
    sent_at     timestamptz not null default now()
);

-- Loading a chat's history is "all messages for one ride, oldest first",
-- so index exactly that.
create index if not exists messages_ride_sent_idx on messages (ride_id, sent_at);

-- Turn on row level security with no policies: Supabase's public web API can't read
-- anyone's chats. The Java backend connects as the database owner, so it still can.
alter table messages enable row level security;

-- When the rides table exists, link messages to it (and delete a ride's chat with it):
-- alter table messages
--     add constraint messages_ride_fk foreign key (ride_id)
--     references rides (ride_id) on delete cascade;
