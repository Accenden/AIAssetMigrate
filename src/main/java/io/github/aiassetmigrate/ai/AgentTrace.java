package io.github.aiassetmigrate.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.ContextKey;
import io.opentelemetry.context.Scope;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;

/** Observes the custom HTTP model adapter and the application's own tool calls. */
public final class AgentTrace {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final ContextKey<Tracer> TRACER = ContextKey.named("aiassetmigrate.tracer");

    private AgentTrace() {}

    public static Scope activate(Tracer tracer) {
        return Context.current().with(TRACER, tracer).makeCurrent();
    }

    public static LLMClient observe(LLMClient model) {
        return new LLMClient() {
            @Override public String description() { return model.description(); }

            @Override public JsonNode generate(String prompt) throws AiException {
                Tracer tracer = Context.current().get(TRACER);
                if (tracer == null) return model.generate(prompt);
                Span span = tracer.spanBuilder("chat").startSpan();
                try (Scope ignored = span.makeCurrent()) {
                    span.setAttribute("gen_ai.operation.name", "chat");
                    span.setAttribute("gen_ai.input.messages", messages("user", prompt));
                    JsonNode reply = model.generate(prompt);
                    span.setAttribute("gen_ai.output.messages", messages("assistant", reply.toString()));
                    span.setStatus(StatusCode.OK);
                    return reply;
                } catch (AiException | RuntimeException e) {
                    span.setStatus(StatusCode.ERROR);
                    throw e;
                } finally {
                    span.end();
                }
            }
        };
    }

    private static String messages(String role, String content) {
        return JSON.valueToTree(List.of(Map.of("role", role, "content", content))).toString();
    }

    public static <T> T tool(String name, Map<String, String> arguments, Supplier<T> call, Function<T, String> result) {
        Tracer tracer = Context.current().get(TRACER);
        if (tracer == null) return call.get();
        Span span = tracer.spanBuilder("execute_tool " + name).startSpan();
        try (Scope ignored = span.makeCurrent()) {
            span.setAttribute("gen_ai.operation.name", "execute_tool");
            span.setAttribute("gen_ai.tool.name", name);
            span.setAttribute("gen_ai.tool.call.arguments", JSON.valueToTree(arguments).toString());
            T value = call.get();
            span.setAttribute("gen_ai.tool.call.result", result.apply(value));
            span.setStatus(StatusCode.OK);
            return value;
        } catch (RuntimeException e) {
            span.setStatus(StatusCode.ERROR);
            throw e;
        } finally {
            span.end();
        }
    }
}
