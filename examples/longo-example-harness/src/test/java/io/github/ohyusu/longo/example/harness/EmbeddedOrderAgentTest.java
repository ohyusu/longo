package io.github.ohyusu.longo.example.harness;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertThrows;

class EmbeddedOrderAgentTest {
    @Test
    void runsTwoTurnsWithoutServiceOrCompileFlow() throws Exception {
        assertThrows(ClassNotFoundException.class, () -> Class.forName(
                "io.github.ohyusu.longo.cli.LongoCli"));
        assertThrows(ClassNotFoundException.class, () -> Class.forName(
                "io.github.ohyusu.longo.http.SessionHttpServer"));
        EmbeddedOrderAgent.main(new String[0]);
    }
}
