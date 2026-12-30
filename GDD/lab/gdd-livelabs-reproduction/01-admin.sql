whenever oserror exit failure
whenever sqlerror exit sql.sqlcode
set echo off verify off
alter session set container=CAT1PDB;
alter session enable shard ddl;

create user @SCHEMA@ identified by "@PASSWORD@";
grant create session, create table, alter session,
  unlimited tablespace to @SCHEMA@;

create tablespace set @TABLESPACE@
  using template (
    datafile size 8M
    extent management local uniform size 256K
    segment space management auto
  );
exit
