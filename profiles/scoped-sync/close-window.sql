\set ON_ERROR_STOP on
BEGIN;
SET LOCAL lock_timeout='3s';
DROP VIEW tagtog_scoped_sync.tagtog_crm_person_links,
          tagtog_scoped_sync.tagtog_crm_registration_links,
          tagtog_scoped_sync.tagtog_crm_project_links RESTRICT;
DROP TABLE tagtog_scoped_sync.fixture RESTRICT;
DROP SCHEMA tagtog_scoped_sync RESTRICT;
COMMIT;
