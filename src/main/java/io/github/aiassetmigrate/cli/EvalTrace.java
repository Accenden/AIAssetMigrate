package io.github.aiassetmigrate.cli;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.aiassetmigrate.ai.AgentTrace;
import io.opentelemetry.context.Scope;
import io.opentelemetry.exporter.otlp.http.trace.OtlpHttpSpanExporter;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;

import java.time.Duration;
import java.util.Collection;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;

/** One KUMA receiver lease per input. Missing or failed export must never replace the answer. */
final class EvalTrace implements AutoCloseable {
    private final Collection<CompletableResultCode> exports = new ConcurrentLinkedQueue<>();
    private final SdkTracerProvider provider;
    private final Scope scope;

    EvalTrace(JsonNode settings) {
        String endpoint = settings.path("OTEL_EXPORTER_OTLP_TRACES_ENDPOINT").asText();
        String headers = settings.path("OTEL_EXPORTER_OTLP_TRACES_HEADERS").asText();
        String protocol = settings.path("OTEL_EXPORTER_OTLP_TRACES_PROTOCOL").asText();
        SdkTracerProvider active = null;
        if (endpoint.matches("http://127\\.0\\.0\\.1:[0-9]{1,5}/v1/traces")
                && headers.matches("Authorization=Bearer [A-Za-z0-9_-]+") && protocol.equals("http/protobuf")) {
            try {
                var exporter = OtlpHttpSpanExporter.builder().setEndpoint(endpoint)
                        .addHeader("Authorization", headers.substring("Authorization=".length()))
                        .setTimeout(Duration.ofSeconds(3)).build();
                active = SdkTracerProvider.builder()
                        .addSpanProcessor(SimpleSpanProcessor.create(new CheckedExporter(exporter))).build();
            } catch (RuntimeException e) {
                System.err.println("Trace receiver setup failed.");
            }
        }
        provider = active;
        scope = provider == null ? null : AgentTrace.activate(provider.get("aiassetmigrate"));
    }

    boolean delivered() {
        return provider != null && !exports.isEmpty()
                && provider.forceFlush().join(4, TimeUnit.SECONDS).isSuccess()
                && CompletableResultCode.ofAll(exports).join(4, TimeUnit.SECONDS).isSuccess();
    }

    @Override public void close() {
        if (scope != null) scope.close();
        if (provider != null) provider.close();
    }

    // SimpleSpanProcessor's flush alone does not confirm successful HTTP delivery.
    private final class CheckedExporter implements SpanExporter {
        private final SpanExporter delegate;

        CheckedExporter(SpanExporter delegate) { this.delegate = delegate; }

        @Override public CompletableResultCode export(Collection<SpanData> spans) {
            CompletableResultCode result = delegate.export(spans);
            exports.add(result);
            return result;
        }

        @Override public CompletableResultCode flush() { return delegate.flush(); }
        @Override public CompletableResultCode shutdown() { return delegate.shutdown(); }
    }
}
