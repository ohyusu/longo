#!/usr/bin/env python3
"""Prepare a new private default-entry deployment. No PostgreSQL start, migration,
production qualification or execution; explicit test scope may create test-only admission.
"""
from pathlib import Path
import argparse,base64,hashlib,json,os,re,secrets,subprocess,sys

def main(argv=None):
    p=argparse.ArgumentParser(description=__doc__)
    for name in ['classpath','jdk','worker-jdk','oci-runtime','oci-image','oci-platform','base-profile','output','database-url','database-user','database-password-file']:
        p.add_argument('--'+name,required=True)
    p.add_argument('--service-port',required=True,type=int);p.add_argument('--model-port',required=True,type=int)
    p.add_argument('--repository',default=str(Path(__file__).resolve().parents[2]),help='Checkout supplying the TypeScript source client')
    p.add_argument('--scope',required=True,choices=['INTEGRATION_TEST_ONLY','LIVE'],help='LIVE prepares an unqualified candidate; approval remains external')
    a=p.parse_args(argv);a.integration=a.scope=='INTEGRATION_TEST_ONLY';root=Path(a.output).absolute();base=Path(__file__).resolve().parent
    if root.exists():raise SystemExit('Output must be a new directory; existing state is never replaced')
    match = re.fullmatch(r'jdbc:postgresql://127\.0\.0\.1:([0-9]{1,5})/(longo_workspace_[a-z0-9][a-z0-9_]{0,31})', a.database_url)
    if not match or a.database_user != match.group(2):
        raise SystemExit('Use a dedicated loopback longo_workspace_* database and its identically named owner')
    db_port = int(match.group(1))
    if any(not 1024 <= port <= 65535 for port in (a.service_port, a.model_port, db_port)):
        raise SystemExit('Ports must be in the range 1024..65535')
    if len({a.service_port,a.model_port,db_port})!=3:raise SystemExit('Ports must be distinct')
    cp=[str(Path(x).resolve(strict=True)) for x in json.loads(Path(a.classpath).read_text())]
    if len(cp)!=len(set(cp)) or not cp or any(not x.endswith('.jar') or 'test-fixtures' in x or '/test-classes/' in x for x in cp):raise SystemExit('Explicit distinct production JARs only')
    jdk=Path(a.jdk).resolve(strict=True);worker_jdk=Path(a.worker_jdk).resolve(strict=True);oci=Path(a.oci_runtime).resolve(strict=True)
    if not re.fullmatch(r'[^\s@]+@sha256:[a-f0-9]{64}',a.oci_image):raise SystemExit('An actual pinned OCI digest is required')
    os.umask(0o077);root.mkdir(mode=0o700);root=root.resolve()
    for d in ['source','private','worker-home','retention','retention/content','retention/pins','helper-classes']:(root/d).mkdir(mode=0o700)
    (root/'source/hello.txt').write_text('original managed workspace\n');(root/'source/README.md').write_text('Default entry consumer; original isolated source.\n')
    # The whole fixture product is one exact text output. This fixed, original
    # verifier rejects wrong content, missing final newline, and extra lines.
    verifier='''#!/bin/sh
set -eu
{
  IFS= read -r actual || { printf '%s\\n' 'missing complete output line' >&2; exit 1; }
  [ "$actual" = 'updated through original managed authority' ] || { printf '%s\\n' 'unexpected output' >&2; exit 1; }
  extra=''
  if IFS= read -r extra || [ -n "$extra" ]; then
    printf '%s\\n' 'extra output bytes' >&2; exit 1
  fi
} < hello.txt
printf '%s\\n' 'PROJECT_VERIFY_OK'
'''
    (root/'source/verify.sh').write_text(verifier)
    (root/'fixture-contract.json').write_text(json.dumps({'expectedContent':'updated through original managed authority\n',
        'verificationArgv':['/bin/sh','verify.sh'],'verificationKind':'PROJECT_VERIFY_SCRIPT','scopePaths':['.'],
        'originalFiles':{name:hashlib.sha256((root/'source'/name).read_bytes()).hexdigest() for name in ['hello.txt','README.md','verify.sh']},
        'onlyExpectedChangedFile':'hello.txt','scope':'The complete fixed fixture task; not arbitrary real project quality'},indent=2)+'\n')
    commands=[]
    def run(argv,**kw):
        commands.append(argv);result=subprocess.run(argv,capture_output=True,text=True,check=False,**kw)
        if result.returncode:
            (root/'failed-command.stdout').write_text(result.stdout);(root/'failed-command.stderr').write_text(result.stderr)
            raise RuntimeError('Preparation command failed; see private outputs')
        return result
    run(['git','init','-b','main',str(root/'source')]);run(['git','-C',str(root/'source'),'add','hello.txt','README.md','verify.sh'])
    run(['git','-C',str(root/'source'),'-c','user.name=Longo Default Entry','-c','user.email=longo-workspace@example.invalid','commit','-m','Original consumer source'])
    for name in ['business-token','model-token']:(root/'private'/name).write_text(secrets.token_urlsafe(32))
    for name in ['inbox-key.base64','material-key.base64']:(root/'private'/name).write_text(base64.b64encode(secrets.token_bytes(32)).decode())
    password=Path(a.database_password_file).read_text().strip()
    if not re.fullmatch(r'[\x21-\x7e]{1,8192}',password):raise RuntimeError('Explicit bounded test database password required')
    (root/'private/database-password').write_text(password)
    inp={'directory':str(root),'classpath':cp,'serviceJdk':str(jdk),'workerJdk':str(worker_jdk),'ociRuntime':str(oci),'ociImage':a.oci_image,
         'ociPlatform':a.oci_platform,'baseProfile':str(Path(a.base_profile).resolve(strict=True)),'modelEndpoint':f'http://127.0.0.1:{a.model_port}/v1',
         'serviceEndpoint':f'http://127.0.0.1:{a.service_port}','modelPort':a.model_port,'executionScope':'default-entry-'+secrets.token_hex(8),
         'databaseUrl':a.database_url,'databaseUser':a.database_user,'repository':str(Path(a.repository).resolve(strict=True))}
    input_file=root/'preparation-input.json';input_file.write_text(json.dumps(inp,indent=2)+'\n')
    before={x:hashlib.sha256(Path(x).read_bytes()).hexdigest() for x in cp}
    try:
        run([str(jdk/'bin/javac'),'--release','17','-cp',os.pathsep.join(cp),'-d',str(root/'helper-classes'),str(base/'PrepareDefaultEntry.java'),str(base/'IntegrationEntry.java')])
        run([str(jdk/'bin/java'),'-Duser.home='+str(root/'worker-home'),'-cp',os.pathsep.join([str(root/'helper-classes'),*cp]),'PrepareDefaultEntry',str(input_file)],timeout=300)
        if a.integration:
            run([str(jdk/'bin/java'),'-Duser.home='+str(root/'worker-home'),'-cp',os.pathsep.join([str(root/'helper-classes'),*cp]),
                 'io.github.ohyusu.longo.producthost.session.IntegrationEntry','prepare',str(root/'deployment.json')],timeout=300)
    finally:
        (root/'preparation-commands.json').write_text(json.dumps(commands,indent=2)+'\n')
        after={x:hashlib.sha256(Path(x).read_bytes()).hexdigest() for x in cp}
        (root/'jar-fence.json').write_text(json.dumps({'before':before,'after':after,'drift':before!=after},indent=2)+'\n')
    if before!=after:raise RuntimeError('Installed JARs changed during preparation')
    print(root/'deployment.json')
    print('Prepared only; service.template.json is deliberately unqualified and cannot launch')

if __name__=='__main__':main()
