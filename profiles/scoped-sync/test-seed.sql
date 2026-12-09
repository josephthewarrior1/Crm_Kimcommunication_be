CREATE ROLE qa_runtime;
CREATE SCHEMA tagtog;
CREATE TABLE tagtog.instance_owner (id bigint,application text,company_id bigint,dataset_id uuid);
INSERT INTO tagtog.instance_owner VALUES (1,'CRM',101,'00000000-0000-4000-8000-000000000003');
CREATE TABLE events (id bigint, sync_destination text);
CREATE TABLE app_users (id bigint);
CREATE TABLE user_roles (user_id bigint,role text);
CREATE TABLE user_allowed_events (user_id bigint,event_id bigint);
CREATE TABLE tagtog_identity_links (crm_user_id bigint,issuer text,subject text,management_suspended boolean);
CREATE TABLE event_participants (id bigint,event_id bigint,database_id bigint);
CREATE TABLE tagtog_crm_project_links (
 company_id bigint,pms_dataset_id uuid,crm_dataset_id uuid,ems_dataset_id uuid,pms_project_id bigint,
 event_id bigint,ems_event_id bigint,managed boolean,destination text,client_company_id bigint,version bigint,
 source_hash text,payload_hash text,event_snapshot jsonb,source_snapshot jsonb,updated_at timestamptz);
CREATE TABLE tagtog_crm_registration_links (
 company_id bigint,pms_dataset_id uuid,pms_project_id bigint,registration_id bigint,source_person_key text,
 participant_id bigint,destination text,participant_snapshot jsonb,source_snapshot jsonb,source_registered_at timestamptz);
CREATE TABLE tagtog_crm_person_links (
 company_id bigint,ems_dataset_id uuid,source_person_key text,database_id bigint,destination text,
 profile_snapshot jsonb,email_id bigint,email_snapshot jsonb);
INSERT INTO events VALUES (103,'PARTICIPANT'),(203,'PARTICIPANT');
INSERT INTO app_users VALUES (111);
INSERT INTO user_roles VALUES (111,'MANAGER');
INSERT INTO user_allowed_events VALUES (111,103);
INSERT INTO tagtog_identity_links VALUES (111,'https://accounts.example.test','test-subject',false);
INSERT INTO event_participants VALUES (105,103,106),(205,203,206);
INSERT INTO tagtog_crm_project_links(company_id,pms_dataset_id,crm_dataset_id,ems_dataset_id,pms_project_id,event_id,ems_event_id,managed,destination,version)
 SELECT 101,'00000000-0000-4000-8000-000000000001','00000000-0000-4000-8000-000000000003',
 '00000000-0000-4000-8000-000000000002',102+n,103+n,104+n,false,'PARTICIPANT',1 FROM unnest(ARRAY[0,100]) AS n;
INSERT INTO tagtog_crm_person_links(company_id,ems_dataset_id,source_person_key,database_id,destination)
 SELECT 101,'00000000-0000-4000-8000-000000000002','person-'||n,106+n,'PARTICIPANT' FROM unnest(ARRAY[0,100]) AS n;
INSERT INTO tagtog_crm_registration_links(company_id,pms_dataset_id,pms_project_id,registration_id,source_person_key,participant_id,destination)
 SELECT 101,'00000000-0000-4000-8000-000000000001',102+n,107+n,'person-'||n,105+n,'PARTICIPANT' FROM unnest(ARRAY[0,100]) AS n;
GRANT SELECT ON ALL TABLES IN SCHEMA public TO qa_runtime;
