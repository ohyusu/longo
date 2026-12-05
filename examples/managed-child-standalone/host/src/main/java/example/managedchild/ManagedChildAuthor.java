package example.managedchild;

import io.github.ohyusu.longo.durable.material.ScopeContext;
import io.github.ohyusu.longo.service.application.ManagedApplicationFactory;
import io.github.ohyusu.longo.service.application.ManagedApplications;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.Arrays;

/** Application-owned entry over the public preparation, inspection and opening APIs. */
public final class ManagedChildAuthor {
    private ManagedChildAuthor() {}

    public static void main(String[] args) throws Exception {
        if (args.length < 3) throw new IllegalArgumentException(
                "CONTROL_DIRECTORY prepare[-children] DEFINITION NEW_BUNDLE | inspect BUNDLE | open-check BUNDLE CREDENTIAL_FILE | serve-children HOST_CONFIG | admin-install INSTALL_CONFIG");
        Path controls=Path.of(args[0]);
        if (!Files.isDirectory(controls,LinkOption.NOFOLLOW_LINKS)) throw new IllegalArgumentException("Existing control directory required");
        var factory=new ChildApplicationFactory(controls.resolve("provider-entries"));
        if (args[1].equals("open-check")) {
            if (args.length!=4) throw new IllegalArgumentException("Exact open-check arguments required");
            var original=ManagedApplications.load(factory,Path.of(args[2]));
            Path file=Path.of(args[3]);
            if (!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS)) throw new IllegalArgumentException("Regular credential file required");
            String token;
            try(var input=Files.newInputStream(file,LinkOption.NOFOLLOW_LINKS)) {
                byte[] bytes=input.readNBytes(16385);
                if(bytes.length>16384)throw new IllegalArgumentException("Credential size exceeded");
                token=new String(bytes,StandardCharsets.UTF_8).strip();
            }
            if(token.isBlank())throw new IllegalArgumentException("Nonempty credential required");
            ManagedApplicationFactory.Credentials credentials=ref->{
                if(!ref.equals(ChildApplicationFactory.CREDENTIAL))throw new IllegalArgumentException("Undeclared credential");
                return token;
            };
            try(var opened=ManagedApplications.open(original,factory,credentials,
                    new ScopeContext("child-source","child-tenant","child-application"))) {
                System.out.println("OPENED "+original.releaseRef()+"; no model invocation or database access");
            }
            return;
        }
        if(!args[1].equals("prepare")&&!args[1].equals("prepare-children")&&!args[1].equals("inspect")
                &&!args[1].equals("serve-children")&&!args[1].equals("admin-install"))
            throw new IllegalArgumentException("Unsupported Child author command");
        ManagedApplications.run(Arrays.copyOfRange(args,1,args.length),factory);
    }
}
