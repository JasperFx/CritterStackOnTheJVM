-- A Marten-shaped schema, reduced to what Spike 1 exercises.
drop table if exists mt_doc_user cascade;
drop table if exists mt_doc_target cascade;
drop table if exists mt_events cascade;
drop table if exists mt_streams cascade;
drop sequence if exists mt_events_sequence;
drop function if exists mt_quick_append_events(uuid, uuid[], text[], jsonb[], bigint[], bigint);

create table mt_doc_user (
    id uuid primary key,
    data jsonb not null,
    mt_version uuid not null,
    mt_last_modified timestamptz default now(),
    user_name varchar unique,
    age int check (age is null or age >= 0)
);

create table mt_doc_target (
    id uuid primary key,
    data jsonb not null,
    mt_version uuid not null,
    mt_last_modified timestamptz default now()
);

create table mt_streams (
    id uuid primary key,
    version bigint not null default 0,
    is_archived boolean not null default false
);

create sequence mt_events_sequence;

create table mt_events (
    seq_id bigint primary key,
    id uuid not null unique,
    stream_id uuid not null references mt_streams(id),
    version bigint not null,
    data jsonb not null,
    type text not null,
    ts bigint,
    unique (stream_id, version)
);

-- Shaped like Marten's mt_quick_append_events: array parameters, version checked server-side BEFORE nextval
-- (#4749/#4765), returns bigint[] = [final stream version, seq_1 .. seq_n].
create function mt_quick_append_events(stream uuid, ids uuid[], types text[], bodies jsonb[], ts bigint[], expected bigint)
returns bigint[] language plpgsql as $fn$
declare
    current_version bigint;
    n int := coalesce(array_length(ids, 1), 0);
    result bigint[];
    seq bigint;
begin
    insert into mt_streams(id, version) values (stream, 0) on conflict (id) do nothing;
    select version into current_version from mt_streams where id = stream for update;
    if expected is not null and current_version <> expected then
        raise exception 'Unexpected starting version % for stream %, expected %', current_version, stream, expected
            using errcode = 'MT003', table = 'mt_streams';
    end if;
    result := array[current_version + n];
    for i in 1 .. n loop
        seq := nextval('mt_events_sequence');
        insert into mt_events(seq_id, id, stream_id, version, data, type, ts)
            values (seq, ids[i], stream, current_version + i, bodies[i], types[i], ts[i]);
        result := result || seq;
    end loop;
    update mt_streams set version = current_version + n where id = stream;
    return result;
end
$fn$;
