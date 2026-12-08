import com.openai.core.ObjectMappers;
import com.openai.models.responses.ResponseOutputText;

class OpenAiConsumer {
    public static void main(String[] args) throws Exception {
        var mapper = ObjectMappers.jsonMapper();
        var output = mapper.readValue(
            "{\"type\":\"output_text\",\"text\":\"ready\",\"annotations\":[]}", ResponseOutputText.class);
        var serialized = mapper.readTree(mapper.writeValueAsBytes(output));
        if (!"ready".equals(output.text()) || !"ready".equals(serialized.path("text").asText())) {
            throw new AssertionError("OpenAI response text did not round-trip through the SDK mapper");
        }
    }
}
