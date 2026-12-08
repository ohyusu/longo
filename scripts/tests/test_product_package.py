"""Offline artifact/launcher tests. Synthetic JARs never establish runtime qualification."""
import contextlib
import hashlib
import importlib.util
import io
import json
import os
from pathlib import Path
import signal
import subprocess
import sys
import tarfile
import tempfile
import time
from types import SimpleNamespace
import unittest
from unittest.mock import patch
import zipfile

ROOT = Path(__file__).resolve().parents[2]
spec = importlib.util.spec_from_file_location('package_managed', ROOT / 'scripts/package_managed.py')
package = importlib.util.module_from_spec(spec)
spec.loader.exec_module(package)


class ProductPackageTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory(prefix='longo-product-package-test-')
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name).resolve()
        self.repo = self.root / 'repository'; self.repo.mkdir()
        self.first = self.jar('example', 'z-runtime', '1',
                              package.PRODUCT_CLASSES + package.PRODUCT_RESOURCES + package.POSTGRES_RESOURCES)
        self.second = self.jar('example', 'a-runtime', '1', ['example/Second.class'])
        self.cp = self.root / 'classpath.json'; self.cp.write_text(json.dumps([str(self.first), str(self.second)]))
        self.sdk = self.root / 'sdk.tgz'
        metadata = {'name': '@ohyusu/longo-app-client', 'version': '0.0.0', 'exports': {
            '.': {'types': './dist/index.d.ts', 'import': './dist/index.js', 'default': './dist/index.js'}}}
        with tarfile.open(self.sdk, 'w:gz') as archive:
            for name, data in [('package/package.json', json.dumps(metadata).encode()),
                               ('package/dist/index.js', b'export {};'), ('package/dist/index.d.ts', b'export {};')]:
                info = tarfile.TarInfo(name); info.size = len(data); archive.addfile(info, io.BytesIO(data))
        self.output = self.root / 'installed'
        self.args = SimpleNamespace(output=self.output, maven_arguments=[], maven_repository=self.repo,
                                    product_classpath=self.cp, sdk_package=self.sdk,
                                    sdk_sha256=hashlib.sha256(self.sdk.read_bytes()).hexdigest())

    def jar(self, group, name, version, entries):
        path = self.repo / group.replace('.', '/') / name / version / (name + '-' + version + '.jar')
        path.parent.mkdir(parents=True, exist_ok=True)
        with zipfile.ZipFile(path, 'w') as archive:
            for entry in entries: archive.writestr(entry, b'' if entry.endswith('/') else b'inert fixture')
        return path

    def assemble(self):
        with contextlib.redirect_stdout(io.StringIO()):
            package.package_product(self.args, ROOT)

    def launch(self, *args, **kwargs):
        return subprocess.run([str(self.output / 'bin/longo'), *args], capture_output=True, text=True, **kwargs)

    def test_managed_example_uses_declared_reactor_version(self):
        module = self.root / 'examples/longo-example-managed'
        module.mkdir(parents=True)
        prefix = '<project xmlns="http://maven.apache.org/POM/4.0.0">'
        for version in ('0.1.0-SNAPSHOT', '0.1.0-alpha.1', '2.0.0'):
            (self.root / 'pom.xml').write_text(prefix + '<version>' + version + '</version></project>')
            (module / 'pom.xml').write_text(prefix + '<parent><version>' + version
                                           + '</version></parent><artifactId>longo-example-managed</artifactId></project>')
            self.assertEqual(module / 'target' / ('longo-example-managed-' + version + '.jar'),
                             package.managed_example_jar(self.root))
        (module / 'pom.xml').write_text(prefix + '<parent><version>wrong</version></parent>'
                                        '<artifactId>longo-example-managed</artifactId></project>')
        with self.assertRaisesRegex(ValueError, 'root reactor version'):
            package.managed_example_jar(self.root)

    def test_preview_publication_preserves_a_concurrent_empty_directory(self):
        real_run = subprocess.run
        real_is_symlink = Path.is_symlink
        for raced in (False, True):
            with self.subTest(raced=raced):
                output = self.root / ('raced' if raced else 'new')
                inspection_finished = False
                claimed = None

                def run(argv, **kwargs):
                    nonlocal inspection_finished
                    if argv[0] == 'fixture-maven':
                        option = next(value for value in argv if value.startswith('-Dmanaged.runtime.directory='))
                        (Path(option.split('=', 1)[1]) / 'lib').mkdir(parents=True)
                    elif '-cp' in argv:
                        inspection_finished = True
                    else:
                        return real_run(argv, **kwargs)
                    return subprocess.CompletedProcess(argv, 0)

                def is_symlink(path):
                    nonlocal claimed
                    result = real_is_symlink(path)
                    if raced and path == output and inspection_finished and claimed is None:
                        # The initial and final existence checks have both seen an absent destination.
                        output.mkdir()
                        claimed = output.stat()
                    return result

                argv = ['package_managed.py', '--output', str(output), '--maven', 'fixture-maven']
                with patch.object(sys, 'argv', argv), patch.object(package, 'managed_example_jar', return_value=self.first), \
                        patch.object(subprocess, 'run', side_effect=run), patch.object(Path, 'is_symlink', is_symlink), \
                        contextlib.redirect_stdout(io.StringIO()):
                    if raced:
                        with self.assertRaises((FileExistsError, subprocess.CalledProcessError)):
                            package.main()
                        self.assertIsNotNone(claimed)
                        self.assertTrue(os.path.samestat(claimed, output.stat()))
                        self.assertEqual([], list(output.iterdir()))
                    else:
                        package.main()
                        self.assertTrue((output / 'package.sha256.json').is_file())
                        manifest = json.loads((output / 'package.sha256.json').read_text())
                        for name in ('README.md', 'README.zh.md'):
                            self.assertEqual((ROOT / 'examples/longo-example-managed' / name).read_bytes(),
                                             (output / name).read_bytes())
                            self.assertEqual(hashlib.sha256((output / name).read_bytes()).hexdigest(), manifest[name])
                        self.assertEqual(self.first.read_bytes(), (output / 'lib' / (
                            'io.github.ohyusu.longo.' + self.first.name)).read_bytes())

    def test_preview_rejects_unusable_output_names_before_building(self):
        for name in ('runtime:preview', 'runtime\npreview'):
            with self.subTest(name=name):
                output = self.root / name
                errors = io.StringIO()
                argv = ['package_managed.py', '--output', str(output)]
                with patch.object(sys, 'argv', argv), \
                        patch.object(subprocess, 'run', side_effect=AssertionError('unexpected build')) as build, \
                        contextlib.redirect_stderr(errors), self.assertRaises(SystemExit) as stopped:
                    package.main()
                self.assertEqual(2, stopped.exception.code)
                self.assertIn('Unsupported classpath directory', errors.getvalue())
                build.assert_not_called()
                self.assertFalse(output.exists())

    def test_preview_launcher_usage_names_the_installed_command(self):
        launcher = ROOT / 'examples/longo-example-managed/bin/longo'
        result = subprocess.run(['/bin/sh', str(launcher)], capture_output=True, text=True)
        self.assertEqual(2, result.returncode)
        self.assertEqual('', result.stdout)
        self.assertTrue(result.stderr.startswith('Usage: longo prepare '), result.stderr)

    def test_sdk_requires_a_root_export_and_regular_export_files(self):
        entry = {'types': './dist/index.d.ts', 'import': './dist/index.js', 'default': './dist/index.js'}
        for exports, directory in (({}, False), ({'./client': entry}, False), ({'.': entry}, True)):
            with self.subTest(exports=exports, directory=directory):
                metadata = {'name': '@ohyusu/longo-app-client', 'exports': exports}
                with tarfile.open(self.sdk, 'w:gz') as archive:
                    for name, data in [('package/package.json', json.dumps(metadata).encode()),
                                       ('package/dist/index.js', b'export {};'),
                                       ('package/dist/index.d.ts', b'export {};')]:
                        member = tarfile.TarInfo(name)
                        if directory and name.endswith('.d.ts'):
                            member.type = tarfile.DIRTYPE
                            archive.addfile(member)
                        else:
                            member.size = len(data)
                            archive.addfile(member, io.BytesIO(data))
                self.args.sdk_sha256 = hashlib.sha256(self.sdk.read_bytes()).hexdigest()
                with self.assertRaises(ValueError):
                    package.product_inputs(self.args)
                self.assertFalse(self.output.exists())

    def test_order_and_all_payload_integrity(self):
        self.assemble()
        self.assertEqual(['lib/z-runtime-1.jar', 'lib/a-runtime-1.jar'], (self.output / 'classpath.list').read_text().splitlines())
        self.assertEqual(0, self.launch('verify').returncode)
        for name in ('README.md', 'README.zh.md'):
            self.assertEqual((ROOT / 'packaging/managed' / name).read_bytes(), (self.output / name).read_bytes())
        for relative in ['classpath.list', 'sdk/sdk.tgz', 'bin/longo', 'distribution.json',
                         'package.sha256.json', 'README.md', 'README.zh.md']:
            path = self.output / relative; original = path.read_bytes(); path.write_bytes(original + b'\n')
            result = subprocess.run(['/bin/sh', str(self.output / 'bin/longo'), 'verify'], capture_output=True)
            self.assertNotEqual(0, result.returncode, relative)
            path.write_bytes(original)
        (self.output / 'lib/foreign.jar').write_bytes(b'foreign')
        self.assertNotEqual(0, self.launch('verify').returncode)

    def test_collision_and_external_repository_are_rejected_before_output(self):
        duplicate = self.jar('other', 'z-runtime', '1', ['example/Other.class'])
        self.cp.write_text(json.dumps([str(self.first), str(duplicate)]))
        with self.assertRaisesRegex(ValueError, 'colliding'):
            self.assemble()
        self.assertFalse(self.output.exists())
        self.cp.write_text(json.dumps([str(self.first), str(ROOT / 'LICENSE')]))
        with self.assertRaisesRegex(ValueError, 'one explicitly selected'):
            self.assemble()
        self.assertFalse(self.output.exists())

    def test_longo_namespace_rejects_mixed_runtime_versions(self):
        api = self.jar('io.github.ohyusu.longo', 'longo-api', '1', ['example/Api.class'])
        core = self.jar('io.github.ohyusu.longo', 'longo-core', '2', ['example/Core.class'])
        self.cp.write_text(json.dumps([str(self.first), str(api), str(core)]))
        with self.assertRaisesRegex(ValueError, 'Mixed first-party runtime versions'):
            self.assemble()
        self.assertFalse(self.output.exists())

    def test_longo_and_compileflow_versions_are_independent(self):
        api = self.jar('io.github.ohyusu.longo', 'longo-api', '1', ['example/Api.class'])
        upstream = self.jar('com.alibaba.compileflow', 'compileflow-api', '2.0', ['example/Upstream.class'])
        self.cp.write_text(json.dumps([str(self.first), str(api), str(upstream)]))
        _, _, _, versions = package.product_inputs(self.args)
        self.assertEqual({'Longo': '1', 'CF': '2.0'}, versions)

    def test_test_classes_cannot_hide_under_either_runtime_namespace(self):
        for prefix in ('io/github/ohyusu/longo/', 'com/alibaba/compileflow/'):
            with self.subTest(prefix=prefix):
                hidden = self.jar('example', 'runtime-extra', '1', [prefix + 'testkit/Fixture.class'])
                self.cp.write_text(json.dumps([str(self.first), str(hidden)]))
                with self.assertRaisesRegex(ValueError, 'Test assembly'):
                    self.assemble()
                self.assertFalse(self.output.exists())

    def test_test_artifacts_and_manifest_classpath_cannot_extend_runtime(self):
        forbidden = self.jar('io.github.ohyusu.longo', 'longo-durable-conformance', '1', ['fixture.class'])
        self.cp.write_text(json.dumps([str(self.first), str(forbidden)]))
        with self.assertRaisesRegex(ValueError, 'main runtime'): self.assemble()
        self.assertFalse(self.output.exists())
        self.cp.write_text(json.dumps([str(self.first), str(self.second)]))
        with zipfile.ZipFile(self.second, 'a') as archive:
            archive.writestr('META-INF/MANIFEST.MF', 'Manifest-Version: 1.0\r\nClass-Path: external\r\n .jar\r\n\r\n')
        with self.assertRaisesRegex(ValueError, 'Class-Path'): self.assemble()
        self.assertFalse(self.output.exists())

    def test_existing_output_and_atomic_claim_competitor_are_preserved(self):
        self.output.mkdir(); sentinel = self.output / 'sentinel'; sentinel.write_text('foreign')
        with self.assertRaisesRegex(ValueError, 'new directory'): self.assemble()
        self.assertEqual('foreign', sentinel.read_text())
        sentinel.unlink(); self.output.rmdir()
        original = package.product_inputs
        def compete(args):
            result = original(args)
            self.output.mkdir(); sentinel.write_text('competitor')
            return result
        with patch.object(package, 'product_inputs', side_effect=compete):
            with self.assertRaises(FileExistsError): self.assemble()
        self.assertEqual('competitor', sentinel.read_text())

    def test_web_entry_requires_bundled_assets_in_the_same_artifact(self):
        self.jar('example', 'z-runtime', '1', package.PRODUCT_CLASSES)
        self.jar('example', 'a-runtime', '1', package.PRODUCT_RESOURCES)
        with self.assertRaisesRegex(ValueError, 'bundled browser resources'): self.assemble()
        self.assertFalse(self.output.exists())

    def test_web_entry_rejects_assets_without_classpath_directory(self):
        self.jar('example', 'z-runtime', '1', package.PRODUCT_CLASSES + ('web/index.html',))
        with self.assertRaisesRegex(ValueError, 'bundled browser resources'):
            self.assemble()
        self.assertFalse(self.output.exists())

    def test_postgres_sql_without_discoverable_directory_is_rejected_before_output(self):
        # This shape caused actual Flyway adminInstall to skip CF migrations even though
        # the SQL payload was present and unchanged inside an otherwise valid package.
        sql = ('db/compileflow-durable/postgres/migration/V1__durable_kernel.sql',)
        self.jar('example', 'z-runtime', '1', package.PRODUCT_CLASSES + package.PRODUCT_RESOURCES + sql)
        with self.assertRaisesRegex(ValueError, 'discoverable migration directory and SQL'):
            self.assemble()
        self.assertFalse(self.output.exists())

    def test_postgres_migrations_cannot_be_supplied_by_another_runtime_artifact(self):
        self.jar('example', 'z-runtime', '1', package.PRODUCT_CLASSES + package.PRODUCT_RESOURCES)
        self.jar('example', 'a-runtime', '1', package.POSTGRES_RESOURCES)
        with self.assertRaisesRegex(ValueError, 'discoverable migration directory and SQL'):
            self.assemble()
        self.assertFalse(self.output.exists())

    def test_changed_input_during_copy_is_rejected_and_owned_output_cleaned(self):
        original = package.shutil.copyfile
        def mutate(source, target):
            result = original(source, target)
            if source == self.first: self.first.write_bytes(self.first.read_bytes() + b'changed')
            return result
        with patch.object(package.shutil, 'copyfile', side_effect=mutate):
            with self.assertRaisesRegex(ValueError, 'changed during'): self.assemble()
        self.assertFalse(self.output.exists())

    def test_launcher_binds_fixed_entries_environment_and_exec_signals(self):
        self.assemble()
        home = self.root / 'worker home'; home.mkdir()
        config = self.root / 'external config.json'; config.write_text('{}')
        observed = self.root / 'observed.json'
        java = self.root / 'fake-java'
        java.write_text('#!' + sys.executable + '\n' +
            'import json,os,sys,time\n'
            'if sys.argv[1:]==["-version"]:\n print(\'openjdk version "25.0.2"\',file=sys.stderr);sys.exit(0)\n'
            'json.dump({"argv":sys.argv[1:],"pid":os.getpid(),"config":os.environ.get("LONGO_MANAGED_CONFIGURATION_FILE")},open(os.environ["OBSERVED"],"w"))\n'
            'if os.environ.get("WAIT"): time.sleep(30)\n'
            'sys.exit(7)\n')
        java.chmod(0o755)
        env = dict(os.environ, JAVA_EXECUTABLE=str(java), JAVA_HOME='/deliberately/not-selected',
                   LONGO_WORKER_HOME=str(home), OBSERVED=str(observed))
        result = self.launch('serve', str(config), env=env)
        self.assertEqual(7, result.returncode); self.assertEqual('', result.stdout)
        value = json.loads(observed.read_text()); argv = value['argv']
        self.assertEqual('-Duser.home=' + str(home), argv[0])
        self.assertEqual([str(self.output / 'lib/z-runtime-1.jar'), str(self.output / 'lib/a-runtime-1.jar')], argv[2].split(os.pathsep))
        self.assertEqual(['io.github.ohyusu.longo.service.ManagedServiceMain',
                          'io.github.ohyusu.longo.producthost.session.ManagedWorkspaceServiceBootstrap', str(config)], argv[3:])
        result = self.launch('web', str(config), env=env)
        self.assertEqual(7, result.returncode)
        value = json.loads(observed.read_text())
        self.assertEqual(str(config), value['config'])
        self.assertIn('-Dlongo.appserver.host=io.github.ohyusu.longo.producthost.session.ManagedSessionProductHost', value['argv'])
        self.assertEqual(['io.github.ohyusu.longo.web.LongoWebMain', '--no-open', '--startup-frame=json'], value['argv'][-3:])
        observed.unlink(); env['WAIT'] = '1'
        proc = subprocess.Popen([str(self.output / 'bin/longo'), 'app-server', str(config)], env=env,
                                stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        try:
            deadline = time.monotonic() + 10
            while not observed.exists() and time.monotonic() < deadline: time.sleep(.02)
            value = json.loads(observed.read_text())
            self.assertEqual(proc.pid, value['pid']); self.assertEqual(str(config), value['config'])
            self.assertIn('-Dlongo.appserver.host=io.github.ohyusu.longo.producthost.session.ManagedSessionProductHost', value['argv'])
            proc.send_signal(signal.SIGTERM)
            stdout, _ = proc.communicate(timeout=5)
            self.assertEqual(-signal.SIGTERM, proc.returncode); self.assertEqual(b'', stdout)
        finally:
            if proc.poll() is None: proc.kill(); proc.communicate()


if __name__ == '__main__': unittest.main()
