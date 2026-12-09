-- This companion follows the transformed, data-free native schema in the same transaction.
REVOKE ALL ON DATABASE crm_single FROM PUBLIC;
REVOKE CREATE ON SCHEMA public FROM PUBLIC;
ALTER TABLE public.databases ALTER COLUMN mobile_phone TYPE varchar(255),
    ALTER COLUMN normalized_phone TYPE varchar(255), ALTER COLUMN source TYPE varchar(255);
ALTER TABLE tagtog.instance_owner ADD CHECK (company_id = office_id);
ALTER TABLE public.session_tokens ADD CHECK (tagtog_company_id IS NULL OR tagtog_company_id = office_id);
ALTER TABLE public.tagtog_crm_project_links ADD CHECK (company_id=office_id);
ALTER TABLE public.tagtog_crm_registration_links ADD CHECK (company_id=office_id);
ALTER TABLE public.tagtog_crm_person_links ADD CHECK (company_id=office_id);
DO $scope$
DECLARE row record; count_tables integer:=0;
BEGIN
  FOR row IN SELECT n.nspname AS ns,c.relname AS tbl
      FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
      JOIN pg_attribute a ON a.attrelid=c.oid AND a.attname='office_id' AND NOT a.attisdropped
      WHERE c.relkind='r' AND n.nspname IN ('public','tagtog')
  LOOP
    EXECUTE format('ALTER TABLE %I.%I ENABLE ROW LEVEL SECURITY',row.ns,row.tbl);
    EXECUTE format('ALTER TABLE %I.%I FORCE ROW LEVEL SECURITY',row.ns,row.tbl);
    EXECUTE format('CREATE POLICY office_scope ON %I.%I USING(false) WITH CHECK(false)',row.ns,row.tbl);
    count_tables:=count_tables+1;
  END LOOP;
  IF count_tables<>25 THEN RAISE EXCEPTION 'Unreviewed native tables'; END IF;
END $scope$;
