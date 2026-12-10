"""Validate both SQL phases and office isolation in a disposable, network-isolated PostgreSQL 17."""
import argparse
import os
from pathlib import Path
import secrets
import subprocess
import time
import uuid

from render_schema import render
from import_office import convert
from schema import TABLES, MARKER

def run(args, data=None, env=None):
    proc=subprocess.run(args,input=data,capture_output=True,text=True,encoding="utf8",env=env)
    if proc.returncode:
        # Never include SQL input, environment values or connection configuration in output.
        msg=" ".join(l for l in proc.stderr.splitlines() if "ERROR:" in l)
        raise RuntimeError(msg[:250] or "Local test subprocess failed")
    return proc.stdout.strip()

def verify(schema_path):
    context=run(["docker","context","inspect","-f",'{{ (index .Endpoints "docker").Host }}'])
    if not context.startswith(("npipe://","unix://")) or os.environ.get("DOCKER_HOST","").startswith(("tcp:","ssh:")):
        raise RuntimeError("Choose a local Docker daemon")
    schema=render(schema_path.read_text(encoding="utf-8-sig"))
    name="crm-scope-smoke-"+uuid.uuid4().hex[:12]
    # Session secrets exist in the disposable client environment only.
    env=dict(os.environ,CRM_OFFICE_BIND_KEY=secrets.token_hex(32),TAGTOG_IAM_ISSUER="urn:crm:smoke")
    cid=run(["docker","run","--pull=never","--rm","-d","--network","none","--name",name,
             "--tmpfs","/var/lib/postgresql/data","-e","POSTGRES_HOST_AUTH_METHOD=trust","postgres:17-bookworm"])
    try:
        for attempt in range(60):
            if subprocess.run(["docker","exec",cid,"pg_isready","-U","postgres"],capture_output=True).returncode==0:
                break
            time.sleep(1)
        else: raise RuntimeError("Disposable Postgres did not start")
        def sql(body,db="crm_single",user="postgres"):
            return run(["docker","exec","-i","-e","CRM_OFFICE_BIND_KEY","-e","TAGTOG_IAM_ISSUER",cid,
                        "psql","-XqAtw","-v","ON_ERROR_STOP=1","-U",user,"-d",db],body,env)
        sql("CREATE ROLE crm_single_app LOGIN NOINHERIT; CREATE ROLE crm_single_onboard LOGIN NOINHERIT;\nCREATE DATABASE crm_single;","postgres")
        sql(schema)
        columns=dict(line.split("|",1) for line in sql("""
            SELECT n.nspname||'.'||c.relname,string_agg(a.attname,',' ORDER BY a.attnum)
            FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
            JOIN pg_attribute a ON a.attrelid=c.oid AND a.attnum>0 AND NOT a.attisdropped AND a.attname<>'office_id'
            WHERE c.relkind='r' AND n.nspname IN ('tagtog','public') GROUP BY n.nspname,c.relname
        """).splitlines())
        for office in (11,22):
            dataset=uuid.uuid4()
            dump=[]
            for table in TABLES:
                cols=columns[table]
                rows=[]
                if table==MARKER:
                    cols="id,application,company_id,dataset_id"
                    rows=[f"1\tCRM\t9\t{dataset}"]
                if table=="public.app_users":
                    cols="id,username,email,password,created_at"
                    rows=["81\tlegacy\tlegacy@example.test\tDO-NOT-COPY\t2026-01-01 00:00:00"]
                dump.extend([f"COPY {table} ({cols}) FROM stdin;",*rows,"\\."])
            converted=convert(("\n".join(dump)+"\n").encode(),9,office,dataset)
            assert b"DO-NOT-COPY" not in converted
            sql(converted.decode())
        assert sql("SELECT string_agg(office_id::text,',' ORDER BY office_id) FROM app_users WHERE id=81")=="11,22"
        sql(Path(__file__).with_name("02-session-scopes.sql").read_text(encoding="utf8"))
        assert sql("SELECT count(*) FROM tagtog.instance_owner",user="crm_single_app")=="0"
        ids=[]
        for office in (11,22):
            body=f"""\\getenv k CRM_OFFICE_BIND_KEY
BEGIN;
SELECT crm_control.ensure_actor({office},'urn:crm:smoke','7','operator@example.test','Office operator','ADMIN',:'k');
SELECT string_agg(DISTINCT office_id::text,',') FROM app_users;
COMMIT;
SELECT count(*) FROM app_users;"""
            values=sql(body,user="crm_single_app").splitlines()
            assert len(values)==3 and values[1:]==[str(office),"0"], values[1:]
            ids.append(int(values[0]))
        assert len(set(ids))==2
        sql(Path(__file__).with_name("06-preserve-crm-roles.sql").read_text(encoding="utf8"))
        staff=sql(r"""\getenv k CRM_OFFICE_BIND_KEY
BEGIN;
SELECT crm_control.ensure_actor(11,'urn:crm:smoke','8','qa-staff@example.test','QA staff','MANAGER',:'k') AS uid \gset
SELECT role FROM public.user_roles WHERE user_id=:'uid';
UPDATE public.user_roles SET role='ADMIN' WHERE user_id=:'uid';
SELECT crm_control.is_native_admin(:'uid');
SELECT crm_control.ensure_actor(11,'urn:crm:smoke','8','qa-staff@example.test','QA staff','MANAGER',:'k') AS uid \gset
SELECT role FROM public.user_roles WHERE user_id=:'uid';
DELETE FROM public.user_roles WHERE user_id=:'uid';
SELECT crm_control.ensure_actor(11,'urn:crm:smoke','8','qa-staff@example.test','QA staff','MANAGER',:'k') AS uid \gset
SELECT count(*) FROM public.user_roles WHERE user_id=:'uid';
UPDATE public.tagtog_identity_links SET management_suspended=true WHERE crm_user_id=:'uid';
COMMIT;""", user="crm_single_app").splitlines()
        assert staff==["MANAGER","t","ADMIN","0"], staff
        inherited=sql(r"""\getenv k CRM_OFFICE_BIND_KEY
BEGIN;
SELECT crm_control.ensure_actor(11,'urn:crm:smoke','10','owner-qa@example.test','Owner QA','ADMIN',:'k') AS uid \gset
SELECT crm_control.is_native_admin(:'uid');
SELECT role FROM public.user_roles WHERE user_id=:'uid';
SELECT crm_control.ensure_actor(11,'urn:crm:smoke','10','owner-qa@example.test','Owner QA','MANAGER',:'k') AS uid \gset
SELECT role FROM public.user_roles WHERE user_id=:'uid';
COMMIT;""",user="crm_single_app").splitlines()
        assert inherited==["f","ADMIN","MANAGER"], inherited
        try:
            sql(r"""\getenv k CRM_OFFICE_BIND_KEY
SELECT crm_control.ensure_actor(11,'urn:crm:smoke','8','qa-staff@example.test','QA staff','MANAGER',:'k');""",user="crm_single_app")
        except RuntimeError as error:
            assert "Local identity unavailable" in str(error), "Suspended profile must remain disabled"
        else:
            raise AssertionError("Suspended profile was restored by SSO")
        assert sql("SELECT count(*) FROM crm_control.offices")=="2"
        print("PASS: native DDL, two same-address users, transaction-local visibility and default deny")
    finally:
        # The container ID is returned by the Docker run above, and resolved by this process only.
        subprocess.run(["docker","stop","-t","1",cid],capture_output=True,check=True)

if __name__=="__main__":
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("schema",type=Path)
    verify(parser.parse_args().schema)
