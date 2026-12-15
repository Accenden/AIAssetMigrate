package io.github.aiassetmigrate.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.aiassetmigrate.ai.AIEngine;
import io.github.aiassetmigrate.ai.LLMClient;
import io.github.aiassetmigrate.application.DefaultAssetManager;
import io.github.aiassetmigrate.domain.PlanStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringReader;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class EvalSessionTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    @TempDir Path directory;
    private final ArrayDeque<JsonNode> replies = new ArrayDeque<>();
    private final List<String> prompts = new ArrayList<>();
    private final LLMClient model = new LLMClient() {
        @Override public String description() { return "test"; }
        @Override public JsonNode generate(String prompt) throws AiException {
            prompts.add(prompt);
            if (replies.isEmpty()) throw new AiException(AiException.Reason.UNAVAILABLE, "offline");
            return replies.remove();
        }
    };

    private String input(String id, String text) {
        return JSON.createObjectNode().put("id", id).put("input", text)
                .set("otlp", JSON.createObjectNode().put("OTEL_EXPORTER_OTLP_TRACES_HEADERS", "secret-marker"))
                .toString() + "\n";
    }

    private List<JsonNode> run(String lines) throws Exception {
        var buffer = new StringWriter();
        Path output = Files.createDirectories(directory.resolve("output"));
        try (var manager = new DefaultAssetManager(directory.resolve("state"))) {
            var project = manager.importAssets(Path.of("test-env/samples/clean").toAbsolutePath()).snapshot().project();
            EvalSession.run(new BufferedReader(new StringReader(lines)), new PrintWriter(buffer),
                    manager, project.id(), output, model);
        }
        List<JsonNode> answers = new ArrayList<>();
        for (String line : buffer.toString().lines().toList()) answers.add(JSON.readTree(line));
        return answers;
    }

    @Test void matchesIdsAndKeepsOnlyConversationDataAcrossTurns() throws Exception {
        replies.add(JSON.readTree("""
                {"action":"SHOW_INVENTORY"}
                """));
        replies.add(JSON.readTree("""
                {"action":"LIST_TARGETS"}
                """));
        var answers = run(input("α-01", "Inventory?\nPlease.") + input("002", "What targets can I use?"));
        assertEquals(2, answers.size());
        assertEquals("α-01", answers.getFirst().get("id").asText());
        assertEquals("002", answers.getLast().get("id").asText());
        String firstReply = answers.getFirst().get("output").asText();
        assertTrue(firstReply.contains("8 asset(s) - 3 MODEL, 2 MATERIAL, 3 TEXTURE"), firstReply);
        assertTrue(firstReply.contains("Supported targets: godot 4.3, unity 6000.0."), firstReply);
        assertTrue(answers.getLast().get("output").asText().contains("godot 4.3"));
        assertTrue(prompts.getLast().contains("8 asset(s)"));
        assertTrue(prompts.stream().noneMatch(p -> p.contains("secret-marker")));
        assertTrue(answers.stream().allMatch(a -> a.get("telemetry_export_ok").isBoolean()
                && !a.get("telemetry_export_ok").booleanValue()));
    }

    @Test void draftPersistsButOutOfScopePathsAndApprovalAreRejected() throws Exception {
        Path output = directory.resolve("output");
        var draft = JSON.createObjectNode().put("action", "CREATE_PLAN");
        var parameters = draft.putObject("parameters").put("target", "godot").put("version", "4.3");
        parameters.put("output", directory.toString());
        replies.add(draft.deepCopy());
        parameters.put("output", output.toString());
        replies.add(draft);
        replies.add(JSON.createObjectNode().put("action", "APPROVE"));
        var answers = run(input("1", "Use another folder") + input("2", "Use the allowed folder")
                + input("3", "Approve that draft"));
        assertTrue(answers.getFirst().get("output").asText().contains("Only " + output));
        String answer = answers.get(1).get("output").asText();
        assertTrue(answer.startsWith("Draft plan "), answer);
        UUID id = UUID.fromString(answer.split(" ")[2]);
        assertTrue(prompts.getLast().contains(id.toString()));
        assertTrue(answers.getLast().get("output").asText().contains("AI_OUTPUT_REJECTED"));
        try (var manager = new DefaultAssetManager(directory.resolve("state"));
             var entries = Files.list(output)) {
            assertEquals(PlanStatus.DRAFT, manager.loadPlan(id).status());
            assertEquals(0, entries.count());
        }
    }

    @Test void invalidLengthsReturnOneReplyEachAndBoundaryReachesAgent() throws Exception {
        replies.add(JSON.createObjectNode().put("action", "HISTORY"));
        String limit = "x".repeat(AIEngine.MAX_REQUEST_LENGTH);
        var answers = run(input("1", " ") + input("2", limit + "x") + input("3", limit));
        assertEquals(3, answers.size());
        assertEquals(1, prompts.size());
        assertTrue(answers.getLast().get("output").asText().contains("No validation history"));
    }

    @Test void stopsOnBadProtocolOrUnavailableModel() {
        assertThrows(IOException.class, () -> run("{invalid}\n"));
        assertThrows(IOException.class, () -> run("{\"input\":\"missing id\"}\n"));
        assertThrows(IOException.class, () -> run(input("1", "Show inventory")));
    }

    @Test void hostBridgePreservesJsonAndPropagatesSanitizedFailures() throws Exception {
        replies.add(JSON.createObjectNode().put("action", "HISTORY"));
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var host = executor.submit(() -> {
                ModelBridge.serve(directory, model);
                return null;
            });
            try {
                for (int i = 0; i < 100 && !Files.exists(directory.resolve("ready")); i++) Thread.sleep(20);
                var client = new ModelBridge(directory);
                assertEquals("HISTORY", client.generate("first\nquery").get("action").asText());
                var error = assertThrows(LLMClient.AiException.class, () -> client.generate("second"));
                assertEquals(LLMClient.AiException.Reason.UNAVAILABLE, error.reason());
            } finally {
                Files.createFile(directory.resolve("stop"));
                host.get(3, TimeUnit.SECONDS);
            }
        }
        assertEquals(List.of("first\nquery", "second"), prompts);
    }
}
