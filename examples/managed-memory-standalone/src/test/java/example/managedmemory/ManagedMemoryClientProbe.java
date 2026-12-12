package example.managedmemory;

import java.util.Map;
import java.util.TreeMap;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Run alongside the standalone public client. No service or database is required. */
public final class ManagedMemoryClientProbe {
    private ManagedMemoryClientProbe() {}

    public static void main(String[] args) {
        var files = new TreeMap<String, String>();
        for (int i = 1; i <= 4; i++) {
            files.put("request-%06d.json".formatted(i), "a".repeat(64));
            files.put("response-%06d.json".formatted(i), "b".repeat(64));
        }
        JsonNode exercise = JsonMapper.builder().build().valueToTree(Map.of(
                "schema", "example.managed-memory-result/1", "passed", true, "providerFiles", files));
        ManagedMemoryClient.verifyProviderFiles(exercise, files);
        files.put("request-000005.json", "c".repeat(64));
        reject(exercise, files);
        files.remove("request-000005.json");
        files.put("response-000001.json", "d".repeat(64));
        reject(exercise, files);
        System.out.println("PASS exercise files retained, extra request and replaced response rejected");
    }

    private static void reject(JsonNode exercise, Map<String, String> files) {
        try { ManagedMemoryClient.verifyProviderFiles(exercise, files); }
        catch (IllegalStateException rejected) {
            if ("PROVIDER_FILES_CHANGED_DURING_RESTART".equals(rejected.getMessage())) return;
            throw rejected;
        }
        throw new AssertionError("Restart changed the original provider files");
    }
}
