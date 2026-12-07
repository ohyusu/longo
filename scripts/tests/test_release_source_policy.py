"""Public source path admission, including ignored-but-tracked local files."""
import importlib.util
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

SCRIPTS = Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location('release_source_policy', SCRIPTS / 'release_source_policy.py')
policy = importlib.util.module_from_spec(spec)
spec.loader.exec_module(policy)


class ReleaseSourcePolicyTest(unittest.TestCase):
    def test_rejects_generated_private_and_credential_paths(self):
        paths = [
            'out/report.json', 'logs/session.log', 'node_modules/pkg/index.js',
            'module/target/classes/Main.class', 'client/dist/main.js', '.git/config',
            'product/clients/.app-client-cache/hash/dist/index.js',
            'product/clients/web/.app-client/package.json',
            'product/clients/desktop/.app-client-prepare.lock/owner',
            'product/clients/terminal/.app-client-stage-example/package.json',
            'docs/reference/EXAMPLE_REVIEW_2030_01_01.zh.md',
            'docs/architecture/EXAMPLE_EVOLUTION_2030_01_01.md',
            '.local-tool/run.json', 'nested/.tool-cache/state.json', 'x/test-results-2/results.json',
            'docs/research/review.md', 'docs/greenfield/evidence/raw.json',
            'docs/architecture/adr/0001-example.md',
            'docs/ADR/0001-example.md', 'module/docs/adrs/0002-example.md',
            'architecture-decision-records/0003.md', 'docs/architecture_decision_records/0004.md',
            'docs/ADR.md', 'docs/ADR-0005.zh.md', 'docs/architecture-decision-records.rst',
            'testing/review-probes/local.py', 'testing/bakeoff/terminal/src/benchmark.ts',
            'evals/code/evidence/2026-08-26-run.json',
            'evals/code/adapters/order-session/pom.xml',
            'evals/code/corpus/order-session-v1/fixtures/orders/example.json',
            'evals/code/native_sample_pair.py', 'evals/code/sample_upstream_runner.py',
            'scripts/example-research.sh', 'docs/EXAMPLE_MIGRATION_IMPLEMENTATION.md',
            'module/EXAMPLE_REVIEW_2030_01_01.md',
            'product/clients/desktop/release/linux/app',
            'product/clients/desktop/release-unsigned/app',
            '.env', '.env.production', 'x/.npmrc', '.pypirc', 'settings-security.xml',
            'release-signing.key', 'signer.p12', '.m2/settings.xml', '.ssh/id_ed25519',
            'x/__pycache__/code.pyc', 'x/._source', 'x/.DS_Store',
        ]
        for name in paths:
            with self.subTest(name=name):
                self.assertIsNotNone(policy.path_violation(name))

    def test_keeps_public_contracts_protocol_fixtures_and_examples(self):
        for name in [
            'LICENSE', 'NOTICE', 'pom.xml', '.github/workflows/ci.yml',
            'docs/reference/ADRIFT.md', 'module/src/main/java/Address.java',
            'docs/reference/RELEASE_CRITERIA.zh.md', 'scripts/release_artifacts.py',
            'testing/fixtures/compileflow.agent-session-entry-v5.json',
            'evals/code/corpus/smoke-v1/manifest.json', 'module/src/test/resources/material-v2/release.json',
            '.mvn/wrapper/maven-wrapper.properties', 'product/clients/web/.storybook/main.ts',
            '.env.example', 'example/.env.template', 'example/.env.sample',
        ]:
            with self.subTest(name=name):
                self.assertIsNone(policy.path_violation(name))

    def test_rejects_unsafe_names_without_shell_splitting(self):
        for name in ['', '/outside', '../outside', 'a/../outside', 'a//b', 'a/./b',
                     'a\\b', 'a\n.env', 'a\tfile']:
            with self.subTest(name=name):
                self.assertIsNotNone(policy.path_violation(name))
        self.assertIsNone(policy.path_violation('space name/Unicode-中文.txt'))

    def test_working_tree_preview_does_not_mask_ignored_tracked_files(self):
        with tempfile.TemporaryDirectory(prefix='longo-public-source-') as tmp:
            root = Path(tmp)
            env = {k: v for k, v in os.environ.items() if not k.startswith('GIT_')}
            env.update(GIT_CONFIG_NOSYSTEM='1', GIT_CONFIG_SYSTEM=os.devnull,
                       GIT_CONFIG_GLOBAL=os.devnull)
            def git(*args):
                subprocess.run(['git', '-C', tmp, '-c', 'core.hooksPath=' + os.devnull,
                                *args], env=env, check=True, capture_output=True)
            git('init', '--quiet', '--template=')
            (root / '.gitignore').write_text('out/\n.env*\n')
            (root / 'README.md').write_text('synthetic fixture\n')
            (root / '.env').write_text('SYNTHETIC=placeholder\n')
            (root / 'out').mkdir()
            (root / 'out/report.json').write_text('{}\n')
            git('add', '.gitignore', 'README.md')
            self.assertEqual('PASS', policy.inspect(root)['status'])
            self.assertEqual('PASS', policy.inspect(root, True)['status'])
            git('add', '-f', '.env', 'out/report.json')
            for working in [False, True]:
                result = policy.inspect(root, working)
                self.assertEqual({'.env', 'out/report.json'}, {r['path'] for r in result['violations']})
            (root / '.env').unlink()
            self.assertIn('.env', {r['path'] for r in policy.inspect(root)['violations']})
            self.assertNotIn('.env', {r['path'] for r in policy.inspect(root, True)['violations']})
            (root / 'new-public.txt').write_text('new untracked public source\n')
            self.assertEqual(policy.inspect(root)['files'], policy.inspect(root, True)['files'])


    def test_documentation_checks_the_selected_index_or_worktree_without_leaking_content(self):
        with tempfile.TemporaryDirectory(prefix='longo-document-policy-') as tmp:
            root = Path(tmp)
            env = {k: v for k, v in os.environ.items() if not k.startswith('GIT_')}
            env.update(GIT_CONFIG_NOSYSTEM='1', GIT_CONFIG_SYSTEM=os.devnull,
                       GIT_CONFIG_GLOBAL=os.devnull)
            def git(*args):
                subprocess.run(['git', '-C', tmp, '-c', 'core.hooksPath=' + os.devnull,
                                *args], env=env, check=True, capture_output=True)
            git('init', '--quiet', '--template=')
            private_path = '/Users/synthetic-developer/projects/private-checkout/'
            (root / 'README.md').write_text('Inspect '+private_path+'\n')
            (root / 'Fixture.java').write_text('// Synthetic path: '+private_path+'\n')
            git('add', 'README.md', 'Fixture.java')
            result = policy.inspect(root)
            self.assertEqual('FAIL', result['status'])
            self.assertEqual([{'path': 'README.md',
                               'reason': 'absolute local checkout path in documentation'}],
                             result['violations'])
            self.assertNotIn(private_path, str(result))
            (root / 'README.md').write_text('Inspect $HOME/projects/example.\n')
            self.assertEqual('FAIL', policy.inspect(root)['status'])
            self.assertEqual('PASS', policy.inspect(root, True)['status'])
            git('add', 'README.md')
            self.assertEqual('PASS', policy.inspect(root)['status'])
            (root / 'untracked.md').write_text('Inspect /home/synthetic/work/private/.\n')
            self.assertEqual('PASS', policy.inspect(root)['status'])
            self.assertEqual('FAIL', policy.inspect(root, True)['status'])


    def test_evaluation_corpus_rejects_local_paths_in_each_git_scope(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            def git(*args):
                subprocess.run(['git', '-C', tmp, *args], check=True, capture_output=True)
            git('init', '--quiet', '--template=')
            corpus = root / 'evals/code/corpus/sample'
            corpus.mkdir(parents=True)
            data = corpus / 'input.jsonl'
            relative = data.relative_to(root).as_posix()
            data.write_text('{"source":"fixtures/public.java"}\n')
            git('add', '--', relative)
            for local in ('/tmp/private-source', '/private/tmp/private-source',
                          '/var/folders/ab/private-source', '/home/user/research/source',
                          '/Users/example/research/source'):
                with self.subTest(local=local):
                    data.write_text('{"source":"' + local + '"}\n')
                    self.assertEqual('PASS', policy.inspect(root)['status'])
                    result = policy.inspect(root, True)
                    self.assertEqual([{'path': relative, 'reason': 'machine-local path in evaluation corpus'}],
                                     result['violations'])
                    self.assertNotIn(local, str(result))
            git('add', '--', relative)
            data.write_text('{"source":"fixtures/public.java"}\n')
            self.assertEqual('FAIL', policy.inspect(root)['status'])
            self.assertEqual('PASS', policy.inspect(root, True)['status'])

    def test_history_rejects_deleted_private_content_and_limits_scope_to_selected_commit(self):
        with tempfile.TemporaryDirectory(prefix='longo-history-policy-') as tmp:
            root = Path(tmp) / 'repo'
            root.mkdir()
            env = {k: v for k, v in os.environ.items() if not k.startswith('GIT_')}
            env.update(GIT_CONFIG_NOSYSTEM='1', GIT_CONFIG_SYSTEM=os.devnull,
                       GIT_CONFIG_GLOBAL=os.devnull,
                       GIT_AUTHOR_NAME='Fixture', GIT_AUTHOR_EMAIL='fixture@example.invalid',
                       GIT_COMMITTER_NAME='Fixture', GIT_COMMITTER_EMAIL='fixture@example.invalid')
            def git(*args, cwd=root):
                return subprocess.check_output(['git', '-C', str(cwd),
                                                '-c', 'core.hooksPath=' + os.devnull, *args],
                                               env=env, stderr=subprocess.PIPE).decode().strip()
            git('init', '--quiet', '--template=')
            (root / 'README.md').write_text('Public instructions\n')
            git('add', 'README.md')
            git('commit', '-qm', 'public root')
            clean = git('rev-parse', 'HEAD')
            (root / 'notes.md').write_text('Inspect /Users/synthetic/projects/private/\n')
            # Assemble synthetic credential shapes rather than storing literal credentials.
            markers = [
                'gh' + 'p_' + 'a' * 36,
                'github' + '_pat_' + 'b' * 80,
                'sk' + '-proj-' + 'c' * 50,
                'AK' + 'IA' + 'D' * 16,
                '-----BEGIN ' + 'PRIVATE KEY' + '-----',
            ]
            (root / 'src').mkdir()
            for index, marker in enumerate(markers):
                (root / 'src' / f'Fixture{index}.java').write_text('// ' + marker + '\n')
            (root / 'src' / 'Safe.java').write_text('// github_pat_placeholder and sk-proj-example\n')
            credential_paths = {f'src/Fixture{i}.java' for i in range(len(markers))}
            (root / 'docs/research').mkdir(parents=True)
            (root / 'docs/research/review.md').write_text('Internal review\n')
            git('add', '.')
            git('commit', '-qm', 'private material')
            result = policy.inspect(root)
            self.assertEqual(credential_paths,
                             {row['path'] for row in result['violations']
                              if row['reason'] == 'potential credential in text source'})
            for marker in markers:
                self.assertNotIn(marker, str(result))
            for path in credential_paths:
                (root / path).write_text('// redacted placeholder\n')
            self.assertEqual(credential_paths,
                             {row['path'] for row in policy.inspect(root)['violations']
                              if row['reason'] == 'potential credential in text source'})
            self.assertFalse(any(row['reason'] == 'potential credential in text source'
                                 for row in policy.inspect(root, True)['violations']))
            git('rm', '-q', '-f', 'notes.md', 'docs/research/review.md', *sorted(credential_paths))
            git('rm', '-q', 'src/Safe.java')
            git('commit', '-qm', 'remove private material')
            tip = git('rev-parse', 'HEAD')
            self.assertEqual('PASS', policy.inspect(root)['status'])
            self.assertEqual('PASS', policy.inspect_history(root, clean)['status'])
            result = policy.inspect_history(root, tip)
            self.assertEqual('FAIL', result['status'])
            self.assertEqual(3, result['commits'])
            self.assertEqual(2, result['trees'])
            self.assertEqual({'notes.md', 'docs/research/review.md'} | credential_paths,
                             {row['path'] for row in result['violations']})
            for marker in markers:
                self.assertNotIn(marker, str(result))
            self.assertNotIn('/Users/synthetic/', str(result))
            with self.assertRaises(ValueError):
                policy.inspect_history(root, 'HEAD')
            clone = Path(tmp) / 'shallow'
            git('clone', '--quiet', '--depth=1', root.as_uri(), str(clone))
            with self.assertRaisesRegex(ValueError, 'non-shallow'):
                policy.inspect_history(clone, tip)


if __name__ == '__main__':
    unittest.main()
