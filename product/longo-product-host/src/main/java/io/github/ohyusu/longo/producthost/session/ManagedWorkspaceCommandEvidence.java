package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.code.execution.*;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;

/** Private projection of an already authorized native command. It neither dispatches nor proves success. */
final class ManagedWorkspaceCommandEvidence {
    private static final int MAX_BYTES=4*1024*1024;
    private static final String FILE="original-command-material.json";
    record Original(WorkspaceOperationIdentity operation,PreparedWorkspaceCommand prepared,TrustedVerifierSpec spec) {}

    /** Called by the verified native dispatch guard while the original complete W is held. */
    static void retain(WorkspaceOperationIdentity operation,PreparedWorkspaceCommand prepared,TrustedVerifierSpec spec){
        requireMaterial(operation,prepared,spec);
        try {
            OwnerPrivateStateFiles.privateDirectory(operation.artifactDirectory(),"Original command material");
            Path file = operation.artifactDirectory().resolve(FILE);
            Path staged = file.resolveSibling(FILE + ".preparing");
            // The workspace lock serializes publication. Persist invocation order with the
            // original material so neither a directory name nor a wall clock orders commands.
            int ordinal = Files.exists(file, LinkOption.NOFOLLOW_LINKS) ? ordinal(file)
                    : Files.exists(staged, LinkOption.NOFOLLOW_LINKS) ? ordinal(staged)
                    : inventory(file.getParent().getParent().getParent(), true).size() + 1;
            WorkspaceResourcePreparation.writeExact(file, encode(operation, prepared, spec, ordinal));
        }catch(IOException unavailable){throw new IllegalStateException("workspace.original-command-material-unavailable",unavailable);}
    }
    static Original read(Path path,WorkspaceExecutionResources resources,WorkspaceExecutionResources.Binding binding)throws IOException{
        byte[] bytes=ProductStoreLifecycle.read(path,MAX_BYTES);var n=WorkspaceResourceDocuments.read(bytes,MAX_BYTES);
        byte[] preparedBytes=Base64.getDecoder().decode(text(n,"prepared"));
        var prepared=PreparedWorkspaceCommand.read(preparedBytes,text(n,"preparedRef"));
        var spec=TrustedVerifierSpec.read(Base64.getDecoder().decode(text(n,"spec")));
        var operation=resources.operation(binding,text(n,"transactionDomainRef"),text(n,"runId"),text(n,"effectId"),prepared.digest());
        requireMaterial(operation,prepared,spec);
        if(!path.equals(operation.artifactDirectory().resolve(FILE))||!path.toRealPath().equals(path)
                ||!Arrays.equals(bytes,encode(operation,prepared,spec,ordinal(n))))throw invalid();
        return new Original(operation,prepared,spec);
    }
    static List<Path> candidates(Path originalCoding)throws IOException{
        return inventory(originalCoding, false);
    }
    private static List<Path> inventory(Path originalCoding, boolean countPending)throws IOException{
        if(!Files.exists(originalCoding,LinkOption.NOFOLLOW_LINKS))return List.of();
        if(!originalCoding.toRealPath().equals(originalCoding))throw invalid();
        var found=new ArrayList<Path>();int count=0;
        try(var entries=Files.newDirectoryStream(originalCoding)){
            for(Path entry:entries){
                if(++count>4096)throw new IOException("Original command material inventory exceeds bound");
                if(!entry.getFileName().toString().matches("[a-f0-9]{64}"))continue;
                Path path=entry.resolve("artifacts").resolve(FILE);
                if(Files.exists(path,LinkOption.NOFOLLOW_LINKS))found.add(path);
                else if (countPending) {
                    // A crash before rename has already reserved this ordinal. Never reuse it for the next command.
                    Path pending = path.resolveSibling(FILE + ".preparing");
                    if (Files.exists(pending, LinkOption.NOFOLLOW_LINKS)) found.add(pending);
                }
            }
        }
        found.sort(Comparator.comparing(Path::toString));return List.copyOf(found);
    }
    static int ordinal(Path file) throws IOException {
        return ordinal(WorkspaceResourceDocuments.read(ProductStoreLifecycle.read(file, MAX_BYTES), MAX_BYTES));
    }

    private static int ordinal(tools.jackson.databind.JsonNode node) {
        if (!node.has("ordinal")) return 0; // Legacy material cannot disambiguate competing outcomes.
        var value = node.get("ordinal");
        if (!value.isInt() || value.intValue() < 1 || value.intValue() > 4096) throw invalid();
        return value.intValue();
    }

    private static byte[] encode(WorkspaceOperationIdentity operation,PreparedWorkspaceCommand prepared,TrustedVerifierSpec spec,int ordinal){
        var fields=new LinkedHashMap<String,Object>();fields.put("schema","cfa.managed-command-material/1");
        if (ordinal > 0) fields.put("ordinal", ordinal);
        fields.put("transactionDomainRef",operation.transactionDomainRef());fields.put("runId",operation.runId());fields.put("effectId",operation.effectId());
        fields.put("preparedRef",prepared.digest());fields.put("prepared",Base64.getEncoder().encodeToString(prepared.value().bytes()));
        fields.put("spec",Base64.getEncoder().encodeToString(spec.canonicalBytes()));return WorkspaceResourceDocuments.encode(fields,MAX_BYTES);
    }
    private static void requireMaterial(WorkspaceOperationIdentity operation,PreparedWorkspaceCommand prepared,TrustedVerifierSpec spec){
        var p=prepared.target();var c=prepared.command();
        if(!p.sessionRef().equals(operation.session())||!p.storeId().equals(operation.storeId().toString())
                ||!p.resourceOperationId().equals(operation.resourceOperationId().toString())||!p.planDigest().equals(operation.planDigest())
                ||!p.executionDomainRef().equals(operation.executionDomainRef())||!prepared.digest().equals(operation.preparedRef())
                ||!prepared.source().occurrenceRef().runRef().runId().equals(operation.runId())
                ||!prepared.source().occurrenceRef().runRef().transactionDomainRef().equals(operation.transactionDomainRef())
                ||!c.mode().equals(spec.mode())||!c.argv().equals(spec.argv())||!c.cwd().equals(spec.cwd())
                ||!c.requestedTimeout().equals(spec.requestedTimeout())||!c.effectiveTimeout().equals(spec.effectiveTimeout())
                ||!c.timeoutSource().equals(spec.timeoutSource()))throw invalid();
        match(c.stdin(),spec.stdin());
        match(c.environment().content(),WorkspaceResourceDocuments.encode(Map.of("environment",spec.environment()),1024*1024));
        match(c.runner().content(),WorkspaceResourceDocuments.encode(Map.of("originalCommandDigest",spec.originalCommandDigest(),
                "originalWorkspace",spec.originalWorkspace(),"fingerprint",spec.runnerFingerprint(),"configuration",spec.runnerConfiguration()),65536));
    }
    private static void match(Blob expected,byte[] bytes){
        if(bytes.length!=expected.byteLength()||!("sha256:"+WorkspaceResourceDocuments.digest(bytes)).equals(expected.digest()))throw invalid();
    }
    private static String text(tools.jackson.databind.JsonNode n,String key){return WorkspaceResourceDocuments.string(n,key);}
    private static IllegalStateException invalid(){return new IllegalStateException("workspace.original-command-material-mismatch");}
}
