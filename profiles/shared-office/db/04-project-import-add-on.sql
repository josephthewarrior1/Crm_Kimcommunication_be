\set ON_ERROR_STOP on
BEGIN;
DO $$
BEGIN
    IF current_database() <> 'crm_single' OR session_user <> 'postgres'
       OR NOT EXISTS (SELECT FROM pg_class WHERE oid = 'public.events'::regclass
                      AND relrowsecurity AND relforcerowsecurity)
       OR to_regprocedure('tagtog.office_id()') IS NULL THEN
        RAISE EXCEPTION 'Choose the prepared shared CRM database';
    END IF;
END $$;
\ir ../../../src/main/resources/db/changelog/changes/crm-project-import-add-on.sql
COMMIT;
