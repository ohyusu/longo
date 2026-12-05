package io.github.ohyusu.longo.protocol.decode;

import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.*;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Checked against independently constructed Python JSON/SHA-256 fixtures, never writer-generated expectations. */
class ForkCanonicalVectorTest {
    @Test void independentLocalAndPgProfileVectorsKeepBaseCapabilitiesAndExactBytes() throws Exception {
        for (String id : new String[]{"local-owner-session", "pg-session"}) {
            byte[] original=bytes("profile-contract/effective-"+id+".json");
            var base=ProfileReaderV1.readEffective(original,1_048_576);
            var expected=ProfileReaderV1.readEffective(bytes("fork-contract/effective-"+id+"-fork.json"),1_048_576);
            var actual=EffectiveProfile.withSessionForks(base,EffectiveProfile.ForkLimits.standard());
            assertEquals(expected,actual);
            byte[] value=ProfileCodec.encode(actual.value()).bytes();
            assertEquals("sha256:"+HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value)),actual.digest());
            byte[] wrapper=("{\"digest\":\""+actual.digest()+"\",\"value\":"
                    +new String(value,java.nio.charset.StandardCharsets.UTF_8)+"}").getBytes(java.nio.charset.StandardCharsets.UTF_8);
            assertArrayEquals(bytes("fork-contract/effective-"+id+"-fork.json"),wrapper);
            assertTrue(actual.value().limits().memory().isEmpty());
            assertTrue(actual.value().limits().context().isEmpty());
            assertEquals(0,actual.value().limits().session().maxChildSessions());
            assertEquals(base.value().controlRecovery(),actual.value().controlRecovery());
            assertEquals(base.value().retention(),actual.value().retention());
        }
    }
    @Test void independentSourceViewIsReceiptIntegrityNotProtectedMaterialOrContentLookup() throws Exception {
        var source=ForkSource.of(SessionRef.of("source-scope","source-session"),new ForkSessionRequest.Prefix(7),9,0,7);
        byte[] expected=bytes("fork-contract/prefix-source-view.json");
        assertArrayEquals(expected,ForkCodec.sourceView(source).bytes());
        assertEquals("sha256:"+HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(expected)),source.viewRef());
    }
    private static byte[] bytes(String path) throws Exception {
        try(var stream=ForkCanonicalVectorTest.class.getResourceAsStream("/"+path)) { assertNotNull(stream,path);return stream.readAllBytes(); }
    }
}
