"""Offline contract tests. All connection/GPG/Git boundaries are fakes; no SDK execution."""
import argparse
import base64
from contextlib import ExitStack
import hashlib
import importlib.util
import io
import json
from pathlib import Path
import shutil
import shlex
import subprocess
import struct
import sys
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch
import zipfile

SCRIPTS=Path(__file__).resolve().parents[1]
sys.path.insert(0,str(SCRIPTS))
import release_artifacts as a
spec=importlib.util.spec_from_file_location('uploader',SCRIPTS/'upload-central-bundle.py')
u=importlib.util.module_from_spec(spec);spec.loader.exec_module(u)
PRIMARY='A'*40;SUB='B'*40;COMMIT='c'*40;TREE='d'*40;VERSION='1.0.0-test'
VALID='[GNUPG:] VALIDSIG '+SUB+' 2026-10-24 1 0 4 0 1 10 00 '+PRIMARY+'\n'


def synthetic_class(name='p/Probe',source='Probe.java',major=61):
    # Minimal parser fixture, deliberately not executed as a Java class.
    def text(v):
        b=v.encode();return b'\x01'+struct.pack('>H',len(b))+b
    cp=text(name)+b'\x07\x00\x01'+text('SourceFile')+text(source)
    return struct.pack('>IHHH',0xcafebabe,0,major,5)+cp+struct.pack('>HHHHHHH',1,2,0,0,0,0,1)+struct.pack('>HIH',3,2,4)


class Gates(unittest.TestCase):
    def setUp(self):
        self.tmp=tempfile.TemporaryDirectory();self.addCleanup(self.tmp.cleanup);self.root=Path(self.tmp.name)
        (self.root/'scripts').mkdir()
        for name in ('release-modules.txt','release-artifact-variants.json'):
            shutil.copyfile(SCRIPTS/name,self.root/'scripts'/name)
        for name in ('LICENSE','NOTICE'):(self.root/name).write_bytes(name.encode())
        # Accidental network access anywhere in these tests is an immediate failure.
        self.socket=patch('socket.socket',side_effect=AssertionError('real network forbidden'));self.socket.start();self.addCleanup(self.socket.stop)

    def test_public_javadoc_requires_supported_top_level_and_nested_pages(self):
        docs = self.root / 'docs/reference'
        docs.mkdir(parents=True)
        modules = [line.split('|') for line in (SCRIPTS / 'release-modules.txt').read_text().splitlines() if line]
        ledger = docs / 'PUBLIC_API_BASELINE.txt'
        api_namespace = modules[0][1]
        expected = [api_namespace + '.Example', api_namespace + '.Example$Result']
        lines = []
        for module, namespace, path in modules:
            lines.append('module ' + module + ' ' + namespace)
            if module == modules[0][0]:
                lines.extend('type ' + name for name in expected)
        ledger.write_text('\n'.join(lines) + '\n')
        api_jar = None
        for row in a.identities(self.root, VERSION):
            if row['role'] != 'MAIN_JAVADOC':
                continue
            jar = self.root / row['producerPath']
            jar.parent.mkdir(parents=True, exist_ok=True)
            with zipfile.ZipFile(jar, 'w') as archive:
                archive.writestr('index.html', 'index')
                if row['artifactId'] == modules[0][0]:
                    api_jar = jar
                    archive.writestr(expected[0].replace('.', '/') + '.html', 'type')
        with self.assertRaisesRegex(ValueError, 'Example.Result.html'):
            a.verify_public_javadoc(self.root, VERSION)
        with zipfile.ZipFile(api_jar, 'a') as archive:
            archive.writestr(expected[1].replace('.', '/').replace('$', '.') + '.html', 'nested')
        self.assertEqual(a.verify_public_javadoc(self.root, VERSION),
                         {'modules': len(modules), 'publicTypes': 2})
        with zipfile.ZipFile(api_jar, 'w') as archive:
            for name in expected:
                page = name.replace('.', '/').replace('$', '.') + '.html'
                archive.writestr(api_namespace + '/' + page, 'modular type')
        self.assertEqual(a.verify_public_javadoc(self.root, VERSION),
                         {'modules': len(modules), 'publicTypes': 2})
        with zipfile.ZipFile(api_jar, 'w') as archive:
            for name in expected:
                page = name.replace('.', '/').replace('$', '.') + '.html'
                archive.writestr('wrong.module/' + page, 'unrelated page')
        with self.assertRaisesRegex(ValueError, 'missing Javadoc pages'):
            a.verify_public_javadoc(self.root, VERSION)
        ledger.write_text(ledger.read_text() + 'type ' + expected[0] + '\n')
        with self.assertRaisesRegex(ValueError, 'invalid public Javadoc type'):
            a.verify_public_javadoc(self.root, VERSION)

    def test_prepare_staging_preserves_unrecognized_output_before_removing_any_file(self):
        directory = self.root / 'target' / 'release-staging'
        directory.mkdir(parents=True)
        known = directory / ('longo-api-' + VERSION + '.jar')
        known.write_bytes(b'previous candidate')
        note = directory / 'release-notes.txt'
        note.write_bytes(b'local notes')
        with self.assertRaisesRegex(ValueError, 'unrecognized file'):
            a.prepare_staging(self.root, VERSION)
        self.assertEqual(known.read_bytes(), b'previous candidate')
        self.assertEqual(note.read_bytes(), b'local notes')
        note.unlink()
        (directory / 'longo-bom-0.9.0.pom').touch()
        (directory / 'longo-core-0.9.0.jar').touch()
        a.prepare_staging(self.root, VERSION)
        self.assertEqual(list(directory.iterdir()), [])

    def test_prepare_staging_requires_real_output_directories(self):
        outside = self.root / 'another-output'
        outside.mkdir()
        note = outside / 'NOTICE'
        note.write_bytes(b'other build')
        target = self.root / 'target'
        target.symlink_to(outside, target_is_directory=True)
        with self.assertRaisesRegex(ValueError, 'linked release output directory'):
            a.prepare_staging(self.root, VERSION)
        target.unlink()
        target.mkdir()
        (target / 'release-staging').symlink_to(outside, target_is_directory=True)
        with self.assertRaisesRegex(ValueError, 'linked release output directory'):
            a.prepare_staging(self.root, VERSION)
        self.assertEqual(note.read_bytes(), b'other build')

    def test_exact_inventory_and_sbom_alias(self):
        rows=a.identities(self.root,VERSION);self.assertEqual(len(rows),80)
        metadata=[r for r in rows if r['role']=='RELEASE_METADATA'];self.assertEqual(len(metadata),1)
        self.assertNotEqual(metadata[0]['stagedName'],Path(metadata[0]['repositoryPath']).name)
        self.assertEqual(len([r for r in rows if r['classifier']=='tests']),1)
        for artifact,module in [('longo-diagnostics','extensions/longo-diagnostics'),
                                ('longo-client','services/longo-client')]:
            declared=[r for r in rows if r['artifactId']==artifact]
            self.assertEqual({(r['extension'],r['classifier']) for r in declared},
                             {('pom',''),('jar',''),('jar','sources'),('jar','javadoc')})
            self.assertEqual({r['modulePath'] for r in declared},{module})

    def test_undeclared_variant(self):
        p=self.root/'scripts/release-artifact-variants.json';x=json.loads(p.read_text());x['additional'][0]['classifier']='tests2';a.write_json(p,x)
        with self.assertRaises(ValueError):a.identities(self.root,VERSION)

    def test_duplicate_json_key(self):
        p=self.root/'bad.json';p.write_text('{"a":1,"a":2}')
        with self.assertRaises(ValueError):a.read_json(p)

    def test_graph_rejects_classifier_version_scope(self):
        p=self.root/'tree';p.write_text(''.join('+- io.github.ohyusu.longo:'+name+':jar:'+VERSION+':compile\n'
            for name in ('longo-api','longo-core','longo-protocol')))
        a.check_graph(self.root,VERSION,p,'minimal')
        valid=p.read_text()
        for replacement in [valid.replace(':jar:',':jar:tests:'),valid.replace(VERSION,'2'),valid.replace(':compile',':test')]:
            p.write_text(replacement)
            with self.assertRaises(ValueError):a.check_graph(self.root,VERSION,p,'minimal')

    def test_minimal_and_harness_test_graphs_include_exact_protocol_closure(self):
        p=self.root/'tree'
        minimal=['longo-api','longo-core','longo-protocol']
        for lane in ('minimal','tests'):
            scope='test' if lane=='tests' else 'compile'
            lines=[a.GROUP+':'+name+':jar:'+VERSION+':'+scope for name in minimal]
            if lane=='tests':
                lines.extend([a.GROUP+':longo-harness:jar:'+VERSION+':test',
                              a.GROUP+':longo-harness:test-jar:tests:'+VERSION+':test'])
            p.write_text('\n'.join(lines));a.check_graph(self.root,VERSION,p,lane)
            p.write_text('\n'.join(line for line in lines if ':longo-protocol:' not in line))
            with self.assertRaisesRegex(ValueError,'identity set mismatch'):a.check_graph(self.root,VERSION,p,lane)
            p.write_text('\n'.join(lines+[a.GROUP+':longo-spring-ai:jar:'+VERSION+':'+scope]))
            with self.assertRaisesRegex(ValueError,'identity set mismatch'):a.check_graph(self.root,VERSION,p,lane)

    def test_independent_bom_consumers_reject_wrong_dependency_closure(self):
        p = self.root / 'tree'
        closures = {
            'protocol-bom': ('longo-api', 'longo-protocol'),
            'http-bom': ('longo-api', 'longo-core', 'longo-protocol', 'longo-harness', 'longo-http'),
        }
        for lane, artifacts in closures.items():
            with self.subTest(lane=lane):
                lines = [a.GROUP+':'+artifact+':jar:'+VERSION+':compile' for artifact in artifacts]
                p.write_text('\n'.join(lines))
                a.check_graph(self.root, VERSION, p, lane)
                for invalid in (lines[:-1], lines+[a.GROUP+':longo-client:jar:'+VERSION+':compile'],
                                [line.replace(VERSION, '2') for line in lines],
                                [line.replace(':compile', ':test') for line in lines]):
                    p.write_text('\n'.join(invalid))
                    with self.assertRaises(ValueError):
                        a.check_graph(self.root, VERSION, p, lane)

    def test_independent_bom_consumers_verify_candidate_bytes_and_exact_classpath(self):
        candidate = self.root / 'candidate'
        local = self.root / 'local'
        rows = a.identities(self.root, VERSION)
        paths = {}
        for row in rows:
            if row['role'] not in ('MAIN_BINARY', 'MAIN_POM'):
                continue
            relative = Path(row['repositoryPath'])
            for repository in (candidate, local):
                target = repository / relative
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_bytes(str(relative).encode())
            if row['role'] == 'MAIN_BINARY':
                paths[row['artifactId']] = local / relative
        cp = self.root / 'classpath'
        for lane, artifacts in (
                ('protocol-bom', ('longo-api', 'longo-protocol')),
                ('http-bom', ('longo-api', 'longo-core', 'longo-protocol', 'longo-harness', 'longo-http'))):
            with self.subTest(lane=lane):
                jars = [paths[artifact] for artifact in artifacts]
                cp.write_text(a.os.pathsep.join(map(str, jars)))
                self.assertEqual(len(a.resolved(self.root, VERSION, cp, candidate, local, lane)), len(jars))
                for invalid in (jars[:-1], jars+[paths['longo-client']], jars+[jars[0]],
                                jars[:-1]+[candidate/jars[-1].relative_to(local)]):
                    cp.write_text(a.os.pathsep.join(map(str, invalid)))
                    with self.assertRaises(ValueError):
                        a.resolved(self.root, VERSION, cp, candidate, local, lane)
                cp.write_text(a.os.pathsep.join(map(str, jars)))
                for target in (jars[-1], jars[-1].with_suffix('.pom')):
                    original = target.read_bytes()
                    target.write_bytes(b'not the staged candidate')
                    try:
                        with self.assertRaisesRegex(ValueError, 'noncandidate'):
                            a.resolved(self.root, VERSION, cp, candidate, local, lane)
                    finally:
                        target.write_bytes(original)

    def test_independent_bom_fixtures_declare_only_their_unversioned_artifact(self):
        from xml.etree import ElementTree as ET
        ns = {'m': 'http://maven.apache.org/POM/4.0.0'}
        for name in ('protocol', 'http'):
            pom = ET.parse(SCRIPTS.parent/'testing/fixtures'/('release-'+name+'-consumer')/'pom.xml')
            direct = pom.findall('m:dependencies/m:dependency', ns)
            managed = pom.findall('m:dependencyManagement/m:dependencies/m:dependency', ns)
            self.assertEqual(len(direct), 1)
            self.assertEqual(direct[0].findtext('m:groupId', namespaces=ns), a.GROUP)
            self.assertEqual(direct[0].findtext('m:artifactId', namespaces=ns), 'longo-'+name)
            self.assertIsNone(direct[0].find('m:version', ns))
            self.assertEqual(len(managed), 1)
            self.assertEqual(managed[0].findtext('m:groupId', namespaces=ns), a.GROUP)
            self.assertEqual(managed[0].findtext('m:artifactId', namespaces=ns), 'longo-bom')
            self.assertEqual(managed[0].findtext('m:version', namespaces=ns), '${candidateVersion}')
            self.assertEqual(managed[0].findtext('m:type', namespaces=ns), 'pom')
            self.assertEqual(managed[0].findtext('m:scope', namespaces=ns), 'import')

    def test_class_parser_and_major(self):
        self.assertEqual(a.class_source(synthetic_class()),('p/Probe','Probe.java'))
        for data in [synthetic_class(major=65),synthetic_class()[:-1],b'invalid']:
            with self.assertRaises(ValueError):a.class_source(data)

    def test_zip_duplicate_and_unsafe(self):
        for names in [('a','a'),('../a',),('/a',),('a\\b',)]:
            stream=io.BytesIO()
            with zipfile.ZipFile(stream,'w') as z:
                for name in names:z.writestr(name,b'x')
            stream.seek(0)
            with zipfile.ZipFile(stream) as z,self.assertRaises(ValueError):a.zip_entries(z)

    def test_legal_allows_safe_empty_directories_with_strict_default(self):
        jar=self.root/'documentation.jar'
        self.write_bundle(jar,{'META-INF/LICENSE':b'LICENSE','META-INF/NOTICE':b'NOTICE',
            'legal/LICENSE':b'Doclet license','src/':b'','src/example.module/':b''})
        original=jar.read_bytes()
        a.project_legal(self.root,jar)
        self.assertEqual(jar.read_bytes(),original)
        with zipfile.ZipFile(jar) as archive:
            with self.assertRaisesRegex(ValueError,'unexpected ZIP directory'):a.zip_entries(archive)
        for names in [('src/','src/'),('../src/',),('/src/',),('src\\bad/',)]:
            stream=io.BytesIO()
            with zipfile.ZipFile(stream,'w') as archive:
                for name in names:archive.writestr(name,b'')
            stream.seek(0)
            with zipfile.ZipFile(stream) as archive,self.assertRaisesRegex(ValueError,'duplicate ZIP entry|unsafe path'):
                a.zip_entries(archive,allow_empty_directories=True)
        stream=io.BytesIO()
        with zipfile.ZipFile(stream,'w') as archive:
            link=zipfile.ZipInfo('src/link/');link.create_system=3;link.external_attr=0o120777<<16
            archive.writestr(link,b'target')
        stream.seek(0)
        with zipfile.ZipFile(stream) as archive,self.assertRaisesRegex(ValueError,'encrypted/symlink ZIP entry'):
            a.zip_entries(archive,allow_empty_directories=True)

    def test_primary_subkey_and_failure_states(self):
        self.assertEqual(a.check_validsig(VALID,PRIMARY,{SUB:PRIMARY,PRIMARY:PRIMARY}),SUB)
        for status in [VALID+VALID,VALID.replace(PRIMARY,'C'*40),VALID.replace(SUB,'C'*40),
                       *[VALID+'[GNUPG:] '+v+' x\n' for v in ('BADSIG','ERRSIG','EXPSIG','EXPKEYSIG','REVKEYSIG','NO_PUBKEY')]]:
            with self.assertRaises(ValueError):a.check_validsig(status,PRIMARY,{SUB:PRIMARY,PRIMARY:PRIMARY})
        direct='[GNUPG:] VALIDSIG '+PRIMARY+' 2026-10-24 1 0 4 0 1 10 00\n'
        self.assertEqual(a.check_validsig(direct,PRIMARY,{PRIMARY:PRIMARY}),PRIMARY)

    def make_staging(self):
        staging=self.root/'stage';staging.mkdir();rows=a.identities(self.root,VERSION)
        for row in rows:
            target=staging/row['stagedName']
            if row['extension']=='jar':
                self.write_bundle(target,{'fixture-identity.txt':row['repositoryPath'].encode(),
                    'META-INF/LICENSE':(self.root/'LICENSE').read_bytes(),'META-INF/NOTICE':(self.root/'NOTICE').read_bytes(),
                    'legal/LICENSE':b'Separate JDK documentation fixture license'})
            else:target.write_bytes(row['repositoryPath'].encode())
        for n in ('LICENSE','NOTICE'):(staging/n).write_text(n)
        self.checksums(staging)
        return staging

    def checksums(self,staging):
        (staging/'SHA256SUMS').write_text(''.join(a.file_sha(f)+'  '+f.name+'\n' for f in sorted(staging.iterdir()) if f.name!='SHA256SUMS'))

    def test_staging_rejects_missing_extra_and_tamper(self):
        st=self.make_staging();self.assertEqual(len(a.inventory(self.root,VERSION,st)),80)
        self.assertEqual(len(list(st.iterdir())),83)
        self.assertEqual(len((st/'SHA256SUMS').read_text().splitlines()),82)
        f=st/'extra.jar';f.write_bytes(b'x')
        with self.assertRaises(ValueError):a.inventory(self.root,VERSION,st)
        f.unlink();f=st/'LICENSE';f.write_bytes(b'changed')
        with self.assertRaises(ValueError):a.inventory(self.root,VERSION,st)

    def alter_legal(self,jar,entry,mode):
        with zipfile.ZipFile(jar) as archive:
            entries={name:archive.read(name) for name in archive.namelist()}
        if mode=='missing':entries.pop(entry)
        elif mode=='wrong':entries[entry]=b'changed project bytes'
        self.write_bundle(jar,entries)
        if mode=='duplicate':
            with zipfile.ZipFile(jar,'a') as archive:archive.writestr(entry,entries[entry])

    def test_inventory_legal_all_classifiers_despite_recomputed_checksums(self):
        st=self.make_staging();rows=a.inventory(self.root,VERSION,st);self.assertEqual(len(rows),80)
        for classifier in ('','sources','javadoc','tests'):
            row=next(r for r in rows if r['extension']=='jar' and r['classifier']==classifier)
            jar=st/row['stagedName'];original=jar.read_bytes()
            for entry in ('META-INF/LICENSE','META-INF/NOTICE'):
                for mode in ('missing','wrong','duplicate'):
                    with self.subTest(classifier=classifier,entry=entry,mode=mode):
                        jar.write_bytes(original);self.alter_legal(jar,entry,mode);self.checksums(st)
                        with zipfile.ZipFile(jar) as archive:self.assertEqual(archive.read('legal/LICENSE'),b'Separate JDK documentation fixture license')
                        with self.assertRaisesRegex(ValueError,'project legal|duplicate ZIP entry'):a.inventory(self.root,VERSION,st)
            jar.write_bytes(original);self.checksums(st)
        self.assertEqual(len(a.inventory(self.root,VERSION,st)),80)

    def test_stage_legal_all_classifiers_before_payload_copy(self):
        st=self.make_staging();rows=a.identities(self.root,VERSION)
        for row in rows:
            producer=self.root/row['producerPath'];producer.parent.mkdir(parents=True,exist_ok=True)
            shutil.copyfile(st/row['stagedName'],producer)
        good=self.root/'good-stage';good.mkdir()
        with patch.object(a,'tests_provenance',return_value={'fixture':'legal gate only'}):a.stage(self.root,VERSION,good)
        self.assertEqual({p.name for p in good.iterdir()},{r['stagedName'] for r in rows})
        for row in rows:self.assertEqual((good/row['stagedName']).read_bytes(),(st/row['stagedName']).read_bytes())
        sequence=0
        for classifier in ('','sources','javadoc','tests'):
            row=next(r for r in rows if r['extension']=='jar' and r['classifier']==classifier)
            jar=self.root/row['producerPath'];original=jar.read_bytes()
            for entry in ('META-INF/LICENSE','META-INF/NOTICE'):
                for mode in ('missing','wrong','duplicate'):
                    with self.subTest(classifier=classifier,entry=entry,mode=mode):
                        jar.write_bytes(original);self.alter_legal(jar,entry,mode)
                        sequence+=1;target=self.root/('rejected-stage-'+str(sequence));target.mkdir()
                        with patch.object(a,'tests_provenance',side_effect=AssertionError('legal rejection must precede provenance/copy')):
                            with self.assertRaisesRegex(ValueError,'project legal|duplicate ZIP entry'):a.stage(self.root,VERSION,target)
                        self.assertEqual(list(target.iterdir()),[])
            jar.write_bytes(original)

    def make_bundle(self,st):
        bundle=self.root/'bundle.zip';entries={}
        for r in a.inventory(self.root,VERSION,st):
            data=(st/r['stagedName']).read_bytes();name=r['repositoryPath'];entries[name]=data;entries[name+'.asc']=b'fake-signature'
            for alg in a.DIGESTS:entries[name+'.'+alg]=hashlib.new(alg,data).hexdigest().encode()
        self.write_bundle(bundle,entries);return bundle,entries

    def write_bundle(self,path,entries):
        with zipfile.ZipFile(path,'w') as z:
            for k,v in entries.items():z.writestr(k,v)

    def verified_bundle(self,st,bundle):
        def fake_run(argv,**kw):
            return SimpleNamespace(returncode=0,stdout=COMMIT if argv[0]=='git' else VALID,stderr='')
        provenance={'sourceCommit':COMMIT,'sourceTree':TREE,'testsJarSha256':a.file_sha(st/('longo-harness-'+VERSION+'-tests.jar'))}
        with patch.object(a,'tests_provenance',return_value=provenance),patch.object(a,'git_facts',return_value={'sourceCommit':COMMIT,'sourceTree':TREE}),patch.object(a,'signer_keys',return_value={SUB:PRIMARY,PRIMARY:PRIMARY}),patch.object(a.subprocess,'run',side_effect=fake_run):
            return a.verify_bundle(self.root,VERSION,st,bundle,PRIMARY,'fake-gpg',self.root,COMMIT,TREE,'v'+VERSION)

    def test_actual_bundle_identity_bytes_checksums(self):
        st=self.make_staging();bundle,entries=self.make_bundle(st);r=self.verified_bundle(st,bundle)
        self.assertEqual(r['nonDirectoryEntryCount'],480);self.assertEqual(r['signingFingerprints'],[SUB])
        for name in [next(k for k in entries if k.endswith('.asc')),next(k for k in entries if k.endswith('.sha256'))]:
            changed=dict(entries);changed.pop(name);self.write_bundle(bundle,changed)
            with self.assertRaises(ValueError):self.verified_bundle(st,bundle)
        changed=dict(entries);name=next(k for k in entries if k.endswith('.sha256'));changed[name]=b'0'*64;self.write_bundle(bundle,changed)
        with self.assertRaises(ValueError):self.verified_bundle(st,bundle)
        changed=dict(entries);name=next(k for k in entries if k.endswith('-cyclonedx.json'));changed[name]=b'wrong';self.write_bundle(bundle,changed)
        with self.assertRaises(ValueError):self.verified_bundle(st,bundle)

    def test_provenance_source_class_legal_binding(self):
        m=self.root/'longo-harness';src=m/'src/test/java/p';src.mkdir(parents=True);(src/'Probe.java').write_text('package p; class Probe {}')
        classes=m/'target/test-classes/p';classes.mkdir(parents=True);(classes/'Probe.class').write_bytes(synthetic_class())
        compiler=m/'target/maven-status/maven-compiler-plugin/testCompile/default-testCompile';compiler.mkdir(parents=True)
        (compiler/'inputFiles.lst').write_text(str(src/'Probe.java')+'\n');(compiler/'createdFiles.lst').write_text('p/Probe.class\n')
        (m/'pom.xml').write_text('<project/>')
        for n in ('LICENSE','NOTICE'):(self.root/n).write_text(n)
        (m/('target/longo-harness-'+VERSION+'.jar')).write_bytes(b'main')
        entries={'p/Probe.class':synthetic_class(),'META-INF/LICENSE':b'LICENSE','META-INF/NOTICE':b'NOTICE','META-INF/MANIFEST.MF':b'Automatic-Module-Name: io.github.ohyusu.longo.harness\r\n',
          'META-INF/longo/test-sources/p/Probe.java':(src/'Probe.java').read_bytes(),
          'META-INF/maven/'+a.GROUP+'/longo-harness/pom.xml':b'<project/>',
          'META-INF/maven/'+a.GROUP+'/longo-harness/pom.properties':b'properties'}
        jar=m/('target/longo-harness-'+VERSION+'-tests.jar');self.write_bundle(jar,entries)
        with patch.object(a,'git_facts',return_value={'sourceCommit':None,'sourceTree':None,'qualification':'local-preparation'}):
            self.assertEqual(len(a.tests_provenance(self.root,VERSION)['classes']),1)
            for key in ['META-INF/LICENSE','META-INF/longo/test-sources/p/Probe.java','p/Probe.class']:
                changed=dict(entries);changed[key]=b'wrong';self.write_bundle(jar,changed)
                with self.assertRaises(ValueError):a.tests_provenance(self.root,VERSION)

    def test_uploader_local_admission_and_changed_bytes(self):
        st=self.make_staging();bundle,_=self.make_bundle(st);receipt=self.verified_bundle(st,bundle);rp=self.root/'receipt.json';a.write_json(rp,receipt)
        args=SimpleNamespace(bundle=bundle,receipt=rp,expected_receipt_sha256=a.file_sha(rp),expected_bundle_sha256=receipt['bundleSha256'],expected_staging_sha256=receipt['stagingManifestSha256'],expected_commit=COMMIT,expected_tree=TREE,version=VERSION,tag='v'+VERSION)
        with tempfile.TemporaryFile() as sealed:self.assertEqual(u.admit(args,sealed)['verdict'],'PASS')
        cli=['upload-central-bundle.py','--bundle',str(bundle),'--receipt',str(rp),'--expected-receipt-sha256',args.expected_receipt_sha256,'--expected-bundle-sha256',args.expected_bundle_sha256,'--expected-staging-sha256',args.expected_staging_sha256,'--expected-commit',COMMIT,'--expected-tree',TREE,'--version',VERSION,'--tag','v'+VERSION,'--output',str(self.root/'local.json')]
        with patch.object(sys,'argv',cli),patch.object(u,'Portal',side_effect=AssertionError('credentials/network constructor forbidden without explicit flag')):u.main()
        self.assertFalse(a.read_json(self.root/'local.json')['uploaded'])
        bundle.write_bytes(b'changed')
        with tempfile.TemporaryFile() as sealed,self.assertRaises(ValueError):u.admit(args,sealed)
        receipt['sourceCommit']=None;a.write_json(rp,receipt);args.expected_receipt_sha256=a.file_sha(rp)
        with tempfile.TemporaryFile() as sealed,self.assertRaises(ValueError):u.admit(args,sealed)

    def test_consumer_archive_closed_allowlist_and_partial_failure(self):
        source=self.root/'evidence';source.mkdir()
        wanted=['harness-tests-compile.stdout','harness-tests-compile.exit','consumer-launch-environment.txt',
            'harness-tests-consumer/dependency-tree.txt','harness-tests-consumer/test-classpath.txt',
            'harness-tests-consumer/resolved-bytes.json','file-consumer-bom/bom.sha256',
            'protocol-bom-classpath.stdout','http-bom-jpms.exit','http-bom-consumer/resolved-bytes.json',
            'protocol-bom-consumer/assembly-poms.sha256','openai-runtime-classpath.txt',
            'openai-resolve.maven-config-entries']
        wanted += [label + '.' + suffix for label in ('openai-resolve','openai-runtime')
                   for suffix in ('argv','tool.argv','stdout','stderr','exit','started','finished')]
        excluded=['local-repository/secret','candidate-repository/artifact.jar','harness-tests-local-repository/x',
            'user-home/key','maven-user-home/settings.xml','tmp/token','consumer-settings.xml',
            'implicit-env.txt','harness-tests-consumer/src/test.java','harness-tests-consumer/target/test.class',
            'protocol-bom-local-repository/private','http-bom-consumer/target/private.class']
        for name in wanted+excluded:
            f=source/name;f.parent.mkdir(parents=True,exist_ok=True);f.write_text(name)
        result=a.export_consumer_evidence(self.root,source,VERSION,7)
        receipt=a.read_json(result['archiveReceipt']);archive=Path(result['archiveReceipt']).parent
        self.assertEqual(receipt['consumerExitCode'],7);self.assertEqual(receipt['archiveState'],'COMPLETE')
        self.assertEqual({r['path'] for r in receipt['files']},set(wanted))
        self.assertEqual({str(f.relative_to(archive)) for f in archive.rglob('*') if f.is_file()},set(wanted)|{'archive.json'})
        for row in receipt['files']:self.assertEqual(a.file_sha(archive/row['path']),row['sha256'])
        # A rejected selected symlink leaves an explicit partial archive failure, never reads its target.
        (source/'harness-tests-load.stdout').symlink_to(source/'implicit-env.txt')
        with self.assertRaises(ValueError):a.export_consumer_evidence(self.root,source,VERSION,0)
        receipts=[a.read_json(p) for p in (self.root/'target/release-evidence/consumer').glob('*/archive.json')]
        self.assertEqual(sorted(r['archiveState'] for r in receipts),['COMPLETE','FAILED'])

    def test_consumer_actual_exit_trap_success_failure_and_archive_failure(self):
        text=(SCRIPTS/'verify-release-consumer.sh').read_text()
        cleanup=text[text.index('cleanup() {'):text.index('# Keep the admitted input list')]
        shutil.copyfile(SCRIPTS/'release_artifacts.py',self.root/'scripts/release_artifacts.py')
        for original,archive_failure,expected in [(0,False,0),(7,False,7),(0,True,1),(7,True,7)]:
            with self.subTest(original=original,archive_failure=archive_failure):
                source=Path(tempfile.mkdtemp(prefix='longo-release-consumer.',dir='/tmp'))
                self.addCleanup(shutil.rmtree,source,ignore_errors=True)
                (source/'harness-tests-load.stdout').write_text('actual fake consumer log')
                target=self.root/'target/release-evidence/consumer'
                if target.exists():shutil.rmtree(target)
                if archive_failure:target.parent.mkdir(parents=True,exist_ok=True);target.write_text('blocks archive directory')
                shell='set -eu\nproject_root='+shlex.quote(str(self.root))+'\nproject_version='+VERSION+'\nevidence_dir='+shlex.quote(str(source))+'\n'+cleanup+'\nexit '+str(original)+'\n'
                result=subprocess.run(['sh','-c',shell],capture_output=True,text=True)
                self.assertEqual(result.returncode,expected,result.stderr)
                if archive_failure:
                    self.assertTrue(source.exists());self.assertIn('evidence export failed',result.stderr);target.unlink()
                else:
                    receipts=list(target.glob('*/archive.json'));self.assertEqual(len(receipts),1)
                    self.assertEqual(a.read_json(receipts[0])['consumerExitCode'],original)
                    self.assertEqual((receipts[0].parent/'harness-tests-load.stdout').read_text(),'actual fake consumer log')
                    self.assertEqual(source.exists(),original!=0)

    def test_gpg_capture_bounded_exact_bytes_and_failed_key_listing(self):
        evidence=self.root/'gpg';evidence.mkdir();a.write_json(evidence/'index.json',[])
        output=b'[GNUPG:] ERRSIG fixture failure\n'+b'x'*70000
        diagnostic=b'bad signature\n'+b'y'*20000
        with patch.object(a.subprocess,'run',return_value=SimpleNamespace(returncode=2,stdout=output,stderr=diagnostic)):
            with self.assertRaises(ValueError):a.signer_keys('fake-gpg',self.root,PRIMARY,evidence)
        record=a.read_json(evidence/'key-list.json');self.assertEqual(record['exitCode'],2)
        self.assertEqual(base64.b64decode(record['stdout']['base64']),output[:65536])
        self.assertEqual(record['stdout']['sha256'],a.sha(output));self.assertTrue(record['stdout']['truncated'])
        self.assertEqual(base64.b64decode(record['stderr']['base64']),diagnostic[:16384])
        self.assertIn('ERRSIG',record['status']['text']);self.assertIsNone(record['acceptedSigningFingerprint'])
        self.assertEqual(a.read_json(evidence/'index.json')[0]['sha256'],a.file_sha(evidence/'key-list.json'))

    def test_gpg_success_key_owner_and_payload_diagnostics(self):
        st=self.make_staging();bundle,_=self.make_bundle(st)
        listing='pub:::::::::\nfpr:::::::::'+PRIMARY+':\nsub:::::::::\nfpr:::::::::'+SUB+':\n'
        def fake_run(argv,**kw):
            return SimpleNamespace(returncode=0,stdout=COMMIT if argv[0]=='git' else listing if '--list-keys' in argv else VALID,stderr='fake diagnostic')
        provenance={'sourceCommit':COMMIT,'sourceTree':TREE,'testsJarSha256':a.file_sha(st/('longo-harness-'+VERSION+'-tests.jar'))}
        with patch.object(a,'tests_provenance',return_value=provenance),patch.object(a,'git_facts',return_value={'sourceCommit':COMMIT,'sourceTree':TREE}),patch.object(a.subprocess,'run',side_effect=fake_run):
            receipt=a.verify_bundle(self.root,VERSION,st,bundle,PRIMARY,'fake-gpg',self.root,COMMIT,TREE,'v'+VERSION)
        index=Path(receipt['gpgEvidence']['indexPath']);self.assertEqual(a.file_sha(index),receipt['gpgEvidence']['indexSha256'])
        rows=a.read_json(index);self.assertEqual(len(rows),81)
        key=a.read_json(index.parent/'key-list.json');self.assertEqual(key['acceptedKeyOwners'],{PRIMARY:PRIMARY,SUB:PRIMARY})
        for row in rows:
            self.assertEqual(a.file_sha(index.parent/row['path']),row['sha256'])
            if row['path']=='key-list.json':continue
            record=a.read_json(index.parent/row['path']);self.assertEqual(record['acceptedSigningFingerprint'],SUB)
            self.assertEqual(record['authorizedPrimaryFingerprint'],PRIMARY);self.assertEqual(record['repositoryPath']+'.json',row['path'])
            self.assertEqual(record['observedValidSigFingerprints'],[{'signing':SUB,'primary':PRIMARY,'trusted':False}])

    def test_bundle_failure_receipt_keeps_previous_and_current_gpg_diagnostics(self):
        st=self.make_staging();bundle,_=self.make_bundle(st);out=self.root/'result.json';calls=0
        listing='pub:::::::::\nfpr:::::::::'+PRIMARY+':\nsub:::::::::\nfpr:::::::::'+SUB+':\n'
        def fake_run(argv,**kw):
            nonlocal calls
            if argv[0]=='git':return SimpleNamespace(returncode=0,stdout=COMMIT,stderr='')
            if '--list-keys' in argv:return SimpleNamespace(returncode=0,stdout=listing,stderr='')
            calls+=1
            return SimpleNamespace(returncode=0 if calls==1 else 2,stdout=VALID if calls==1 else '[GNUPG:] ERRSIG fixture\n',stderr='failure detail' if calls==2 else '')
        provenance={'sourceCommit':COMMIT,'sourceTree':TREE,'testsJarSha256':a.file_sha(st/('longo-harness-'+VERSION+'-tests.jar'))}
        cli=['release_artifacts.py','bundle','--root',str(self.root),'--version',VERSION,'--staging',str(st),'--bundle',str(bundle),
             '--primary-fingerprint',PRIMARY,'--gnupg-home',str(self.root),'--gpg','fake-gpg','--commit',COMMIT,'--tree',TREE,'--tag','v'+VERSION,'--output',str(out)]
        with patch.object(sys,'argv',cli),patch.object(a,'tests_provenance',return_value=provenance),patch.object(a,'git_facts',return_value={'sourceCommit':COMMIT,'sourceTree':TREE}),patch.object(a.subprocess,'run',side_effect=fake_run):
            with self.assertRaisesRegex(ValueError,'GPG signature failure'):a.main()
        receipt=a.read_json(out);self.assertEqual(receipt['verdict'],'FAIL');self.assertEqual(calls,2)
        index=Path(receipt['gpgEvidence']['indexPath']);self.assertEqual(a.file_sha(index),receipt['gpgEvidence']['indexSha256'])
        rows=a.read_json(index);self.assertEqual(len(rows),3)
        first=a.read_json(index.parent/rows[1]['path']);failed=a.read_json(index.parent/rows[2]['path'])
        self.assertEqual(first['acceptedSigningFingerprint'],SUB);self.assertEqual(failed['exitCode'],2)
        self.assertIn('ERRSIG',failed['status']['text']);self.assertEqual(failed['stderr']['text'],'failure detail')
        self.assertIsNone(failed['acceptedSigningFingerprint'])

    def test_api_upload_and_status_only_fake_connection(self):
        identifier='12345678-1234-4234-8234-123456789abc';calls=[];data=[]
        class Connection:
            def putrequest(self,method,path):calls.append((method,path))
            def putheader(self,k,v):pass
            def endheaders(self):pass
            def send(self,b):data.append(b)
            def request(self,method,path,**kw):calls.append((method,path))
            def getresponse(self):
                body=identifier.encode() if len(calls)==1 else json.dumps({'deploymentId':identifier,'deploymentState':'VALIDATED'}).encode()
                return SimpleNamespace(status=201 if len(calls)==1 else 200,read=lambda n:body)
            def close(self):pass
        portal=u.Portal('fake-user','fake-password',Connection)
        result=u.upload_and_wait(portal,io.BytesIO(b'abc'),{'bundleSha256':'e'*64,'bundleBytes':3,'version':VERSION},self.root/'upload.json')
        self.assertTrue(result['validated']);self.assertEqual(len(calls),2)
        self.assertTrue(calls[0][1].startswith('/api/v1/publisher/upload?'));self.assertTrue(calls[1][1].startswith('/api/v1/publisher/status?'))
        self.assertIn(b'abc',data)

    def test_unknown_upload_never_retries(self):
        class Fake:
            calls=0
            def upload(self,*args):self.calls+=1;raise TimeoutError()
        fake=Fake();out=self.root/'unknown.json'
        with self.assertRaises(TimeoutError):u.upload_and_wait(fake,io.BytesIO(b'x'),{'bundleSha256':'e'*64,'bundleBytes':1,'version':VERSION},out)
        self.assertEqual(fake.calls,1);r=a.read_json(out);self.assertEqual(r['uploadKnowledge'],'UNKNOWN');self.assertIsNone(r['deploymentId'])

        with self.assertRaisesRegex(ValueError, 'reconciliation'):
            u.upload_and_wait(fake, io.BytesIO(b'x'), {'bundleSha256':'e'*64,'bundleBytes':1,'version':VERSION}, out)
        self.assertEqual(fake.calls, 1)

    def test_failed_poll_resumes_only_same_acknowledged_upload(self):
        identifier = '12345678-1234-4234-8234-123456789abc'
        class Fake:
            uploads = polls = 0
            def upload(self, *args):
                self.uploads += 1
                return 201, identifier.encode()
            def status(self, observed):
                self.polls += 1
                if self.polls == 1:
                    raise TimeoutError()
                return 200, json.dumps(dict(deploymentId=observed, deploymentState='VALIDATED')).encode()
        portal = Fake()
        receipt = dict(sourceCommit=COMMIT, sourceTree=TREE, version=VERSION, bundleSha256='e'*64, bundleBytes=1)
        out = self.root / 'upload.json'
        with self.assertRaisesRegex(ValueError, 'missing original'):
            u.upload_and_wait(portal, None, receipt, out, resume_only=True)
        with self.assertRaises(TimeoutError):
            u.upload_and_wait(portal, io.BytesIO(b'x'), receipt, out)
        ack = out.with_suffix('.ack.json').read_bytes()
        for field in ('sourceCommit', 'version', 'bundleSha256'):
            with self.assertRaisesRegex(ValueError, 'binding mismatch'):
                u.upload_and_wait(portal, None, {**receipt, field: 'changed'}, out, resume_only=True)
        result = u.upload_and_wait(portal, None, receipt, out, resume_only=True)
        self.assertEqual(identifier, result['deploymentId'])
        self.assertTrue(result['validated'])
        self.assertEqual(ack, out.with_suffix('.ack.json').read_bytes())
        self.assertEqual(result, u.upload_and_wait(portal, None, receipt, out))
        self.assertEqual((1, 2), (portal.uploads, portal.polls))

    def test_remote_failed_or_publish_never_promoted(self):
        identifier='12345678-1234-4234-8234-123456789abc'
        for state in ('FAILED','PUBLISHING','PUBLISHED'):
            class Fake:
                def upload(self,*args):return 201,identifier.encode()
                def status(self,*args):return 200,json.dumps({'deploymentId':identifier,'deploymentState':state,'errors':['fixture error']}).encode()
            out=self.root/(state + '-failed.json')
            with self.assertRaises(ValueError):u.upload_and_wait(Fake(),io.BytesIO(b'x'),{'bundleSha256':'e'*64,'bundleBytes':1,'version':VERSION},out)
            self.assertFalse(a.read_json(out)['validated']);self.assertEqual(a.read_json(out)['lastDeploymentState'],state)


if __name__=='__main__':unittest.main(verbosity=2)
