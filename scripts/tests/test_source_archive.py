"""Actual local Git/tar infrastructure cases. Never Maven, Java, GPG, SDK or network."""
import copy
import gzip
import hashlib
import io
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tarfile
import tempfile
import unittest

SCRIPTS = Path(__file__).resolve().parents[1]
HELPER = SCRIPTS / 'verify-source-archive.py'
REAL_GIT = shutil.which('git')
REAL_GZIP = shutil.which('gzip')
REAL_SHASUM = shutil.which('shasum')
GIT_OPTIONS = ['-c','core.hooksPath=/dev/null','-c','core.attributesFile=/dev/null',
               '-c','core.fsmonitor=false','-c','core.autocrlf=false','-c','core.filemode=true',
               '-c','init.templateDir=','-c','tar.umask=0022','-c','commit.gpgsign=false']


def isolated_env():
    env={k:v for k,v in os.environ.items() if not k.startswith('GIT_')}
    env.update(GIT_CONFIG_NOSYSTEM='1',GIT_CONFIG_SYSTEM='/dev/null',GIT_CONFIG_GLOBAL='/dev/null',
               GIT_ATTR_NOSYSTEM='1',GIT_OPTIONAL_LOCKS='0',GIT_NO_REPLACE_OBJECTS='1',
               PYTHONDONTWRITEBYTECODE='1')
    return env


class Case:
    def __init__(self, root):
        self.root = root
        self.repository = root / 'repository'
        self.repository.mkdir()
        self.env = isolated_env()
        self.prefix = 'longo-0.1.0-SNAPSHOT'
        self.git('init','--quiet','--template=')
        self.git('config','user.name','Source Archive Synthetic Test')
        self.git('config','user.email','source-archive-test@example.invalid')
        self.write('data.txt',b'original bytes\n')
        self.write('space name/Unicode-中文.txt','UTF-8 payload\n'.encode())
        self.write('bin/runner',b'#!/bin/sh\nexit 0\n',0o755)
        self.write('empty.bin',b'')
        self.commit()

    def write(self,path,data,mode=0o644):
        target=self.repository/path;target.parent.mkdir(parents=True,exist_ok=True);target.write_bytes(data);target.chmod(mode)

    def run(self,argv,env=None,expected=None):
        proc = subprocess.run(argv, cwd=self.repository, env=env or self.env,
                              capture_output=True, timeout=40)
        if expected is not None:assert proc.returncode==expected,(argv,proc.returncode,proc.stderr.decode())
        return proc

    def git(self,*argv):return self.run([REAL_GIT,*GIT_OPTIONS,*argv],expected=0).stdout

    def commit(self):
        self.git('add','--all');self.git('commit','--quiet','--no-gpg-sign','-m','Synthetic source-archive fixture')
        self.commit_id=self.git('rev-parse','HEAD').decode().strip();self.tree=self.git('rev-parse','HEAD^{tree}').decode().strip()

    def archive(self,name='source'):
        raw=self.run([REAL_GIT,*GIT_OPTIONS,'archive','--format=tar','--prefix='+self.prefix+'/',self.commit_id],expected=0).stdout
        path=self.root/(name+'.tar.gz');path.write_bytes(gzip.compress(raw,mtime=0));return path

    def check(self,archive=None,env=None,commit=None,tree=None,prefix=None):
        return self.run([str(Path(sys.executable).resolve()),str(HELPER),'--repository',str(self.repository),
            '--commit',commit or self.commit_id,'--tree',tree or self.tree,'--archive',str(archive or self.archive()),'--prefix',prefix or self.prefix],env=env)

    def mutate(self,mode):
        original=self.archive();items=[]
        with tarfile.open(original,'r:gz') as tar:
            for member in tar:
                data=tar.extractfile(member).read() if member.isfile() else b''
                items.append((copy.copy(member),data))
        target=self.prefix+'/data.txt'
        row=next((m,d) for m,d in items if m.name==target)
        if mode=='missing':items=[(m,d) for m,d in items if m.name!=target]
        elif mode in ['duplicate-file','duplicate-directory']:
            items.append(row if mode=='duplicate-file' else next((m,d) for m,d in items if m.isdir()))
        elif mode=='blob':items=[(m,b'changed bytes!\n' if m.name==target else d) for m,d in items]
        elif mode=='mode':row[0].mode=0o755
        elif mode=='trailing':pass
        else:
            member=tarfile.TarInfo(self.prefix+'/extra.txt');data=b'x';member.mode=0o644
            if mode=='extra-directory':member.name=self.prefix+'/not-an-ancestor';member.type=tarfile.DIRTYPE;member.mode=0o755;data=b''
            elif mode=='escape':member.name=self.prefix+'/../outside'
            elif mode=='absolute':member.name='/outside'
            elif mode=='wrong-root':member.name='other/extra.txt'
            elif mode=='symlink':member.type=tarfile.SYMTYPE;member.linkname='../../outside';data=b''
            elif mode=='hardlink':member.type=tarfile.LNKTYPE;member.linkname=target;data=b''
            elif mode=='fifo':member.type=tarfile.FIFOTYPE;data=b''
            elif mode=='pax':member.name=target;member.pax_headers={'SCHILY.xattr.user.unreviewed':'value'};items=[(m,d) for m,d in items if m.name!=target];data=row[1]
            member.size=len(data);items.append((member,data))
        stream=io.BytesIO()
        with tarfile.open(fileobj=stream,mode='w',format=tarfile.PAX_FORMAT) as tar:
            for member,data in items:
                member.size=len(data);tar.addfile(member,io.BytesIO(data) if member.isfile() else None)
        raw=stream.getvalue()
        if mode=='trailing':raw+=b'not zero'.ljust(512,b'\0')
        output=self.root/(mode+'.tar.gz');output.write_bytes(gzip.compress(raw,mtime=0));return output

    def packaging_fixture(self):
        for name in ['package-source-release.sh','check-release-source.sh','check-release-version.sh','verify-release-product-sources.sh','verify-source-archive.py','verify-current-protocol.py','release_source_policy.py','verify-client-license-materials.py','verify-documentation.py','verify-documentation-localization.py']:
            source=SCRIPTS/name;self.write('scripts/'+name,source.read_bytes(),0o644)
        guard=(SCRIPTS/'verify-release-product-sources.sh').read_text().split("required_paths='",1)[1].split("'",1)[0].split()
        for name in guard:
            if not (self.repository/name).exists():self.write(name,b'SYNTHETIC infrastructure placeholder\n')
        # Exercise the actual documentation checks with paired synthetic pages.
        pairs = {}
        for name in guard:
            if not name.endswith('.md'):
                continue
            english = name[:-6] + '.md' if name.endswith('.zh.md') else name
            chinese = english[:-3] + '.zh.md'
            if english in pairs:
                continue
            en = f"# Example\n\nEnglish | [简体中文]({Path(chinese).name})\n\nSynthetic example.\n".encode()
            zh = f"# 示例\n\n[English]({Path(english).name}) | 简体中文\n\n合成示例。\n".encode()
            self.write(english, en)
            self.write(chinese, zh)
            pairs[english] = {'en': hashlib.sha256(en).hexdigest(), 'zh': hashlib.sha256(zh).hexdigest()}
        self.write('docs/localization.json', json.dumps({'schema': 1, 'pairs': pairs, 'legacy': {}}).encode())
        # A source packager validates the exact retained license inventory, not just
        # the existence of the manifest. Use a synthetic, internally consistent fixture.
        base = 'packaging/licenses/bun-1.3.14/'
        for relative in ('UPSTREAM-NOTICE.txt', 'JavaScriptCore-COPYING.LIB'):
            self.write(base+relative, b'SYNTHETIC licensing fixture\n')
        material_name = 'native/example/LICENSE'
        content = b'SYNTHETIC upstream component license\n'
        self.write(base+material_name, content)
        entries = []
        for relative in ('UPSTREAM-NOTICE.txt', 'JavaScriptCore-COPYING.LIB', material_name):
            payload = (self.repository/(base+relative)).read_bytes()
            entry = {'path': base+relative, 'name': relative, 'origin': 'upstream-license-file',
                     'source': 'https://example.invalid/license', 'sha256': hashlib.sha256(payload).hexdigest()}
            if relative == material_name:
                entry['component'] = 'example'
            entries.append(entry)
        self.write(base+'sources.json', json.dumps({
            'schema': 'longo.bun-runtime-notices/1',
            'runtime': {'version': '1.3.14', 'revision': '1'*40},
            'files': entries,
            'nativeComponents': [{'id': 'example', 'sourceRevision': '2'*40, 'materials': [material_name]}],
        }).encode())
        self.write('mvnw',b'#!/bin/sh\nprintf "0.1.0-SNAPSHOT\\n"\n',0o755)
        self.write('mvnw.cmd',b'rem synthetic placeholder; never executed\n')
        self.write('.mvn/wrapper/maven-wrapper.properties',b'distributionUrl=https://repo.maven.apache.org/maven2/org/apache/maven/apache-maven/3.9.13/apache-maven-3.9.13-bin.zip\ndistributionSha256Sum='+b'0'*64+b'\n')
        self.commit()

    def pack(self,env=None,tag=None):
        path=self.root/'packaged.tar.gz';argv=['/bin/sh',str(self.repository/'scripts/package-source-release.sh'),str(path)]
        if tag:argv.append(tag)
        return self.run(argv,env={**self.env,'ALLOW_SNAPSHOT_RELEASE':'1',**(env or {})}),path

    def wrappers(self,git_failure=None,gzip_failure=None):
        directory=self.root/'wrappers';directory.mkdir();log=self.root/'gzip-starts'
        if git_failure:
            script=f'''#!/bin/sh\nfor arg do\n if [ "$arg" = "{git_failure}" ]; then echo 'SYNTHETIC git failure' >&2; exit 42; fi\ndone\nexec '{REAL_GIT}' "$@"\n'''
            (directory/'git').write_text(script);(directory/'git').chmod(0o755)
        script=f'''#!/bin/sh\nprintf started\\n >> '{log}'\n'''+(f'exit {gzip_failure}\n' if gzip_failure else f"exec '{REAL_GZIP}' \"$@\"\n")
        (directory/'gzip').write_text(script);(directory/'gzip').chmod(0o755)
        return {'PATH':str(directory)+os.pathsep+self.env['PATH']},log

    def post_validation_drift_wrapper(self,archive,mode):
        directory=self.root/'drift-git-wrapper';directory.mkdir()
        script=f'''#!{Path(sys.executable).resolve()}
import hashlib,json,os,pathlib,subprocess,sys
actual_argv=[{REAL_GIT!r},*sys.argv[1:]]
if 'status' not in sys.argv[1:]:
    os.execv(actual_argv[0],actual_argv)
process=subprocess.run(actual_argv,capture_output=True)
root=pathlib.Path({str(self.root)!r})
counter=root/'status-count'
count=int(counter.read_text()) if counter.exists() else 0
if process.returncode==0:
    count+=1
    counter.write_text(str(count))
log=root/'status-events.jsonl'
invocation=len(log.read_text().splitlines())+1 if log.exists() else 1
(root/f'status-{{invocation:03d}}.stdout').write_bytes(process.stdout)
(root/f'status-{{invocation:03d}}.stderr').write_bytes(process.stderr)
with log.open('a') as stream:
    stream.write(json.dumps({{'actualArgv':actual_argv,'exitCode':process.returncode,
        'statusCount':count,'clean':process.stdout==b''}})+'\\n')
if process.returncode==0 and count==2:
    target=pathlib.Path({str(archive)!r})
    mode={mode!r}
    payload=b'NOT A GZIP ARCHIVE: changed after verification\\n'
    def identity(value):
        return {{'mode':value.st_mode,'dev':value.st_dev,'ino':value.st_ino,
            'size':value.st_size,'mtimeNs':value.st_mtime_ns,'ctimeNs':value.st_ctime_ns}}
    with target.open('rb') as original:
        before=original.read()
        before_identity=identity(os.fstat(original.fileno()))
        if mode=='write':
            target.write_bytes(payload)
        elif mode=='replace':
            replacement=root/'replacement.tar.gz'
            replacement.write_bytes(payload)
            os.replace(replacement,target)
        elif mode=='symlink':
            replacement=root/'replacement-link'
            destination=root/'symlink-payload.tar.gz'
            destination.write_bytes(payload)
            replacement.symlink_to(destination)
            os.replace(replacement,target)
        else:
            raise AssertionError(mode)
        after_fd_identity=identity(os.fstat(original.fileno()))
    after=target.read_bytes()
    (root/'mutation.json').write_text(json.dumps({{
        'trigger':'second fixed_repository status returned clean','mode':mode,
        'actualGitExitCode':process.returncode,'statusCount':count,
        'beforeSha256':hashlib.sha256(before).hexdigest(),
        'afterSha256':hashlib.sha256(after).hexdigest(),'changedBytes':len(after),
        'beforeIdentity':before_identity,'afterFdIdentity':after_fd_identity,
        'afterPathIdentity':identity(target.lstat()),'pathIsSymlink':target.is_symlink()
    }},indent=2)+'\\n')
sys.stdout.buffer.write(process.stdout)
sys.stderr.buffer.write(process.stderr)
raise SystemExit(process.returncode)
'''
        (directory/'git').write_text(script);(directory/'git').chmod(0o755)
        return {**self.env,'PATH':str(directory)+os.pathsep+self.env['PATH']}

    def checksum_wrapper(self,mode):
        directory=self.root/'checksum-wrapper';directory.mkdir()
        script=f'''#!{Path(sys.executable).resolve()}
import hashlib,json,pathlib,subprocess,sys
root=pathlib.Path({str(self.root)!r})
counter=root/'checksum-count'
count=int(counter.read_text())+1 if counter.exists() else 1
counter.write_text(str(count))
mode={mode!r}
archive=pathlib.Path(sys.argv[-1])
data=archive.read_bytes()
digest=hashlib.sha256(data).hexdigest()
line=(digest+'  '+str(archive)+'\\n').encode()
status=0
stdout=b''
stderr=b''
delegated_argv=None
delegated_exit=None
if mode=='healthy':
    delegated_argv=[{REAL_SHASUM!r},*sys.argv[1:]]
    process=subprocess.run(delegated_argv,capture_output=True)
    stdout,stderr,status=process.stdout,process.stderr,process.returncode
    delegated_exit=process.returncode
elif mode=='exit44':
    status=44
    stderr=b'SYNTHETIC shasum failure: exit 44\\n'
elif mode=='missing':
    pass
elif mode=='non-hex':
    stdout=('g'*64+'  '+str(archive)+'\\n').encode()
elif mode=='multiple-results':
    stdout=line+line
elif mode=='wrong-64hex':
    wrong=('0' if digest[0]!='0' else '1')+digest[1:]
    stdout=(wrong+'  '+str(archive)+'\\n').encode()
else:
    raise AssertionError(mode)
(root/f'checksum-{{count:03d}}.stdout').write_bytes(stdout)
(root/f'checksum-{{count:03d}}.stderr').write_bytes(stderr)
with (root/'checksum-events.jsonl').open('a') as stream:
    stream.write(json.dumps({{'argv':sys.argv,'mode':mode,'count':count,
        'exitCode':status,'inputSha256':digest,'inputBytes':len(data),
        'delegatedArgv':delegated_argv,'delegatedExitCode':delegated_exit}})+'\\n')
sys.stdout.buffer.write(stdout)
sys.stderr.buffer.write(stderr)
raise SystemExit(status)
'''
        (directory/'shasum').write_text(script);(directory/'shasum').chmod(0o755)
        return {'PATH':str(directory)+os.pathsep+self.env['PATH']}



    def late_output_wrapper(self, kind):
        directory = self.root / 'late-output-wrapper'
        directory.mkdir()
        target = self.root / ('packaged.tar.gz.sha256' if kind == 'checksum' else 'packaged.tar.gz')
        script = f'''#!{Path(sys.executable).resolve()}
import pathlib, subprocess, sys
process = subprocess.run([{REAL_SHASUM!r}, *sys.argv[1:]], capture_output=True)
if process.returncode == 0:
    target = pathlib.Path({str(target)!r})
    kind = {kind!r}
    if kind == 'directory':
        target.mkdir()
    elif kind == 'symlink':
        target.symlink_to(target.parent / 'other-owner-missing-target')
    else:
        target.write_bytes(b'OTHER OWNER OUTPUT\\n')
sys.stdout.buffer.write(process.stdout)
sys.stderr.buffer.write(process.stderr)
raise SystemExit(process.returncode)
'''
        wrapper = directory / 'shasum'
        wrapper.write_text(script)
        wrapper.chmod(0o755)
        return {'PATH': str(directory) + os.pathsep + self.env['PATH']}

class SourceArchiveTest(unittest.TestCase):
    def case(self, name):
        directory = tempfile.TemporaryDirectory(prefix=f'longo-source-{name}-')
        self.addCleanup(directory.cleanup)
        return Case(Path(directory.name).resolve())

    def assert_rejected(self,process):
        self.assertNotEqual(0,process.returncode,process.stdout.decode());self.assertEqual('FAIL',json.loads(process.stdout)['status'])

    def test_healthy_actual_git_bytes_modes_unicode_and_spaces(self):
        case=self.case('healthy');process=case.check();self.assertEqual(0,process.returncode,process.stderr.decode())
        self.assertEqual(4,json.loads(process.stdout)['files'])

    def test_polluted_tar_members_are_rejected_before_extraction(self):
        for mode in ['missing','extra','extra-directory','duplicate-file','duplicate-directory','escape','absolute','wrong-root','symlink','hardlink','fifo','mode','blob','pax','trailing']:
            with self.subTest(mode=mode):
                case=self.case('tar-'+mode);process=case.check(case.mutate(mode));self.assert_rejected(process)
                if mode=='trailing':self.assertIn(b'nonzero data after end marker',process.stderr)
                self.assertFalse((case.root/'outside').exists())

    def test_git_export_ignore_and_substitution_do_not_redefine_expected_bytes(self):
        for attribute in ['export-ignore','export-subst']:
            with self.subTest(attribute=attribute):
                case=self.case(attribute);case.write('.gitattributes',('data.txt '+attribute+'\n').encode())
                if attribute=='export-subst':case.write('data.txt',b'$Format:%H$\n')
                case.commit();self.assert_rejected(case.check())

    def test_fixed_head_tree_dirty_source_and_git_failure(self):
        case=self.case('fixed-head');archive=case.archive();old=case.commit_id
        case.write('more.txt',b'new\n');case.commit();self.assert_rejected(case.check(archive,commit=old))
        case=self.case('fixed-tree');self.assert_rejected(case.check(tree='0'*40))
        case=self.case('dirty');archive=case.archive();case.write('data.txt',b'dirty\n');self.assert_rejected(case.check(archive))
        for command in ['ls-tree','cat-file']:
            case=self.case('git-failure-'+command);archive=case.archive();env,_=case.wrappers(git_failure=command)
            self.assert_rejected(case.check(archive,env={**case.env,**env}))

    def test_release_product_sources_require_only_current_app_protocol_exports(self):
        case = self.case('app-protocol-exports')
        case.packaging_fixture()
        command = ['/bin/sh', str(SCRIPTS / 'verify-release-product-sources.sh'), str(case.repository)]
        for current in ('docs/protocol/app-protocol-v2.schema.json',
                        'product/clients/protocol/golden/app-protocol-v2-corpus.json'):
            with self.subTest(current=current):
                obsolete = current.replace('-v2', '-v1')
                case.write(obsolete, b'{}')
                rejected = case.run(command)
                self.assertNotEqual(0, rejected.returncode)
                self.assertIn(b'multiple App Protocol exports', rejected.stderr)
                path = case.repository / current
                path.unlink()
                missing = case.run(command)
                self.assertNotEqual(0, missing.returncode)
                self.assertIn(current.encode(), missing.stderr)
                (case.repository / obsolete).unlink()
                case.write(current, b'{}')
        accepted = case.run(command)
        self.assertEqual(0, accepted.returncode, accepted.stderr.decode())

    def test_release_source_gate_accepts_physical_repository_through_directory_alias(self):
        case = self.case('release-root-alias')
        case.packaging_fixture()
        alias = case.root / 'source-alias'
        alias.symlink_to(case.repository, target_is_directory=True)
        command = ['/bin/sh', str(alias / 'scripts/check-release-source.sh')]
        env = {**case.env, 'ALLOW_SNAPSHOT_RELEASE': '1'}
        accepted = case.run(command, env=env)
        self.assertEqual(0, accepted.returncode, accepted.stderr.decode())
        self.assertIn(b'Release source verified:', accepted.stdout)
        case.write('data.txt', b'dirty source')
        rejected = case.run(command, env=env)
        self.assertNotEqual(0, rejected.returncode)
        self.assertIn(b'Release source worktree is not clean', rejected.stderr)

    def test_packager_preserves_gates_and_uses_actual_git_archive(self):
        case=self.case('packager-healthy');case.packaging_fixture();process,path=case.pack()
        self.assertEqual(0,process.returncode,process.stderr.decode());self.assertTrue(path.exists());self.assertTrue(Path(str(path)+'.sha256').exists())
        self.assertIn('Release source verified:',process.stdout.decode());self.assertIn('Verified source archive:',process.stdout.decode())
        self.assertEqual(2, process.stdout.count(b'Documentation localization verification passed.'))
        self.assertEqual(2, process.stdout.count(b'Documentation verification passed:'))
        checked=case.check(path);self.assertEqual(0,checked.returncode,checked.stderr.decode())
        case=self.case('packager-bad-tag');case.packaging_fixture();process,path=case.pack(tag='v0.1.0-SNAPSHOT')
        self.assertNotEqual(0,process.returncode);self.assertIn(b'Release tag does not exist',process.stderr);self.assertFalse(path.exists())
        case=self.case('packager-missing-guard');case.packaging_fixture();(case.repository/'product/clients/desktop/main/index.ts').unlink();case.commit();process,path=case.pack()
        self.assertNotEqual(0,process.returncode);self.assertIn(b'missing required product input',process.stderr);self.assertFalse(path.exists())

    def test_packager_rejects_unreviewed_or_missing_translation_and_invalid_links(self):
        for defect in ('unreviewed', 'missing', 'broken-link', 'legacy'):
            with self.subTest(defect=defect):
                case = self.case('docs-' + defect)
                case.packaging_fixture()
                en = 'longo-protocol/README.md'
                zh = 'longo-protocol/README.zh.md'
                if defect == 'missing':
                    (case.repository / zh).unlink()
                elif defect == 'unreviewed':
                    path = case.repository / en
                    path.write_text(path.read_text(encoding='utf-8') + '\nChanged after review.\n', encoding='utf-8')
                elif defect == 'broken-link':
                    path = case.repository / en
                    value = path.read_text(encoding='utf-8') + '\n[missing](absent.txt)\n'
                    path.write_text(value, encoding='utf-8')
                    manifest = case.repository / 'docs/localization.json'
                    data = json.loads(manifest.read_text(encoding='utf-8'))
                    data['pairs'][en]['en'] = hashlib.sha256(value.encode()).hexdigest()
                    manifest.write_text(json.dumps(data), encoding='utf-8')
                else:
                    case.write('legacy.md', b'# Untranslated page\n')
                    manifest = case.repository / 'docs/localization.json'
                    data = json.loads(manifest.read_text(encoding='utf-8'))
                    data['legacy']['legacy.md'] = 'en'
                    manifest.write_text(json.dumps(data), encoding='utf-8')
                case.commit()
                process, path = case.pack()
                self.assertNotEqual(0, process.returncode)
                self.assertIn(b'Documentation', process.stdout + process.stderr)
                self.assertFalse(path.exists())
                self.assertFalse(Path(str(path) + '.sha256').exists())

    def test_tagged_packager_rejects_private_content_removed_from_tip(self):
        case = self.case('packager-private-history')
        case.packaging_fixture()
        case.write('docs/research/review.md', b'SYNTHETIC private historical fixture\n')
        case.write('notes.md', b'Inspect /Users/synthetic/projects/private/\n')
        case.commit()
        case.git('rm', '-q', 'docs/research/review.md', 'notes.md')
        case.commit()
        case.git('tag', 'v0.1.0-SNAPSHOT')
        process, path = case.pack(tag='v0.1.0-SNAPSHOT')
        self.assertNotEqual(0, process.returncode)
        self.assertIn(b'reachable-history', process.stdout)
        self.assertIn(b'docs/research/review.md', process.stdout)
        self.assertIn(b'notes.md', process.stdout)
        self.assertNotIn(b'/Users/synthetic/', process.stdout)
        self.assertFalse(path.exists())
        self.assertFalse(Path(str(path)+'.sha256').exists())

    def test_source_packager_rejects_incomplete_or_modified_bun_license_inventory(self):
        base = 'packaging/licenses/bun-1.3.14/'
        for mode in ('missing', 'modified', 'unlisted', 'missing-component'):
            with self.subTest(mode=mode):
                case = self.case('packager-license-'+mode)
                case.packaging_fixture()
                if mode == 'missing':
                    (case.repository/(base+'native/example/LICENSE')).unlink()
                elif mode == 'modified':
                    case.write(base+'native/example/LICENSE', b'Modified fixture license\n')
                elif mode == 'unlisted':
                    case.write(base+'unlisted.txt', b'Unexpected material\n')
                else:
                    manifest = case.repository/(base+'sources.json')
                    spec = json.loads(manifest.read_bytes())
                    spec['nativeComponents'][0]['materials'].append('native/example/ABSENT')
                    manifest.write_text(json.dumps(spec))
                case.commit()
                process, path = case.pack()
                self.assertNotEqual(0, process.returncode)
                self.assertIn(b'Client licensing materials rejected:', process.stderr)
                self.assertFalse(path.exists())
                self.assertFalse(Path(str(path)+'.sha256').exists())

    def test_committed_private_or_local_files_fail_before_publication(self):
        for index, name in enumerate(['out/review.json', 'docs/research/review.md',
                                      'evals/code/evidence/2026-08-26-run.json', '.env.production']):
            with self.subTest(name=name):
                case=self.case('private-source-'+str(index));case.packaging_fixture()
                case.write(name,b'SYNTHETIC private fixture\n');case.commit()
                checked=case.check();self.assert_rejected(checked)
                self.assertIn(b'forbidden release source path',checked.stderr)
                process,path=case.pack();self.assertNotEqual(0,process.returncode)
                self.assertIn(name,(process.stdout+process.stderr).decode());self.assertFalse(path.exists())
                self.assertFalse(Path(str(path)+'.sha256').exists())

    def test_packager_git_archive_and_gzip_failures_are_not_hidden(self):
        case=self.case('packager-archive-failure');case.packaging_fixture();env,log=case.wrappers(git_failure='archive');process,path=case.pack(env)
        self.assertEqual(42,process.returncode,process.stderr.decode());self.assertIn(b'compression was not started',process.stderr)
        self.assertFalse(log.exists());self.assertFalse(path.exists());self.assertFalse(Path(str(path)+'.sha256').exists())
        case=self.case('packager-gzip-failure');case.packaging_fixture();env,log=case.wrappers(gzip_failure=43);process,path=case.pack(env)
        self.assertEqual(43,process.returncode,process.stderr.decode());self.assertTrue(log.exists());self.assertFalse(path.exists())

    def test_packager_rejects_export_ignore_and_isolates_external_git_config(self):
        case=self.case('packager-export-ignore');case.packaging_fixture();case.write('.gitattributes',b'data.txt export-ignore\n');case.commit();process,path=case.pack()
        self.assertNotEqual(0,process.returncode);self.assertIn(b'missing Git files',process.stderr);self.assertFalse(path.exists())
        case=self.case('packager-env');case.packaging_fixture();config=case.root/'external-config';attributes=case.root/'external-attributes'
        attributes.write_text('* export-ignore\n');config.write_text('[core]\nattributesFile = '+str(attributes)+'\n[tar]\numask = 0077\n')
        env={'GIT_CONFIG_GLOBAL':str(config),'GIT_DIR':'/nonexistent-inherited-git-dir','GIT_WORK_TREE':'/nonexistent-inherited-worktree'}
        process,path=case.pack(env);self.assertEqual(0,process.returncode,process.stderr.decode())
        self.assertTrue(path.is_file())

    def test_post_validation_drift_rejects_fd_or_path_changes(self):
        payload=b'NOT A GZIP ARCHIVE: changed after verification\n'
        self.assertEqual(47,len(payload))
        for mode in ['write','replace','symlink']:
            with self.subTest(mode=mode):
                case=self.case('post-validation-'+mode);archive=case.archive()
                original=archive.read_bytes();healthy=case.check(archive)
                self.assertEqual(0,healthy.returncode,healthy.stderr.decode())
                receipt=json.loads(healthy.stdout);self.assertEqual('PASS',receipt['status'])
                self.assertEqual(len(original),receipt['archiveBytes'])
                self.assertEqual(hashlib.sha256(original).hexdigest(),receipt['archiveSha256'])
                process=case.check(archive,env=case.post_validation_drift_wrapper(archive,mode))
                self.assert_rejected(process)
                self.assertIn(b'Source archive verification failed:',process.stderr)
                self.assertEqual('2',(case.root/'status-count').read_text())
                events=[json.loads(line) for line in (case.root/'status-events.jsonl').read_text().splitlines()]
                self.assertEqual([1,2],[event['statusCount'] for event in events])
                for index,event in enumerate(events,1):
                    self.assertEqual(0,event['exitCode']);self.assertTrue(event['clean'])
                    self.assertEqual(REAL_GIT,event['actualArgv'][0])
                    self.assertIn('status',event['actualArgv'])
                    self.assertEqual(b'',(case.root/f'status-{index:03d}.stdout').read_bytes())
                mutation=json.loads((case.root/'mutation.json').read_text())
                self.assertEqual('second fixed_repository status returned clean',mutation['trigger'])
                self.assertEqual(2,mutation['statusCount']);self.assertEqual(0,mutation['actualGitExitCode'])
                self.assertEqual(47,mutation['changedBytes']);self.assertEqual(payload,archive.read_bytes())
                self.assertEqual(receipt['archiveSha256'],mutation['beforeSha256'])
                self.assertEqual(hashlib.sha256(payload).hexdigest(),mutation['afterSha256'])
                self.assertNotEqual(mutation['beforeSha256'],mutation['afterSha256'])
                before=mutation['beforeIdentity'];after_fd=mutation['afterFdIdentity'];after_path=mutation['afterPathIdentity']
                self.assertEqual((before['dev'],before['ino']),(after_fd['dev'],after_fd['ino']))
                if mode=='write':
                    self.assertEqual((before['dev'],before['ino']),(after_path['dev'],after_path['ino']))
                    self.assertEqual(47,after_fd['size']);self.assertFalse(archive.is_symlink())
                else:
                    self.assertNotEqual((before['dev'],before['ino']),(after_path['dev'],after_path['ino']))
                    self.assertEqual(len(original),after_fd['size'])
                    self.assertEqual(mode=='symlink',mutation['pathIsSymlink'])
                    self.assertEqual(mode=='symlink',archive.is_symlink())

    def test_packager_checksum_failure_or_invalid_result_cannot_publish(self):
        for mode in ['healthy','exit44','missing','non-hex','multiple-results','wrong-64hex']:
            with self.subTest(mode=mode):
                case=self.case('packager-checksum-'+mode);case.packaging_fixture()
                process,path=case.pack(case.checksum_wrapper(mode));sidecar=Path(str(path)+'.sha256')
                self.assertEqual('1',(case.root/'checksum-count').read_text())
                events=[json.loads(line) for line in (case.root/'checksum-events.jsonl').read_text().splitlines()]
                self.assertEqual(1,len(events));event=events[0]
                self.assertEqual(1,event['count']);self.assertEqual(mode,event['mode'])
                self.assertEqual(['-a','256'],event['argv'][1:3])
                self.assertEqual(4,len(event['argv']))
                self.assertEqual(44 if mode=='exit44' else 0,event['exitCode'])
                self.assertIn(b'Release source verified:',process.stdout)
                if mode=='healthy':
                    self.assertEqual(0,process.returncode,process.stderr.decode())
                    self.assertEqual(0,event['delegatedExitCode']);self.assertEqual(REAL_SHASUM,event['delegatedArgv'][0])
                    self.assertTrue(path.is_file());self.assertTrue(sidecar.is_file())
                    digest=hashlib.sha256(path.read_bytes()).hexdigest()
                    self.assertEqual(digest,event['inputSha256'])
                    self.assertEqual(path.stat().st_size,event['inputBytes'])
                    self.assertEqual(f'{digest}  {path.name}\n',sidecar.read_text())
                    self.assertIn(b'Verified source archive:',process.stdout)
                    checked=case.check(path);self.assertEqual(0,checked.returncode,checked.stderr.decode())
                    receipt=json.loads(checked.stdout);self.assertEqual('PASS',receipt['status'])
                    self.assertEqual(digest,receipt['archiveSha256']);self.assertEqual(path.stat().st_size,receipt['archiveBytes'])
                else:
                    self.assertNotEqual(0,process.returncode,process.stdout.decode())
                    self.assertRegex(process.stderr.decode(),r'(?i)(checksum|shasum)')
                    self.assertNotIn(b'Verified source archive:',process.stdout)
                    self.assertFalse(path.exists());self.assertFalse(sidecar.exists())
                    emitted=(case.root/'checksum-001.stdout').read_bytes()
                    if mode=='exit44':
                        self.assertIn(b'44',process.stderr)
                    elif mode=='missing':
                        self.assertEqual(b'',emitted)
                    elif mode=='non-hex':
                        self.assertEqual('g'*64,emitted.decode().split()[0])
                    elif mode=='multiple-results':
                        self.assertEqual(2,len(emitted.splitlines()))
                    elif mode=='wrong-64hex':
                        reported=emitted.decode().split()[0]
                        self.assertRegex(reported,r'^[0-9a-f]{64}$')
                        self.assertNotEqual(event['inputSha256'],reported)



    def test_packager_preserves_outputs_claimed_after_initial_validation(self):
        for kind in ['archive', 'checksum', 'directory', 'symlink']:
            with self.subTest(kind=kind):
                case = self.case('late-output-' + kind)
                case.packaging_fixture()
                process, archive = case.pack(case.late_output_wrapper(kind))
                checksum = Path(str(archive) + '.sha256')
                occupied = checksum if kind == 'checksum' else archive
                counterpart = archive if kind == 'checksum' else checksum
                self.assertNotEqual(0, process.returncode, process.stdout.decode())
                self.assertNotIn(b'Verified source archive:', process.stdout)
                self.assertFalse(os.path.lexists(counterpart))
                if kind == 'directory':
                    self.assertTrue(occupied.is_dir())
                    self.assertEqual([], list(occupied.iterdir()))
                elif kind == 'symlink':
                    self.assertTrue(occupied.is_symlink())
                    self.assertEqual(occupied.parent / 'other-owner-missing-target', occupied.readlink())
                    self.assertFalse(occupied.exists())
                else:
                    self.assertEqual(b'OTHER OWNER OUTPUT\n', occupied.read_bytes())

    def test_packager_rejects_existing_dangling_output_links_before_building(self):
        for kind in ['archive', 'checksum']:
            with self.subTest(kind=kind):
                case = self.case('existing-output-link-' + kind)
                case.packaging_fixture()
                archive = case.root / 'packaged.tar.gz'
                checksum = Path(str(archive) + '.sha256')
                occupied = checksum if kind == 'checksum' else archive
                counterpart = archive if kind == 'checksum' else checksum
                missing = case.root / 'original-missing-target'
                occupied.symlink_to(missing)
                process, _ = case.pack()
                self.assertNotEqual(0, process.returncode, process.stdout.decode())
                self.assertNotIn(b'Release source verified:', process.stdout)
                self.assertTrue(occupied.is_symlink())
                self.assertEqual(missing, occupied.readlink())
                self.assertFalse(missing.exists())
                self.assertFalse(os.path.lexists(counterpart))


    def test_packager_preserves_a_second_output_claimed_at_atomic_publication(self):
        case = self.case('second-output-atomic-conflict')
        case.packaging_fixture()
        archive = case.root / 'packaged.tar.gz'
        checksum = Path(str(archive) + '.sha256')
        directory = case.root / 'atomic-link-wrapper'
        directory.mkdir()
        wrapper = directory / 'python3'
        wrapper.write_text(f'''#!{Path(sys.executable).resolve()}
import os, pathlib, re, sys
if len(sys.argv) == 5 and sys.argv[1] == '-' and re.fullmatch('[0-9a-f]{{64}}', sys.argv[-1]):
    program = sys.stdin.read()
    original_link = os.link
    checksum = pathlib.Path({str(checksum)!r})
    def claim_before_link(source, destination, **options):
        if pathlib.Path(destination) == checksum:
            checksum.write_bytes(b'OTHER OWNER CHECKSUM\\n')
        return original_link(source, destination, **options)
    os.link = claim_before_link
    sys.argv = sys.argv[1:]
    exec(compile(program, '<source-publication>', 'exec'))
else:
    os.execv({str(Path(sys.executable).resolve())!r}, [{str(Path(sys.executable).resolve())!r}, *sys.argv[1:]])
''')
        wrapper.chmod(0o755)
        process, _ = case.pack({'PATH': str(directory) + os.pathsep + case.env['PATH']})
        self.assertNotEqual(0, process.returncode, process.stdout.decode())
        self.assertNotIn(b'Verified source archive:', process.stdout)
        self.assertIn(b'Partial publication retained', process.stderr)
        self.assertEqual(b'OTHER OWNER CHECKSUM\n', checksum.read_bytes())
        checked = case.check(archive)
        self.assertEqual(0, checked.returncode, checked.stderr.decode())
        self.assertFalse(list(case.root.glob('.longo-source-publish-*')))

if __name__=='__main__':unittest.main()
