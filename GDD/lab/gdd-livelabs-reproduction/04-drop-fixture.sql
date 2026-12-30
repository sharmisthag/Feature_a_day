whenever oserror exit failure
whenever sqlerror exit sql.sqlcode
set echo off verify off
alter session set container=CAT1PDB;
alter session enable shard ddl;

drop user @SCHEMA@ cascade;
drop tablespace set @TABLESPACE@ including contents and datafiles;
exit
