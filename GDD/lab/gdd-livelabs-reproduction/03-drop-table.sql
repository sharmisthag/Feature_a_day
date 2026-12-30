whenever oserror exit failure
whenever sqlerror exit sql.sqlcode
set echo off verify off
alter session enable shard ddl;
drop table enterprise_events;
exit
