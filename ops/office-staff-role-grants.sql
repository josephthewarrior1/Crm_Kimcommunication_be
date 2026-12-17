-- PMS and EMS are separate. Run this only against the selected, single-office CRM clone.
-- Use psql -X -v ON_ERROR_STOP=1 with database_name, app_role, office_id, dataset_id
-- and issuer supplied explicitly. The default is a dry run. Set apply=1 to commit.
\set ON_ERROR_STOP on
\if :{?apply}
\else
  \set apply 0
\endif
BEGIN;
SET LOCAL search_path = pg_catalog, public;
SET LOCAL lock_timeout = '1500ms';
SET LOCAL statement_timeout = '8s';
SET LOCAL idle_in_transaction_session_timeout = '15s';
SET LOCAL tagtog_acl.target_db = :'database_name';
SET LOCAL tagtog_acl.service = :'app_role';
SET LOCAL tagtog_acl.office_id = :'office_id';
SET LOCAL tagtog_acl.dataset_id = :'dataset_id';
SET LOCAL tagtog_acl.issuer = :'issuer';

DO $check$
DECLARE
    service text := current_setting('tagtog_acl.service');
    office bigint := current_setting('tagtog_acl.office_id')::bigint;
    dataset uuid := current_setting('tagtog_acl.dataset_id')::uuid;
    source_issuer text := current_setting('tagtog_acl.issuer');
    verified oid;
    item text;
BEGIN
    SELECT oid INTO verified FROM pg_roles
        WHERE rolname=service AND rolcanlogin AND NOT
            (rolsuper OR rolcreatedb OR rolcreaterole OR rolreplication OR rolbypassrls);
    IF current_database() <> current_setting('tagtog_acl.target_db')
       OR service !~ '^[a-z_][a-z0-9_]{0,62}$' OR verified IS NULL
       OR service IN (current_user,session_user)
       OR EXISTS (SELECT FROM pg_auth_members WHERE member=verified)
       OR NOT (office>0) OR source_issuer !~ '^https://[a-z0-9.-]+$'
       OR (SELECT count(*) FROM tagtog.instance_owner)<>1
       OR NOT EXISTS (SELECT FROM tagtog.instance_owner
           WHERE id=1 AND application='CRM' AND company_id=office AND dataset_id=dataset)
       OR NOT EXISTS (SELECT FROM public.tagtog_identity_links WHERE issuer=source_issuer)
       OR EXISTS (SELECT FROM public.tagtog_identity_links WHERE issuer IS DISTINCT FROM source_issuer)
    THEN RAISE EXCEPTION 'Wrong CRM database, runtime role, office, dataset or issuer'; END IF;
    IF NOT EXISTS (
        SELECT FROM pg_proc WHERE oid=to_regprocedure('public.crm_tagtog_lock_native_users()')
         AND prosecdef AND proowner=(SELECT relowner FROM pg_class WHERE oid='public.app_users'::regclass)
         AND proconfig @> ARRAY['search_path=pg_catalog, pg_temp','lock_timeout=5s']::text[]
    ) OR NOT has_function_privilege(service,'public.crm_tagtog_lock_native_users()','EXECUTE')
       OR NOT has_table_privilege(service,'public.user_roles','INSERT')
       OR NOT has_table_privilege(service,'public.user_roles','DELETE')
       OR NOT has_table_privilege(service,'public.user_roles','SELECT')
    THEN RAISE EXCEPTION 'CRM office migrations or base privileges are missing'; END IF;
    FOREACH item IN ARRAY ARRAY['public.app_users','public.tagtog_identity_links','public.tagtog_crm_account_changes'] LOOP
        IF NOT coalesce(has_sequence_privilege(service,pg_get_serial_sequence(item,'id'),'USAGE'),false)
        THEN RAISE EXCEPTION 'Missing sequence permission for %',item; END IF;
    END LOOP;
    IF has_schema_privilege(service,'public','CREATE') OR has_schema_privilege(service,'tagtog','CREATE')
       OR has_table_privilege(service,'tagtog.instance_owner','INSERT,UPDATE,DELETE,TRUNCATE')
       OR has_table_privilege(service,'public.app_users','DELETE,TRUNCATE')
       OR has_any_column_privilege(service,'public.app_users','UPDATE')
       OR has_table_privilege(service,'public.tagtog_identity_links','DELETE,TRUNCATE')
       OR has_column_privilege(service,'public.tagtog_identity_links','subject','UPDATE')
       OR has_column_privilege(service,'public.tagtog_identity_links','issuer','UPDATE')
       OR has_column_privilege(service,'public.tagtog_identity_links','crm_user_id','UPDATE')
       OR has_column_privilege(service,'public.tagtog_identity_links','management_suspended','UPDATE')
       OR has_any_column_privilege(service,'public.tagtog_crm_account_changes','UPDATE')
       OR has_table_privilege(service,'public.tagtog_crm_account_changes','DELETE,TRUNCATE')
    THEN RAISE EXCEPTION 'Unexpected privileges on CRM identity or audit tables'; END IF;
END $check$;

-- INSERT is needed when provisioning an SSO-only staff profile. Existing profile
-- data, account bindings, session hashes, expiration and audit history remain immutable.
GRANT INSERT (username,email,full_name,password,created_at) ON public.app_users TO :"app_role";
GRANT INSERT (issuer,subject,crm_user_id,link_version,updated_at),
      UPDATE (link_version,updated_at) ON public.tagtog_identity_links TO :"app_role";
-- PostgreSQL requires an UPDATE privilege to lock a row FOR UPDATE.
GRANT UPDATE (role) ON public.user_roles TO :"app_role";
GRANT INSERT (issuer,subject,native_id,actor_subject,action)
      ON public.tagtog_crm_account_changes TO :"app_role";
GRANT UPDATE (tagtog_mapping_version) ON public.session_tokens TO :"app_role";

-- Ask PostgreSQL to plan exactly the writes needed by the service. No test rows,
-- sequence values or user sessions are touched, even during a dry run.
SET LOCAL ROLE :"app_role";
SELECT crm_user_id, management_suspended, link_version FROM public.tagtog_identity_links
 WHERE false FOR UPDATE;
SELECT r.role FROM public.user_roles r JOIN public.app_users u ON u.id=r.user_id
 WHERE false ORDER BY r.role FOR UPDATE OF r;
SELECT l.crm_user_id FROM public.tagtog_identity_links l JOIN public.user_roles r ON r.user_id=l.crm_user_id
 WHERE false ORDER BY l.crm_user_id LIMIT 1 FOR UPDATE;
EXPLAIN (COSTS OFF) INSERT INTO public.app_users(username,email,full_name,password,created_at)
 SELECT '', '', '', '!tagtog-sso!', CURRENT_TIMESTAMP WHERE false RETURNING id;
EXPLAIN (COSTS OFF) INSERT INTO public.tagtog_identity_links(issuer,subject,crm_user_id,link_version,updated_at)
 SELECT '', '', 0, '', CURRENT_TIMESTAMP WHERE false;
EXPLAIN (COSTS OFF) UPDATE public.tagtog_identity_links SET link_version='', updated_at=CURRENT_TIMESTAMP
 WHERE false AND issuer='' AND subject='' AND crm_user_id=0 AND link_version='' AND NOT management_suspended;
EXPLAIN (COSTS OFF) UPDATE public.session_tokens SET tagtog_mapping_version=''
 WHERE false AND tagtog_issuer='' AND tagtog_subject='' AND user_id=0 AND tagtog_company_id=0
 AND tagtog_mapping_version='' AND NOT tagtog_revoked AND tagtog_session_id IS NOT NULL
 AND tagtog_expires_at>CURRENT_TIMESTAMP AND expires_at>(CURRENT_TIMESTAMP AT TIME ZONE 'UTC');
EXPLAIN (COSTS OFF) INSERT INTO public.tagtog_crm_account_changes(issuer,subject,native_id,actor_subject,action)
 SELECT '', '', 0, 0, 'role' WHERE false;
RESET ROLE;
\if :apply
 COMMIT;
 \echo CRM_STAFF_GRANTS_APPLIED
\else
 ROLLBACK;
 \echo CRM_STAFF_GRANTS_DRY_RUN_OK
\endif
