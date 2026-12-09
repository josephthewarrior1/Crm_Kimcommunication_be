"""Build a separate shared-office CRM jar from the checked-out native application."""
import argparse
from pathlib import Path
import os
import shutil
import subprocess
import tempfile
from zipfile import ZipFile

PROFILE = Path(__file__).resolve().parent
REPO = PROFILE.parents[1]

def build(output, offline, replace=False):
    if output.exists() and not replace:
        raise ValueError("Choose a new output path for the optional shared-office jar")
    maven = shutil.which("mvn") or shutil.which("mvn.cmd")
    if not maven:
        raise RuntimeError("Maven and JDK 17 are required")
    with tempfile.TemporaryDirectory() as temporary:
        stage = Path(temporary)
        shutil.copy2(REPO / "pom.xml", stage / "pom.xml")
        shutil.copytree(REPO / "src/main", stage / "src/main")
        subprocess.run(["git", "init", "--quiet"], cwd=stage, check=True)
        apply = ["git", "-c", "core.autocrlf=input", "apply"]
        subprocess.run([*apply, "--check", str(PROFILE / "native.patch")], cwd=stage, check=True)
        subprocess.run([*apply, str(PROFILE / "native.patch")], cwd=stage, check=True)
        for source in (PROFILE / "src/main").rglob("*.java"):
            target = stage / source.relative_to(PROFILE)
            if target.exists():
                raise RuntimeError("Native source now provides " + target.name)
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(source, target)
        shutil.copytree(PROFILE / "src/test", stage / "src/test")
        args=[maven, "-q", "-Dproject.build.sourceEncoding=UTF-8", "package"]
        if offline: args.insert(1,"--offline")
        subprocess.run(args,cwd=stage,check=True)
        artifacts=list((stage/"target").glob("*.jar"))
        if len(artifacts)!=1: raise RuntimeError("Expected one packaged Spring Boot artifact")
        with ZipFile(artifacts[0]) as jar:
            for entry in ("com/crm/tagtog/OfficeSessionFilter","com/crm/tagtog/OfficeDataSource","com/crm/integration/OfficeSyncRegistry"):
                if "BOOT-INF/classes/"+entry+".class" not in jar.namelist():
                    raise RuntimeError("Missing shared CRM class: "+entry)
        output.parent.mkdir(parents=True,exist_ok=True)
        if replace:
            with tempfile.NamedTemporaryFile(dir=output.parent, delete=False) as swap:
                pending = Path(swap.name)
            try:
                shutil.copyfile(artifacts[0], pending)
                os.replace(pending, output)
            finally:
                pending.unlink(missing_ok=True)
        else:
            with artifacts[0].open("rb") as source, output.open("xb") as target:
                shutil.copyfileobj(source, target)

if __name__=="__main__":
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output",type=Path)
    parser.add_argument("--offline",action="store_true")
    opts=parser.parse_args()
    output = opts.output.resolve() if opts.output else REPO / "target" / "crm-shared-office.jar"
    build(output, opts.offline, replace=opts.output is None)
