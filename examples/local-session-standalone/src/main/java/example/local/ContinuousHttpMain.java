package example.local;

import io.github.ohyusu.longo.api.wire.CommandIntentInput;
import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.client.AgentClient;
import io.github.ohyusu.longo.client.ClientOptions;
import io.github.ohyusu.longo.http.SessionPrincipal;
import io.github.ohyusu.longo.http.SessionHttpServer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;

public final class ContinuousHttpMain {
    private ContinuousHttpMain() {}
    public static void main(String[] args) throws Exception {
        String token = UUID.randomUUID().toString();
        var actor = new CommandIntentInput.IntentActor("continuous-consumer", "user", CommandIntentInput.ActorKind.HUMAN);
        var principal = new SessionPrincipal("consumer-tenant", "consumer-application", actor, "sha256:" + "a".repeat(64),
                Set.of(SessionPrincipal.Permission.CREATE_SESSION, SessionPrincipal.Permission.SUBMIT, SessionPrincipal.Permission.READ,
                        SessionPrincipal.Permission.CANCEL_TURN, SessionPrincipal.Permission.CLOSE_NEW_WORK, SessionPrincipal.Permission.SEAL_COMMANDS));
        try (ObservationHost host = new ObservationHost();
                SessionHttpServer server = SessionHttpServer.localV1(host.agent,
                        supplied -> supplied.equals(token) ? Optional.of(principal) : Optional.empty(),
                        "consumer-tenant", "consumer-application", 0, 8, 32);
                AgentClient client = AgentClient.open(ClientOptions.of(server.uri(), () -> token, "continuous-consumer", "user",
                        ClientOptions.ActorKind.HUMAN, Duration.ofSeconds(15), 4_194_304, 1_048_576))) {
            var result = new TreeMap<String,Object>(ContinuousObservationScenario.run(client, host));
            result.put("driver", "HTTP");
            System.out.println(new String(InternalMaterialCodec.encode(result, 262144).bytes(), StandardCharsets.UTF_8));
        }
    }
}
