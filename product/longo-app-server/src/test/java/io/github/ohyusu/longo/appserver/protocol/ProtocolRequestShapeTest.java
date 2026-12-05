package io.github.ohyusu.longo.appserver.protocol;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

class ProtocolRequestShapeTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Test
    void requiresCompleteCapabilitiesAndRejectsUnknownNestedFields() {
        ObjectNode valid = params(new AppProtocol.InitializeParams("2", "shape-test",
                new AppProtocol.ClientCapabilities(true, false, false, true, true)));
        AppProtocol.InitializeParams decoded = read("initialize", valid, AppProtocol.InitializeParams.class);
        assertThat(decoded.capabilities().questionRequests()).isFalse();
        for (String name : List.of("assistantDeltas", "approvalRequests", "questionRequests",
                "artifactRanges", "workspaceDiffPages")) {
            ObjectNode missing = valid.deepCopy();
            ((ObjectNode) missing.get("capabilities")).remove(name);
            invalid("initialize", missing, AppProtocol.InitializeParams.class);
        }
        ObjectNode unknown = valid.deepCopy();
        ((ObjectNode) unknown.get("capabilities")).put("typoCapability", true);
        invalid("initialize", unknown, AppProtocol.InitializeParams.class);
    }

    @Test
    void acceptsAnOmittedOrExactWorkspaceInTaskSearch() {
        String method = "project/taskSearch";
        var type = AppProtocol.ProjectTaskSearchParams.class;
        ObjectNode global = params(new AppProtocol.ProjectTaskSearchParams("invoice", 1, false));
        assertThat(global.has("workspacePath")).isFalse();
        assertThat(read(method, global, type).workspacePath()).isEmpty();
        ObjectNode scoped = global.deepCopy().put("workspacePath", "/Shop/One");
        assertThat(read(method, scoped, type).workspacePath()).contains("/Shop/One");
        invalid(method, scoped.deepCopy().putNull("workspacePath"), type);
        invalid(method, scoped.deepCopy().put("workspacePath", " /Shop/One"), type);
        invalid(method, scoped.deepCopy().put("workspacePath", ""), type);
        invalid(method, scoped.deepCopy().put("workspacePath", 12), type);
        invalid(method, scoped.deepCopy().put("workspaceTypo", "ignored"), type);
        scoped.remove("limit");
        invalid(method, scoped, type);
    }

    @Test
    void requiresCompleteMutationPreferencesBeforeDefaultValuesCanBeWritten() {
        ObjectNode valid = update();
        AppProtocol.ProductStateUpdateParams decoded =
                read("product/state/update", valid, AppProtocol.ProductStateUpdateParams.class);
        assertThat(decoded.expectedRevision()).isZero();
        assertThat(decoded.preferences().notifyWhenUnfocused()).isTrue();
        assertThat(decoded.preferences().locale()).isEmpty();
        ObjectNode missing = valid.deepCopy();
        ((ObjectNode) missing.get("preferences")).remove("notifyWhenUnfocused");
        invalid("product/state/update", missing, AppProtocol.ProductStateUpdateParams.class);
        ObjectNode unknown = valid.deepCopy();
        ((ObjectNode) unknown.get("draft")).put("unknownDraftFact", true);
        invalid("product/state/update", unknown, AppProtocol.ProductStateUpdateParams.class);
    }

    @Test
    void rejectsScalarCoercionInsteadOfChangingTheDeclaredWireTypes() {
        ObjectNode valid = update();
        ObjectNode revision = valid.deepCopy();
        revision.put("expectedRevision", "0");
        invalid("product/state/update", revision, AppProtocol.ProductStateUpdateParams.class);
        for (String value : List.of("\"false\"", "0", "1", "null")) {
            ObjectNode changed = valid.deepCopy();
            ((ObjectNode) changed.get("preferences")).set("notifyWhenUnfocused", JSON.readTree(value));
            invalid("product/state/update", changed, AppProtocol.ProductStateUpdateParams.class);
        }
        for (String value : List.of("1", "1.5", "true")) {
            ObjectNode changed = valid.deepCopy();
            ((ObjectNode) changed.get("preferences")).set("locale", JSON.readTree(value));
            invalid("product/state/update", changed, AppProtocol.ProductStateUpdateParams.class);
        }
        for (String value : List.of("\"240\"", "240.5")) {
            ObjectNode changed = valid.deepCopy();
            ((ObjectNode) changed.get("preferences")).set("sessionWidth", JSON.readTree(value));
            invalid("product/state/update", changed, AppProtocol.ProductStateUpdateParams.class);
        }
        for (String value : List.of("0", "\"0\"")) {
            ObjectNode changed = valid.deepCopy();
            ((ObjectNode) changed.get("preferences")).set("theme", JSON.readTree(value));
            invalid("product/state/update", changed, AppProtocol.ProductStateUpdateParams.class);
        }
        ObjectNode metadata = valid.deepCopy();
        ((ObjectNode) metadata.get("draft").get("metadata")).put("label", 42);
        invalid("product/state/update", metadata, AppProtocol.ProductStateUpdateParams.class);
        ObjectNode initialize = params(new AppProtocol.InitializeParams("2", "shape-test",
                new AppProtocol.ClientCapabilities(false, false, false, false, false)));
        initialize.put("protocolVersion", 2);
        invalid("initialize", initialize, AppProtocol.InitializeParams.class);
    }

    @Test
    void preservesOriginalSessionJsonValuesForTheOriginalAuthorityReader() {
        Map<String, Object> original = new LinkedHashMap<>();
        original.put("nullable", null);
        original.put("number", 1.25);
        original.put("nested", Arrays.asList(null, false, 0, Map.of("exact", "unchanged")));
        ObjectNode valid = params(new AppSessionProtocol.SessionOutputsParams(original, Map.of(), 1, 1024));
        AppSessionProtocol.SessionOutputsParams decoded =
                read("turn/outputs", valid, AppSessionProtocol.SessionOutputsParams.class);
        assertThat(decoded.originalTurn()).containsKey("nullable");
        assertThat(decoded.originalTurn().get("nullable")).isNull();
        assertThat(decoded.originalTurn()).isEqualTo(original);
        assertThat(decoded.previousPage()).isEmpty();
    }

    private static ObjectNode update() {
        var preferences = new AppProtocol.ProductUiPreferences(AppProtocol.ProductTheme.SYSTEM, "", true, 240, 400,
                AppProtocol.ProductDetailTab.CHANGES, AppProtocol.ProductTranscriptMode.NORMAL);
        var draft = new AppProtocol.ProductPromptDraft(1, List.of(), List.of(), Map.of());
        return params(new AppProtocol.ProductStateUpdateParams(0, "", preferences, draft));
    }

    private static ObjectNode params(Object value) {
        return JSON.valueToTree(value);
    }

    private static <T> T read(String method, JsonNode params, Class<T> type) {
        byte[] frame = JSON.writeValueAsString(Map.of("jsonrpc", "2.0", "id", "shape-request",
                "method", method, "params", params)).getBytes(StandardCharsets.UTF_8);
        return ProtocolJson.params(ProtocolJson.request(frame), type);
    }

    private static void invalid(String method, JsonNode params, Class<?> type) {
        ProtocolJson.ProtocolFailure failure = catchThrowableOfType(ProtocolJson.ProtocolFailure.class,
                () -> read(method, params, type));
        assertThat(failure).isNotNull();
        assertThat(failure.reason()).isEqualTo(AppProtocol.AppErrorReason.INVALID_PARAMS);
        assertThat(failure.requestId()).isEqualTo("shape-request");
    }
}
