package io.github.aiassetmigrate.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.aiassetmigrate.ai.LLMClient;
import io.github.aiassetmigrate.ai.OpenAIAdapter;
import io.github.aiassetmigrate.auth.AccountSession;
import io.github.aiassetmigrate.auth.AccountStore;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;

/**
 * One request at a time through a private directory mounted for a single container.
 * Only the host opens the Windows account store. Publish complete files by rename.
 */
public final class ModelBridge implements LLMClient {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final Path directory;
    private final String description;
    private int sequence;

    ModelBridge(Path directory) throws IOException {
        this.directory = directory;
        this.description = Files.readString(directory.resolve("ready"));
    }

    @Override public String description() { return description; }

    @Override public JsonNode generate(String prompt) throws AiException {
        int id = ++sequence;
        try {
            publish(directory, "request-" + id, prompt);
            Path reply = directory.resolve("reply-" + id);
            long start = System.nanoTime();
            while (!Files.isRegularFile(reply, LinkOption.NOFOLLOW_LINKS)) {
                if (System.nanoTime() - start > Duration.ofSeconds(105).toNanos()) {
                    throw new AiException(AiException.Reason.UNAVAILABLE, "Host model timed out");
                }
                Thread.sleep(50);
            }
            JsonNode response = JSON.readTree(Files.readString(reply));
            Files.delete(reply);
            if (response.has("error")) {
                throw new AiException(AiException.Reason.valueOf(response.get("error").asText()), "Host model failed");
            }
            return response.required("result");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AiException(AiException.Reason.INTERRUPTED, "Host model interrupted");
        } catch (IOException | IllegalArgumentException e) {
            throw new AiException(AiException.Reason.UNAVAILABLE, "Cannot read the host model reply");
        }
    }

    private static void publish(Path directory, String name, String body) throws IOException {
        Path temporary = Files.createTempFile(directory, "message-", ".tmp");
        Files.writeString(temporary, body);
        Files.move(temporary, directory.resolve(name), StandardCopyOption.ATOMIC_MOVE);
    }

    /** Launched by run.py on the host. The parent owns and cleans up the directory. */
    public static void main(String[] args) {
        try {
            Path directory = Path.of(args[0]);
            LLMClient model = OpenAIAdapter.forSession(AccountSession.forStore(AccountStore.forCurrentUser()));
            serve(directory, model);
        } catch (Exception e) {
            System.err.println("Model bridge failed. Check 'auth status', the selected model and the temporary folder.");
            System.exit(1);
        }
    }

    static void serve(Path directory, LLMClient model) throws IOException, InterruptedException {
        publish(directory, "ready", model.description());
        int id = 1;
        while (Files.isDirectory(directory) && !Files.exists(directory.resolve("stop"))) {
            Path request = directory.resolve("request-" + id);
            if (!Files.isRegularFile(request, LinkOption.NOFOLLOW_LINKS)) {
                Thread.sleep(50);
                continue;
            }
            String prompt = Files.readString(request);
            Files.delete(request);
            var reply = JSON.createObjectNode();
            try {
                reply.set("result", model.generate(prompt));
            } catch (AiException e) {
                reply.put("error", e.reason().name());
            }
            publish(directory, "reply-" + id, reply.toString());
            id++;
        }
    }
}
