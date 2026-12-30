whenever oserror exit failure
whenever sqlerror exit sql.sqlcode
set echo off verify off
alter session enable shard ddl;

create sharded table enterprise_events (
  entity varchar2(60) not null,
  event_id varchar2(60) not null,
  val number(12) not null,
  state varchar2(40) not null,
  constraint enterprise_events_pk primary key (entity, event_id)
)
partition by consistent hash (entity)
partitions auto
tablespace set @TABLESPACE@;
exit
