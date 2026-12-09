\set ON_ERROR_STOP on
BEGIN;
SET LOCAL lock_timeout='3s';
SET LOCAL statement_timeout='12s';
CREATE TEMP TABLE scope_preconditions (valid boolean NOT NULL CHECK(valid)) ON COMMIT DROP;
INSERT INTO scope_preconditions VALUES (
  (SELECT count(*)=1 AND count(*) FILTER(WHERE id=1 AND application='CRM'
      AND company_id=:'company_id'::bigint AND dataset_id=:'crm_dataset_id'::uuid)=1 FROM tagtog.instance_owner)
  AND :'expires_at'::timestamptz>CURRENT_TIMESTAMP
  AND EXISTS(SELECT FROM pg_roles WHERE rolname=:'runtime_role' AND NOT rolsuper AND NOT rolbypassrls)
  AND NOT has_column_privilege(:'runtime_role','public.tagtog_crm_registration_links','source_registered_at','UPDATE')
  AND NOT has_column_privilege(:'runtime_role','public.tagtog_crm_project_links','version','UPDATE')
  AND NOT has_column_privilege(:'runtime_role','public.tagtog_crm_person_links','profile_snapshot','UPDATE')
);
CREATE SCHEMA tagtog_scoped_sync AUTHORIZATION CURRENT_USER;
REVOKE ALL ON SCHEMA tagtog_scoped_sync FROM PUBLIC;
CREATE TABLE tagtog_scoped_sync.fixture (
 singleton boolean PRIMARY KEY CHECK(singleton), company_id bigint NOT NULL, pms_dataset_id uuid NOT NULL,
 ems_dataset_id uuid NOT NULL, crm_dataset_id uuid NOT NULL, actor_id bigint NOT NULL, project_id bigint NOT NULL,
 ems_event_id bigint NOT NULL, crm_event_id bigint NOT NULL, registration_id bigint NOT NULL, participant_id bigint NOT NULL,
 contact_id bigint NOT NULL, person_key text NOT NULL, expires_at timestamptz NOT NULL
);
INSERT INTO tagtog_scoped_sync.fixture
 SELECT true, p.company_id,p.pms_dataset_id,p.ems_dataset_id,p.crm_dataset_id,u.id,p.pms_project_id,p.ems_event_id,p.event_id,
        r.registration_id,r.participant_id,person.database_id,person.source_person_key,:'expires_at'::timestamptz
 FROM public.tagtog_crm_project_links p
 JOIN public.events e ON e.id=p.event_id AND e.sync_destination='PARTICIPANT'
 JOIN public.tagtog_crm_registration_links r ON r.company_id=p.company_id AND r.pms_dataset_id=p.pms_dataset_id
       AND r.pms_project_id=p.pms_project_id AND r.registration_id=:'registration_id'::bigint AND r.participant_id=:'participant_id'::bigint AND r.destination='PARTICIPANT'
 JOIN public.tagtog_crm_person_links person ON person.company_id=r.company_id AND person.ems_dataset_id=p.ems_dataset_id
       AND person.source_person_key=r.source_person_key AND person.destination='PARTICIPANT'
 JOIN public.event_participants ep ON ep.id=r.participant_id AND ep.event_id=e.id AND ep.database_id=person.database_id
 JOIN public.tagtog_identity_links identity ON identity.issuer=:'issuer' AND identity.subject=:'actor_subject' AND NOT identity.management_suspended
 JOIN public.app_users u ON u.id=identity.crm_user_id
 JOIN public.user_roles ur ON ur.user_id=u.id AND ur.role='MANAGER'
 JOIN public.user_allowed_events granted ON granted.user_id=u.id AND granted.event_id=e.id
 WHERE p.company_id=:'company_id'::bigint AND p.pms_project_id=:'project_id'::bigint AND p.ems_event_id=:'ems_event_id'::bigint AND p.event_id=:'crm_event_id'::bigint AND p.managed=false
   AND p.crm_dataset_id=:'crm_dataset_id'::uuid AND p.ems_dataset_id=:'ems_dataset_id'::uuid
   AND p.pms_dataset_id=:'pms_dataset_id'::uuid AND p.destination='PARTICIPANT' AND p.client_company_id IS NULL;
DO $$BEGIN IF (SELECT count(*) FROM tagtog_scoped_sync.fixture)<>1 THEN RAISE EXCEPTION 'Exact assigned participant link missing'; END IF;END$$;
ALTER TABLE tagtog_scoped_sync.fixture ENABLE ROW LEVEL SECURITY;
CREATE POLICY crm_scoped_actor ON tagtog_scoped_sync.fixture FOR SELECT TO :"runtime_role"
 USING(expires_at>CURRENT_TIMESTAMP
   AND EXISTS(SELECT FROM public.tagtog_identity_links i WHERE i.crm_user_id=actor_id AND NOT i.management_suspended
        AND i.issuer=:'issuer' AND i.subject=:'actor_subject')
   AND EXISTS(SELECT FROM public.user_roles r WHERE r.user_id=actor_id AND r.role='MANAGER')
   AND EXISTS(SELECT FROM public.user_allowed_events e WHERE e.user_id=actor_id AND e.event_id=crm_event_id));
-- Views use their owner's base-table permissions. Repeat the trusted eligibility
-- predicate inside each projection so it applies even to an owner exempt from RLS.
SELECT pg_get_expr(polqual,polrelid) AS eligibility FROM pg_policy
 WHERE polrelid='tagtog_scoped_sync.fixture'::regclass AND polname='crm_scoped_actor' \gset
CREATE VIEW tagtog_scoped_sync.tagtog_crm_project_links WITH (security_barrier=true) AS
 SELECT t.* FROM public.tagtog_crm_project_links t WHERE EXISTS(
  SELECT FROM (SELECT * FROM tagtog_scoped_sync.fixture WHERE :eligibility) f WHERE f.expires_at>CURRENT_TIMESTAMP AND t.company_id=f.company_id AND t.pms_dataset_id=f.pms_dataset_id
  AND t.crm_dataset_id=f.crm_dataset_id AND t.ems_dataset_id=f.ems_dataset_id AND t.pms_project_id=f.project_id AND t.event_id=f.crm_event_id
  AND t.ems_event_id=f.ems_event_id AND t.managed=false AND t.destination='PARTICIPANT') WITH LOCAL CHECK OPTION;
CREATE VIEW tagtog_scoped_sync.tagtog_crm_registration_links WITH (security_barrier=true) AS
 SELECT t.* FROM public.tagtog_crm_registration_links t WHERE EXISTS(
  SELECT FROM (SELECT * FROM tagtog_scoped_sync.fixture WHERE :eligibility) f WHERE f.expires_at>CURRENT_TIMESTAMP AND t.company_id=f.company_id AND t.pms_dataset_id=f.pms_dataset_id
  AND t.pms_project_id=f.project_id AND t.registration_id=f.registration_id AND t.participant_id=f.participant_id
  AND t.source_person_key=f.person_key AND t.destination='PARTICIPANT') WITH LOCAL CHECK OPTION;
CREATE VIEW tagtog_scoped_sync.tagtog_crm_person_links WITH (security_barrier=true) AS
 SELECT t.* FROM public.tagtog_crm_person_links t WHERE EXISTS(
  SELECT FROM (SELECT * FROM tagtog_scoped_sync.fixture WHERE :eligibility) f WHERE f.expires_at>CURRENT_TIMESTAMP AND t.company_id=f.company_id AND t.ems_dataset_id=f.ems_dataset_id
  AND t.database_id=f.contact_id AND t.source_person_key=f.person_key AND t.destination='PARTICIPANT') WITH LOCAL CHECK OPTION;
GRANT USAGE ON SCHEMA tagtog_scoped_sync TO :"runtime_role";
GRANT SELECT ON ALL TABLES IN SCHEMA tagtog_scoped_sync TO :"runtime_role";
GRANT UPDATE (version,source_hash,payload_hash,event_snapshot,source_snapshot,destination,updated_at)
 ON tagtog_scoped_sync.tagtog_crm_project_links TO :"runtime_role";
GRANT UPDATE (participant_snapshot,source_snapshot,destination,source_registered_at)
 ON tagtog_scoped_sync.tagtog_crm_registration_links TO :"runtime_role";
GRANT UPDATE (profile_snapshot,email_id,email_snapshot)
 ON tagtog_scoped_sync.tagtog_crm_person_links TO :"runtime_role";
SET LOCAL ROLE :"runtime_role";
DO $$
BEGIN
  IF (SELECT count(*) FROM tagtog_scoped_sync.fixture)<>1
     OR (SELECT count(*) FROM tagtog_scoped_sync.tagtog_crm_project_links)<>1
     OR (SELECT count(*) FROM tagtog_scoped_sync.tagtog_crm_person_links)<>1
     OR (SELECT count(*) FROM tagtog_scoped_sync.tagtog_crm_registration_links)<>1
     OR has_table_privilege(current_user,'tagtog_scoped_sync.fixture','UPDATE')
     OR has_table_privilege(current_user,'tagtog_scoped_sync.tagtog_crm_project_links','INSERT')
     OR has_column_privilege(current_user,'tagtog_scoped_sync.tagtog_crm_project_links','event_id','UPDATE')
     OR NOT has_column_privilege(current_user,'tagtog_scoped_sync.tagtog_crm_registration_links','source_registered_at','UPDATE')
  THEN RAISE EXCEPTION 'Unexpected scoped record count or privileges'; END IF;
END $$;
COMMIT;
