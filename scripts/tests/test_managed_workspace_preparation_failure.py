"""Exercise the canonical consumer with a protocol fixture; no Java/PG/OCI/model execution."""
from pathlib import Path
import json
import os
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
OPERATION = '11111111-1111-1111-1111-111111111111'
ATTEMPT = '22222222-2222-2222-2222-222222222222'


class ManagedWorkspacePreparationFailureTest(unittest.TestCase):
    def test_settled_failure_ends_the_actual_consumer_before_submit_or_model(self):
        bun = os.environ.get('LONGO_TEST_BUN') or shutil.which('bun')
        self.assertIsNotNone(bun, 'Bun is required for this canonical TypeScript consumer test')
        with tempfile.TemporaryDirectory(prefix='longo-readiness-failure-test-') as directory:
            root = Path(directory).resolve()
            (root / 'fixture-contract.json').write_text('{}')
            deployment = {'directory': str(root), 'repository': str(ROOT), 'java': '/must/not/start/java',
                          'workerHome': str(root), 'classpath': [], 'productConfiguration': str(root / 'absent.json')}
            (root / 'deployment.json').write_text(json.dumps(deployment))
            client = root / 'fixture-client.mjs'
            client.write_text('''import {writeFileSync} from "node:fs";
const seen={methods:[],submitCalls:0,modelCalls:0,readinessCalls:0};
const failure={operationId:"''' + OPERATION + '''",attemptId:"''' + ATTEMPT + '''",reasonCode:"VOLUME_SPACE_BUDGET_EXCEEDED"};
const session={scope:"fixture-scope",sessionId:"fixture-session"};
export const spawnAppServer=()=>({pid:1234,exit:Promise.resolve({code:0,signal:null})});
export class LongoAppClient {
 async initialize(){seen.methods.push("initialize");return {result:{protocolVersion:"2"}};}
 async close(){writeFileSync(process.env.LONGO_TEST_COUNTS,JSON.stringify(seen));}
}
export class LongoSessionClient {
 async authority(){seen.methods.push("session/authority");return {mode:"MANAGED",intentVersion:"cfa.command-intent/1",defaultCreateRequest:{}};}
 async creationScope(){seen.methods.push("session/creationScope");return {scope:"fixture-parent"};}
 async offer(intent){seen.methods.push(intent.method);if(intent.method!=="session/create"){seen.submitCalls++;seen.modelCalls++;throw new Error("Unexpected SUBMIT/model path");}
 return {disposition:"ACCEPTED",projectionFailure:"",declaration:{receipt:{result:{sessionRef:session}}}};}
 async workspaceReadiness(){seen.methods.push("session/workspaceReadiness");seen.readinessCalls++;return {...session,state:"NOT_READY",preparationFailure:[failure]};}
}
export const requireSessionObservation=value=>value;
''')
            environment = dict(os.environ, LONGO_WORKSPACE_CLIENT_ENTRY=str(client), LONGO_TEST_COUNTS=str(root / 'counts.json'))
            for key in ['LONGO_WORKSPACE_APP_SERVER_LAUNCHER', 'LONGO_WORKSPACE_APP_SERVER_JFR_SETTINGS']:
                environment.pop(key, None)
            process = subprocess.run([str(bun), str(ROOT / 'scripts/managed-workspace-consumer-src/consume.ts'),
                                      str(root / 'deployment.json'), 'first'], env=environment,
                                     capture_output=True, text=True, timeout=10)
            self.assertNotEqual(0, process.returncode)
            self.assertIn('WORKSPACE_PREPARATION_FAILED VOLUME_SPACE_BUDGET_EXCEEDED', process.stderr)
            counts = json.loads((root / 'counts.json').read_text())
            self.assertEqual(1, counts['readinessCalls'])
            self.assertEqual(0, counts['submitCalls']); self.assertEqual(0, counts['modelCalls'])
            self.assertNotIn('session/submit', counts['methods'])
            observed = json.loads((root / 'consumer-first/workspace-readiness.json').read_text())
            self.assertEqual(OPERATION, observed['preparationFailure'][0]['operationId'])
            self.assertEqual(ATTEMPT, observed['preparationFailure'][0]['attemptId'])
            self.assertFalse((root / 'consumer-first/submit-intent.json').exists())
            self.assertFalse((root / 'consumer-first/result.json').exists())
            self.assertEqual({'code': 0, 'signal': None}, json.loads((root / 'consumer-first/app-exit.json').read_text()))


if __name__ == '__main__': unittest.main()
