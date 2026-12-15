package io.github.aiassetmigrate.cli;

import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import io.github.aiassetmigrate.ai.AIEngine;
import io.github.aiassetmigrate.ai.AgentTrace;
import io.github.aiassetmigrate.ai.LLMClient;
import io.github.aiassetmigrate.ai.OpenAIAdapter;
import io.github.aiassetmigrate.application.DefaultAssetManager;
import io.github.aiassetmigrate.auth.AccountSession;
import io.github.aiassetmigrate.auth.AccountStore;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** A fresh inventory, model and conversation for each JSON-lines process. */
public final class EvalSession {
    private static final ObjectMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();

    private EvalSession() {}

    public static void main(String[] args) {
        try {
            String bridge = System.getenv("AAM_MODEL_DIR");
            LLMClient model = bridge == null
                    ? OpenAIAdapter.forSession(AccountSession.forStore(AccountStore.forCurrentUser()))
                    : new ModelBridge(Path.of(bridge));
            Path workspace = Path.of("").toAbsolutePath();
            Path source = workspace.resolve("assets");
            if (bridge == null) {
                Path root = workspace.endsWith("course-demo") ? workspace.getParent() : workspace;
                source = root.resolve("test-env/samples/clean");
            }
            Path session = bridge == null ? Files.createTempDirectory("aam-case-")
                    : Files.createTempDirectory(workspace, "aam-case-");
            try (var manager = new DefaultAssetManager(session.resolve("state"));
                 var in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
                 var out = new PrintWriter(System.out, true, StandardCharsets.UTF_8)) {
                UUID project = manager.importAssets(source).snapshot().project().id();
                Path output = bridge == null ? Files.createDirectory(session.resolve("output")) : workspace.resolve("output");
                run(in, out, manager, project, output, model);
            } finally {
                try (var paths = Files.walk(session)) {
                    for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
                }
            }
        } catch (Exception e) {
            System.err.println("Evaluation failed. Check the model connection, sample assets and input format.");
            System.exit(1);
        }
    }

    static void run(BufferedReader in, PrintWriter out, DefaultAssetManager manager, UUID project,
                    Path output, LLMClient client) throws IOException {
        List<AIEngine.Turn> history = new ArrayList<>();
        LLMClient model = AgentTrace.observe(client);
        String line;
        while ((line = in.readLine()) != null) {
            JsonNode input = JSON.readTree(line);
            JsonNode id = input.path("id");
            JsonNode question = input.path("input");
            if (!id.isTextual() || id.asText().isBlank() || !question.isTextual()) {
                throw new IOException("Expected a string id and text input");
            }
            String request = question.textValue();
            String answer;
            boolean exported;
            try (var trace = new EvalTrace(input.path("otlp"))) {
                if (request.isBlank() || request.length() > AIEngine.MAX_REQUEST_LENGTH) {
                    answer = "Please enter a request of 1 to " + AIEngine.MAX_REQUEST_LENGTH + " characters.";
                } else {
                    var result = manager.command(project, request, model, history, Optional.of(output));
                    if (result.findings().stream().anyMatch(f -> f.code().equals("AI_UNAVAILABLE"))) {
                        throw new IOException("Model unavailable");
                    }
                    var text = new StringWriter();
                    AgentCommand.print(new PrintWriter(text), result);
                    answer = text.toString().stripTrailing();
                    history.add(new AIEngine.Turn(request, result.message()));
                }
                exported = trace.delivered();
            }
            out.println(JSON.createObjectNode().put("id", id.asText()).put("output", answer)
                    .put("telemetry_export_ok", exported));
            if (out.checkError()) throw new IOException("Response pipe closed");
        }
    }
}
