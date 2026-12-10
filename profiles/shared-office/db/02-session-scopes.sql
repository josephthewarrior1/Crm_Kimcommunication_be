\set ON_ERROR_STOP on
\getenv office_bind_key CRM_OFFICE_BIND_KEY
\getenv iam_issuer TAGTOG_IAM_ISSUER
BEGIN;
DO $$
BEGIN
 IF current_database()<>'crm_single' OR session_user<>'postgres' THEN
  RAISE EXCEPTION 'Wrong local migration target';
 END IF;
 IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname='crm_single_control') THEN
  CREATE ROLE crm_single_control NOLOGIN NOSUPERUSER NOBYPASSRLS NOINHERIT NOCREATEDB NOCREATEROLE;
 END IF;
END $$;

CREATE TEMP TABLE shared_crm_inputs(bind_key text NOT NULL CHECK (bind_key ~ '^[A-Za-z0-9_-]{64}$'),
  issuer text NOT NULL CHECK (length(issuer) BETWEEN 1 AND 500));
INSERT INTO shared_crm_inputs VALUES (:'office_bind_key', :'iam_issuer');
DROP TABLE shared_crm_inputs;

REVOKE ALL ON DATABASE crm_single FROM PUBLIC;
GRANT CONNECT ON DATABASE crm_single TO crm_single_app,crm_single_onboard;
REVOKE CREATE ON SCHEMA public FROM PUBLIC;
DO $roles$
DECLARE r text;
BEGIN
 FOREACH r IN ARRAY ARRAY['crm_single_app','crm_single_onboard'] LOOP
  IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname=r AND rolcanlogin AND NOT rolsuper AND NOT rolbypassrls
                 AND NOT rolcreaterole AND NOT rolcreatedb AND NOT rolinherit) THEN
    RAISE EXCEPTION 'Missing restricted shared CRM role %',r;
  END IF;
 END LOOP;
 IF EXISTS(SELECT FROM pg_roles WHERE rolname='crm_single_control' AND
              (rolcanlogin OR rolsuper OR rolbypassrls OR rolcreaterole OR rolcreatedb OR rolinherit)) THEN
   RAISE EXCEPTION 'Unsafe shared CRM control role';
 END IF;
 IF EXISTS(SELECT FROM pg_auth_members m JOIN pg_roles r ON r.oid=m.member
           WHERE r.rolname IN ('crm_single_app','crm_single_onboard','crm_single_control')) THEN
   RAISE EXCEPTION 'Shared CRM roles cannot inherit other memberships';
 END IF;
END $roles$;
CREATE SCHEMA crm_crypto;
CREATE EXTENSION pgcrypto WITH SCHEMA crm_crypto;
REVOKE ALL ON SCHEMA crm_crypto FROM PUBLIC;
GRANT USAGE ON SCHEMA crm_crypto TO crm_single_control;
CREATE SCHEMA crm_control AUTHORIZATION crm_single_control;
GRANT USAGE ON SCHEMA crm_control TO crm_single_app,crm_single_onboard;
GRANT USAGE ON SCHEMA tagtog,public TO crm_single_app,crm_single_control;

SET LOCAL ROLE crm_single_control;
CREATE TABLE crm_control.settings (
 singleton boolean PRIMARY KEY CHECK (singleton),
 binding_key_hash bytea NOT NULL,
 scope_key bytea NOT NULL,
 iam_issuer text NOT NULL
);
INSERT INTO crm_control.settings VALUES (true,sha256(convert_to(:'office_bind_key','UTF8')),
 crm_crypto.gen_random_bytes(32),:'iam_issuer');
CREATE TABLE crm_control.offices (
 id bigint PRIMARY KEY CHECK(id>0), dataset_id uuid NOT NULL UNIQUE DEFAULT gen_random_uuid()
);
CREATE TABLE crm_control.session_directory (
 fingerprint bytea PRIMARY KEY CHECK(octet_length(fingerprint)=32),
 office_id bigint NOT NULL REFERENCES crm_control.offices(id),
 native_session_id bigint NOT NULL, expires_at timestamptz NOT NULL,
 UNIQUE (office_id,native_session_id)
);
CREATE TABLE crm_control.managed_actors (
 office_id bigint NOT NULL REFERENCES crm_control.offices(id), issuer text NOT NULL, subject text NOT NULL,
 native_id bigint NOT NULL, admin_origin text CHECK(admin_origin IN ('INHERITED','EXPLICIT')), PRIMARY KEY(office_id,issuer,subject), UNIQUE(office_id,native_id)
);
RESET ROLE;
INSERT INTO crm_control.offices(id,dataset_id) SELECT office_id,dataset_id FROM tagtog.instance_owner;

CREATE FUNCTION crm_control.scope_signature(p_office text) RETURNS text
LANGUAGE sql STABLE SECURITY DEFINER PARALLEL RESTRICTED SET search_path=pg_catalog,pg_temp AS $$
 SELECT encode(crm_crypto.hmac(convert_to(concat_ws(':',current_database(),session_user,
        pg_backend_pid(),pg_current_xact_id(),p_office),'UTF8'),s.scope_key,'sha256'),'hex')
 FROM crm_control.settings s WHERE s.singleton
$$;
CREATE OR REPLACE FUNCTION tagtog.office_id() RETURNS bigint
LANGUAGE plpgsql STABLE SECURITY DEFINER PARALLEL RESTRICTED SET search_path=pg_catalog,pg_temp AS $$
DECLARE token text:=current_setting('crm_single.scope',true); parts text[];
BEGIN
 IF token IS NULL OR length(token)>84 THEN RETURN NULL; END IF;
 parts:=regexp_match(token,'^([1-9][0-9]{0,18})[.]([0-9a-f]{64})$');
 IF parts IS NULL OR parts[2]<>crm_control.scope_signature(parts[1]) THEN RETURN NULL; END IF;
 RETURN parts[1]::bigint;
END $$;
CREATE FUNCTION crm_control.put_scope(p_office bigint) RETURNS bigint
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
DECLARE bound bigint:=tagtog.office_id();
BEGIN
 IF bound IS NOT NULL AND bound<>p_office THEN RAISE EXCEPTION 'Office changed within transaction' USING ERRCODE='42501'; END IF;
 PERFORM set_config('crm_single.scope',p_office::text||'.'||crm_control.scope_signature(p_office::text),true);
 RETURN p_office;
END $$;
CREATE FUNCTION crm_control.require_key(p_key text) RETURNS void
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
BEGIN
 IF p_key IS NULL OR length(p_key)<>64 OR NOT EXISTS (SELECT FROM crm_control.settings
    WHERE singleton AND binding_key_hash=sha256(convert_to(p_key,'UTF8'))) THEN
   RAISE EXCEPTION 'Verified authorization required' USING ERRCODE='42501';
 END IF;
END $$;

DO $$
DECLARE r record; old_check text; n integer:=0; qualified text;
BEGIN
 FOR r IN SELECT c.oid,nspname,relname,a.attnum FROM pg_class c JOIN pg_namespace ns ON ns.oid=c.relnamespace
          JOIN pg_attribute a ON a.attrelid=c.oid AND a.attname='office_id' AND NOT a.attisdropped
          WHERE c.relkind='r' AND nspname IN ('public','tagtog') LOOP
  qualified:=format('%I.%I',r.nspname,r.relname);
  SELECT conname INTO STRICT old_check FROM pg_constraint
    WHERE conrelid=r.oid AND contype='c' AND conkey=ARRAY[r.attnum]::smallint[];
  EXECUTE format('ALTER TABLE %s DROP CONSTRAINT %I',qualified,old_check);
  EXECUTE format('ALTER TABLE %s ADD CONSTRAINT known_office FOREIGN KEY(office_id) REFERENCES crm_control.offices(id)',qualified);
  EXECUTE format('DROP POLICY office_scope ON %s',qualified);
  EXECUTE format('CREATE POLICY office_scope ON %s TO crm_single_app USING (office_id=(SELECT tagtog.office_id())) WITH CHECK (office_id=(SELECT tagtog.office_id()))',qualified);
  EXECUTE format('GRANT %s ON %s TO crm_single_app',
    CASE WHEN r.nspname='tagtog' THEN 'SELECT' ELSE 'SELECT,INSERT,UPDATE,DELETE' END,qualified);
  n:=n+1;
 END LOOP;
 IF n<>25 THEN RAISE EXCEPTION 'Unreviewed native table coverage'; END IF;
END $$;
GRANT USAGE ON ALL SEQUENCES IN SCHEMA public TO crm_single_app;
CREATE POLICY marker_provision ON tagtog.instance_owner TO crm_single_control USING(true) WITH CHECK (office_id=company_id);
GRANT SELECT,INSERT ON tagtog.instance_owner TO crm_single_control;
DO $$
DECLARE t text; seq text;
BEGIN
 FOREACH t IN ARRAY ARRAY['app_users','user_roles','tagtog_identity_links'] LOOP
  EXECUTE format('CREATE POLICY provision_actor ON public.%I TO crm_single_control USING (office_id=(SELECT tagtog.office_id())) WITH CHECK (office_id=(SELECT tagtog.office_id()))',t);
 END LOOP;
 FOREACH t IN ARRAY ARRAY['app_users','tagtog_identity_links'] LOOP
  seq:=pg_get_serial_sequence('public.'||t,'id');
  EXECUTE format('GRANT USAGE ON SEQUENCE %s TO crm_single_control',seq);
 END LOOP;
END $$;
GRANT SELECT,INSERT,UPDATE ON public.app_users,public.tagtog_identity_links TO crm_single_control;
GRANT SELECT,INSERT,DELETE ON public.user_roles TO crm_single_control;

CREATE FUNCTION crm_control.ensure_office(p_office bigint) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
DECLARE dataset uuid;
BEGIN
 IF p_office IS NULL OR p_office<=0 THEN RAISE EXCEPTION 'Invalid IAM office' USING ERRCODE='22023'; END IF;
 INSERT INTO crm_control.offices(id) VALUES(p_office) ON CONFLICT(id) DO NOTHING;
 SELECT dataset_id INTO STRICT dataset FROM crm_control.offices WHERE id=p_office;
 INSERT INTO tagtog.instance_owner(office_id,id,application,company_id,dataset_id)
 VALUES(p_office,1,'CRM',p_office,dataset) ON CONFLICT(office_id,id) DO NOTHING;
 IF NOT EXISTS(SELECT FROM tagtog.instance_owner WHERE office_id=p_office AND company_id=p_office
               AND id=1 AND application='CRM' AND dataset_id=dataset) THEN
  RAISE EXCEPTION 'Native CRM dataset mismatch'; END IF;
 RETURN dataset;
END $$;
CREATE FUNCTION crm_control.bind_authorized_office(p_office bigint,p_key text) RETURNS bigint
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
BEGIN
 PERFORM crm_control.require_key(p_key);
 PERFORM crm_control.ensure_office(p_office);
 RETURN crm_control.put_scope(p_office);
END $$;
CREATE FUNCTION crm_control.record_native_admin() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
BEGIN
 IF TG_OP IN ('UPDATE','DELETE') AND OLD.role='ADMIN' THEN
  UPDATE crm_control.managed_actors SET admin_origin=NULL WHERE office_id=OLD.office_id AND native_id=OLD.user_id;
 END IF;
 IF TG_OP IN ('UPDATE','INSERT') AND NEW.role='ADMIN' THEN
  UPDATE crm_control.managed_actors SET admin_origin='EXPLICIT' WHERE office_id=NEW.office_id AND native_id=NEW.user_id;
 END IF;
 RETURN NULL;
END $$;
CREATE TRIGGER crm_record_native_admin AFTER INSERT OR UPDATE OR DELETE ON public.user_roles
FOR EACH ROW EXECUTE FUNCTION crm_control.record_native_admin();
CREATE FUNCTION crm_control.is_native_admin(p_user bigint) RETURNS boolean
LANGUAGE sql STABLE SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
 SELECT EXISTS(SELECT FROM public.user_roles WHERE office_id=tagtog.office_id() AND user_id=p_user AND role='ADMIN')
 AND NOT EXISTS(SELECT FROM crm_control.managed_actors WHERE office_id=tagtog.office_id()
                AND native_id=p_user AND admin_origin IS DISTINCT FROM 'EXPLICIT')
$$;
CREATE FUNCTION crm_control.ensure_actor(p_office bigint,p_issuer text,p_subject text,p_email text,
                                         p_name text,p_role text,p_key text) RETURNS bigint
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
DECLARE uid bigint; uname text; email_value text:=lower(btrim(p_email));
BEGIN
 PERFORM crm_control.require_key(p_key);
 IF p_issuer IS NULL OR NOT EXISTS(SELECT FROM crm_control.settings WHERE singleton AND iam_issuer=p_issuer)
    OR length(coalesce(p_subject,'')) NOT BETWEEN 1 AND 64 OR length(coalesce(email_value,'')) NOT BETWEEN 3 AND 255
    OR email_value !~ '^[^[:space:]@]+@[^[:space:]@]+$' OR length(coalesce(p_name,''))>255
    OR p_role IS NULL OR p_role NOT IN ('ADMIN','MANAGER') THEN
  RAISE EXCEPTION 'Invalid local IAM profile' USING ERRCODE='22023';
 END IF;
 PERFORM crm_control.ensure_office(p_office);
 PERFORM crm_control.put_scope(p_office);
 PERFORM pg_advisory_xact_lock(hashtextextended(p_office::text||':'||p_issuer||':'||p_subject,0));
 SELECT native_id INTO uid FROM crm_control.managed_actors
  WHERE office_id=p_office AND issuer=p_issuer AND subject=p_subject;
 IF NOT FOUND THEN
  IF EXISTS(SELECT FROM public.app_users WHERE lower(email)=email_value)
     OR EXISTS(SELECT FROM public.tagtog_identity_links WHERE issuer=p_issuer AND subject=p_subject) THEN
    RAISE EXCEPTION 'Native identity requires explicit reconciliation' USING ERRCODE='23505'; END IF;
  uname:='iam-'||encode(sha256(convert_to(p_issuer||':'||p_subject,'UTF8')),'hex');
  INSERT INTO public.app_users(username,email,full_name,password,created_at)
    VALUES(uname,email_value,nullif(btrim(p_name),''),'!LOCAL-IAM-ONLY!',now()) RETURNING id INTO uid;
  INSERT INTO public.tagtog_identity_links(issuer,subject,crm_user_id,updated_at) VALUES(p_issuer,p_subject,uid,now());
  INSERT INTO public.user_roles(user_id,role) VALUES(uid,p_role);
  INSERT INTO crm_control.managed_actors(office_id,issuer,subject,native_id,admin_origin)
     VALUES(p_office,p_issuer,p_subject,uid,CASE WHEN p_role='ADMIN' THEN 'INHERITED' END);
 ELSE
  IF NOT EXISTS(SELECT FROM public.tagtog_identity_links WHERE issuer=p_issuer AND subject=p_subject
      AND crm_user_id=uid AND NOT management_suspended) THEN
    RAISE EXCEPTION 'Local identity unavailable' USING ERRCODE='42501'; END IF;
  UPDATE public.app_users SET email=email_value, full_name=nullif(btrim(p_name),'') WHERE id=uid
     AND (email,full_name) IS DISTINCT FROM (email_value,nullif(btrim(p_name),''));
  -- A prior automatic OWNER grant expires on demotion. Explicit native grants and revocations survive.
  IF p_role='MANAGER' AND EXISTS(SELECT FROM crm_control.managed_actors
      WHERE office_id=p_office AND native_id=uid AND admin_origin='INHERITED') THEN
    DELETE FROM public.user_roles WHERE user_id=uid AND role='ADMIN';
    IF FOUND AND NOT EXISTS(SELECT FROM public.user_roles WHERE user_id=uid) THEN
      INSERT INTO public.user_roles(user_id,role) VALUES(uid,'MANAGER');
    END IF;
  END IF;
 END IF;
 RETURN uid;
END $$;

CREATE FUNCTION crm_control.index_session() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
BEGIN
 IF TG_OP IN ('UPDATE','DELETE') THEN
  DELETE FROM crm_control.session_directory WHERE office_id=OLD.office_id AND native_session_id=OLD.id;
 END IF;
 IF TG_OP IN ('INSERT','UPDATE') THEN
  IF NEW.token_hash ~ '^[0-9a-f]{64}$' AND NEW.tagtog_company_id=NEW.office_id AND NOT NEW.tagtog_revoked
     AND NEW.tagtog_expires_at IS NOT NULL THEN
    INSERT INTO crm_control.session_directory(fingerprint,office_id,native_session_id,expires_at)
    VALUES(sha256(decode(NEW.token_hash,'hex')),NEW.office_id,NEW.id,
           least(NEW.expires_at AT TIME ZONE 'UTC',NEW.tagtog_expires_at));
  END IF;
 END IF;
 RETURN NULL;
END $$;
CREATE TRIGGER crm_single_session_index AFTER INSERT OR UPDATE OR DELETE ON public.session_tokens
FOR EACH ROW EXECUTE FUNCTION crm_control.index_session();
CREATE FUNCTION crm_control.bind_session(p_hash text) RETURNS bigint
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
DECLARE bound bigint;
BEGIN
 IF p_hash IS NOT NULL AND length(p_hash)=64 AND p_hash ~ '^[0-9a-f]{64}$' THEN
  SELECT office_id INTO bound FROM crm_control.session_directory
     WHERE fingerprint=sha256(decode(p_hash,'hex')) AND expires_at>statement_timestamp();
 END IF;
 IF bound IS NULL THEN PERFORM set_config('crm_single.scope','',true); RETURN NULL; END IF;
 RETURN crm_control.put_scope(bound);
END $$;

ALTER FUNCTION tagtog.office_id() OWNER TO crm_single_control;
DO $$
DECLARE fn regprocedure;
BEGIN
 FOR fn IN SELECT p.oid::regprocedure FROM pg_proc p WHERE p.pronamespace='crm_control'::regnamespace LOOP
   EXECUTE format('ALTER FUNCTION %s OWNER TO crm_single_control',fn);
 END LOOP;
END $$;
REVOKE EXECUTE ON ALL FUNCTIONS IN SCHEMA crm_control FROM PUBLIC;
REVOKE EXECUTE ON FUNCTION tagtog.office_id() FROM PUBLIC;
GRANT EXECUTE ON FUNCTION tagtog.office_id() TO crm_single_app;
GRANT EXECUTE ON FUNCTION crm_control.bind_session(text),crm_control.bind_authorized_office(bigint,text),
 crm_control.ensure_actor(bigint,text,text,text,text,text,text) TO crm_single_app;
GRANT EXECUTE ON FUNCTION crm_control.is_native_admin(bigint) TO crm_single_app;
GRANT EXECUTE ON FUNCTION crm_control.ensure_office(bigint) TO crm_single_onboard;
REVOKE ALL ON FUNCTION public.crm_tagtog_lock_native_users() FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.crm_tagtog_lock_native_users() TO crm_single_app;
COMMIT;
