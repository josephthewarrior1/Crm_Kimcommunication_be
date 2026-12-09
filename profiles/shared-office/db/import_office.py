"""Convert an explicitly identified dedicated-office data-only PG dump into one office import."""
import argparse
import re
import sys
from pathlib import Path
from uuid import UUID

from schema import HISTORY, MARKER, TABLES

COPY=re.compile(rb"^COPY ([\w.]+) \(([^)]+)\) FROM stdin;\r?\n(.*?)^\\\.\r?$",re.M|re.S)
LINKS={"public.tagtog_crm_project_links","public.tagtog_crm_person_links","public.tagtog_crm_registration_links"}

def convert(raw,source,target,dataset):
    if min(source,target)<=0 or max(source,target)>=2**63 or not UUID(str(dataset)).int:
        raise ValueError("Expected positive office identifiers and a dataset UUID")
    blocks={}
    for match in COPY.finditer(raw):
        table=match[1].decode("ascii")
        if table in blocks or table not in set(TABLES)|HISTORY:
            raise ValueError("Unexpected or repeated source table")
        cols=[word.strip() for word in match[2].split(b",")]
        if len(set(cols))!=len(cols) or b"office_id" in cols or not all(re.fullmatch(rb"[a-z][a-z0-9_]*",c) for c in cols):
            raise ValueError("Expected a dedicated native table")
        rows=[]
        for line in match[3].split(b"\n"):
            if not line: continue
            cells=line.removesuffix(b"\r").split(b"\t")
            if len(cells)!=len(cols): raise ValueError("Invalid COPY row width")
            if table==MARKER or table in LINKS:
                pos=cols.index(b"company_id")
                if cells[pos]!=str(source).encode(): raise ValueError("Source office marker mismatch")
                cells[pos]=str(target).encode()
            if table==MARKER:
                marker=dict(zip(cols,cells))
                if (marker[b"id"],marker[b"application"],marker[b"dataset_id"])!=(b"1",b"CRM",str(dataset).encode()):
                    raise ValueError("Source CRM dataset mismatch")
            if table=="public.app_users": cells[cols.index(b"password")]=b"!SHARED-SSO-ONLY!"
            if table not in HISTORY and table!="public.session_tokens":
                rows.append(b"\t".join([*cells,str(target).encode()]))
        blocks[table]=(cols,rows)
    required=set(TABLES)-{"public.session_tokens","public.database_merge_audits"}
    if not required.issubset(blocks) or len(blocks[MARKER][1])!=1:
        raise ValueError("Incomplete native office data")
    sql=[b"\\set ON_ERROR_STOP on\nBEGIN;\n",f"""DO $guard$ BEGIN
 IF current_database()<>'crm_single' OR session_user<>'postgres' OR to_regclass('crm_control.offices') IS NOT NULL
 OR EXISTS (SELECT FROM tagtog.instance_owner WHERE office_id={target}) THEN
 RAISE EXCEPTION 'Import requires phase 1 and an unused target office'; END IF;
END $guard$;
SET LOCAL search_path=public,pg_catalog;
""".encode()]
    for table in TABLES:
        if table=="public.session_tokens" or table not in blocks: continue
        cols,rows=blocks[table]
        sql.append(b"COPY "+table.encode()+b" ("+b",".join([*cols,b"office_id"])+b") FROM stdin;\n")
        sql.extend(row+b"\n" for row in rows)
        sql.append(b"\\.\n")
    sql.append(b"CREATE TEMP TABLE shared_watermarks(seq text, n bigint) ON COMMIT DROP;\n")
    for seq,n in re.findall(rb"SELECT pg_catalog.setval\('(public\.\w+)', (\d+), true\);",raw):
        sql.append(b"INSERT INTO shared_watermarks VALUES ('"+seq+b"',"+n+b");\n")
    sql.append(b"""DO $advance$
DECLARE s record; high bigint; native_high bigint; current_high bigint; ledger_called boolean;
BEGIN
 FOR s IN SELECT t.relname,a.attname,pg_get_serial_sequence('public.'||t.relname,a.attname) AS seq
  FROM pg_class t JOIN pg_attribute a ON a.attrelid=t.oid AND a.attnum>0 AND NOT a.attisdropped
  WHERE t.relnamespace='public'::regnamespace AND t.relkind='r' LOOP
  IF s.seq IS NULL THEN CONTINUE; END IF;
  EXECUTE format('SELECT max(%I) FROM public.%I',s.attname,s.relname) INTO high;
  SELECT max(n) INTO native_high FROM shared_watermarks WHERE seq=s.seq;
  EXECUTE format('SELECT last_value,is_called FROM %s',s.seq::regclass) INTO current_high,ledger_called;
  high:=greatest(high,native_high,CASE WHEN ledger_called THEN current_high END);
  PERFORM setval(s.seq::regclass,greatest(1,high),high IS NOT NULL);
 END LOOP;
END $advance$;
COMMIT;
""")
    return b"".join(sql)

if __name__=="__main__":
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("archive",type=Path,help="Trusted native pg_dump --data-only plain SQL file")
    p.add_argument("--source-office",type=int,required=True)
    p.add_argument("--target-office",type=int,required=True)
    p.add_argument("--dataset",type=UUID,required=True)
    args=p.parse_args()
    sys.stdout.buffer.write(convert(args.archive.read_bytes(),args.source_office,args.target_office,args.dataset))
