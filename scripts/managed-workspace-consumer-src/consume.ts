import {readFile,writeFile,appendFile,mkdir} from "node:fs/promises";
import {join} from "node:path";
import {pathToFileURL} from "node:url";
import assert from "node:assert/strict";
import {createHash,randomUUID} from "node:crypto";
import {execFileSync} from "node:child_process";

const [deploymentFile,mode="first"] = process.argv.slice(2);
if(!deploymentFile||!["first","restore"].includes(mode))throw new Error("consume.ts deployment.json first|restore");
const deployment=JSON.parse(await readFile(deploymentFile,"utf8"));
const root=deployment.directory;
const fixture=JSON.parse(await readFile(join(root,"fixture-contract.json"),"utf8"));
const digest=(bytes:string|Buffer)=>createHash("sha256").update(bytes).digest("hex");
const git=(...args:string[])=>execFileSync("git",["-C",join(root,"source"),...args],{encoding:"utf8"}).trim();
const clientEntry=process.env.LONGO_WORKSPACE_CLIENT_ENTRY??join(deployment.repository,"product/clients/typescript/src/index.ts");
const api=await import(pathToFileURL(clientEntry).href);
const out=join(root,"consumer-"+mode);await mkdir(out,{mode:0o700});
const save=async(name:string,value:unknown)=>writeFile(join(out,name+".json"),JSON.stringify(value,null,2)+"\n");
const appJfrSettings=process.env.LONGO_WORKSPACE_APP_SERVER_JFR_SETTINGS;
if(appJfrSettings!==undefined)assert.ok(!appJfrSettings.includes(",")&&!out.includes(","),"AppServer JFR paths must not contain commas");
const appJvmArgs=[...(appJfrSettings===undefined?[]:[
  "-Xlog:jfr+startup=off",
  "-XX:StartFlightRecording=filename="+join(out,"app.jfr")+",settings="+appJfrSettings+",dumponexit=true,maxsize=64m",
]),"-Duser.home="+deployment.workerHome,
  "-Dlongo.appserver.host=io.github.ohyusu.longo.producthost.session.ManagedSessionProductHost",
  "-cp",deployment.classpath.join(":"),"io.github.ohyusu.longo.appserver.LongoAppServerMain"];
const appLauncher=process.env.LONGO_WORKSPACE_APP_SERVER_LAUNCHER;
assert.ok(appLauncher===undefined||appJfrSettings===undefined,"Installed launcher does not accept direct JVM diagnostics");
const appCommand=appLauncher??deployment.java;
const appArgs=appLauncher===undefined?appJvmArgs:["app-server",deployment.productConfiguration];
await save("app-command",{command:appCommand,args:appArgs,
  ...(appLauncher===undefined?{}:{launcherSha256:digest(await readFile(appLauncher))})});
const transport=api.spawnAppServer({command:appCommand,args:appArgs,
  cwd:root,env:{...process.env,
    ...(appLauncher===undefined?{}:{JAVA_EXECUTABLE:deployment.java,LONGO_WORKER_HOME:deployment.workerHome}),
    LONGO_MANAGED_CONFIGURATION_FILE:deployment.productConfiguration},
  onDiagnostic:(text:string)=>{void appendFile(join(out,"app.stderr"),text);}});
const connection=new api.LongoAppClient(transport,{clientVersion:"default-entry-consumer/1"});
const client=new api.LongoSessionClient(connection);
const read=(value:any)=>api.requireSessionObservation(value);
const accepted=(value:any)=>{assert.equal(value.disposition,"ACCEPTED");assert.equal(value.projectionFailure,"");return value.declaration.receipt;};
const turnTarget=(ref:any)=>({...ref.sessionRef,turnId:ref.turnId});
const interactionTarget=(ref:any)=>({...turnTarget(ref.turnRef),interactionId:ref.interactionId});
const deadline=Date.now()+240_000;
const pause=()=>new Promise(resolve=>setTimeout(resolve,150));
let state:any;
let primaryFailure:unknown;
const exactTarget=async(receipt:any)=>{
  assert.equal(git("rev-parse","HEAD"),receipt.commitOid);assert.equal(git("rev-parse","HEAD^{tree}"),receipt.treeOid);
  assert.equal(git("status","--porcelain"),"");
  assert.deepEqual(git("ls-files").split("\n").sort(),Object.keys(fixture.originalFiles).sort());
  assert.equal(await readFile(join(root,"source/hello.txt"),"utf8"),fixture.expectedContent);
  for(const name of ["verify.sh","README.md"])assert.equal(digest(await readFile(join(root,"source",name))),fixture.originalFiles[name]);
  assert.deepEqual(git("diff","--name-only",receipt.parentOid,receipt.commitOid,"--").split("\n"),[fixture.onlyExpectedChangedFile]);
};
const completeDelivery=(value:any)=>{
  assert.equal(value.scope,state.session.scope);assert.equal(value.sessionId,state.session.sessionId);assert.equal(value.reviewRef,state.review.reviewRef);
  assert.ok(["COMMITTED","ALREADY_COMMITTED"].includes(value.outcome));assert.equal(value.deliveryComplete,true);
  assert.equal(value.targetHandoff.kind,"MANAGED");assert.equal(value.targetHandoff.status,"CONFIRMED");
  assert.equal(value.targetVerification.status,"PASSED");assert.equal(value.targetVerification.originalCommandDigest,state.review.verification.commandDigest);
  assert.equal(value.targetVerification.expectedWorkspaceDigest,value.targetVerification.observedWorkspaceDigest);
  assert.equal(value.receipt.length,1);const receipt=value.receipt[0];
  assert.equal(receipt.scope,state.session.scope);assert.equal(receipt.sessionId,state.session.sessionId);assert.equal(receipt.reviewRef,state.review.reviewRef);
  assert.equal(receipt.operationId,state.deliveryIntent.operationId);assert.equal(receipt.parentOid,state.deliveryIntent.expectedHeadOid);
  assert.equal(receipt.treeOid,state.deliveryIntent.expectedTreeOid);assert.equal(value.targetHandoff.observedHeadOid,receipt.commitOid);
  assert.equal(value.targetVerification.targetTreeOid,receipt.treeOid);return receipt;
};
try{
  const initialized=await connection.initialize();await save("initialize",initialized);
  await save("process",{pid:transport.pid,mode});
  const authority=await client.authority();assert.equal(authority.mode,"MANAGED");await save("authority",authority);
  if(mode==="first"){
    const scope=read(await client.creationScope()).scope;
    const create={method:"session/create",params:{parentScope:scope,commandKey:"m3-original-create",intentVersion:authority.intentVersion,request:authority.defaultCreateRequest,retryOriginal:false}};
    await save("create-intent",create);const createReply=await client.offer(create);await save("create",createReply);
    const createReceipt=accepted(createReply),session=createReceipt.result.sessionRef;
    const repeated=await client.offer(create,true);assert.deepEqual(accepted(repeated),createReceipt);await save("create-repeated",repeated);
    let ready:any;
    while(Date.now()<deadline){
      ready=await client.workspaceReadiness(session);await save("last-workspace-readiness",ready);
      if(ready.preparationFailure.length!==0){
        await save("workspace-readiness",ready);
        const failed=ready.preparationFailure[0];
        throw new Error("WORKSPACE_PREPARATION_FAILED "+failed.reasonCode+" operation="+failed.operationId+" attempt="+failed.attemptId);
      }
      if(ready.state==="READY")break;await pause();
    }
    await save("workspace-readiness",ready);assert.equal(ready.state,"READY");
    const request=JSON.parse(await readFile(join(root,"submit-request.json"),"utf8"));
    const submit={method:"session/submit",params:{...session,commandKey:"m3-original-submit",intentVersion:authority.intentVersion,request,retryOriginal:false}};
    await save("submit-intent",submit);const submitted=await client.offer(submit);await save("submit",submitted);
    const submitReceipt=accepted(submitted),turnRef=submitReceipt.result.turnRef,turn=turnTarget(turnRef);
    state={session,turn,turnRef,create,submit,createReceipt,submitReceipt,approvals:[],firstAppPid:transport.pid};
    await writeFile(join(root,"original-state.json"),JSON.stringify(state,null,2)+"\n");
    const responded=new Set<string>();let observation:any;
    while(Date.now()<deadline){
      observation=read(await client.turn(turn));await save("last-turn",observation);const progress=observation.turn.progress;
      if(progress.state==="TERMINAL")break;
      if(progress.state==="BLOCKED")throw new Error("Original Turn BLOCKED; see retained observation");
      if(progress.state==="WAITING")for(const ref of progress.interactionRefs){
        const target=interactionTarget(ref);
        const interaction=read(await client.interaction(target)).interaction;
        if(interaction.state!=="PENDING"||responded.has(ref.interactionId))continue;
        const prepared=read(await client.preparedView({...target,expectedRevision:interaction.revision,
          preparedCallRef:interaction.preparedCallRef,preparedCallViewRef:interaction.preparedCallViewRef}));
        assert.ok(["WORKSPACE_MUTATION","WORKSPACE_COMMAND"].includes(prepared.kind));
        await save("prepared-"+state.approvals.length,prepared);
        const bad={method:"interaction/respond",params:{...target,commandKey:"m3-wrong-digest-"+state.approvals.length,intentVersion:authority.intentVersion,
          request:{expectedRevision:interaction.revision,decision:{kind:"APPROVE",preparedCallRef:"sha256:"+"0".repeat(64)}},retryOriginal:false}};
        const rejected=await client.offer(bad);await save("wrong-digest-"+state.approvals.length,rejected);assert.equal(rejected.disposition,"REJECTED");
        assert.equal(read(await client.interaction(target)).interaction.state,"PENDING");
        const respond={method:"interaction/respond",params:{...target,commandKey:"m3-approve-"+state.approvals.length,intentVersion:authority.intentVersion,
          request:{expectedRevision:interaction.revision,decision:{kind:"APPROVE",preparedCallRef:interaction.preparedCallRef}},retryOriginal:false}};
        const reply=await client.offer(respond);accepted(reply);state.approvals.push({intent:respond,receipt:reply.declaration.receipt,prepared});
        responded.add(ref.interactionId);await writeFile(join(root,"original-state.json"),JSON.stringify(state,null,2)+"\n");
      }
      await pause();
    }
    await save("terminal",observation);assert.equal(observation.turn.progress.state,"TERMINAL");assert.equal(observation.turn.progress.termination.reason,"COMPLETED");
    assert.deepEqual(state.approvals.map((a:any)=>a.prepared.kind),["WORKSPACE_MUTATION","WORKSPACE_COMMAND"]);
    let previous:any={},pages:any[]=[];
    for(let page=0;page<100;page++){
      const value=read(await client.outputs({originalTurn:observation,previousPage:previous,maxItems:100,maxBytes:1_000_000}));pages.push(value);
      if(value.nextPageRef===undefined)break;previous=value;
    }
    await save("outputs",pages);
    const product=JSON.parse(await readFile(deployment.productConfiguration,"utf8"));
    const token=(await readFile(product.credentialFile,"utf8")).trim();const content=[];
    for(const output of pages.flatMap((page:any)=>page.items)){
      const response=await fetch(product.endpoint+"/v1/materials/"+encodeURIComponent(output.contentRef),{
        headers:{Authorization:"Bearer "+token,"CFA-Command-Scope":state.session.scope,Accept:"application/json"}});
      assert.equal(response.status,200);content.push(await response.json());
    }
    await save("public-output-materials",content);assert.ok(JSON.stringify(content).includes("DEFAULT_ENTRY_COMPLETE"));
    state.terminal=observation;state.outputs=pages;await writeFile(join(root,"original-state.json"),JSON.stringify(state,null,2)+"\n");
    const review=await client.workspaceReview(state.session);await save("workspace-review",review);
    assert.equal(review.scope,state.session.scope);assert.equal(review.sessionId,state.session.sessionId);
    assert.deepEqual(review.files.map((file:any)=>file.path),[fixture.onlyExpectedChangedFile]);
    assert.equal(review.files[0].baselineDigest,fixture.originalFiles[fixture.onlyExpectedChangedFile]);
    assert.equal(review.files[0].currentDigest,digest(fixture.expectedContent));
    assert.equal(review.verification.status,"VERIFIED");assert.equal(review.verification.kind,fixture.verificationKind);
    assert.equal(review.verification.turnId,state.turn.turnId);
    const sourceBefore={head:git("rev-parse","HEAD"),status:git("status","--porcelain"),
      files:Object.fromEntries(await Promise.all(Object.keys(fixture.originalFiles).map(async name=>[name,digest(await readFile(join(root,"source",name)))])))};
    assert.equal(sourceBefore.head,review.baseCommit);assert.equal(sourceBefore.status,"");assert.deepEqual(sourceBefore.files,fixture.originalFiles);
    await save("source-before-delivery",sourceBefore);state.review=review;
    const preview=await client.deliveryPreview({...state.session,reviewRef:review.reviewRef});await save("delivery-preview",preview);
    assert.equal(preview.outcome,"READY");assert.equal(preview.verificationKind,fixture.verificationKind);
    assert.deepEqual(preview.files.map((file:any)=>file.path),[fixture.onlyExpectedChangedFile]);
    state.deliveryIntent={...state.session,reviewRef:review.reviewRef,operationId:randomUUID(),expectedHeadOid:preview.headOid,
      expectedTreeOid:preview.treeOid,previewDigest:preview.previewDigest,message:"Complete original managed workspace fixture"};
    await writeFile(join(root,"original-state.json"),JSON.stringify(state,null,2)+"\n");await save("delivery-intent",state.deliveryIntent);
    state.delivery=await client.deliveryCommit(state.deliveryIntent);await save("delivery-commit",state.delivery);
    const receipt=completeDelivery(state.delivery);await exactTarget(receipt);
    await writeFile(join(root,"original-state.json"),JSON.stringify(state,null,2)+"\n");
  }else{
    state=JSON.parse(await readFile(join(root,"original-state.json"),"utf8"));assert.notEqual(transport.pid,state.firstAppPid);
    assert.deepEqual(accepted(await client.offer(state.create,true)),state.createReceipt);
    assert.deepEqual(accepted(await client.offer(state.submit,true)),state.submitReceipt);
    for(const original of state.approvals)assert.deepEqual(accepted(await client.offer(original.intent,true)),original.receipt);
    const observation=read(await client.turn(state.turn));await save("restored-turn",observation);
    assert.deepEqual(observation.turn.turnRef,state.turnRef);assert.equal(observation.turn.progress.termination.reason,"COMPLETED");
    assert.equal((await client.workspaceReadiness(state.session)).state,"READY");
    const reconciled=await client.deliveryReconcile(state.deliveryIntent);await save("delivery-reconciled",reconciled);
    const receipt=completeDelivery(reconciled);assert.deepEqual(receipt,state.delivery.receipt[0]);
    assert.deepEqual(reconciled.targetVerification,state.delivery.targetVerification);await exactTarget(receipt);
  }
  await save("result",{session:state.session,turn:state.turn,originalIdentityPreserved:true,appPid:transport.pid,
    stage:mode,defaultProtocolPassed:true,fullDeliveryPassed:true,productionQualificationClaim:false,modelQualityClaim:false});
}catch(error){primaryFailure=error;await save("failure",{name:(error as Error).name,message:(error as Error).message});throw error;}
finally{
  try{await connection.close();const exit=await transport.exit;await save("app-exit",exit);assert.deepEqual(exit,{code:0,signal:null});}
  catch(cleanup){await save("cleanup-failure",{name:(cleanup as Error).name,message:(cleanup as Error).message});if(primaryFailure===undefined)throw cleanup;}
}
