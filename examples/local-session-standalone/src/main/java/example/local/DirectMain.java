package example.local;

import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import java.nio.charset.StandardCharsets;
import java.util.TreeMap;

public final class DirectMain {
    private DirectMain() {}
    public static void main(String[] args) throws Exception {
        for (String forbidden : new String[]{"io.github.ohyusu.longo.http.SessionHttpServer",
                "io.github.ohyusu.longo.client.AgentClient", "org.postgresql.Driver", "com.mysql.cj.jdbc.Driver"}) {
            try { Class.forName(forbidden, false, DirectMain.class.getClassLoader()); throw new IllegalStateException("Forbidden direct dependency present: " + forbidden); }
            catch (ClassNotFoundException expected) { /* Exact direct classpath intentionally omits transport/database code. */ }
        }
        try (LocalHost host = new LocalHost()) {
            var result = new TreeMap<String,Object>(SessionScenario.run(host.agent.sessionAccess(), host));
            result.put("driver", "DIRECT");
            System.out.println(new String(InternalMaterialCodec.encode(result, 262144).bytes(), StandardCharsets.UTF_8));
        }
    }
}
