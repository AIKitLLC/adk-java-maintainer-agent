/*
 * Copyright 2026 AI Kit LLC.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package net.aikit.adkmaintainer;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Zero-dependency OpenAI-compatible LLM client with primary Meta Model API routing
 * ({@code muse-ember-1.1} -&gt; {@code muse-ember-1.0} on {@code https://api.meta.ai/v1}) and
 * automatic fallback to OpenRouter and Gemini OpenAI-compatible endpoints.
 *
 * <p>Wire contract invariants:
 * <ul>
 *   <li>Meta primary credentials resolve from {@code META_API_KEY} with alias {@code MODEL_API_KEY}.</li>
 *   <li>Sends {@code max_tokens: 262144} and strictly omits {@code response_format} for Meta Muse.</li>
 *   <li>Fallback order: Meta Model API -&gt; OpenRouter ({@code OPENROUTER_API_KEY}) -&gt; Gemini ({@code GEMINI_API_KEY}).</li>
 *   <li>Never exposes API key values in readiness metadata or error messages.</li>
 * </ul>
 */
public final class MetaMuseLlmClient {

    public static final String PROVIDER_META = "meta-model-api";
    public static final String PROVIDER_OPENROUTER = "openrouter";
    public static final String PROVIDER_GEMINI = "gemini";

    public static final String DEFAULT_META_BASE_URL = "https://api.meta.ai/v1";
    public static final String DEFAULT_OPENROUTER_BASE_URL = "https://openrouter.ai/api/v1";
    public static final String DEFAULT_GEMINI_BASE_URL = "https://generativelanguage.googleapis.com/v1beta/openai";

    public static final List<String> DEFAULT_META_MODELS = List.of("muse-ember-1.1", "muse-ember-1.0");
    public static final List<String> DEFAULT_OPENROUTER_MODELS = List.of("meta-llama/llama-3.3-70b-instruct:free");
    public static final List<String> DEFAULT_GEMINI_MODELS = List.of("gemini-2.5-flash");

    public static final int MAX_OUTPUT_TOKENS = 262_144;
    public static final String PRIMARY_KEY_ENV = "META_API_KEY";
    public static final String ALIAS_KEY_ENV = "MODEL_API_KEY";
    public static final String OPENROUTER_KEY_ENV = "OPENROUTER_API_KEY";
    public static final String GEMINI_KEY_ENV = "GEMINI_API_KEY";

    public static final String MODELS_ENV = "OSM_META_MODELS";
    public static final String SINGLE_MODEL_ENV = "OSM_META_MODEL";
    public static final String BASE_URL_ENV = "OSM_META_BASE_URL";
    public static final String OPENROUTER_BASE_URL_ENV = "OSM_OPENROUTER_BASE_URL";
    public static final String GEMINI_BASE_URL_ENV = "OSM_GEMINI_BASE_URL";

    private final List<ProviderTarget> providers;
    private final Duration timeout;
    private final HttpClient httpClient;

    public record ProviderTarget(
            String provider,
            String baseUrl,
            List<String> models,
            String apiKey,
            String sourceEnv,
            boolean omitResponseFormat
    ) {}

    public record CompletionResult(String provider, String model, String content, int attempts) {}

    public record ApiKeyResolution(String sourceEnv, String value) {}

    public MetaMuseLlmClient(List<ProviderTarget> providers, Duration timeout) {
        this.providers = List.copyOf(providers);
        this.timeout = timeout == null ? Duration.ofSeconds(60) : timeout;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    public static MetaMuseLlmClient fromEnv(Map<String, String> env) {
        return fromEnv(env, Duration.ofSeconds(60));
    }

    public static MetaMuseLlmClient fromEnv(Map<String, String> env, Duration timeout) {
        List<ProviderTarget> targets = new ArrayList<>();
        resolveApiKey(env).ifPresent(k -> targets.add(new ProviderTarget(
                PROVIDER_META,
                resolveBaseUrl(env),
                resolveModelChain(env),
                k.value(),
                k.sourceEnv(),
                true
        )));
        String orKey = nonBlank(env, OPENROUTER_KEY_ENV);
        if (orKey != null) {
            targets.add(new ProviderTarget(
                    PROVIDER_OPENROUTER,
                    stripTrailingSlash(nonBlankOrDefault(env, OPENROUTER_BASE_URL_ENV, DEFAULT_OPENROUTER_BASE_URL)),
                    DEFAULT_OPENROUTER_MODELS,
                    orKey,
                    OPENROUTER_KEY_ENV,
                    false
            ));
        }
        String geminiKey = nonBlank(env, GEMINI_KEY_ENV);
        if (geminiKey != null) {
            targets.add(new ProviderTarget(
                    PROVIDER_GEMINI,
                    stripTrailingSlash(nonBlankOrDefault(env, GEMINI_BASE_URL_ENV, DEFAULT_GEMINI_BASE_URL)),
                    DEFAULT_GEMINI_MODELS,
                    geminiKey,
                    GEMINI_KEY_ENV,
                    false
            ));
        }
        return new MetaMuseLlmClient(targets, timeout);
    }

    public static String resolveBaseUrl(Map<String, String> env) {
        return stripTrailingSlash(nonBlankOrDefault(env, BASE_URL_ENV, DEFAULT_META_BASE_URL));
    }

    public static List<String> resolveModelChain(Map<String, String> env) {
        String raw = nonBlank(env, MODELS_ENV);
        if (raw == null) {
            raw = nonBlank(env, SINGLE_MODEL_ENV);
        }
        if (raw == null) {
            return DEFAULT_META_MODELS;
        }
        List<String> parsed = Arrays.stream(raw.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .distinct()
                .toList();
        return parsed.isEmpty() ? DEFAULT_META_MODELS : parsed;
    }

    public static Optional<ApiKeyResolution> resolveApiKey(Map<String, String> env) {
        String primary = nonBlank(env, PRIMARY_KEY_ENV);
        if (primary != null) {
            return Optional.of(new ApiKeyResolution(PRIMARY_KEY_ENV, primary));
        }
        String alias = nonBlank(env, ALIAS_KEY_ENV);
        if (alias != null) {
            return Optional.of(new ApiKeyResolution(ALIAS_KEY_ENV, alias));
        }
        return Optional.empty();
    }

    public static Map<String, Object> readiness(Map<String, String> env) {
        Optional<ApiKeyResolution> meta = resolveApiKey(env);
        List<String> chain = resolveModelChain(env);
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("provider", PROVIDER_META);
        info.put("base_url", resolveBaseUrl(env));
        info.put("default_model", chain.getFirst());
        info.put("model_chain", chain);
        info.put("max_output_tokens", MAX_OUTPUT_TOKENS);
        info.put("omit_json_object_response_format", true);
        info.put("api_key_present", meta.isPresent());
        info.put("api_key_source", meta.map(ApiKeyResolution::sourceEnv).orElse("none"));
        info.put("openrouter_configured", nonBlank(env, OPENROUTER_KEY_ENV) != null);
        info.put("gemini_configured", nonBlank(env, GEMINI_KEY_ENV) != null);
        return info;
    }

    public static Map<String, Object> buildChatCompletionsPayload(
            String model,
            String systemPrompt,
            String userPrompt
    ) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", model);
        payload.put("messages", List.of(
                Map.of("role", "system", "content", systemPrompt == null ? "" : systemPrompt),
                Map.of("role", "user", "content", userPrompt == null ? "" : userPrompt)
        ));
        payload.put("max_tokens", MAX_OUTPUT_TOKENS);
        // Meta Model API breaks on response_format: json_object; omit it strictly.
        return payload;
    }

    public CompletionResult complete(String systemPrompt, String userPrompt) throws IOException {
        if (providers.isEmpty()) {
            throw new IllegalStateException("No LLM API keys configured: set " + PRIMARY_KEY_ENV
                    + ", " + ALIAS_KEY_ENV + ", " + OPENROUTER_KEY_ENV + ", or " + GEMINI_KEY_ENV);
        }
        IOException lastError = null;
        int attempts = 0;
        for (ProviderTarget target : providers) {
            URI endpoint = URI.create(target.baseUrl() + "/chat/completions");
            for (String model : target.models()) {
                attempts++;
                String body = MiniJson.stringify(buildChatCompletionsPayload(model, systemPrompt, userPrompt));
                HttpRequest request = HttpRequest.newBuilder(endpoint)
                        .timeout(timeout)
                        .header("Authorization", "Bearer " + target.apiKey())
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                        .build();
                try {
                    HttpResponse<String> response = httpClient.send(
                            request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                    int status = response.statusCode();
                    if (status >= 200 && status < 300) {
                        String content = extractAssistantContent(response.body());
                        if (content != null && !content.isBlank()) {
                            return new CompletionResult(target.provider(), model, content, attempts);
                        }
                        lastError = new IOException(target.provider() + " returned empty content for " + model);
                    } else {
                        lastError = new IOException(target.provider() + " HTTP " + status + " for " + model);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException(target.provider() + " request interrupted for " + model, e);
                } catch (IOException e) {
                    lastError = new IOException(target.provider() + " transport error for " + model
                            + ": " + redact(e.getMessage(), target.apiKey()), e);
                }
            }
        }
        throw lastError != null ? lastError : new IOException("All LLM providers failed");
    }

    private String extractAssistantContent(String responseBody) {
        Map<String, Object> root = MiniJson.parseObject(responseBody);
        List<Object> choices = MiniJson.asList(root.get("choices"));
        if (choices.isEmpty()) {
            return null;
        }
        Map<String, Object> first = MiniJson.asObject(choices.getFirst());
        Map<String, Object> message = MiniJson.asObject(first.get("message"));
        return MiniJson.asString(message.get("content"), "");
    }

    private static String redact(String raw, String secret) {
        if (raw == null || raw.isBlank()) {
            return "error";
        }
        String out = (secret == null || secret.isEmpty()) ? raw : raw.replace(secret, "[REDACTED]");
        return out.length() > 200 ? out.substring(0, 200) : out;
    }

    private static String nonBlank(Map<String, String> env, String key) {
        if (env == null) {
            return null;
        }
        String val = env.get(key);
        return val == null || val.isBlank() ? null : val.trim();
    }

    private static String nonBlankOrDefault(Map<String, String> env, String key, String fallback) {
        String val = nonBlank(env, key);
        return val != null ? val : fallback;
    }

    private static String stripTrailingSlash(String url) {
        String out = url;
        while (out.endsWith("/")) {
            out = out.substring(0, out.length() - 1);
        }
        return out;
    }
}
