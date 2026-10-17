-- Ledgerline database roles.
--
-- This file is a PostgreSQL init script: the postgres image runs everything in
-- /docker-entrypoint-initdb.d once, on first initialisation of an empty data directory,
-- as the superuser. compose.yaml mounts docker/postgres/init there, and the tests and the
-- jOOQ code generator mount this same file into a throwaway container, so there is exactly
-- one definition of the roles.
--
-- Passwords come from the environment:
--   LEDGERLINE_DB_OWNER_PASSWORD   role that owns the schema and runs the migrations
--   LEDGERLINE_DB_APP_PASSWORD     role the application connects as (DML only)
-- Both are required; psql stops with "variable not set" when one is missing.
--
-- After creating the roles the script creates the ledgerline database when it does not
-- exist yet (compose creates it through POSTGRES_DB, Testcontainers uses its own default
-- database) and hands the public schema to the owner role.

\set ON_ERROR_STOP on

\getenv owner_password LEDGERLINE_DB_OWNER_PASSWORD
\getenv app_password LEDGERLINE_DB_APP_PASSWORD

CREATE ROLE ledgerline_owner LOGIN PASSWORD :'owner_password' NOSUPERUSER NOCREATEDB NOCREATEROLE;
CREATE ROLE ledgerline_app LOGIN PASSWORD :'app_password' NOSUPERUSER NOCREATEDB NOCREATEROLE;

-- Create the database only when it is missing, so the same script works for compose
-- (which already created it via POSTGRES_DB) and for Testcontainers (which did not).
SELECT 'CREATE DATABASE ledgerline OWNER ledgerline_owner'
 WHERE NOT EXISTS (SELECT FROM pg_database WHERE datname = 'ledgerline')\gexec

\connect ledgerline

-- The owner role owns the schema the migrations write into; the application role may use it
-- but not create objects in it.
ALTER SCHEMA public OWNER TO ledgerline_owner;
GRANT USAGE ON SCHEMA public TO ledgerline_app;
REVOKE CREATE ON SCHEMA public FROM PUBLIC;
