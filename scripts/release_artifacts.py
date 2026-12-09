#!/usr/bin/env python3
"""Project-specific artifact identities and offline evidence checks; never uploads."""
import argparse
import base64
import hashlib
import io
import json
import os
from pathlib import Path, PurePosixPath
import re
import shutil
import struct
import subprocess
import tempfile
import zipfile

GROUP = 'io.github.ohyusu.longo'
MAX_ZIP = 1_000_000_000
MAX_EXPANDED = 1_073_741_824
DIGESTS = ('md5', 'sha1', 'sha256', 'sha512')


def require(ok, message):
    if not ok:
        raise ValueError(message)


def sha(data):
    return hashlib.sha256(data).hexdigest()


def file_sha(path):
    with open(path, 'rb') as stream:
        h = hashlib.sha256()
        for b in iter(lambda: stream.read(1024 * 1024), b''):
            h.update(b)
        return h.hexdigest()


def unique_object(pairs):
    result = {}
    for k, v in pairs:
        require(k not in result, 'duplicate JSON key: ' + k)
        result[k] = v
    return result


def read_json(path):
    return json.loads(Path(path).read_text(encoding='utf-8'), object_pairs_hook=unique_object)


def write_json(path, value):
    path = Path(path)
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(value, ensure_ascii=False, sort_keys=True, indent=2) + '\n', encoding='utf-8')


def safe_name(name):
    require(isinstance(name, str) and name and '\\' not in name and '\x00' not in name,
            'unsafe path')
    require(not name.startswith('/') and all(x not in ('', '.', '..') for x in name.rstrip('/').split('/')),
            'unsafe path: ' + name)
    return name


def regular(path):
    path = Path(path)
    require(path.is_file() and not path.is_symlink(), 'missing or nonregular input: ' + str(path))
    return path


def contained(root, relative):
    safe_name(relative)
    p = root / relative
    require(p.resolve().is_relative_to(root.resolve()), 'input escaped root')
    for ancestor in (p, *p.parents):
        if ancestor == root:
            break
        require(not ancestor.is_symlink(), 'symlink input: ' + str(p))
    return regular(p)


def identities(root, version):
    require(bool(re.fullmatch(r'[0-9A-Za-z][0-9A-Za-z._-]*', version)), 'invalid explicit version')
    spec = read_json(root / 'scripts/release-artifact-variants.json')
    require(set(spec) == {'schema','groupId','javaModuleCount','javaVariants','pomOnly','additional'}, 'spec fields')
    require(spec['schema'] == 'cfa.release-artifact-variants/1' and spec['groupId'] == GROUP
            and spec['javaModuleCount'] == 19, 'spec owner/count')
    variants = [('pom','','MAIN_POM'), ('jar','','MAIN_BINARY'), ('jar','sources','MAIN_SOURCES'),
                ('jar','javadoc','MAIN_JAVADOC')]
    require(spec['javaVariants'] == [dict(zip(('extension','classifier','role'), v)) for v in variants],
            'unapproved standard variant')
    require(spec['pomOnly'] == [{'artifactId':'longo-parent','modulePath':'.'},
                               {'artifactId':'longo-bom','modulePath':'longo-bom'}],
            'unapproved POM-only owner')
    modules = []
    for line in (root / 'scripts/release-modules.txt').read_text().splitlines():
        parts = line.split('|')
        require(len(parts) == 3 and all(parts), 'invalid module row')
        aid, module_name, path = parts
        require(re.fullmatch(r'longo-[a-z0-9-]+', aid) and safe_name(path), 'invalid module identity')
        modules.append((aid, module_name, path))
    require(len(modules) == 19 and len({x[0] for x in modules}) == 19, 'module scope drift')
    expected_extra = [
        {'artifactId':'longo-harness','extension':'jar','classifier':'tests','role':'INTERNAL_TESTS',
         'modulePath':'longo-harness','producerPath':'longo-harness/target/longo-harness-{version}-tests.jar',
         'stagedName':'longo-harness-{version}-tests.jar'},
        {'artifactId':'longo-parent','extension':'json','classifier':'cyclonedx','role':'RELEASE_METADATA',
         'modulePath':'.','producerPath':'target/longo-{version}-bom.json','stagedName':'longo-{version}-bom.json'}]
    require(spec['additional'] == expected_extra, 'unapproved additional variant')
    result = []
    def add(aid, ext, classifier, role, module, producer, staged):
        filename = aid + '-' + version + ('-' + classifier if classifier else '') + '.' + ext
        result.append(dict(groupId=GROUP, artifactId=aid, version=version, extension=ext,
                           classifier=classifier, role=role, modulePath=module, producerPath=producer,
                           stagedName=staged, repositoryPath=GROUP.replace('.', '/')+'/'+aid+'/'+version+'/'+filename))
    for aid, _, module in modules:
        for ext, classifier, role in variants:
            filename = aid+'-'+version+('-'+classifier if classifier else '')+'.'+ext
            add(aid, ext, classifier, role, module, module+'/pom.xml' if ext == 'pom' else module+'/target/'+filename, filename)
    for item in spec['pomOnly']:
        aid, module = item['artifactId'], item['modulePath']
        add(aid,'pom','','MAIN_POM',module, 'pom.xml' if module == '.' else module+'/pom.xml',aid+'-'+version+'.pom')
    for item in spec['additional']:
        add(item['artifactId'],item['extension'],item['classifier'],item['role'],item['modulePath'],
            item['producerPath'].format(version=version),item['stagedName'].format(version=version))
    require(len({x['repositoryPath'] for x in result}) == len(result) == 80, 'duplicate artifact identity')
    require(len({x['stagedName'] for x in result}) == len(result), 'duplicate staging alias')
    return sorted(result, key=lambda x:x['repositoryPath'])


def inventory(root, version, staging):
    rows = identities(root, version)
    expected = {x['stagedName'] for x in rows} | {'LICENSE','NOTICE','SHA256SUMS'}
    require({x.name for x in staging.iterdir()} == expected, 'flat staging set differs from declared payload/legal/checksum set')
    checks = {}
    for line in regular(staging/'SHA256SUMS').read_text().splitlines():
        match = re.fullmatch(r'([0-9a-f]{64})  ([A-Za-z0-9][A-Za-z0-9._-]*)', line)
        require(match is not None, 'malformed staging checksum')
        digest, name = match.groups()
        require(name not in checks, 'duplicate staging checksum')
        checks[name] = digest
    require(set(checks) == expected-{'SHA256SUMS'}, 'staging checksum set mismatch')
    for name, digest in checks.items():
        require(file_sha(regular(staging/name)) == digest, 'staged hash mismatch: '+name)
    for row in rows:
        f = regular(staging/row['stagedName'])
        if row['extension']=='jar':
            project_legal(root,f)
        row.update(bytes=f.stat().st_size, sha256=checks[f.name])
    return rows


def git_facts(root):
    def git(*args):
        p = subprocess.run(['git','-C',str(root),*args],capture_output=True,text=True)
        require(p.returncode == 0, 'not a Git source snapshot')
        return p.stdout.strip()
    try:
        require(Path(git('rev-parse','--show-toplevel')).resolve() == root.resolve(), 'not Git root')
        require(not git('status','--porcelain=v1','--untracked-files=all'), 'dirty source')
        return {'sourceCommit':git('rev-parse','HEAD'),'sourceTree':git('rev-parse','HEAD^{tree}'),'qualification':'clean-git-source'}
    except ValueError:
        return {'sourceCommit':None,'sourceTree':None,'qualification':'local-preparation'}


def class_source(data):
    stream = io.BytesIO(data)
    def u(n):
        b=stream.read(n); require(len(b)==n,'truncated class'); return int.from_bytes(b,'big')
    require(u(4)==0xcafebabe, 'not classfile')
    minor, major=u(2),u(2)
    require(major==61 and minor==0,'tests class is not non-preview Java 17')
    count=u(2); cp={}; i=1
    while i<count:
        tag=u(1)
        if tag==1:
            n=u(2); b=stream.read(n);require(len(b)==n,'truncated UTF8'); cp[i]=b
        elif tag in (7,8,16,19,20): cp[i]=u(2)
        elif tag in (3,4,9,10,11,12,17,18): u(4)
        elif tag in (5,6): u(8);i+=1
        elif tag==15:u(3)
        else: raise ValueError('unsupported constant pool tag')
        i+=1
    u(2); name=cp[cp[u(2)]].decode('utf-8');u(2)
    for _ in range(u(2)):u(2)
    def attrs():
        out=[]
        for _ in range(u(2)):
            key=cp[u(2)];n=u(4);b=stream.read(n);require(len(b)==n,'truncated attribute');out.append((key,b))
        return out
    for _ in range(2):
        for _ in range(u(2)):u(2);u(2);u(2);attrs()
    source=[cp[int.from_bytes(v,'big')].decode('utf-8') for k,v in attrs() if k==b'SourceFile' and len(v)==2]
    require(len(source)==1 and stream.read()==b'', 'missing/ambiguous SourceFile')
    return name, source[0]


def zip_entries(archive, *, allow_empty_directories=False):
    infos=archive.infolist();require(len(infos)<=5000,'too many ZIP entries')
    seen=set();total=0;files={}
    for item in infos:
        safe_name(item.filename)
        require(item.filename not in seen,'duplicate ZIP entry');seen.add(item.filename)
        require(not item.flag_bits & 1 and (item.external_attr >> 16) & 0o170000 != 0o120000,'encrypted/symlink ZIP entry')
        total+=item.file_size;require(total<=MAX_EXPANDED,'expanded ZIP too large')
        if not item.is_dir():files[item.filename]=item
    if not allow_empty_directories:
        for item in infos:
            if item.is_dir():require(any(x.startswith(item.filename) for x in files),'unexpected ZIP directory')
    return files


def project_legal(root, jar):
    """Require the project's original legal bytes in every independently shipped JAR."""
    jar=regular(jar)
    require(jar.stat().st_size<MAX_ZIP,'JAR too large: '+jar.name)
    with zipfile.ZipFile(jar) as archive:
        entries=zip_entries(archive, allow_empty_directories=True)
        for name in ('LICENSE','NOTICE'):
            entry='META-INF/'+name
            require(entry in entries,'missing project legal entry: '+jar.name+'!/'+entry)
            expected=regular(root/name).read_bytes()
            require(entries[entry].file_size==len(expected) and archive.read(entry)==expected,
                    'project legal bytes differ: '+jar.name+'!/'+entry)


def tests_provenance(root, version):
    module=root/'longo-harness'; source_root=module/'src/test/java'; classes=module/'target/test-classes'
    sources={str(p.relative_to(source_root)):p for p in source_root.rglob('*.java')}
    require(sources,'missing test sources')
    for rel in sources:contained(source_root,rel)
    require(not any(p.is_symlink() for p in source_root.rglob('*')),'symlink test source')
    actual_classes={str(p.relative_to(classes)):p for p in classes.rglob('*.class')}
    require(actual_classes,'missing test classes')
    compiler=module/'target/maven-status/maven-compiler-plugin/testCompile/default-testCompile'
    declared={Path(x).resolve() for x in regular(compiler/'inputFiles.lst').read_text().splitlines() if x}
    require(declared=={p.resolve() for p in sources.values()},'compiler test inputs differ from frozen test sources')
    created={x.replace('\\','/') for x in regular(compiler/'createdFiles.lst').read_text().splitlines() if x}
    require(created==set(actual_classes),'compiler created classes differ from actual test classes')
    jar=regular(module/f'target/longo-harness-{version}-tests.jar')
    records=[]
    with zipfile.ZipFile(jar) as z:
        entries=zip_entries(z)
        require({n for n in entries if n.endswith('.class')}==set(actual_classes),'tests JAR class set drift')
        prefix='META-INF/longo/test-sources/'
        require({n[len(prefix):] for n in entries if n.startswith(prefix)}==set(sources),'embedded test source set drift')
        for name in ('LICENSE','NOTICE'):
            require(z.read('META-INF/'+name)==regular(root/name).read_bytes(),'tests legal bytes differ')
        manifest=z.read('META-INF/MANIFEST.MF').decode('utf-8').replace('\r\n','\n').splitlines()
        require(manifest.count('Automatic-Module-Name: io.github.ohyusu.longo.harness')==1,'tests automatic module name differs')
        embedded_pom='META-INF/maven/'+GROUP+'/longo-harness/pom.xml'
        require(z.read(embedded_pom)==regular(module/'pom.xml').read_bytes(),'tests embedded POM bytes differ')
        for rel,p in sources.items():require(z.read(prefix+rel)==p.read_bytes(),'embedded source bytes differ: '+rel)
        for rel,p in actual_classes.items():
            contained(classes,rel);b=p.read_bytes();require(z.read(rel)==b,'tests class bytes differ: '+rel)
            name,source=class_source(b);require(name+'.class'==rel,'class internal name mismatch')
            source_rel=(name.rsplit('/',1)[0]+'/' if '/' in name else '')+source
            require(source_rel in sources,'unbound generated/unknown class source: '+rel)
            records.append({'class':rel,'classSha256':sha(b),'source':source_rel,'sourceSha256':file_sha(sources[source_rel])})
        resources={}
        rroot=module/'src/test/resources'
        if rroot.exists():
            for p in rroot.rglob('*'):
                if p.is_file():
                    rel=str(p.relative_to(rroot));contained(rroot,rel)
                    require(not rel.startswith('META-INF/'),'reserved test resource path')
                    require(z.read(rel)==p.read_bytes(),'test resource bytes differ')
                    resources[rel]=file_sha(p)
        allowed=set(actual_classes)|{prefix+x for x in sources}|set(resources)|{'META-INF/LICENSE','META-INF/NOTICE','META-INF/MANIFEST.MF',
            'META-INF/maven/'+GROUP+'/longo-harness/pom.xml','META-INF/maven/'+GROUP+'/longo-harness/pom.properties'}
        require(set(entries)==allowed,'undeclared tests JAR resource')
    return dict(git_facts(root),schema='cfa.tests-artifact-provenance/1',version=version,testsJarSha256=file_sha(jar),
                mainJarSha256=file_sha(module/f'target/longo-harness-{version}.jar'),
                pomSha256=file_sha(module/'pom.xml'),legal={n:file_sha(root/n) for n in ('LICENSE','NOTICE')},
                sources={r:file_sha(p) for r,p in sorted(sources.items())},resources=resources,classes=sorted(records,key=lambda r:r['class']))


def prepare_staging(root, version):
    """Clear only declared SDK files from the fixed, flat Maven staging directory."""
    target = root / 'target'
    directory = target / 'release-staging'
    for path in (target, directory):
        require(not path.is_symlink(), 'linked release output directory: ' + str(path))
        path.mkdir(exist_ok=True)
    entries = list(directory.iterdir())
    versions = {version}
    for entry in entries:
        regular(entry)
        match = re.fullmatch(r'longo-bom-([0-9A-Za-z][0-9A-Za-z._-]*)\.pom', entry.name)
        if match:
            versions.add(match.group(1))
    allowed = {'LICENSE', 'NOTICE', 'SHA256SUMS'}
    for candidate_version in versions:
        allowed.update(row['stagedName'] for row in identities(root, candidate_version))
    for entry in entries:
        require(entry.name in allowed, 'unrecognized file in SDK staging: ' + entry.name)
    for entry in entries:
        entry.unlink()


def verify_public_javadoc(root, version):
    """Require a page in its release Javadoc JAR for every reviewed public type."""
    jars = {row['artifactId']: row for row in identities(root, version)
            if row['role'] == 'MAIN_JAVADOC'}
    namespaces = {module: namespace for module, namespace, _ in
                  (line.split('|') for line in regular(root / 'scripts/release-modules.txt').read_text().splitlines()
                   if line)}
    expected = {}
    module = None
    for line in regular(root / 'docs/reference/PUBLIC_API_BASELINE.txt').read_text(encoding='utf-8').splitlines():
        if line.startswith('module '):
            parts = line.split()
            require(len(parts) == 3 and parts[1] in jars
                    and namespaces.get(parts[1]) == parts[2] and parts[1] not in expected,
                    'invalid or duplicate Javadoc module in public API ledger: ' + line)
            module = parts[1]
            expected[module] = set()
        elif line.startswith('type '):
            name = line[5:]
            require(module is not None and name.startswith(namespaces[module] + '.')
                    and re.fullmatch(r'[A-Za-z_$][A-Za-z0-9_$]*(?:\.[A-Za-z_$][A-Za-z0-9_$]*)+', name),
                    'invalid public Javadoc type in API ledger: ' + name)
            page = name.replace('.', '/').replace('$', '.') + '.html'
            require(page not in expected[module], 'duplicate public Javadoc type: ' + name)
            expected[module].add(page)
    require(set(expected) == set(jars) and any(expected.values()),
            'public Javadoc ledger does not cover the release modules')
    missing = []
    for module, pages in expected.items():
        jar = contained(root, jars[module]['producerPath'])
        require(jar.stat().st_size < MAX_ZIP, 'Javadoc JAR too large: ' + jar.name)
        with zipfile.ZipFile(jar) as archive:
            files = zip_entries(archive, allow_empty_directories=True)
            # JDK 17 emits module directories for modular Javadoc; ordinary
            # non-modular Javadoc uses the package path directly.
            def present(page):
                return any(candidate in files and files[candidate].file_size > 0
                           for candidate in (page, namespaces[module] + '/' + page))
            missing.extend(module + ': ' + page for page in sorted(pages) if not present(page))
    require(not missing, 'supported Java types missing Javadoc pages: ' + '; '.join(missing))
    return {'modules': len(jars), 'publicTypes': sum(map(len, expected.values()))}


def stage(root, version, directory):
    rows=identities(root,version)
    # Target directory listing is an early drift detector; actual bundle equality remains authoritative.
    for module in {r['modulePath'] for r in rows if r['role']=='MAIN_BINARY'}:
        aid=next(r['artifactId'] for r in rows if r['modulePath']==module)
        expected={Path(r['producerPath']).name for r in rows if r['modulePath']==module and r['extension']=='jar'}
        actual={p.name for p in (root/module/'target').glob(aid+'-'+version+'*.jar')}
        require(actual==expected,'undeclared or missing target JAR: '+module)
    for r in rows:
        if r['extension']=='jar':
            project_legal(root,contained(root,r['producerPath']))
    provenance=tests_provenance(root,version)
    for r in rows:
        shutil.copyfile(contained(root,r['producerPath']),directory/r['stagedName'])
    write_json(root/'target/release-evidence/harness-tests-provenance.json',provenance)


# Export only known evidence files, never repositories, source/build trees or settings.
def export_consumer_evidence(root, source, version, consumer_exit):
    require(0 <= consumer_exit <= 255, 'invalid consumer exit code')
    require(source.is_dir() and not source.is_symlink(), 'invalid consumer evidence directory')
    destination=root/'target/release-evidence/consumer'
    for part in (destination, *destination.parents):
        if part == root:break
        require(not part.is_symlink(), 'symlink consumer archive directory')
    destination.mkdir(parents=True, exist_ok=True)
    archive=Path(tempfile.mkdtemp(prefix='run-', dir=destination))
    receipt={'schema':'cfa.consumer-evidence/1','version':version,'consumerExitCode':consumer_exit,
             'sourceDirectory':str(source),'archiveState':'IN_PROGRESS','files':[]}
    receipt_path=archive/'archive.json'
    write_json(receipt_path,receipt)
    names=set(('release-modules.txt','staging-SHA256SUMS','staging-manifest.sha256',
        'staging-consumed.sha256','consumer-launch-environment.txt','consumer-tool-paths.txt',
        'consumer-tools.sha256','artifact-inventory.json','repository-payloads.txt',
        'dependency-tree.txt','all-modules-identities.json','minimal-dependency-tree.txt',
        'minimal-runtime-classpath.txt','minimal-identities.json','file-consumer-summary.txt',
        'external-runtime-classpath.txt','openai-runtime-classpath.txt'))
    labels=['staging-manifest-shape','staging-manifest-verify','file-java-version',
        'file-javac-version','file-maven-version','all-modules-resolve','minimal-resolve',
        'minimal-runtime','openai-resolve','openai-runtime',
        'external-extension-alpha-install','external-extension-beta-install',
        'external-consumer-resolve','external-consumer-runtime','harness-tests-compile','harness-tests-load']
    for lane in ('direct','bom'):
        labels += ['file-'+lane+'-resolve','file-'+lane+'-acceptance']
        labels += ['file-'+lane+'-'+mode+'-'+action for mode in ('classpath','jpms') for action in ('write','verify')]
        labels += ['file-'+lane+'-jpms-compile']
        names.update('file-consumer-'+lane+'/'+name for name in ('dependency-tree.txt','runtime-classpath.txt',
            'runtime-jars.txt','runtime-jars.sha256','runtime-jars.sorted.sha256','candidate-poms.sha256','bom.sha256'))
    for lane in ('protocol-bom','http-bom'):
        labels += [lane+'-'+action for action in ('resolve','classpath','jpms-compile','jpms')]
        names.update(lane+'-consumer/'+name for name in
            ('dependency-tree.txt','runtime-classpath.txt','identities.json','resolved-bytes.json','assembly-poms.sha256'))
    names.update(label+'.'+suffix for label in labels for suffix in
        ('argv','tool.argv','started','finished','stdout','stderr','exit','maven-config-entries'))
    names.update('file-graph-'+part+'.'+suffix for part in
        ('dependency-tree.txt','runtime-jars.txt','runtime-jars.sha256','runtime-jars.sorted.sha256') for suffix in ('diff','exit'))
    names.update('harness-tests-consumer/'+name for name in
        ('dependency-tree.txt','test-classpath.txt','identities.json','resolved-bytes.json'))
    total=0
    try:
        for name in sorted(names):
            candidate=source/name
            if not candidate.exists() and not candidate.is_symlink():continue
            f=contained(source,name);size=f.stat().st_size;total+=size
            require(size <= 128*1024*1024 and total <= 512*1024*1024, 'consumer evidence size limit: '+name)
            target=archive/name;target.parent.mkdir(parents=True,exist_ok=True)
            digest=file_sha(f);shutil.copyfile(f,target)
            require(target.stat().st_size==size and file_sha(target)==digest,'consumer evidence changed: '+name)
            receipt['files'].append({'path':name,'bytes':size,'sha256':digest})
        receipt['archiveState']='COMPLETE';write_json(receipt_path,receipt)
    except Exception as ex:
        receipt['archiveState']='FAILED';receipt['error']=str(ex)[:4096];write_json(receipt_path,receipt)
        raise
    return {'archiveReceipt':str(receipt_path),'archiveReceiptSha256':file_sha(receipt_path),
            'consumerExitCode':consumer_exit,'fileCount':len(receipt['files'])}


def gpg_evidence_reference(directory):
    index=directory/'index.json'
    return {'indexPath':str(index),'indexSha256':file_sha(index)}


def gpg_capture(argv, logical_argv, directory, relative, primary):
    # Retention is bounded; full-stream digests/counts describe any truncated diagnostics.
    # Commands list public fingerprints or verify signatures; never export key material.
    path=directory/relative;records=read_json(directory/'index.json')
    def excerpt(value, limit):
        data=value.encode('utf-8') if isinstance(value,str) else value
        kept=data[:limit]
        return {'text':kept.decode('utf-8',errors='replace'),'base64':base64.b64encode(kept).decode('ascii'),
                'bytes':len(data),'sha256':sha(data),
                'retainedBytes':len(kept),'truncated':len(data)>limit}
    record={'schema':'cfa.gpg-diagnostic/1','repositoryPath':None if relative=='key-list.json' else relative[:-5],
            'command':logical_argv,'authorizedPrimaryFingerprint':primary,'exitCode':None,
            'observedValidSigFingerprints':[],'acceptedSigningFingerprint':None}
    error=None
    try:result=subprocess.run(argv,capture_output=True)
    except OSError as ex:
        error=ex;result=argparse.Namespace(returncode=None,stdout=b'',stderr=str(ex).encode('utf-8'))
    stdout=result.stdout.encode('utf-8') if isinstance(result.stdout,str) else result.stdout
    stderr=result.stderr.encode('utf-8') if isinstance(result.stderr,str) else result.stderr
    status=b'\n'.join(line for line in stdout.splitlines() if line.startswith(b'[GNUPG:] '))
    record.update(exitCode=result.returncode,stdout=excerpt(stdout,65536),status=excerpt(status,65536),stderr=excerpt(stderr,16384))
    for line in status[:65536].decode('utf-8',errors='replace').splitlines()[:128]:
        fields=line.split()
        if len(fields)>=3 and fields[1]=='VALIDSIG':
            record['observedValidSigFingerprints'].append({'signing':fields[2][:128],
                'primary':fields[11][:128] if len(fields)==12 else None,'trusted':False})
    # Save before return-code, key ownership or signature acceptance checks can raise.
    write_json(path,record)
    reference={'path':relative,'sha256':file_sha(path)};records.append(reference);write_json(directory/'index.json',records)
    if error:raise error
    return argparse.Namespace(returncode=result.returncode,stdout=stdout.decode('utf-8'),stderr=stderr.decode('utf-8',errors='replace'))


def gpg_accepted(directory, relative, **facts):
    path=directory/relative;record=read_json(path);record.update(facts);write_json(path,record)
    records=read_json(directory/'index.json')
    next(r for r in records if r['path']==relative)['sha256']=file_sha(path)
    write_json(directory/'index.json',records)


def signer_keys(gpg, home, primary, evidence):
    require(re.fullmatch(r'[0-9A-F]{40}|[0-9A-F]{64}',primary),'invalid signer primary fingerprint')
    result=gpg_capture([gpg,'--homedir',str(home),'--batch','--no-auto-key-retrieve','--with-colons','--fingerprint','--fingerprint','--list-keys',primary],
        ['gpg','--homedir','<authorized-local-keyring>','--batch','--no-auto-key-retrieve','--with-colons','--fingerprint','--fingerprint','--list-keys',primary],evidence,'key-list.json',primary)
    require(result.returncode==0,'cannot read local signing key')
    owner=None;pending=None;keys={}
    for line in result.stdout.splitlines():
        f=line.split(':')
        if f[0] in ('pub','sub'):pending=f[0]
        elif f[0]=='fpr' and pending:
            require(len(f)>9,'invalid key fingerprint listing')
            if pending=='pub':owner=f[9]
            require(owner==primary,'ambiguous primary signing key')
            keys[f[9]]=owner;pending=None
    require(primary in keys,'missing authorized primary key')
    gpg_accepted(evidence,'key-list.json',acceptedKeyOwners=keys)
    return keys


def check_validsig(text, primary, keys):
    rows=[x.split()[2:] for x in text.splitlines() if x.startswith('[GNUPG:] VALIDSIG ')]
    require(len(rows)==1 and len(rows[0]) in (9,10),'missing/ambiguous VALIDSIG')
    f=rows[0]; signing=f[0]; require(keys.get(signing)==primary,'signature key is not owned by authorized primary')
    if len(f)==10:require(f[9]==primary,'VALIDSIG primary fingerprint differs')
    else:require(signing==primary,'subkey signature lacks primary binding')
    require(not any('[GNUPG:] '+x in text for x in ('BADSIG','ERRSIG','EXPSIG','EXPKEYSIG','REVKEYSIG','NO_PUBKEY')),'unacceptable signature status')
    return signing


def verify_bundle(root,version,staging,bundle,primary,gpg,home,commit,tree,tag,evidence=None):
    if evidence is None:
        parent=root/'target/release-evidence/central';parent.mkdir(parents=True,exist_ok=True)
        evidence=Path(tempfile.mkdtemp(prefix='gpg-',dir=parent))
    write_json(evidence/'index.json',[])
    require(not version.endswith('-SNAPSHOT'),'Central bundle requires non-SNAPSHOT')
    require(tag=='v'+version and re.fullmatch('[0-9a-f]{40}',commit or '') and re.fullmatch('[0-9a-f]{40}',tree or ''),'exact commit/tree/tag required')
    facts=git_facts(root)
    require(facts['sourceCommit']==commit and facts['sourceTree']==tree,'bundle source is not the exact clean Git snapshot')
    tag_result=subprocess.run(['git','-C',str(root),'rev-parse','--verify','refs/tags/'+tag+'^{commit}'],capture_output=True,text=True)
    require(tag_result.returncode==0 and tag_result.stdout.strip()==commit,'release tag does not identify source commit')
    rows=inventory(root,version,staging);require(regular(bundle).stat().st_size<MAX_ZIP,'bundle too large')
    provenance=tests_provenance(root,version)
    require(provenance['sourceCommit']==commit and provenance['sourceTree']==tree,'tests provenance source differs')
    tests_row=next(r for r in rows if r['role']=='INTERNAL_TESTS')
    require(provenance['testsJarSha256']==tests_row['sha256'],'tests provenance JAR differs from staging')
    keys=signer_keys(gpg,home,primary,evidence)
    signing_fingerprints=set()
    expected={r['repositoryPath'] for r in rows}
    expected|={p+'.'+s for p in list(expected) for s in ('asc',*DIGESTS)}
    with zipfile.ZipFile(bundle) as z, tempfile.TemporaryDirectory(prefix='longo-signature-') as td:
        entries=zip_entries(z);require(set(entries)==expected,'actual Central bundle set mismatch')
        for i,r in enumerate(rows):
            name=r['repositoryPath'];payload=z.read(name)
            require(len(payload)==r['bytes'] and sha(payload)==r['sha256'],'bundle differs from staged bytes: '+name)
            for algo in DIGESTS:
                digest=z.read(name+'.'+algo).decode('ascii')
                require(digest==hashlib.new(algo,payload).hexdigest(),'bundle checksum mismatch: '+name)
            p=Path(td)/str(i);a=Path(td)/(str(i)+'.asc');p.write_bytes(payload);a.write_bytes(z.read(name+'.asc'))
            result=gpg_capture([gpg,'--homedir',str(home),'--batch','--no-auto-key-retrieve','--status-fd','1','--verify',str(a),str(p)],
                ['gpg','--homedir','<authorized-local-keyring>','--batch','--no-auto-key-retrieve','--status-fd','1','--verify',name+'.asc',name],evidence,name+'.json',primary)
            require(result.returncode==0,'GPG signature failure: '+name)
            signing=check_validsig(result.stdout,primary,keys)
            gpg_accepted(evidence,name+'.json',acceptedSigningFingerprint=signing)
            signing_fingerprints.add(signing)
    return dict(schema='cfa.central-bundle-receipt/1',sourceCommit=commit,sourceTree=tree,tag=tag,version=version,
                artifactSpecSha256=file_sha(root/'scripts/release-artifact-variants.json'),
                stagingManifestSha256=file_sha(staging/'SHA256SUMS'),testsProvenanceSha256=sha(json.dumps(provenance,sort_keys=True,separators=(',',':')).encode()),inventorySha256=sha(json.dumps(rows,sort_keys=True,separators=(',',':')).encode()),
                bundleSha256=file_sha(bundle),bundleBytes=Path(bundle).stat().st_size,payloadCount=len(rows),
                nonDirectoryEntryCount=len(expected),gpgEvidence=gpg_evidence_reference(evidence),signerFingerprint=primary,signingFingerprints=sorted(signing_fingerprints),verdict='PASS',checks=['identities','bytes','tests-provenance','checksums','signatures'])


def consumer_identities(root, version, lane):
    rows = identities(root, version)
    if lane == 'all':
        return {(r['artifactId'], 'jar', '', version) for r in rows if r['role'] == 'MAIN_BINARY'}
    # Reviewed first-party closures of independent consumer POMs, not the whole reactor.
    minimal = {'longo-api', 'longo-core', 'longo-protocol'}
    closures = {
        'minimal': minimal,
        'tests': minimal | {'longo-harness'},
        'protocol-bom': {'longo-api', 'longo-protocol'},
        'http-bom': minimal | {'longo-harness', 'longo-http'},
    }
    require(lane in closures, 'unknown consumer lane: ' + str(lane))
    expected = {(artifact, 'jar', '', version) for artifact in closures[lane]}
    if lane == 'tests':
        expected.add(('longo-harness', 'jar', 'tests', version))
    return expected


def check_graph(root,version,path,lane):
    expected=consumer_identities(root,version,lane)
    found=set()
    for line in Path(path).read_text().splitlines():
        if GROUP+':' not in line:continue
        text=line.split(GROUP+':',1)[1].strip();parts=text.split(':')
        require(len(parts) in (4,5),'ambiguous first-party dependency: '+line)
        if len(parts)==4:aid,ext,v,scope=parts;classifier=''
        else:aid,ext,classifier,v,scope=parts
        if ext=='test-jar':require(classifier=='tests','unexpected test-jar classifier');ext='jar'
        require(scope in (('test',) if lane=='tests' else ('compile','runtime')), 'unexpected dependency scope')
        found.add((aid,ext,classifier,v))
    require(found==expected,'first-party dependency identity set mismatch')


def resolved(root, version, classpath, repository, local_repository, lane='tests'):
    expected={r['repositoryPath']:r for r in identities(root,version)}
    records=[];seen=set()
    for item in classpath.read_text().strip().split(os.pathsep):
        f=regular(Path(item));resolved_file=f.resolve()
        require(resolved_file.is_relative_to(local_repository.resolve()),'resolved outside private local repository')
        relative=str(resolved_file.relative_to(local_repository.resolve()))
        require(relative not in seen,'duplicate resolved JAR');seen.add(relative)
        record={'path':relative,'bytes':f.stat().st_size,'sha256':file_sha(f)}
        if relative.startswith(GROUP.replace('.','/')+'/'):
            require(relative in expected and expected[relative]['extension']=='jar','undeclared resolved variant')
            require(file_sha(contained(repository,relative))==record['sha256'],'resolved noncandidate bytes')
            row=expected[relative]
            pom=f.parent/(row['artifactId']+'-'+version+'.pom')
            staged_pom=repository/str(Path(relative).parent)/(row['artifactId']+'-'+version+'.pom')
            require(file_sha(regular(pom))==file_sha(regular(staged_pom)),'resolved noncandidate POM')
            record['pomSha256']=file_sha(pom)
        records.append(record)
    required_identities=consumer_identities(root,version,lane)
    required={r['repositoryPath'] for r in expected.values() if
              (r['artifactId'],r['extension'],r['classifier'],r['version']) in required_identities}
    require({r for r in seen if r.startswith(GROUP.replace('.','/')+'/')}==required,
            lane+' classpath first-party set mismatch')
    return records


def main():
    p=argparse.ArgumentParser();p.add_argument('command',choices=['spec','prepare-staging','stage','inventory','bundle','graph','resolved','consumer-evidence','public-javadoc'])
    p.add_argument('--root',type=Path,required=True);p.add_argument('--version',required=True)
    p.add_argument('--staging',type=Path);p.add_argument('--output',type=Path);p.add_argument('--bundle',type=Path)
    p.add_argument('--gpg',default='gpg');p.add_argument('--gnupg-home',type=Path);p.add_argument('--primary-fingerprint')
    p.add_argument('--commit');p.add_argument('--tree');p.add_argument('--tag');p.add_argument('--graph',type=Path)
    p.add_argument('--evidence-source',type=Path);p.add_argument('--consumer-exit',type=int);
    p.add_argument('--classpath',type=Path);p.add_argument('--repository',type=Path);p.add_argument('--local-repository',type=Path)
    p.add_argument('--lane',choices=['all','minimal','tests','protocol-bom','http-bom']);a=p.parse_args();root=a.root.resolve()
    if a.command=='consumer-evidence':result=export_consumer_evidence(root,a.evidence_source,a.version,a.consumer_exit)
    elif a.command=='spec':result=identities(root,a.version)
    elif a.command=='public-javadoc':result=verify_public_javadoc(root,a.version)
    elif a.command=='prepare-staging':
        prepare_staging(root, a.version)
        result={'prepared':True}
    elif a.command=='stage':require(a.staging is not None,'missing staging');stage(root,a.version,a.staging);result={'staged':True}
    elif a.command=='inventory':result=inventory(root,a.version,a.staging)
    elif a.command=='resolved':result=resolved(root,a.version,a.classpath,a.repository,a.local_repository,a.lane or 'tests')
    elif a.command=='graph':check_graph(root,a.version,a.graph,a.lane);result={'identityGraph':'PASS'}
    else:
        evidence_parent=a.output.parent if a.output else root/'target/release-evidence/central'
        evidence_parent.mkdir(parents=True,exist_ok=True)
        evidence=Path(tempfile.mkdtemp(prefix='gpg-',dir=evidence_parent));write_json(evidence/'index.json',[])
        try:
            if a.output:
                with zipfile.ZipFile(a.bundle) as z:
                    write_json(a.output.parent/'bundle-entries.json', [{'name':i.filename,'bytes':i.file_size} for i in z.infolist()])
            result=verify_bundle(root,a.version,a.staging,a.bundle,a.primary_fingerprint,a.gpg,a.gnupg_home,a.commit,a.tree,a.tag,evidence)
        except Exception as ex:
            if a.output:write_json(a.output,{'schema':'cfa.central-bundle-failure/1','verdict':'FAIL','error':str(ex),'gpgEvidence':gpg_evidence_reference(evidence)})
            raise
    if a.output:write_json(a.output,result)
    else:print(json.dumps(result,sort_keys=True))


if __name__=='__main__':
    try:main()
    except (ValueError,OSError,KeyError,zipfile.BadZipFile) as ex:
        raise SystemExit('Release artifact verification failed: '+str(ex))
