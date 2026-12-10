\set ON_ERROR_STOP on
BEGIN;
DO $$
BEGIN
 IF current_database() <> 'crm_single' OR session_user <> 'postgres'
   OR NOT EXISTS(SELECT FROM pg_proc WHERE oid=to_regprocedure('crm_control.ensure_actor(bigint,text,text,text,text,text,text)')
                 AND prosecdef AND pg_get_userbyid(proowner)='crm_single_control') THEN
  RAISE EXCEPTION 'Choose the existing shared CRM database';
 END IF;
END $$;
ALTER TABLE crm_control.managed_actors ADD COLUMN IF NOT EXISTS admin_origin text CHECK (admin_origin IN ('INHERITED','EXPLICIT'));
CREATE OR REPLACE FUNCTION crm_control.record_native_admin() RETURNS trigger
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
CREATE OR REPLACE TRIGGER crm_record_native_admin AFTER INSERT OR UPDATE OR DELETE ON public.user_roles
FOR EACH ROW EXECUTE FUNCTION crm_control.record_native_admin();
CREATE OR REPLACE FUNCTION crm_control.is_native_admin(p_user bigint) RETURNS boolean
LANGUAGE sql STABLE SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
 SELECT EXISTS(SELECT FROM public.user_roles WHERE office_id=tagtog.office_id() AND user_id=p_user AND role='ADMIN')
 AND NOT EXISTS(SELECT FROM crm_control.managed_actors WHERE office_id=tagtog.office_id()
                AND native_id=p_user AND admin_origin IS DISTINCT FROM 'EXPLICIT')
$$;
ALTER FUNCTION crm_control.is_native_admin(bigint) OWNER TO crm_single_control;
ALTER FUNCTION crm_control.record_native_admin() OWNER TO crm_single_control;
REVOKE ALL ON FUNCTION crm_control.record_native_admin(),crm_control.is_native_admin(bigint) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION crm_control.is_native_admin(bigint) TO crm_single_app;
CREATE OR REPLACE FUNCTION crm_control.ensure_actor(p_office bigint,p_issuer text,p_subject text,p_email text,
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
COMMIT;
