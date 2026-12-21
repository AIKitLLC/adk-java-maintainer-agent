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
 * Zero-dependency OpenAI-compatible LLM client with primary DeepSeek Flash routing
 * ({@code deepseek-flash} on {@code https://api.deepseek.com/v1}) and automatic fallback
 * to OpenRouter and Gemini OpenAI-compatible endpoints.
 *
 * <p>Wire contract invariants:
 * <ul>
 *   <li>DeepSeek primary credentials resolve from {@code DEEPSEEK_API_KEY}.</li>
 *   <li>Base URL resolves from {@code OSM_DEEPSEEK_BASE_URL} or {@code DEEPSEEK_BASE_URL}
 *       (default {@code https://api.deepseek.com/v1}).</li>
 *   <li>Model chain resolves from {@code OSM_DEEPSEEK_MODELS}, {@code OSM_DEEPSEEK_MODEL}, or
 *       {@code DEEPSEEK_MODEL} (default {@code deepseek-flash}).</li>
 *   <li>Sends {@code "user_id": "osm-adk-java"} for DeepSeek KV-prefix cache affinity.</li>
 *   <li>Sends {@code max_tokens: 262144} and strictly omits {@code response_format} for DeepSeek
 *       (avoids U+0020 space-replacement on non-JSON prompts).</li>
 *   <li>Parses cache telemetry from DeepSeek ({@code prompt_cache_hit_tokens} /
 *       {@code prompt_cache_miss_tokens}), OpenAI ({@code prompt_tokens_details.cached_tokens}),
 *       and Gemini ({@code usageMetadata.cachedContentTokenCount}).</li>
 *   <li>Fallback order: DeepSeek Flash -&gt; OpenRouter ({@code OPENROUTER_API_KEY}) -&gt; Gemini ({@code GEMINI_API_KEY}).</li>
 *   <li>Never exposes API key values in readiness metadata or error messages.</li>
 * </ul>
 */
public final class DeepSeekFlashLlmClient {

    public static final String PROVIDER_DEEPSEEK = "deepseek";
    public static final String PROVIDER_OPENROUTER = "openrouter";
    public static final String PROVIDER_GEMINI = "gemini";

    public static final String DEFAULT_DEEPSEEK_BASE_URL = "https://api.deepseek.com/v1";
    public static final String DEFAULT_OPENROUTER_BASE_URL = "https://openrouter.ai/api/v1";
    public static final String DEFAULT_GEMINI_BASE_URL = "https://generativelanguage.googleapis.com/v1beta/openai";

    public static final String DEFAULT_MODEL = "deepseek-flash";
    public static final String DEFAULT_CACHE_ROUTING_KEY = "osm-adk-java";
    public static final List<String> DEFAULT_DEEPSEEK_MODELS = List.of(DEFAULT_MODEL);
    public static final List<String> DEFAULT_OPENROUTER_MODELS = List.of("deepseek/deepseek-chat-v3-0324:free");
    public static final List<String> DEFAULT_GEMINI_MODELS = List.of("gemini-2.5-flash");

    public static final int MAX_OUTPUT_TOKENS = 262_144;
    public static final String PRIMARY_KEY_ENV = "DEEPSEEK_API_KEY";
    public static final String OPENROUTER_KEY_ENV = "OPENROUTER_API_KEY";
    public static final String GEMINI_KEY_ENV = "GEMINI_API_KEY";

    public static final String MODELS_ENV = "OSM_DEEPSEEK_MODELS";
    public static final String SINGLE_MODEL_ENV = "OSM_DEEPSEEK_MODEL";
    public static final String ALIAS_MODEL_ENV = "DEEPSEEK_MODEL";
    public static final String BASE_URL_ENV = "OSM_DEEPSEEK_BASE_URL";
    public static final String ALIAS_BASE_URL_ENV = "DEEPSEEK_BASE_URL";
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

    public record LlmUsage(
            int promptTokens,
            int completionTokens,
            int promptCacheHitTokens,
            int promptCacheMissTokens
    ) {
        public double cacheHitRatePct() {
            int total = promptCacheHitTokens + promptCacheMissTokens;
            if (total <= 0) {
                total = promptTokens;
            }
            if (total <= 0) {
                return 0.0;
            }
            return Math.round(((double) promptCacheHitTokens / total) * 10_000.0) / 100.0;
        }
    }

    public record CompletionResult(
            String provider,
            String model,
            String content,
            int attempts,
            LlmUsage usage
    ) {
        public CompletionResult(String provider, String model, String content, int attempts) {
            this(provider, model, content, attempts, null);
        }
    }

    public record ApiKeyResolution(String sourceEnv, String value) {}

    public DeepSeekFlashLlmClient(List<ProviderTarget> providers, Duration timeout) {
        this.providers = List.copyOf(providers);
        this.timeout = timeout == null ? Duration.ofSeconds(60) : timeout;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    public static DeepSeekFlashLlmClient fromEnv(Map<String, String> env) {
        return fromEnv(env, Duration.ofSeconds(60));
    }

    public static DeepSeekFlashLlmClient fromEnv(Map<String, String> env, Duration timeout) {
        List<ProviderTarget> targets = new ArrayList<>();
        resolveApiKey(env).ifPresent(k -> targets.add(new ProviderTarget(
                PROVIDER_DEEPSEEK,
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
        return new DeepSeekFlashLlmClient(targets, timeout);
    }

    public static String resolveBaseUrl(Map<String, String> env) {
        String custom = nonBlank(env, BASE_URL_ENV);
        if (custom == null) {
            custom = nonBlank(env, ALIAS_BASE_URL_ENV);
        }
        return stripTrailingSlash(custom != null ? custom : DEFAULT_DEEPSEEK_BASE_URL);
    }

    public static List<String> resolveModelChain(Map<String, String> env) {
        String raw = nonBlank(env, MODELS_ENV);
        if (raw == null) {
            raw = nonBlank(env, SINGLE_MODEL_ENV);
        }
        if (raw == null) {
            raw = nonBlank(env, ALIAS_MODEL_ENV);
        }
        if (raw == null) {
            return DEFAULT_DEEPSEEK_MODELS;
        }
        List<String> parsed = Arrays.stream(raw.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .distinct()
                .toList();
        return parsed.isEmpty() ? DEFAULT_DEEPSEEK_MODELS : parsed;
    }

    public static Optional<ApiKeyResolution> resolveApiKey(Map<String, String> env) {
        String primary = nonBlank(env, PRIMARY_KEY_ENV);
        if (primary != null) {
            return Optional.of(new ApiKeyResolution(PRIMARY_KEY_ENV, primary));
        }
        return Optional.empty();
    }

    public static Map<String, Object> readiness(Map<String, String> env) {
        Optional<ApiKeyResolution> deepseek = resolveApiKey(env);
        List<String> chain = resolveModelChain(env);
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("provider", PROVIDER_DEEPSEEK);
        info.put("base_url", resolveBaseUrl(env));
        info.put("default_model", chain.getFirst());
        info.put("model_chain", chain);
        info.put("cache_routing_key", DEFAULT_CACHE_ROUTING_KEY);
        info.put("max_output_tokens", MAX_OUTPUT_TOKENS);
        info.put("omit_json_object_response_format", true);
        info.put("api_key_present", deepseek.isPresent());
        info.put("api_key_source", deepseek.map(ApiKeyResolution::sourceEnv).orElse("none"));
        info.put("openrouter_configured", nonBlank(env, OPENROUTER_KEY_ENV) != null);
        info.put("gemini_configured", nonBlank(env, GEMINI_KEY_ENV) != null);
        return info;
    }

    public static Map<String, Object> buildChatCompletionsPayload(
            String model,
            String systemPrompt,
            String userPrompt
    ) {
        return buildChatCompletionsPayload(model, systemPrompt, userPrompt, DEFAULT_CACHE_ROUTING_KEY);
    }

    public static Map<String, Object> buildChatCompletionsPayload(
            String model,
            String systemPrompt,
            String userPrompt,
            String cacheRoutingKey
    ) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", model);
        payload.put("messages", List.of(
                Map.of("role", "system", "content", systemPrompt == null ? "" : systemPrompt),
                Map.of("role", "user", "content", userPrompt == null ? "" : userPrompt)
        ));
        payload.put("max_tokens", MAX_OUTPUT_TOKENS);
        if (cacheRoutingKey != null && !cacheRoutingKey.isBlank()) {
            payload.put("user_id", cacheRoutingKey.trim());
        }
        // DeepSeek Flash omits response_format: json_object to prevent U+0020 space-replacement on non-JSON prompts.
        return payload;
    }

    /**
     * Parses cache telemetry from DeepSeek native (`prompt_cache_hit_tokens` / `prompt_cache_miss_tokens`),
     * OpenAI (`prompt_tokens_details.cached_tokens`), or Gemini (`usageMetadata.cachedContentTokenCount`).
     */
    public static Optional<LlmUsage> parseUsage(String responseBody) {
        if (responseBody == null || responseBody.isBlank()) {
            return Optional.empty();
        }
        Map<String, Object> root = MiniJson.parseObject(responseBody);
        Map<String, Object> usage = MiniJson.asObject(root.get("usage"));
        if (!usage.isEmpty()) {
            int promptTokens = MiniJson.asInt(usage.get("prompt_tokens"), 0);
            int completionTokens = MiniJson.asInt(usage.get("completion_tokens"), 0);
            if (usage.containsKey("prompt_cache_hit_tokens") || usage.containsKey("prompt_cache_miss_tokens")) {
                int hit = MiniJson.asInt(usage.get("prompt_cache_hit_tokens"), 0);
                int miss = MiniJson.asInt(usage.get("prompt_cache_miss_tokens"), Math.max(0, promptTokens - hit));
                return Optional.of(new LlmUsage(promptTokens > 0 ? promptTokens : hit + miss, completionTokens, hit, miss));
            }
            Map<String, Object> details = MiniJson.asObject(usage.get("prompt_tokens_details"));
            if (!details.isEmpty() && details.containsKey("cached_tokens")) {
                int cached = MiniJson.asInt(details.get("cached_tokens"), 0);
                int miss = Math.max(0, promptTokens - cached);
                return Optional.of(new LlmUsage(promptTokens, completionTokens, cached, miss));
            }
            return Optional.of(new LlmUsage(promptTokens, completionTokens, 0, promptTokens));
        }

        Map<String, Object> geminiMeta = MiniJson.asObject(root.get("usageMetadata"));
        if (!geminiMeta.isEmpty()) {
            int promptTokens = MiniJson.asInt(geminiMeta.get("promptTokenCount"), 0);
            int completionTokens = MiniJson.asInt(geminiMeta.get("candidatesTokenCount"), 0);
            int cached = MiniJson.asInt(geminiMeta.get("cachedContentTokenCount"), 0);
            int miss = Math.max(0, promptTokens - cached);
            return Optional.of(new LlmUsage(promptTokens, completionTokens, cached, miss));
        }
        return Optional.empty();
    }

    public CompletionResult complete(String systemPrompt, String userPrompt) throws IOException {
        return complete(systemPrompt, userPrompt, DEFAULT_CACHE_ROUTING_KEY);
    }

    public CompletionResult complete(String systemPrompt, String userPrompt, String cacheRoutingKey) throws IOException {
        if (providers.isEmpty()) {
            throw new IllegalStateException("No LLM API keys configured: set " + PRIMARY_KEY_ENV
                    + ", " + OPENROUTER_KEY_ENV + ", or " + GEMINI_KEY_ENV);
        }
        IOException lastError = null;
        int attempts = 0;
        for (ProviderTarget target : providers) {
            URI endpoint = URI.create(target.baseUrl() + "/chat/completions");
            String routingKey = PROVIDER_DEEPSEEK.equals(target.provider()) ? cacheRoutingKey : null;
            for (String model : target.models()) {
                attempts++;
                String body = MiniJson.stringify(buildChatCompletionsPayload(model, systemPrompt, userPrompt, routingKey));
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
                            LlmUsage usage = parseUsage(response.body()).orElse(null);
                            return new CompletionResult(target.provider(), model, content, attempts, usage);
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
