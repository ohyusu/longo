"""Small-file checks only; these are not PostgreSQL, runtime or service qualifications."""
import copy
import hashlib
import json
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch
sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from verify_managed_orders_package import save_service_checkpoint
from orders_prepared_stage import save_stage_sources, borrow_prepared_content, load_prepared_stage, require_unstarted_facts


def data(value): return json.dumps(value, sort_keys=True, separators=(',', ':')).encode()
def digest(value): return hashlib.sha256(value).hexdigest()
def write(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(data(value))


class PreparedStageTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name).resolve()
        self.prior = self.root / 'prior'; self.runtime = self.root / 'runtime'
        self.work = self.prior / 'consumer'; self.state = self.work / 'state'; self.bundle = self.work / 'release'
        self.spec = {'source': {'authorityId': 'orders-package-source', 'tenantId': 'orders-package-tenant', 'applicationId': 'orders-app'},
                     'target': {'authorityId': 'orders-package-target', 'tenantId': 'orders-package-tenant', 'applicationId': 'orders-app'},
                     'accountId': 'orders-account', 'operationNamespace': 'refund',
                     'model': {'endpointUri': 'http://127.0.0.1:45678/v1'}}
        spec_bytes = data(self.spec); spec_ref = digest(spec_bytes)
        write(self.work / 'orders-spec.json', self.spec)
        (self.bundle / 'content').mkdir(parents=True)
        (self.bundle / 'content' / spec_ref).write_bytes(spec_bytes)
        manifest = {'definition': {'content': {'digest': 'sha256:' + spec_ref}}}
        write(self.bundle / 'release.json', manifest)
        self.release = 'sha256:' + digest(data(manifest))
        write(self.prior / 'evidence/release-files.json', {'release.json': self.release[7:], 'content/' + spec_ref: spec_ref})
        self.runtime.mkdir(); (self.runtime / 'artifact.jar').write_bytes(b'actual-small-file')
        runtime_manifest = {'artifact.jar': digest(b'actual-small-file')}
        write(self.runtime / 'package.sha256.json', runtime_manifest)
        write(self.prior / 'evidence/runtime-files.json', runtime_manifest)
        write(self.prior / 'result.json', {'passed': False, 'cleanupConfirmed': True,
            'runtimeAndReleaseUnchanged': True, 'secretLeakInEvidence': False, 'qualification': 'INTEGRATION_TEST_ONLY',
            'productionQualification': 'NOT_GRANTED', 'runtimeManifestSha256': digest(data(runtime_manifest))})
        write(self.prior / 'evidence/provider-oracle.json', {'requests': [], 'errors': []})
        save_stage_sources(self.prior, Path(__file__).resolve().parents[2])
        content = self.state / 'content'; content.mkdir(parents=True)
        distribution = b'complete test bytes'; distribution_ref = 'sha256:' + digest(distribution)
        (content / distribution_ref[7:]).write_bytes(distribution)
        descriptor = {'distributionDigest': distribution_ref}; descriptor_ref = 'sha256:' + digest(data(descriptor))
        write(content / descriptor_ref[7:], descriptor)
        compatibility = {'releaseRef': self.release, 'runtimeDescriptorRef': descriptor_ref}
        compatibility_ref = 'sha256:' + digest(data(compatibility)); write(content / compatibility_ref[7:], compatibility)
        self.registry = {'schema': 'cfa.runtime-qualification-registry/1', 'revision': '1', 'records': [{
            'compatibilityRef': compatibility_ref, 'scope': 'INTEGRATION_TEST_ONLY', 'status': 'ACTIVE'}]}
        write(self.state / 'qualification-registry.json', self.registry)
        q = {'releaseRef': self.release, 'scope': 'INTEGRATION_TEST_ONLY', 'refundRequestId': 'orders-original-request',
             'registry': str(self.state / 'qualification-registry.json'), 'compatibilityRef': compatibility_ref,
             'runtimeDescriptorRef': descriptor_ref, 'runtimeDistributionRef': distribution_ref,
             'runtimeDistributionBytes': str(len(distribution))}
        write(self.work / 'fixture-result.json', q)
        source_db = {'url': 'jdbc:postgresql://127.0.0.1:64504/original_source', 'user': 'source'}
        target_db = {'url': 'jdbc:postgresql://127.0.0.1:64504/original_target', 'user': 'broker'}
        binding = {'database': 'original_target', 'roles': {'owner': 'owner', 'broker': 'broker', 'source': 'source', 'workload': 'workload'}}
        config = {'application': 'orders', 'mode': 'PREVIEW', 'executionScope': 'orders-package-execution',
                  'scope': self.spec['source'], 'defaultReleaseRef': self.release, 'source': source_db,
                  'releases': [{'bundle': str(self.bundle), 'compatibilityRef': compatibility_ref}],
                  'orders': {'target': target_db, 'targetDeployment': binding, 'qualificationRegistry': q['registry']}}
        write(self.work / 'serve.json', config)
        write(self.work / 'install.json', {'source': source_db, 'targetAdmin': {'url': target_db['url'], 'user': 'admin'}, 'targetDeployment': binding})
        self.env = {'LONGO_PACKAGE_TEST_URL': source_db['url'], 'LONGO_PACKAGE_TEST_USER': 'source',
                    'LONGO_PACKAGE_TARGET_TEST_URL': target_db['url'], 'LONGO_PACKAGE_TARGET_USER': 'broker',
                    'LONGO_PACKAGE_OWNER_ROLE': 'owner', 'LONGO_PACKAGE_WORKLOAD_USER': 'workload', 'LONGO_PACKAGE_ADMIN_USER': 'admin'}

    def load(self): return load_prepared_stage(self.prior, self.runtime, self.env)

    def test_valid_checkpoint_borrows_exact_bytes_without_mutating_original(self):
        stage = self.load(); before = {p: p.read_bytes() for p in self.state.rglob('*') if p.is_file()}
        links = borrow_prepared_content(stage, self.root / 'next-state')
        self.assertEqual(len(links), 3)
        self.assertEqual(before, {p: p.read_bytes() for p in before})
        for link in links: self.assertEqual(Path(link['path']).stat().st_ino, Path(link['original']).stat().st_ino)

    def test_service_space_refusal_preserves_the_original_preparation(self):
        path = self.work / 'serve.json'
        original = json.loads(path.read_bytes())
        path.unlink()
        with patch("verify_managed_orders_package.shutil.disk_usage") as usage:
            usage.return_value.free = 0
            with self.assertRaisesRegex(RuntimeError, "INSUFFICIENT_SPACE_FOR_SERVICE_RETENTION"):
                save_service_checkpoint(self.work, original, self.state, 1)
        self.assertEqual(self.load()["config"], original)
        self.assertFalse(list((self.prior / 'evidence').glob('service-*.log')))

    def test_current_registry_revocation_rejects_old_successful_preparation(self):
        self.registry['records'][0]['status'] = 'REVOKED'; write(self.state / 'qualification-registry.json', self.registry)
        with self.assertRaisesRegex(RuntimeError, 'CURRENT_TEST_QUALIFICATION_REQUIRED'): self.load()

    def test_live_scope_cannot_be_inherited_by_test_recovery(self):
        self.registry['records'][0]['scope'] = 'LIVE'; write(self.state / 'qualification-registry.json', self.registry)
        with self.assertRaisesRegex(RuntimeError, 'CURRENT_TEST_QUALIFICATION_REQUIRED'): self.load()

    def test_different_database_cannot_reuse_original_request(self):
        self.env['LONGO_PACKAGE_TARGET_TEST_URL'] += '_new'
        with self.assertRaisesRegex(RuntimeError, 'ORIGINAL_DATABASE_BINDING_REQUIRED'): self.load()

    def test_service_started_checkpoint_is_never_a_preparation_resume(self):
        (self.prior / 'evidence/service-1.log').write_text('')
        with self.assertRaisesRegex(RuntimeError, 'PREVIOUS_SERVICE_START_FORBIDDEN'): self.load()

    def test_previous_provider_call_is_rejected(self):
        write(self.prior / 'evidence/provider-oracle.json', {'requests': [{'step': 0}], 'errors': []})
        with self.assertRaisesRegex(RuntimeError, 'PREVIOUS_PROVIDER_DISPATCH_FORBIDDEN'): self.load()

    def test_corrupt_release_content_is_rejected(self):
        next((self.bundle / 'content').iterdir()).write_bytes(b'changed')
        with self.assertRaisesRegex(RuntimeError, 'PREPARED_CLOSURE_CHANGED'): self.load()

    def test_retained_object_symlink_is_rejected(self):
        target = self.root / 'replacement'; target.write_bytes(b'x')
        p = next((self.state / 'content').iterdir()); p.unlink(); p.symlink_to(target)
        with self.assertRaisesRegex(RuntimeError, 'REGULAR_STAGE_FILE_REQUIRED'): self.load()

    def facts(self):
        source = {k: 0 for k in ['sessions', 'commands', 'turns', 'admissions', 'interactions', 'nativeReceipts', 'nativeRuns', 'nativeOutbox', 'content', 'domains']}
        domain = self.spec['target']
        order = dict(domain, accountId='orders-account', orderId='original-order', currency='CNY', balance=500, version=7)
        request = {k: v for k, v in order.items() if k not in {'balance', 'version'}}
        request.update(namespace='refund', requestId='orders-original-request', issuer='orders-package-auth', subject='applicant', kind='HUMAN', amountMinor=100, expectedOrderVersion=7)
        grants = []
        for subject, kind, action, limit in [('executor','SERVICE','REFUND_DISCLOSE',None), ('executor','SERVICE','TARGET_EXECUTE',None),
                ('executor','SERVICE','TARGET_RECONCILE',None), ('executor','SERVICE','TARGET_REGISTER_APPROVAL',None),
                ('applicant','HUMAN','REFUND_REQUEST',1000), ('applicant','HUMAN','REFUND_DISCLOSE',None), ('approver','HUMAN','REFUND_APPROVE',1000)]:
            grants.append(dict(domain, issuer='orders-package-auth', subject=subject, kind=kind, action=action,
                               accountId='orders-account', currency='CNY', amountLimit=limit, enabled=True))
        return source, {'orders': [order], 'requests': [request], 'guards': [dict(domain, revision=0)],
                        'grants': grants, 'refunds': 0, 'receipts': 0, 'approvals': 0}

    def test_unchanged_target_request_and_current_permissions_pass(self):
        source, target = self.facts(); require_unstarted_facts(source, target, self.spec)

    def test_any_source_ciphertext_or_started_run_refuses_new_keys(self):
        source, target = self.facts()
        for field in ['content', 'nativeRuns', 'commands']:
            changed = dict(source); changed[field] = 1
            with self.assertRaisesRegex(RuntimeError, 'PREVIOUS_SOURCE_EXECUTION_FORBIDDEN'):
                require_unstarted_facts(changed, target, self.spec)

    def test_original_request_cannot_be_rekeyed_or_changed(self):
        source, target = self.facts()
        for field, value in [('requestId','new-operation'), ('amountMinor',101), ('expectedOrderVersion',8)]:
            changed = copy.deepcopy(target); changed['requests'][0][field] = value
            with self.assertRaisesRegex(RuntimeError, 'ORIGINAL_UNDISPATCHED_TARGET_REQUIRED'):
                require_unstarted_facts(source, changed, self.spec)

    def test_revoked_or_unbounded_null_approval_is_not_permission(self):
        source, target = self.facts()
        for change in [{'enabled': False}, {'amountLimit': None}, {'amountLimit': 99}]:
            changed = copy.deepcopy(target); changed['grants'][-1].update(change)
            with self.assertRaisesRegex(RuntimeError, 'CURRENT_TARGET_PERMISSION_REQUIRED'):
                require_unstarted_facts(source, changed, self.spec)

    def test_target_encrypted_fact_forbids_pre_service_resume(self):
        source, target = self.facts()
        for field in ['receipts', 'approvals', 'refunds']:
            changed = copy.deepcopy(target); changed[field] = 1
            with self.assertRaisesRegex(RuntimeError, 'ORIGINAL_UNDISPATCHED_TARGET_REQUIRED'):
                require_unstarted_facts(source, changed, self.spec)

if __name__ == '__main__': unittest.main()
