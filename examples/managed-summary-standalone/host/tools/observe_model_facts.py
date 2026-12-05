#!/usr/bin/env python3
"""Independent READ ONLY snapshot of original model tables plus actual raw-provider entries.

One snapshot is one PostgreSQL REPEATABLE READ transaction. It is an independent
model-fact cut, never represented as atomic with a Session public revision.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
from urllib.parse import urlsplit

SQL = r"""
BEGIN TRANSACTION ISOLATION LEVEL REPEATABLE READ READ ONLY;
SELECT json_build_object(
 'schema','example.summary-model-facts/1',
 'observedAt',clock_timestamp(),'transactionReadOnly',current_setting('transaction_read_only'),
 'isolation',current_setting('transaction_isolation'),'backendPid',pg_backend_pid(),
 'tenant',:'tenant','runId',:'run',
 'attempts',COALESCE((SELECT json_agg(row_to_json(x)) FROM (
   SELECT *,xmin::text row_version FROM cfa_model_attempt WHERE tenant=:'tenant' AND run_id=:'run'
   ORDER BY call_id,attempt_no) x),'[]'::json),
 'usage',COALESCE((SELECT json_agg(row_to_json(x)) FROM (
   SELECT *,xmin::text row_version FROM cfa_model_usage_evidence WHERE tenant=:'tenant' AND run_id=:'run'
   ORDER BY call_id,attempt_no,charge_id,digest) x),'[]'::json),
 'budgets',COALESCE((SELECT json_agg(row_to_json(x)) FROM (
   SELECT *,xmin::text row_version FROM cfa_model_run_budget WHERE tenant=:'tenant' AND run_id=:'run') x),'[]'::json),
 'logicalResults',COALESCE((SELECT json_agg(row_to_json(x)) FROM (
   SELECT *,xmin::text row_version FROM cfa_model_logical_result WHERE tenant=:'tenant' AND run_id=:'run'
   ORDER BY call_id) x),'[]'::json)
);
COMMIT;
"""


def encode_text(value):
    try:
        return value.encode('utf-8')
    except UnicodeEncodeError:
        return b'\xff' + value.encode('utf-16-be', errors='surrogatepass')


def physical(call_id, number):
    return 'model-attempt-' + hashlib.sha256(encode_text(call_id + '\n' + str(number))).hexdigest()


def decode_bytea_json(raw):
    if raw is None:
        return None
    if not isinstance(raw, str) or not raw.startswith('\\x'):
        raise ValueError('EXPECTED_ORIGINAL_POSTGRES_BYTEA')
    return json.loads(bytes.fromhex(raw[2:]))


def correlate(facts, entries):
    if facts['transactionReadOnly'] != 'on' or facts['isolation'] != 'repeatable read':
        raise ValueError('ORIGINAL_READ_ONLY_CUT_REQUIRED')
    attempts = facts['attempts']
    by_physical = {}
    for attempt in attempts:
        if attempt['tenant'] != facts['tenant'] or attempt['run_id'] != facts['runId']:
            raise ValueError('ATTEMPT_SCOPE_CHANGED')
        reservation = decode_bytea_json(attempt['reservation'])
        if (reservation['runId'], reservation['callId'], reservation['attempt']) != (attempt['run_id'], attempt['call_id'], attempt['attempt_no']):
            raise ValueError('ORIGINAL_RESERVATION_IDENTITY_CHANGED')
        key=physical(attempt['call_id'],attempt['attempt_no'])
        if key in by_physical:
            raise ValueError('DUPLICATE_ORIGINAL_ATTEMPT')
        by_physical[key]=attempt
    observed=[]
    matched_responses=0
    seen=set()
    for path, entry in entries:
        if entry['runId'] != facts['runId']:
            continue
        if entry.get('singlePhysicalAttempt') is not True:
            raise ValueError('UNACCOUNTED_PROVIDER_ENTRY')
        key=entry['providerTurnId']
        if key not in by_physical or key in seen:
            raise ValueError('PROVIDER_ENTRY_WITHOUT_UNIQUE_ORIGINAL_ATTEMPT')
        seen.add(key);attempt=by_physical[key]
        response_path=Path(path).with_name(Path(path).name.replace('request-', 'response-', 1))
        if response_path.exists() and attempt['outcome']=='KNOWN_RESPONSE':
            actual=json.loads(response_path.read_bytes())
            saved=decode_bytea_json(attempt['response'])
            if actual.get('schema')!='example.summary-model-response/1' or saved['usage']!=actual['usage']:
                raise ValueError('ORIGINAL_PROVIDER_USAGE_CHANGED')
            saved_text=''.join(p['text'] for p in saved['message']['content'] if p['kind']=='TEXT')
            if saved_text!=actual['text'] or saved['providerResponseId']!='response_'+key:
                raise ValueError('ORIGINAL_PROVIDER_RESPONSE_CHANGED')
            matched_responses+=1
        observed.append({'entryPath':str(path),'physicalTurnId':key,'callId':attempt['call_id'],
                         'attempt':attempt['attempt_no'],'outcome':attempt['outcome']})
    for usage in facts['usage']:
        if usage['tenant']!=facts['tenant'] or usage['run_id']!=facts['runId'] or physical(usage['call_id'],usage['attempt_no']) not in by_physical:
            raise ValueError('USAGE_WITHOUT_ORIGINAL_ATTEMPT')
        decode_bytea_json(usage['usage'])
    return {'schema':'example.summary-model-fact-correlation/1','passed':True,
            'tenant':facts['tenant'],'runId':facts['runId'],'actualProviderEntries':len(observed),
            'reservedAttempts':len(attempts),'originalUsageRows':len(facts['usage']),
            'originalLogicalCalls':len({a['call_id'] for a in attempts}),
            'exactProviderResponsesMatched':matched_responses,
            'budgetRows':len(facts['budgets']),'logicalResultRows':len(facts['logicalResults']),
            'entries':observed,'reservationWithoutEntryIsProviderProof':False,
            'costAndTokenProjectionPerformed':False,'sessionRevisionAtomicityClaimed':False}


def main(config_path, new_directory):
    config=json.loads(config_path.read_text())
    if set(config)!={'schema','jdbcUrl','jdbcUser','jdbcPasswordFile','tenant','runId','providerEntriesDirectory'} or config['schema']!='example.summary-model-observer/1':
        raise ValueError('OBSERVER_CONFIG')
    parsed=urlsplit(config['jdbcUrl'].removeprefix('jdbc:'))
    if parsed.scheme!='postgresql' or parsed.hostname not in ('localhost','127.0.0.1') or (parsed.port is None or not 1024 <= parsed.port <= 65535) or parsed.username or parsed.password or parsed.query or parsed.fragment:
        raise ValueError('OWNED_ISOLATED_POSTGRES_REQUIRED')
    database=parsed.path.removeprefix('/')
    if not re.fullmatch(r'longo_summary_[a-z0-9][a-z0-9_]{0,31}', database) or config['jdbcUser'] != database:
        raise ValueError('OWNED_SUMMARY_DATABASE_REQUIRED')
    secret=Path(config['jdbcPasswordFile']).read_text().strip();output=Path(new_directory);output.mkdir()
    argv=['psql','-X','-w','-q','-A','-t','-v','ON_ERROR_STOP=1',
          '-h',parsed.hostname,'-p',str(parsed.port),'-U',config['jdbcUser'],'-d',database,
          '-v','tenant='+config['tenant'],'-v','run='+config['runId']]
    env={k:v for k,v in os.environ.items() if k in ('PATH','HOME','LANG','TZ')};env['PGPASSWORD']=secret
    (output/'query.sql').write_text(SQL);(output/'command.json').write_text(json.dumps(argv,indent=2)+'\n')
    result=subprocess.run(argv,input=SQL.encode(),env=env,stdout=subprocess.PIPE,stderr=subprocess.PIPE,timeout=20)
    (output/'stderr.log').write_bytes(result.stderr.replace(secret.encode(),b'[REDACTED]'))
    (output/'stdout.json').write_bytes(result.stdout.replace(secret.encode(),b'[REDACTED]'))
    if result.returncode:raise RuntimeError('READ_ONLY_SNAPSHOT_FAILED')
    facts=json.loads(result.stdout);paths=sorted(Path(config['providerEntriesDirectory']).glob('request-*.json'))
    entries=[(p,json.loads(p.read_bytes())) for p in paths]
    correlated=correlate(facts,entries)
    manifest=[{'path':str(p),'bytes':p.stat().st_size,'sha256':hashlib.sha256(p.read_bytes()).hexdigest()} for p in paths]
    (output/'provider-inputs.json').write_text(json.dumps(manifest,indent=2)+'\n')
    (output/'correlation.json').write_text(json.dumps(correlated,indent=2)+'\n')
    print(json.dumps(correlated))

if __name__=='__main__':
    parser=argparse.ArgumentParser();parser.add_argument('config',type=Path);parser.add_argument('new_evidence',type=Path);args=parser.parse_args()
    main(args.config,args.new_evidence)
