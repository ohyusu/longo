package io.github.ohyusu.longo.producthost.delivery;

import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.code.evidence.CodeDigests;
import io.github.ohyusu.longo.code.execution.GitProcessBoundary;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.producthost.evidence.ProductRunEvidenceStore;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class ProductManagedReviewEvidenceTest {
    @TempDir Path temporary;
    @Test void originalBaseReviewFeedsExistingGitDeliveryWithoutALocalTerminalRecord()throws Exception{
        Path repo=Files.createDirectory(temporary.resolve("repo"));git(repo,"init","-b","main");
        Files.writeString(repo.resolve("hello.txt"),"base\n");git(repo,"add",".");commit(repo,"base");String base=git(repo,"rev-parse","HEAD");
        Files.writeString(repo.resolve("hello.txt"),"first turn\n");git(repo,"add",".");commit(repo,"first turn");
        Files.writeString(repo.resolve("hello.txt"),"current session\n");Files.writeString(repo.resolve("added.txt"),"new\n");
        var service=new ProductGitDeliveryService(repo,(s,r)->Optional.empty(),Optional.empty(),AppProtocol.GitDeliveryTargetKind.MANAGED);
        var files=service.reviewFiles(base);assertEquals(List.of("added.txt","hello.txt"),files.stream().map(f->f.evidence().path()).toList());
        var hello=files.get(1);assertEquals(CodeDigests.sha256("base\n"),hello.evidence().baselineDigest());
        assertTrue(hello.patch().contains("-base"));assertTrue(hello.patch().contains("+current session"));
        // Delivery must still refuse an unrelated intervening commit: review uses the original base, not last-Turn evidence.
        var owner=SessionId.of("owner");var key=RunId.of("review");
        var evidence=new ProductDeliveryEvidenceSource.Evidence(files.stream().map(ProductGitDeliveryService.ReviewFile::evidence).toList(),Optional.empty(),"PROJECT_VERIFY_SCRIPT","1".repeat(64),"2".repeat(64));
        var source=(ProductDeliveryEvidenceSource)(s,r)->s.equals(owner)&&r.equals(key)?Optional.of(evidence):Optional.empty();
        var delivery=new ProductGitDeliveryService(repo,source,Optional.empty(),AppProtocol.GitDeliveryTargetKind.MANAGED);
        assertEquals(AppProtocol.GitDeliveryPreviewOutcome.UNAVAILABLE,delivery.preview(new AppProtocol.GitDeliveryPreviewParams("other","review")).outcome());
        assertEquals(AppProtocol.GitDeliveryPreviewOutcome.UNAVAILABLE,delivery.preview(new AppProtocol.GitDeliveryPreviewParams("owner","review")).outcome());
        // A fresh original baseline admits the same evidence seam without creating a Local completed Run.
        var currentBase=git(repo,"rev-parse","HEAD");var reviewed=service.reviewFiles(currentBase);
        var readyEvidence=new ProductDeliveryEvidenceSource.Evidence(reviewed.stream().map(ProductGitDeliveryService.ReviewFile::evidence).toList(),Optional.empty(),"PROJECT_VERIFY_SCRIPT","1".repeat(64),"2".repeat(64));
        var original=new ProductGitDeliveryService(repo,(s,r)->Optional.of(readyEvidence),Optional.empty(),AppProtocol.GitDeliveryTargetKind.MANAGED);
        var preview=original.preview(new AppProtocol.GitDeliveryPreviewParams("owner","review"));assertEquals(AppProtocol.GitDeliveryPreviewOutcome.READY,preview.outcome());
        var request=new AppProtocol.GitDeliveryCommitParams(UUID.randomUUID().toString(),"owner","review",preview.headOid(),preview.treeOid(),preview.previewDigest(),"Reviewed session");
        var result=original.commit(request);assertEquals(AppProtocol.GitDeliveryCommitOutcome.COMMITTED,result.outcome());
        assertEquals(result.receipt(),original.reconcile(request).receipt());
        var store=new ProductRunEvidenceStore(temporary.resolve("state"),repo);assertTrue(store.exactRun(owner,key).isEmpty());
    }
    @Test void reviewHashAndStorageOwnerAreBothRequired()throws Exception{
        Path repo=Files.createDirectory(temporary.resolve("repo"));var store=new ProductRunEvidenceStore(temporary.resolve("state"),repo);
        byte[] bytes="{\"scope\":\"tenant-a\",\"sessionId\":\"same\"}".getBytes(StandardCharsets.UTF_8);
        String ref="sha256:"+CodeDigests.sha256(bytes);var owner=SessionId.of("tenant-a-same");
        store.retainManagedReview(owner,ref,bytes);store.retainManagedReview(owner,ref,bytes);
        assertArrayEquals(bytes,store.managedReview(owner,ref).orElseThrow());
        assertTrue(store.managedReview(SessionId.of("tenant-b-same"),ref).isEmpty());
        assertThrows(IllegalArgumentException.class,()->store.retainManagedReview(owner,"sha256:"+"0".repeat(64),bytes));
        assertTrue(store.exactRun(owner,RunId.of(ref.substring(7))).isEmpty());
    }
    private static void commit(Path repo,String message)throws Exception{git(repo,"-c","user.name=Review Test","-c","user.email=review@example.invalid","commit","-m",message);}
    private static String git(Path root,String...args)throws Exception{
        var command=new ArrayList<String>(List.of("git","-C",root.toString()));command.addAll(List.of(args));var builder=new ProcessBuilder(command).redirectErrorStream(true);GitProcessBoundary.isolate(builder);
        var process=builder.start();String out=new String(process.getInputStream().readAllBytes(),StandardCharsets.UTF_8);assertEquals(0,process.waitFor(),out);return out.strip();
    }
}
