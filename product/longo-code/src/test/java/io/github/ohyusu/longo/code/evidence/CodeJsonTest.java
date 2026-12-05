package io.github.ohyusu.longo.code.evidence;

import java.util.List;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CodeJsonTest {
    @Test
    void acceptsExactlyOneObject() {
        assertThat(CodeJson.object("{\"path\":\"a\"}\n").get("path").stringValue()).isEqualTo("a");
        for (String invalid : List.of("{}", "{\"path\":\"a\",\"path\":\"b\"}", "{\"path\":\"a\"} {}",
                "{\"path\":\"a\"} null", "{\"path\":\"a\"} []", "{\"path\":\"a\"} invalid", "[]", "null")) {
            if (invalid.equals("{}")) {
                assertThat(CodeJson.object(invalid).isObject()).isTrue();
            } else {
                assertThatThrownBy(() -> CodeJson.object(invalid)).as(invalid)
                    .isInstanceOf(IllegalArgumentException.class);
            }
        }
    }
}
