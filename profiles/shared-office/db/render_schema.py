"""Render phase 1 for an empty target using schema-only SQL from the supported native CRM."""
import argparse
from pathlib import Path
from schema import office_schema

def render(source):
    if any(line.upper().startswith(("COPY ","INSERT INTO ","SELECT PG_CATALOG.SETVAL(")) for line in source.splitlines()):
        raise ValueError("Expected a schema-only native SQL source")
    start="""\\set ON_ERROR_STOP on
BEGIN;
DO $guard$ BEGIN
 IF current_database()<>'crm_single' OR session_user<>'postgres' OR to_regclass('public.databases') IS NOT NULL OR to_regnamespace('tagtog') IS NOT NULL THEN
   RAISE EXCEPTION 'Phase 1 requires an empty shared CRM target';
 END IF;
END $guard$;
"""
    return start+office_schema(source)+"\n"+Path(__file__).with_name("01-empty-schema.sql").read_text(encoding="utf8")+"\nCOMMIT;\n"

if __name__=="__main__":
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("schema",type=Path)
    parser.add_argument("output",type=Path)
    args=parser.parse_args()
    content=render(args.schema.read_text(encoding="utf-8-sig"))
    with args.output.open("x",encoding="utf8",newline="\n") as file: file.write(content)
