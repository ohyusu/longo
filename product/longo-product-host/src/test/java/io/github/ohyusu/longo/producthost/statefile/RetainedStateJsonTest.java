package io.github.ohyusu.longo.producthost.statefile;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RetainedStateJsonTest {
    private static final JsonMapper JSON = RetainedStateJson.mapper();
    @TempDir
    Path root;

    @Test
    void pathEncodingIsStableBeforeAndAfterDirectoryCreation() throws Exception {
        Path path = root.resolve("retained").resolve("execution-control");
        var state = new State(true, 7, path, Map.of("z", "last", "a", "first"));
        String before = JSON.writeValueAsString(state);
        assertThat(JSON.readTree(before).path("directory").asString()).isEqualTo(path.toString());
        Files.createDirectories(path);
        assertThat(JSON.writeValueAsString(state)).isEqualTo(before);
        assertThat(JSON.readValue(before, State.class)).isEqualTo(state);
    }

    @Test
    void mapInsertionOrderDoesNotChangeRetainedBytes() {
        Map<String, String> first = new LinkedHashMap<>();
        first.put("a", "first");
        first.put("z", "last");
        Map<String, String> reverse = new LinkedHashMap<>();
        reverse.put("z", "last");
        reverse.put("a", "first");
        assertThat(JSON.writeValueAsBytes(new State(true, 7, root, first)))
            .isEqualTo(JSON.writeValueAsBytes(new State(true, 7, root, reverse)));
    }

    @Test
    void duplicateUnknownAndMissingPropertiesCannotBecomeValidState() {
        for (String document :
                new String[] {"{\"attempted\":true,\"attempted\":false,\"version\":1,\"directory\":"
                + "\"/tmp\",\"facts\":{}}",
                "{\"attempted\":true,\"version\":1,\"directory\":\"/tmp\",\"facts\":{},"
                + "\"unknown\":false}", "{\"version\":1,\"directory\":\"/tmp\",\"facts\":{}}"}) {
            assertThatThrownBy(() -> JSON.readValue(document, State.class)).isInstanceOf(RuntimeException.class);
        }
    }

    @Test
    void nullAndScalarCoercionsCannotAlterOwnershipFlagsOrVersions() {
        for (String document :
                new String[] {"{\"attempted\":null,\"version\":1,\"directory\":\"/tmp\","
                + "\"facts\":{}}",
                "{\"attempted\":\"false\",\"version\":1,\"directory\":"
                + "\"/tmp\",\"facts\":{}}",
                "{\"attempted\":0,\"version\":1,\"directory\":\"/tmp\",\"facts\":{}}",
                "{\"attempted\":true,\"version\":null,\"directory\":\"/tmp\",\"facts\":{}}",
                "{\"attempted\":true,\"version\":1.9,\"directory\":\"/tmp\",\"facts\":{}}",
                "{\"attempted\":true,\"version\":\"1\",\"directory\":\"/tmp\",\"facts\":{}}"}) {
            assertThatThrownBy(() -> JSON.readValue(document, State.class)).isInstanceOf(RuntimeException.class);
        }
    }

    @Test
    void acceptsTheSameObjectShapeWithExactBooleanAndIntegerValues() {
        String document = """
                {"attempted":false,"version":1,"directory":"/tmp","facts":{}}""";
        assertThat(JSON.readValue(document, State.class))
            .isEqualTo(new State(false, 1, Path.of("/tmp"), Map.of()));
    }

    @Test
    void rejectsAnAdditionalDocumentOrTrailingNonJsonContent() {
        String valid = JSON.writeValueAsString(new State(true, 1, root, Map.of()));
        for (String suffix : new String[] {" {}", " null", " []", " invalid"}) {
            assertThatThrownBy(() -> JSON.readTree(valid + suffix)).isInstanceOf(RuntimeException.class);
            assertThatThrownBy(() -> JSON.readValue(valid + suffix, State.class)).isInstanceOf(RuntimeException.class);
        }
        assertThat(JSON.readValue(valid + "\n", State.class)).isEqualTo(new State(true, 1, root, Map.of()));
    }

    private record State(boolean attempted, int version, Path directory, Map<String, String> facts) {}
}
