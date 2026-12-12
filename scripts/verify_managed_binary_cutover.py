#!/usr/bin/env python3
"""Frozen installed A/B PREVIEW deployment cutover; no Maven, OCI, qualification or artifact bridge.
Only this new owned PostgreSQL cluster may be started/stopped. Original binary paths stay unchanged.
"""
import argparse, base64, hashlib, json, os, re, secrets, shutil, socket, subprocess, sys, time, zipfile
from datetime import datetime, timezone
from pathlib import Path
import verify_managed_application as app
import verify_managed_package as support
ROOT = Path(__file__).resolve().parent
CONSUMER_SOURCES = ROOT / 'managed-binary-consumer-src'
PAUSE_CLIENT = ROOT.parent / 'examples/managed-application-standalone/src/main/java/example/research/ManagedPauseClient.java'
BOUND_SOURCES = (Path(__file__).resolve(), Path(app.__file__).resolve(), Path(support.__file__).resolve(),
                 CONSUMER_SOURCES / 'BinaryCutoverClient.java', CONSUMER_SOURCES / 'ReleaseClosureProbe.java', PAUSE_CLIENT)
sha = lambda p: hashlib.sha256(Path(p).read_bytes()).hexdigest()

def write(p, v):
    p.write_text(json.dumps(v, indent=2, sort_keys=True) + '\n')

def require(v, c):
    if not v:
        raise RuntimeError(c)

def now():
    return datetime.now(timezone.utc).isoformat()

def frozen(root, manifest):
    facts = json.loads(manifest.read_text())
    # runtime-before.json is emitted from the ordered service classpath before the original run.
    ordered = [x for x in facts if x['path'].startswith('lib/')]
    names = (root / 'managed.classpath').read_text().splitlines()
    require(len(names) == 41 and len(set(names)) == 41
            and names == [x['path'] for x in ordered], 'EXACT_FROZEN_SERVICE41')
    paths = [(root / n).resolve(strict=True) for n in names]
    for fact, p in zip(ordered, paths):
        require(sha(p) == fact['sha256'] and p.stat().st_size == fact['bytes'], 'FROZEN_JAR_CHANGED:' + fact['path'])
    return paths

def resources(paths):
    out = {}
    for p in paths:
        if not any(owner in p.name for owner in ('compileflow', 'longo')):
            continue
        with zipfile.ZipFile(p) as z:
            for n in z.namelist():
                if n.endswith('.sql') or n == 'managed-read/read-profile.value.json':
                    out[p.name + '!/' + n] = hashlib.sha256(z.read(n)).hexdigest()
    return out

def snapshot(psql, env):
    sql = "SELECT json_build_object(\n 'domain',COALESCE((SELECT json_agg(json_build_object('scope',scope_id,'transactionDomain',transaction_domain_ref,'qualification',deployment_qualification_ref,'tenant',content_tenant)) FROM cfa_durable_application_domain),'[]'::json),\n 'runs',COALESCE((SELECT json_agg(json_build_object('runId',run_id,'processId',process_id,'processCode',process_code,'namespace',namespace,'processVersion',process_version,'requirement',execution_requirement_ref,'status',status,'control',control_state,'leaseOwner',lease_owner,'leaseUntil',lease_until,'termination',termination_kind) ORDER BY run_id) FROM cf_durable_run),'[]'::json),\n 'effects',COALESCE((SELECT json_agg(json_build_object('runId',run_id,'effectId',effect_id,'element',element_id,'dispatch',dispatch_attempts,'reconcile',reconcile_attempts,'status',status,'leaseOwner',lease_owner,'leaseUntil',lease_until) ORDER BY run_id,effect_id) FROM cf_durable_effect),'[]'::json),\n 'attempts',COALESCE((SELECT json_agg(json_build_object('runId',run_id,'effectId',effect_id,'token',attempt_token,'operation',operation,'issuedAt',issued_at,'startedAt',started_at) ORDER BY run_id,attempt_token) FROM cf_durable_effect_attempt),'[]'::json),\n 'sessionBindings',COALESCE((SELECT json_agg(json_build_object('sessionId',session_id,'profileRef',profile_ref,'bindingRef',session_binding_ref,'creationPolicyRef',creation_policy_ref) ORDER BY session_id) FROM cfa_durable_session_head),'[]'::json),\n 'commandIntents',COALESCE((SELECT json_agg(json_build_object('commandId',command_id,'schema',intent_schema,'digest',intent_digest,'bytes',encode(intent_bytes,'hex'),'profileRef',profile_ref) ORDER BY command_id) FROM cfa_durable_command),'[]'::json),\n 'holds',COALESCE((SELECT json_agg(json_build_object('runId',run_id,'scope',cause_scope,'id',cause_id,'origin',cause_origin_ref,'state',state,'addId',add_command_id,'releaseId',release_command_id) ORDER BY run_id,cause_scope,cause_id) FROM cf_durable_run_hold),'[]'::json));"
    return {'authority': app.database_snapshot(psql, env), 'native': support.db_query(psql, env, sql)}

def identity(s, run):
    a = s['authority']
    t = next((x for x in a['turns'] if x['runId'] == run))
    h = next((x for x in a['sessions'] if x['sessionId'] == t['sessionId']))
    return (h, {k: t[k] for k in ('runId', 'sessionId', 'turnId', 'releaseRef')})

def vector(s, run):
    return [{k: v for k, v in x.items() if k in ('runId', 'effectId', 'element', 'dispatch', 'reconcile')} for x in s['native']['effects'] if x['runId'] == run]

def rows(s, kind, run):
    return [x for x in s['native'][kind] if x['runId'] == run]

def commands(s):
    return {x['key']: x for x in s['authority']['commands']}

def mixed_worker_identity(paths, label):
    # These actual A/B class bytes were independently read with javap before this oracle was written.
    prefix = 'com/alibaba/compileflow/durable/runtime/'
    expected = {
        prefix + 'worker/DurableWorkerIdentity.class': '2d0cd922e35dc5da94aea1b00ea7d9c1d932cd5f0152db0fe4a525b31d54ed0b',
        prefix + 'DurableProcessEngineFactory.class': {
            'A': 'bc558d87d499e297350c7e05d76495f53c503a30c2f1f13f5a9eca85c4c88178',
            'B': '81e6c373a8b98ef29213d1de45185c77672f059031d0238d2c6cfbff28785ba8'}[label],
        prefix + 'DurableProcessEngineConfig$Worker.class': {
            'A': '003f343d7fc63f11372bec399d4842d2fb1e68c1aa53b8c24364abf7b0d6724b',
            'B': '63c58396678d4b0f65cf7180cbfb0e0d50e8857e0fad34e5907e75c2de462a98'}[label]}
    found = {}
    for path in paths:
        with zipfile.ZipFile(path) as archive:
            for name in set(archive.namelist()) & expected.keys():
                require(name not in found, 'AMBIGUOUS_WORKER_IDENTITY_CLASS')
                digest = hashlib.sha256(archive.read(name)).hexdigest()
                require(digest == expected[name], 'UNREVIEWED_WORKER_IDENTITY_ENCODING')
                found[name] = {'jar': str(path), 'classSha256': digest}
    require(set(found) == set(expected), 'WORKER_IDENTITY_CLASSES_REQUIRED')
    return found

def mixed_dispatches(psql, env, runs):
    import uuid
    ids = ','.join("'%s'::uuid" % str(uuid.UUID(run)) for run in runs)
    # One statement observes both begun Provider dispatches and their original authority/requirement joins.
    sql = """SELECT COALESCE(json_agg(json_build_object(
      'observedAt',statement_timestamp(),'runId',r.run_id,'namespace',r.namespace,'sessionId',h.session_id,'sessionScope',h.command_scope_ref,
      'turnId',s.turn_id,'releaseRef',h.release_ref,'turnReleaseRef',s.release_ref,
      'requirement',r.execution_requirement_ref,'sessionRequirement',h.execution_requirement_ref,
      'processId',r.process_id,'effectId',e.effect_id,'frontierId',e.frontier_id,'occurrenceSequence',e.occurrence_sequence,
      'status',e.status,'operation',e.running_operation,'owner',e.lease_owner,
      'leaseToken',e.lease_token,'leaseUntil',e.lease_until,'leaseValid',e.lease_until>statement_timestamp(),
      'attemptToken',a.attempt_token,'attemptOperation',a.operation,'issuedAt',a.issued_at,'startedAt',a.started_at,
      'dispatch',e.dispatch_attempts,'reconcile',e.reconcile_attempts,'review',e.review_required_at,'unknownSince',e.unknown_since,
      'unsettled',e.result_envelope IS NULL AND e.completed_at IS NULL AND a.result_envelope IS NULL
           AND a.recorded_at IS NULL AND a.not_executed_at IS NULL,
      'effectExceptHeartbeatSha256',encode(sha256(convert_to((to_jsonb(e)-'lease_until'-'updated_at')::text,'UTF8')),'hex'),
      'attemptRowSha256',encode(sha256(convert_to(row_to_json(a)::text,'UTF8')),'hex'),
      'activeHolds',(SELECT count(*) FROM cf_durable_run_hold c WHERE c.run_id=r.run_id AND c.state='ACTIVE'))
      ORDER BY r.run_id),'[]'::json)
      FROM cf_durable_run r JOIN cfa_durable_submission s ON s.run_id=r.run_id
      JOIN cfa_durable_session_head h ON h.scope_id=s.scope_id AND h.session_id=s.session_id
      JOIN cf_durable_effect e ON e.run_id=r.run_id
      JOIN cf_durable_effect_attempt a ON a.run_id=e.run_id AND a.effect_id=e.effect_id AND a.attempt_token=e.lease_token
      WHERE s.scope_id='research-application-proof' AND r.run_id IN (%s)
      AND e.element_id='provider' AND e.status='RUNNING' AND e.running_operation='DISPATCH'""" % ids
    return support.db_query(psql, env, sql)

def require_mixed_dispatch(value, snapshot_value, run, pid, release):
    session, turn = identity(snapshot_value, run)
    require(value['runId'] == run and value['namespace'] == 'default' and value['sessionId'] == session['sessionId']
            and value['sessionScope'] == session['scope'] and value['turnId'] == turn['turnId']
            and value['releaseRef'] == value['turnReleaseRef'] == session['releaseRef'] == release[7:]
            and value['requirement'] == value['sessionRequirement'] == session['requirementRef']
            and value['processId'] == rows(snapshot_value, 'runs', run)[0]['processId']
            and value['status'] == 'RUNNING' and value['operation'] == value['attemptOperation'] == 'DISPATCH'
            and value['leaseToken'] == value['attemptToken'] and value['leaseValid']
            and value['startedAt'] is not None and value['dispatch'] == 1 and value['reconcile'] == 0
            and value['review'] is None and value['unknownSince'] is None and value['unsettled'] and value['activeHolds'] == 0
            and re.fullmatch(r'durable-' + str(pid) + r'-[0-9a-f]{8}-[0-9a-f]{3}/effect', value['owner'] or ''),
            'ORIGINAL_PROVIDER_ATTEMPT_NOT_OWNED_BY_EXPECTED_BINARY')

def eligible_run(psql, env, run, expected_holds=0):
    # UUID validation before interpolation; every statement here is read-only.
    import uuid
    run = str(uuid.UUID(run))
    sql = """SELECT json_build_object(
      'runId',r.run_id,'requirement',r.execution_requirement_ref,'status',r.status,'control',r.control_state,
      'due',r.available_at<=clock_timestamp(),'availableAt',r.available_at,
      'unleased',r.lease_owner IS NULL AND r.lease_token IS NULL AND r.lease_until IS NULL,
      'notStopping',r.termination_requested_at IS NULL,'notPurging',r.purging_started_at IS NULL,
      'hasContinuation',r.continuation_envelope IS NOT NULL,'retryCode',r.retry_code,
      'activeHolds',(SELECT count(*) FROM cf_durable_run_hold h WHERE h.run_id=r.run_id AND h.state='ACTIVE'),
      'unfinishedEffects',(SELECT count(*) FROM cf_durable_effect e WHERE e.run_id=r.run_id AND e.status IN('PENDING','RUNNING','UNKNOWN')),
      'reviewEffects',(SELECT count(*) FROM cf_durable_effect e WHERE e.run_id=r.run_id AND e.review_required_at IS NOT NULL),
      'activeWaits',(SELECT count(*) FROM cf_durable_wait w WHERE w.run_id=r.run_id AND w.status='ACTIVE'),
      'runRowSha256',encode(sha256(convert_to(row_to_json(r)::text,'UTF8')),'hex'),
      'progressExceptHoldReleaseSha256',encode(sha256(convert_to((to_jsonb(r)-'hold_revision'-'updated_at')::text,'UTF8')),'hex'),
      'continuationSha256',encode(sha256(r.continuation_envelope),'hex'),
      'journalFacts',COALESCE((SELECT json_agg(json_build_object('sequence',j.sequence,'type',j.fact_type,
          'sha256',encode(sha256(j.fact_envelope),'hex')) ORDER BY j.sequence)
          FROM cf_durable_journal j WHERE j.run_id=r.run_id),'[]'::json),
      'journalSha256',(SELECT encode(sha256(convert_to(COALESCE(json_agg(j ORDER BY j.sequence)::text,'[]'),'UTF8')),'hex')
          FROM cf_durable_journal j WHERE j.run_id=r.run_id))
      FROM cf_durable_run r WHERE r.run_id='%s'::uuid""" % run
    result = support.db_query(psql, env, sql)
    require(result and result['runId'] == run and result['status'] == 'RUNNABLE'
            and result['control'] == 'ACTIVE' and result['due'] and result['unleased']
            and result['notStopping'] and result['notPurging'] and result['hasContinuation']
            and result['retryCode'] is None
            and result['activeHolds'] == expected_holds
            and all(result[k] == 0 for k in ('unfinishedEffects', 'reviewEffects', 'activeWaits')),
            'ORIGINAL_A_NOT_ACTUALLY_ELIGIBLE')
    return result

def original(before, after, run):
    require(identity(before, run) == identity(after, run), 'ORIGINAL_SESSION_RUN_BINDING_CHANGED')
    for k, v in commands(before).items():
        require(commands(after).get(k) == v, 'ORIGINAL_COMMAND_RECEIPT_CHANGED:' + k)
    require(before['native']['domain'] == after['native']['domain'], 'ORIGINAL_DOMAIN_OR_QUALIFICATION_CHANGED')
    for kind, key in [('sessionBindings', 'sessionId'), ('commandIntents', 'commandId')]:
        current = {x[key]: x for x in after['native'][kind]}
        for row in before['native'][kind]:
            require(current.get(row[key]) == row, 'ORIGINAL_IMMUTABLE_FACT_CHANGED:' + kind)
    for field in ('runId', 'processId', 'processCode', 'namespace', 'processVersion', 'requirement'):
        require(rows(before, 'runs', run)[0][field] == rows(after, 'runs', run)[0][field], 'ORIGINAL_NATIVE_BINDING_CHANGED:' + field)

def main():
    p = argparse.ArgumentParser(description=__doc__)
    for n in ('runtime-a', 'runtime-b', 'manifest-a', 'manifest-b', 'output', 'postgres-bin', 'java'):
        p.add_argument('--' + n, type=Path, required=True)
    p.add_argument('--port', type=int, required=True)
    p.add_argument('--mode', choices=('held', 'unheld-routing', 'mixed-overlap'), default='held',
                   help='held preserves the original cutover; unheld-routing uses native RELEASE; mixed-overlap verifies concurrent PREVIEW A/B dispatch')
    args = p.parse_args()
    out = args.output.resolve()
    require(not out.exists(), 'NEW_OUTPUT_REQUIRED')
    out.mkdir(parents=True)
    evidence = out / 'evidence'
    evidence.mkdir()
    private = out / 'private'
    private.mkdir(mode=448)
    work = out / 'work'
    work.mkdir()
    states = evidence / 'client-state'
    states.mkdir()
    env = app.clean_environment()
    services = []
    providers = []
    pg_owned = False
    passed = False
    stage = 'preflight'
    failure = None
    bound_sources = BOUND_SOURCES + ((CONSUMER_SOURCES / 'NativeHoldRelease.java',) if args.mode == 'unheld-routing' else ())
    base_sources = {str(x): sha(x) for x in bound_sources}
    write(evidence / 'sources-before.json', base_sources)
    A = frozen(args.runtime_a, args.manifest_a)
    B = frozen(args.runtime_b, args.manifest_b)
    all_paths = list(dict.fromkeys(A + B + [args.manifest_a, args.manifest_b,
                                             args.runtime_a / 'managed.classpath', args.runtime_b / 'managed.classpath']))
    before = {str(x): sha(x) for x in all_paths}
    write(evidence / 'runtime-before.json', before)
    require(resources(A) == resources(B), 'PROFILE_OR_DDL_DIFF')
    write(evidence / 'profile-ddl.json', {'equal': True, 'resources': resources(A), 'sqlCount': sum((x.endswith('.sql') for x in resources(A)))})
    deltas = []
    for a, b in zip(A, B):
        require(a.name == b.name, 'COORDINATE_ORDER_DIFF')
        if sha(a) == sha(b):
            continue
        with zipfile.ZipFile(a) as x, zipfile.ZipFile(b) as y:
            xc = {n: hashlib.sha256(x.read(n)).hexdigest() for n in x.namelist() if n.endswith('.class')}
            yc = {n: hashlib.sha256(y.read(n)).hexdigest() for n in y.namelist() if n.endswith('.class')}
        deltas.append({'jar': a.name, 'a': sha(a), 'b': sha(b), 'classDifferences': sum((xc.get(n) != yc.get(n) for n in xc.keys() | yc.keys()))})
    require(any((x['classDifferences'] > 0 and x['jar'].startswith('com.alibaba.compileflow.') for x in deltas)), 'REAL_PRODUCTION_BINARY_DIFFERENCE_REQUIRED')
    write(evidence / 'binary-differences.json', deltas)
    if args.mode == 'mixed-overlap':
        write(evidence / 'mixed-worker-identity-inputs.json', {
            'A': mixed_worker_identity(A, 'A'), 'B': mixed_worker_identity(B, 'B'),
            'scope': 'Exact frozen internal PID encoding; not a public worker naming contract'})
    public_prefixes = ('io.github.ohyusu.longo.longo-api-', 'io.github.ohyusu.longo.longo-protocol-', 'io.github.ohyusu.longo.longo-client-', 'tools.jackson.core.jackson-core-')
    deps = [x for x in B if x.name.startswith(public_prefixes)]
    require(len(deps) == 4 and all((any((a.name == b.name and sha(a) == sha(b) for a in A)) for b in deps)), 'IDENTICAL_PUBLIC_CLIENT4')

    def invoke(label, argv, runenv=env, success=True, timeout=120):
        write(evidence / (label + '.command.json'), {'argv': list(map(str, argv)), 'cwd': str(work), 'startedAt': now()})
        r = subprocess.run(list(map(str, argv)), cwd=work, env=runenv, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=timeout)
        (evidence / (label + '.log')).write_bytes(r.stdout)
        write(evidence / (label + '.exit.json'), {'exitCode': r.returncode, 'finishedAt': now()})
        require((r.returncode == 0) == success, 'COMMAND_EXIT:' + label)
        return r.stdout

    def snap(label):
        s = snapshot(str(args.postgres_bin / 'psql'), service_env)
        write(evidence / (label + '.json'), s)
        return s

    def launch(label, cp, config):
        nonlocal stage
        stage = label
        service = support.ServiceProcess(evidence / (label + '.log'))
        services.append(service)
        command = [str(args.java), '-Xmx256m', '-cp', os.pathsep.join(map(str, cp)), app.MAIN, 'serve', str(config)]
        write(evidence / (label + '.command.json'), {'argv': command, 'cwd': str(work)})
        service.start(command, work, service_env)
        write(evidence / (label + '.live.json'), {'pid': service.process.pid, 'uri': service.uri})
        return service

    def stop(label, service):
        service.stop()
        write(evidence / (label + '-stopped.json'), {'pid': service.process.pid, 'exitCode': service.process.returncode, 'groupAbsent': not service.group_exists(), 'readerAbsent': not service.reader.is_alive(), 'kind': 'GRACEFUL'})
    try:
        stage = 'consumer-compile'
        classes = work / 'classes'
        classes.mkdir()
        javac = args.java.resolve().with_name('javac')
        jar = args.java.resolve().with_name('jar')
        invoke('consumer-javac', [javac, '--release', '17', '-cp', os.pathsep.join(map(str, deps)), '-d', classes, CONSUMER_SOURCES / 'BinaryCutoverClient.java', PAUSE_CLIENT])
        consumer = work / 'cutover-consumer.jar'
        invoke('consumer-jar', [jar, '--create', '--file', consumer, '-C', classes, '.'])
        clientcp = os.pathsep.join(map(str, [*deps, consumer]))
        write(evidence / 'client-boundary.json', {'dependencies': [{'path': str(x), 'sha256': sha(x)} for x in deps], 'consumer': {'path': str(consumer), 'sha256': sha(consumer)}, 'jdbc': False, 'service': False, 'providerCredentials': False})
        model_token, user_token, admin_token = [secrets.token_urlsafe(32) for _ in range(3)]
        dbpass = secrets.token_urlsafe(32)
        for label, pause in [('A', True), ('B', args.mode == 'mixed-overlap')]:
            d = evidence / ('provider-' + label)
            d.mkdir()
            providers.append(app.Provider(d, model_token, pause_second=pause))
        release = {}
        configs = {}
        dburl = 'jdbc:postgresql://127.0.0.1:' + str(args.port) + '/cfa_binary_cutover'
        service_env = dict(env, LONGO_PACKAGE_TEST_URL=dburl, LONGO_PACKAGE_TEST_USER='cfa_binary', LONGO_PACKAGE_TEST_PASSWORD=dbpass, LONGO_RESEARCH_MODEL=model_token, LONGO_RESEARCH_USER=user_token, LONGO_RESEARCH_ADMIN=admin_token, LONGO_RESEARCH_INBOX=base64.b64encode(secrets.token_bytes(32)).decode(), LONGO_RESEARCH_MATERIAL=base64.b64encode(secrets.token_bytes(32)).decode())
        clientenv = dict(env, LONGO_BINARY_USER=user_token, LONGO_BINARY_ADMIN=admin_token, LONGO_RESEARCH_USER=user_token)
        source_config = {'url': dburl, 'user': 'cfa_binary', 'password': {'env': 'LONGO_PACKAGE_TEST_PASSWORD'}}
        for label, cp, provider in [('A', A, providers[0]), ('B', B, providers[1])]:
            definition = work / ('definition-' + label + '.json')
            bundle = work / ('release-' + label)
            spec = {'schema': 'cfa.research-agent/v1', 'definitionVersion': 'research-v1', 'instructions': 'Use the published catalog to answer with exact source citations.', 'model': {'endpointUri': provider.uri, 'endpointAuthorityId': 'research-provider', 'accountId': 'protocol-fixture', 'modelId': 'research-fixture', 'credentialAuthorityId': 'host-secrets', 'credentialLogicalId': 'research-model'}, 'modelResponseWindowMillis': '120000', 'toolTimeoutMillis': '10000', 'sources': {'policy': app.SOURCE, 'unrelated': {'title': 'Transport', 'uri': 'https://example.org/transport', 'text': 'Transport uses TLS.'}}}
            write(definition, spec)
            raw = invoke('prepare-' + label, [args.java, '-Xmx256m', '-cp', os.pathsep.join(map(str, cp)), app.MAIN, 'prepare', definition, bundle])
            prepared = [json.loads(x) for x in raw.splitlines() if x.startswith(b'{')]
            require(len(prepared) == 1 and prepared[0]['qualification'] == 'NOT_EVALUATED', 'NO_QUALIFICATION_GRANTED')
            release[label] = prepared[0]['releaseRef']
            actor = {'issuer': 'research-auth', 'subject': 'reader', 'kind': 'HUMAN'}
            config = {'schema': 'cfa.managed-read-host/v1', 'mode': 'PREVIEW', 'scope': app.SCOPE, 'executionScope': app.EXECUTION, 'sessionControls': {'maxSessionUpdates': '4', 'maxSessionPauseCauses': '2'}, 'source': source_config, 'inboxKey': {'env': 'LONGO_RESEARCH_INBOX'}, 'material': {'namespace': 'research-content', 'keyAuthorityId': 'research-keys', 'writeKeyId': 'v1', 'keys': [{'keyId': 'v1', 'secret': {'env': 'LONGO_RESEARCH_MATERIAL'}}]}, 'releases': [{'bundle': str(bundle), 'credentials': [{'authorityId': 'host-secrets', 'logicalId': 'research-model', 'secret': {'env': 'LONGO_RESEARCH_MODEL'}}]}], 'defaultReleaseRef': release[label], 'auth': {'business': [{'actor': actor, 'ownerBindingRef': 'sha256:' + hashlib.sha256(b'research-owner').hexdigest(), 'permissions': ['CREATE_SESSION', 'SUBMIT', 'READ', 'PAUSE_TURN', 'RESUME_TURN'], 'tokens': [{'env': 'LONGO_RESEARCH_USER'}]}], 'management': [{'actor': actor, 'permissions': ['READ_OPERATIONS', 'UPDATE_PUBLICATION_POLICY'], 'tokens': [{'env': 'LONGO_RESEARCH_ADMIN'}]}], 'approvers': []}, 'listen': {'host': '127.0.0.1', 'port': 0}}
            configs[label] = private / ('host-' + label + '.json')
            write(configs[label], config)
        require(release['A'] != release['B'], 'DISTINCT_RELEASES')
        write(evidence / 'releases.json', release)
        bundles_before = {str(x): sha(x) for label in ('A', 'B') for x in (work / ('release-' + label)).rglob('*') if x.is_file()}
        write(evidence / 'bundles-before.json', bundles_before)
        stage = 'release-binary-boundary'
        for label, cp, expected in [('A', A, 'MATCH'), ('B', B, 'MISMATCH')]:
            exactcp = os.pathsep.join(map(str, cp))
            probe = invoke('release-A-on-' + label, [args.java, '-Xmx256m', '-cp', exactcp, CONSUMER_SOURCES / 'ReleaseClosureProbe.java', work / 'release-A', expected, exactcp])
            require(('RELEASE_CLOSURE_' + expected).encode() in probe, 'EXACT_BINARY_BOUNDARY:' + label)
        require(all((not p.requests for p in providers)), 'BOUNDARY_PROBE_MUST_NOT_OPEN_PROVIDER')
        stage = 'new-owned-postgres'
        require(1024 < args.port < 65536, 'PORT_RANGE')
        sock = socket.socket()
        sock.bind(('127.0.0.1', args.port))
        sock.close()
        data = private / 'pg'
        socketdir = private / 'socket'
        socketdir.mkdir()
        password = private / 'pg-password'
        password.write_text(dbpass)
        password.chmod(384)
        invoke('pg-init', [args.postgres_bin / 'initdb', '-D', data, '--username=cfa_binary', '--pwfile=' + str(password), '--auth-local=scram-sha-256', '--auth-host=scram-sha-256', '--encoding=UTF8', '--locale=C'])
        pg_owned = True
        invoke('pg-start', [args.postgres_bin / 'pg_ctl', '-D', data, '-l', private / 'postgres.log', '-o', '-h 127.0.0.1 -p ' + str(args.port) + ' -k ' + str(socketdir), '-w', 'start'])
        pg_env = dict(env, PGPASSWORD=dbpass)
        invoke('pg-createdb', [args.postgres_bin / 'createdb', '-h', '127.0.0.1', '-p', str(args.port), '-U', 'cfa_binary', 'cfa_binary_cutover'], pg_env)
        install = work / 'install.json'
        write(install, {'schema': 'cfa.managed-read-install/v1', 'source': source_config})
        invoke('admin-install-A', [args.java, '-Xmx256m', '-cp', os.pathsep.join(map(str, A)), app.MAIN, 'admin-install', install], service_env)
        require(not snap('empty')['authority']['sessions'], 'EMPTY_OWNED_DB')

        def pause(mode, service):
            return invoke('A-' + mode, [args.java, '-Xmx128m', '-cp', clientcp, 'example.research.ManagedPauseClient', mode, service.uri, 'LONGO_RESEARCH_USER', states / 'A'], clientenv, timeout=150)

        def consumer(mode, label, service, expected, target):
            return invoke(label + '-' + mode, [args.java, '-Xmx128m', '-cp', clientcp, 'example.cutover.BinaryCutoverClient', mode, service.uri, states / 'binary', label, expected, target], clientenv, timeout=150)
        a = launch('service-A1', A, configs['A'])
        providers[0].phase = 'MANAGED'
        if args.mode == 'mixed-overlap':
            stage = 'mixed-A-second-provider'
            consumer('create', 'A', a, release['A'], release['A'])
            require(providers[0].second_entered.wait(30), 'A_SECOND_PROVIDER_ADMITTED')
            firstA = snap('mixed-A-second-provider')
            require(len(firstA['authority']['sessions']) == 1 and firstA['authority']['runs'] == 1,
                    'ONE_ORIGINAL_A_RUN')
            arun = firstA['authority']['turns'][0]['runId']
            psql = str(args.postgres_bin / 'psql')
            first_dispatch = mixed_dispatches(psql, service_env, [arun])
            require(len(first_dispatch) == 1 and a.process.poll() is None, 'A_BEGUN_PROVIDER_REQUIRED')
            require_mixed_dispatch(first_dispatch[0], firstA, arun, a.process.pid, release['A'])
            write(evidence / 'mixed-A-dispatch-before-B.json', first_dispatch)
            b = launch('service-B', B, configs['B'])
            require(a.process.poll() is None and b.process.poll() is None, 'B_MUST_NOT_REPLACE_A')
            consumer('policy', 'promote', b, release['A'], release['B'])
            providers[1].phase = 'MANAGED'
            consumer('create', 'B', b, release['B'], release['B'])
            require(providers[1].second_entered.wait(30), 'B_SECOND_PROVIDER_ADMITTED')
            both = snap('mixed-both-second-provider')
            original(firstA, both, arun)
            require(len(both['authority']['sessions']) == 2 and both['authority']['runs'] == 2,
                    'EXACT_TWO_ORIGINAL_CONCURRENT_RUNS')
            brun = next(x['runId'] for x in both['authority']['turns'] if x['runId'] != arun)
            require(identity(both, arun)[0]['requirementRef'] != identity(both, brun)[0]['requirementRef'],
                    'DISTINCT_REGISTERED_REQUIREMENTS')
            require(a.process.poll() is None and b.process.poll() is None, 'BOTH_OWNED_JVMS_REQUIRED_BEFORE_SQL')
            overlap = mixed_dispatches(psql, service_env, [arun, brun])
            require(len(overlap) == 2 and {v['runId'] for v in overlap} == {arun, brun}
                    and len({v['observedAt'] for v in overlap}) == 1
                    and a.process.poll() is None and b.process.poll() is None,
                    'ONE_SQL_OBSERVATION_OF_TWO_LIVE_JVM_DISPATCHES_REQUIRED')
            dispatches = {v['runId']: v for v in overlap}
            require_mixed_dispatch(dispatches[arun], both, arun, a.process.pid, release['A'])
            require_mixed_dispatch(dispatches[brun], both, brun, b.process.pid, release['B'])
            stable = lambda value: {k: v for k, v in value.items() if k not in ('observedAt', 'leaseUntil', 'leaseValid')}
            require(stable(first_dispatch[0]) == stable(dispatches[arun]), 'A_ORIGINAL_PROVIDER_ATTEMPT_CHANGED')
            require(all(p.counts == {'LOCAL': 0, 'MANAGED': 2} and len(p.requests) == 2 and not p.failures for p in providers),
                    'EXACT_TWO_REQUESTS_AT_EACH_FROZEN_PROVIDER')
            write(evidence / 'mixed-overlap.json', {'sqlRows': overlap, 'ownedPids': {'A': a.process.pid, 'B': b.process.pid},
                    'providers': {label: {'endpoint': provider.uri, 'releaseRef': release[label], 'requests': provider.requests.copy()}
                                  for label, provider in zip(('A', 'B'), providers)},
                    'bothProcessesAliveBeforeAndAfterSql': True, 'nativeHoldsUsed': False})
            stage = 'mixed-A-completes-while-B-held'
            providers[0].second_release.set()
            consumer('finish', 'A', a, release['A'], release['A'])
            afterA = snap('mixed-A-completed-B-held')
            original(both, afterA, arun)
            original(both, afterA, brun)
            held_b = mixed_dispatches(psql, service_env, [brun])
            require(len(held_b) == 1 and a.process.poll() is None and b.process.poll() is None,
                    'B_ORIGINAL_ATTEMPT_MUST_REMAIN_ACTIVE')
            require_mixed_dispatch(held_b[0], afterA, brun, b.process.pid, release['B'])
            require(stable(held_b[0]) == stable(dispatches[brun])
                    and vector(both, brun) == vector(afterA, brun)
                    and rows(both, 'attempts', brun) == rows(afterA, 'attempts', brun),
                    'B_ADVANCED_BEFORE_ITS_ORIGINAL_RESPONSE_WAS_RELEASED')
            require(providers[0].counts['MANAGED'] == 3 and providers[1].counts['MANAGED'] == 2,
                    'EXACT_A3_B2_BEFORE_B_RELEASE')
            write(evidence / 'mixed-B-still-original-dispatch.json', held_b)
            stage = 'mixed-B-completes-while-A-alive'
            providers[1].second_release.set()
            consumer('finish', 'B', b, release['B'], release['B'])
            require(a.process.poll() is None and b.process.poll() is None, 'BOTH_JVMS_MUST_SURVIVE_B_COMPLETION')
            final = snap('mixed-final')
            original(both, final, arun)
            original(both, final, brun)
            require(len(final['authority']['sessions']) == 2 and final['authority']['runs'] == 2
                    and len(final['authority']['turns']) == 2
                    and all(t['terminalKind'] == 'SUCCEEDED' for t in final['authority']['turns']),
                    'EXACT_TWO_ORIGINAL_RUNS_COMPLETED_DURING_OVERLAP')
            require(not final['native']['holds']
                    and not any(c['kind'] in ('PAUSE_TURN', 'RESUME_TURN') for c in final['authority']['commands']),
                    'MIXED_SCENARIO_MUST_NOT_USE_HOLDS_OR_CFA_PAUSE_RESUME')
            require(vector(afterA, arun) == vector(final, arun)
                    and rows(afterA, 'attempts', arun) == rows(final, 'attempts', arun), 'B_COMPLETION_REDISPATCHED_A')
            for label, run in (('A', arun), ('B', brun)):
                view = json.loads((states / ('binary/' + label + '-finish-turn.json')).read_text())['turn']
                session, turn = identity(final, run)
                require(view['binding']['executionRef']['runId'] == run
                        and view['turnRef']['sessionRef']['sessionId'] == session['sessionId']
                        and view['turnRef']['sessionRef']['scope'] == session['scope']
                        and view['turnRef']['turnId'] == turn['turnId']
                        and session['releaseRef'] == release[label][7:], 'PUBLIC_FINISH_ORIGINAL_SOURCE_JOIN')
                external = [e for e in rows(final, 'effects', run) if e['element'] in ('provider', 'tool')]
                require(len(external) == 5 and sum(e['element'] == 'provider' for e in external) == 3
                        and sum(e['element'] == 'tool' for e in external) == 2
                        and all(e['status'] == 'COMPLETED' and e['dispatch'] == 1 and e['reconcile'] == 0 for e in external),
                        'EXACT_EXTERNAL_EFFECTS_WITHOUT_REDISPATCH')
                external_ids = {e['effectId'] for e in external}
                attempts = [v for v in rows(final, 'attempts', run) if v['effectId'] in external_ids]
                require(len(attempts) == 5 and {v['effectId'] for v in attempts} == external_ids
                        and all(v['operation'] == 'DISPATCH' and v['startedAt'] is not None for v in attempts),
                        'EXACT_ORIGINAL_EXTERNAL_ATTEMPTS')
                for kind in ('create', 'submit'):
                    require(commands(final)['binary-' + label + '-' + kind]['receiptBytes']
                            == (states / ('binary/' + label + '-' + kind + '.json')).read_bytes().hex(),
                            'ORIGINAL_PUBLIC_RECEIPT_BYTES_CHANGED')
            require(all(p.counts == {'LOCAL': 0, 'MANAGED': 3} and len(p.requests) == 3 and not p.failures for p in providers),
                    'EXACT_SIX_PROVIDER_REQUESTS_WITHOUT_RETRY')
            stop('service-B', b)
            stop('service-A1', a)
            require(all(sha(x) == value for x, value in bundles_before.items()), 'ORIGINAL_RELEASE_MATERIAL_CHANGED')
            write(evidence / 'cutover-oracle.json', {'passed': True, 'mode': args.mode,
                    'originalARun': arun, 'originalBRun': brun, 'releases': release,
                    'originalRegisteredRequirements': {'A': identity(final, arun)[0]['requirementRef'],
                                                      'B': identity(final, brun)[0]['requirementRef']},
                    'sessions': 2, 'runs': 2, 'serviceJvmCount': 2, 'AProviderCalls': 3, 'BProviderCalls': 3,
                    'singleSqlConcurrentBegunProviderAttempts': True, 'sameNativeNamespace': 'default',
                    'leaseOwnersMatchedActualJvmPids': True,
                    'ACompletedWhileBOriginalAttemptHeld': True, 'BCompletedWhileAServiceAlive': True,
                    'originalReceiptBytesPreserved': True, 'mixedConcurrentTopologyCovered': True,
                    'nativeWaitCovered': False, 'unknownCrashCovered': False, 'rollbackDefaultCreateOnly': False,
                    'unheldWrongBinaryClaimCovered': False, 'crossBinaryOldReleaseExecutionCovered': False,
                    'reviewedOrLiveMixedQualificationCovered': False,
                    'sharedIngressAnyReplicaAdmissionCovered': False, 'haOrProductionRollingUpgradeCovered': False,
                    'qualification': 'NOT_GRANTED', 'modelQuality': 'NOT_MEASURED_CONTROLLED_PROTOCOL'})
        else:
            pause('init', a)
            require(providers[0].second_entered.wait(30), 'A_SECOND_PROVIDER_ADMITTED')
            pause('pause', a)
            providers[0].second_release.set()
            pause('await-paused', a)
            held = snap('A-held')
            require(len(held['authority']['sessions']) == 1 and held['authority']['runs'] == 1, 'ONE_ORIGINAL_A_RUN')
            arun = held['authority']['turns'][0]['runId']
            require(identity(held, arun)[0]['releaseRef'] == release['A'][7:], 'A_RELEASE_BINDING')
            require(len(rows(held, 'holds', arun)) == 2 and all((x['state'] == 'ACTIVE' for x in rows(held, 'holds', arun))), 'TWO_NATIVE_ACTIVE_HOLDS')
            require(providers[0].counts['MANAGED'] == 2, 'A_EXACT_PROVIDER2')
            stop('service-A1', a)
            duringB = held
            if args.mode == 'unheld-routing':
                stage = 'native-release-original-A'
                psql = str(args.postgres_bin / 'psql')
                before_release = eligible_run(psql, service_env, arun, expected_holds=2)
                write(evidence / 'A-eligible-except-holds.json', before_release)
                exactcp = os.pathsep.join(map(str, A))
                raw = invoke('native-release-A', [args.java, '-Xmx128m', '-cp', exactcp,
                        CONSUMER_SOURCES / 'NativeHoldRelease.java', states / 'A', arun,
                        identity(held, arun)[0]['requirementRef'], exactcp], service_env)
                require(b'NATIVE_HOLDS_RELEASED_ORIGINAL_RUN_ELIGIBLE' in raw, 'NATIVE_RELEASE_NOT_CONFIRMED')
                eligible = eligible_run(psql, service_env, arun)
                write(evidence / 'A-unheld-before-B.json', eligible)
                require(before_release['progressExceptHoldReleaseSha256'] == eligible['progressExceptHoldReleaseSha256'],
                        'NATIVE_RELEASE_CHANGED_OTHER_RUN_FIELDS')
                prior_journal = before_release['journalFacts']
                require(eligible['journalFacts'][:len(prior_journal)] == prior_journal
                        and len(eligible['journalFacts']) == len(prior_journal) + 2
                        and all(x['type'] == 'RUN_HOLD_RELEASE' for x in eligible['journalFacts'][len(prior_journal):]),
                        'NATIVE_RELEASE_MUST_APPEND_EXACTLY_TWO_ORIGINAL_RESULTS')
                duringB = snap('A-native-released')
                original(held, duringB, arun)
                require(vector(held, arun) == vector(duringB, arun)
                        and rows(held, 'attempts', arun) == rows(duringB, 'attempts', arun),
                        'NATIVE_RELEASE_MUST_NOT_DISPATCH')
                require(not any(x['kind'] == 'RESUME_TURN' for x in duringB['authority']['commands']),
                        'NATIVE_RELEASE_MUST_NOT_FABRICATE_CFA_RESUME')
                write(evidence / 'native-release-boundary.json', {'provider': 'PostgresDurableStore.changeExecutionHold',
                        'serviceClasspathUnchanged': True, 'newEngine': False, 'directSqlWrites': False,
                        'cfaResumeSubmitted': False, 'nativeCommands': 2, 'nativeResultsRetainedAndReplayed': True})
            b = launch('service-B', B, configs['B'])
            beforeB = snap('B-before-CAS')
            original(duringB, beforeB, arun)
            if args.mode == 'unheld-routing':
                before_cas = eligible_run(psql, service_env, arun)
                write(evidence / 'A-unheld-B-ready.json', before_cas)
                require(before_cas == eligible, 'B_STARTUP_CHANGED_ELIGIBLE_A')
            consumer('policy', 'promote', b, release['A'], release['B'])
            providers[1].phase = 'MANAGED'
            consumer('create', 'B', b, release['B'], release['B'])
            consumer('finish', 'B', b, release['B'], release['B'])
            doneB = snap('B-completed')
            original(held, doneB, arun)
            require(vector(duringB, arun) == vector(doneB, arun) and rows(duringB, 'attempts', arun) == rows(doneB, 'attempts', arun) and (rows(duringB, 'holds', arun) == rows(doneB, 'holds', arun)), 'B_ADVANCED_ORIGINAL_A')
            if args.mode == 'unheld-routing':
                after_b = eligible_run(psql, service_env, arun)
                write(evidence / 'A-unheld-B-completed.json', after_b)
                require(after_b == eligible, 'B_CLAIMED_OR_CHANGED_ELIGIBLE_A')
            brun = next((x['runId'] for x in doneB['authority']['turns'] if x['runId'] != arun))
            require(identity(doneB, brun)[0]['releaseRef'] == release['B'][7:], 'B_RELEASE_BINDING')
            publicB = json.loads((states / 'binary/B-finish-turn.json').read_text())['turn']
            require(publicB['binding']['executionRef']['runId'] == brun and publicB['turnRef']['sessionRef']['sessionId'] == identity(doneB, brun)[0]['sessionId'] and (publicB['turnRef']['turnId'] == identity(doneB, brun)[1]['turnId']), 'PUBLIC_B_BINDING_SOURCE_JOIN')
            require(identity(held, arun)[0]['requirementRef'] != identity(doneB, brun)[0]['requirementRef'], 'DISTINCT_REGISTERED_REQUIREMENTS')
            require(providers[0].counts['MANAGED'] == 2 and providers[1].counts['MANAGED'] == 3, 'EXACT_A2_B3_PROVIDER_COUNTS')
            stop('service-B', b)
            if args.mode == 'unheld-routing':
                before_restore = eligible_run(psql, service_env, arun)
                write(evidence / 'A-unheld-before-restore.json', before_restore)
                require(before_restore == eligible, 'B_SHUTDOWN_CHANGED_ELIGIBLE_A')
            a2 = launch('service-A2', A, configs['A'])
            restored = snap('A-restored-before-resume')
            original(held, restored, arun)
            original(doneB, restored, brun)
            if args.mode == 'held':
                require(vector(held, arun) == vector(restored, arun) and rows(held, 'holds', arun) == rows(restored, 'holds', arun), 'A_RESTART_ADVANCED_HELD_WORK')
                pause('release-one', a2)
                pause('finish', a2)
            else:
                invoke('A-finish-native-released', [args.java, '-Xmx128m', '-cp', clientcp,
                        'example.cutover.BinaryCutoverClient', 'finish-native-released', a2.uri, states / 'A',
                        'A-native', release['A'], release['A']], clientenv, timeout=150)
            consumer('policy', 'rollback', a2, release['B'], release['A'])
            consumer('replay-policy', 'promote', a2, release['A'], release['A'])
            consumer('create-only', 'A-new', a2, release['A'], release['A'])
            final = snap('final')
            original(held, final, arun)
            original(doneB, final, brun)
            require(len(final['authority']['sessions']) == 3 and final['authority']['runs'] == 2 and all((x['terminalKind'] == 'SUCCEEDED' for x in final['authority']['turns'])), 'EXACT_ORIGINAL_TWO_RUNS_COMPLETED')
            require(not any((x['state'] == 'ACTIVE' for x in rows(final, 'holds', arun))), 'ORIGINAL_HOLDS_RELEASED')
            require(vector(doneB, brun) == vector(final, brun) and rows(doneB, 'attempts', brun) == rows(final, 'attempts', brun), 'ROLLBACK_ADVANCED_B')
            require(providers[0].counts['MANAGED'] == providers[1].counts['MANAGED'] == 3 and (not any((x.failures for x in providers))), 'EXACT_FINAL_PROVIDER3_EACH')
            if args.mode == 'unheld-routing':
                require(not any(x['kind'] == 'RESUME_TURN' for x in final['authority']['commands']), 'NO_CFA_RESUME_IN_NATIVE_RELEASE_SCENARIO')
                require(rows(duringB, 'holds', arun) == rows(final, 'holds', arun), 'ORIGINAL_NATIVE_RELEASE_RESULTS_CHANGED')
            stop('service-A2', a2)
            prior_sessions = {x['sessionId'] for x in doneB['authority']['sessions']}
            created = [x for x in final['authority']['sessions'] if x['sessionId'] not in prior_sessions]
            require(len(created) == 1 and created[0]['releaseRef'] == release['A'][7:], 'ROLLBACK_NEW_DEFAULT_ADMISSION')
            create_receipt = json.loads((states / 'binary/A-new-create.json').read_text())
            session_ref = create_receipt['result']['sessionRef']
            require(session_ref['sessionId'] == created[0]['sessionId'] and session_ref['scope'] == created[0]['scope'], 'ROLLBACK_PUBLIC_CREATE_SOURCE_JOIN')
            rollback = json.loads((states / 'binary/rollback-policy-receipt.json').read_text())
            binding = next((x for x in final['native']['sessionBindings'] if x['sessionId'] == created[0]['sessionId']))
            require(binding['creationPolicyRef'] == rollback['policyRef'][7:], 'ROLLBACK_EXACT_CREATION_POLICY')
            require(all((t['sessionId'] != created[0]['sessionId'] for t in final['authority']['turns'])), 'CREATE_ONLY_MUST_NOT_SUBMIT')
            require(commands(final)['binary-A-new-create']['receiptBytes'] == (states / 'binary/A-new-create.json').read_bytes().hex(), 'ROLLBACK_ORIGINAL_CREATE_RECEIPT_BYTES')
            require(all((sha(x) == v for x, v in bundles_before.items())), 'ORIGINAL_RELEASE_MATERIAL_CHANGED')
            write(evidence / 'cutover-oracle.json', {'passed': True, 'originalARun': arun, 'originalBRun': brun, 'releases': release, 'originalRegisteredRequirements': {'A': identity(final, arun)[0]['requirementRef'], 'B': identity(final, brun)[0]['requirementRef']}, 'AProviderCalls': 3, 'BProviderCalls': 3, 'serviceJvmCount': 3, 'nativeHoldCountBeforeCutover': 2, 'negativeOldReleaseOnNewBinary': True, 'originalReceiptBytesPreserved': True, 'heldARunDidNotAdvanceDuringB': args.mode == 'held', 'BCompletedBeforeRollback': True, 'originalACompletedAfterRestore': True, 'rollbackDefaultCreateOnly': True, 'sessions': 3, 'runs': 2, 'nativeWaitCovered': False, 'unknownCrashCovered': False, 'unheldWrongBinaryClaimCovered': args.mode == 'unheld-routing', 'nativeOperatorReleaseCovered': args.mode == 'unheld-routing', 'cfaResumeCovered': args.mode == 'held', 'mode': args.mode, 'mixedConcurrentTopologyCovered': False, 'crossBinaryOldReleaseExecutionCovered': False, 'qualification': 'NOT_GRANTED', 'modelQuality': 'NOT_MEASURED_CONTROLLED_PROTOCOL'})
        passed = True
    except Exception as e:
        failure = {'stage': stage, 'type': type(e).__name__, 'code': str(e) if isinstance(e, RuntimeError) else 'SEE_NATIVE_LOG'}
        write(evidence / 'failure.json', failure)
    finally:
        cleanup = []
        for service in reversed(services):
            try:
                if service.process is not None and (service.process.poll() is None or service.group_exists()):
                    service.stop(strict=False)
            except Exception as e:
                cleanup.append(type(e).__name__)
        for provider in providers:
            try:
                provider.close()
            except Exception as e:
                cleanup.append(type(e).__name__)
        if pg_owned and (private / 'pg/postmaster.pid').exists():
            try:
                invoke('pg-stop', [args.postgres_bin / 'pg_ctl', '-D', private / 'pg', '-m', 'fast', '-w', 'stop'])
            except Exception as e:
                cleanup.append(type(e).__name__)
        after = {str(x): sha(x) for x in all_paths}
        write(evidence / 'runtime-after.json', after)
        source_after = {str(x): sha(x) for x in bound_sources}
        write(evidence / 'sources-after.json', source_after)
        fence = {'artifactChanged': [k for k in before if before[k] != after[k]], 'sourceChanged': [k for k in base_sources.keys() | source_after.keys() if base_sources.get(k) != source_after.get(k)]}
        write(evidence / 'fence.json', fence)
        write(evidence / 'provider-summary.json', [{'counts': x.counts, 'requests': x.requests, 'failures': x.failures} for x in providers])
        write(evidence / 'cleanup.json', {'errors': cleanup, 'postgresStopped': pg_owned and (not (private / 'pg/postmaster.pid').exists()), 'services': [{'pid': s.process.pid, 'exitCode': s.process.returncode, 'groupAbsent': not s.group_exists()} for s in services if s.process is not None], 'databaseRetained': True})
        passed = passed and (not cleanup) and (not any(fence.values()))
        write(out / 'result.json', {'passed': passed, 'mode': args.mode, 'failure': failure, 'observedAt': now(), 'scope': 'PREVIEW_CONTROLLED_INTEGRATION', 'qualification': 'NOT_GRANTED', 'modelQuality': 'NOT_MEASURED_CONTROLLED_PROTOCOL'})
        print('BINARY_CUTOVER_PASSED' if passed else 'BINARY_CUTOVER_FAILED', flush=True)
    return 0 if passed else 1
if __name__ == '__main__':
    sys.exit(main())
