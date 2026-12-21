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

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DeepSeekFlashLlmClientTest {

    @Test
    void deepSeekPrimarySendsUserIdRoutingKeyParsesCacheTelemetryAndRespectsPrimaryKey() throws Exception {
        List<String> requestedModels = Collections.synchronizedList(new ArrayList<>());
        AtomicReference<String> lastAuth = new AtomicReference<>("");
        AtomicReference<String> lastBody = new AtomicReference<>("");

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            lastAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            lastBody.set(body);
            requestedModels.add(MiniJson.asString(MiniJson.parseObject(body).get("model"), ""));
            byte[] ok = """
                    {
                      "choices":[{"message":{"content":"deepseek-adk-ok"}}],
                      "usage":{
                        "prompt_tokens":1000,
                        "completion_tokens":50,
                        "prompt_cache_hit_tokens":960,
                        "prompt_cache_miss_tokens":40
                      }
                    }
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, ok.length);
            try (var os = exchange.getResponseBody()) {
                os.write(ok);
            }
        });
        server.start();
        try {
            String dummyPrimary = "deepseek-primary" + "-unit-value";
            Map<String, String> env = Map.of(
                    "DEEPSEEK_API_KEY", dummyPrimary,
                    "OSM_DEEPSEEK_BASE_URL", "http://127.0.0.1:" + server.getAddress().getPort() + "/v1"
            );
            Map<String, Object> info = DeepSeekFlashLlmClient.readiness(env);
            assertEquals("deepseek", info.get("provider"));
            assertEquals("deepseek-flash", info.get("default_model"));
            assertEquals("osm-adk-java", info.get("cache_routing_key"));
            assertEquals(262_144, info.get("max_output_tokens"));
            assertEquals(true, info.get("omit_json_object_response_format"));
            assertEquals("DEEPSEEK_API_KEY", info.get("api_key_source"));
            assertFalse(MiniJson.stringify(info).contains(dummyPrimary));

            var result = DeepSeekFlashLlmClient.fromEnv(env, Duration.ofSeconds(5)).complete("sys", "verify adk");
            assertEquals("deepseek", result.provider());
            assertEquals("deepseek-flash", result.model());
            assertEquals("deepseek-adk-ok", result.content());
            assertEquals(1, result.attempts());
            assertEquals(List.of("deepseek-flash"), requestedModels);
            assertEquals("Bearer " + dummyPrimary, lastAuth.get());
            assertTrue(lastBody.get().contains("\"max_tokens\":262144"));
            assertTrue(lastBody.get().contains("\"user_id\":\"osm-adk-java\""));
            assertFalse(lastBody.get().contains("\"response_format\""));
            assertNotNull(result.usage());
            assertEquals(960, result.usage().promptCacheHitTokens());
            assertEquals(40, result.usage().promptCacheMissTokens());
            assertEquals(96.0, result.usage().cacheHitRatePct());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void parsesOpenAiCachedTokensAndGeminiUsageMetadata() {
        var openAi = DeepSeekFlashLlmClient.parseUsage("""
                {"usage":{"prompt_tokens":200,"completion_tokens":20,"prompt_tokens_details":{"cached_tokens":190}}}
                """).orElseThrow();
        assertEquals(190, openAi.promptCacheHitTokens());
        assertEquals(10, openAi.promptCacheMissTokens());
        assertEquals(95.0, openAi.cacheHitRatePct());

        var gemini = DeepSeekFlashLlmClient.parseUsage("""
                {"usageMetadata":{"promptTokenCount":400,"candidatesTokenCount":30,"cachedContentTokenCount":384}}
                """).orElseThrow();
        assertEquals(384, gemini.promptCacheHitTokens());
        assertEquals(16, gemini.promptCacheMissTokens());
        assertEquals(96.0, gemini.cacheHitRatePct());
    }

    @Test
    void respectsDeepSeekAliasEnvOverridesAndFallsBackToOpenRouterAndGemini() throws Exception {
        List<String> calls = Collections.synchronizedList(new ArrayList<>());
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/deepseek/chat/completions", ex -> {
            calls.add("deepseek:" + MiniJson.asString(MiniJson.parseObject(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)).get("model"), ""));
            ex.sendResponseHeaders(503, -1);
            ex.close();
        });
        server.createContext("/openrouter/chat/completions", ex -> {
            calls.add("openrouter");
            ex.sendResponseHeaders(502, -1);
            ex.close();
        });
        server.createContext("/gemini/chat/completions", ex -> {
            calls.add("gemini");
            byte[] ok = "{\"choices\":[{\"message\":{\"content\":\"gemini-fallback-ok\"}}]}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, ok.length);
            try (var os = ex.getResponseBody()) {
                os.write(ok);
            }
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            Map<String, String> env = Map.of(
                    "DEEPSEEK_API_KEY", "dummy-deepseek-val",
                    "DEEPSEEK_MODEL", "deepseek-flash",
                    "DEEPSEEK_BASE_URL", base + "/deepseek",
                    "OPENROUTER_API_KEY", "dummy-or-val",
                    "GEMINI_API_KEY", "dummy-gem-val",
                    "OSM_OPENROUTER_BASE_URL", base + "/openrouter",
                    "OSM_GEMINI_BASE_URL", base + "/gemini"
            );
            var res = DeepSeekFlashLlmClient.fromEnv(env, Duration.ofSeconds(5)).complete("sys", "fallback");
            assertEquals("gemini", res.provider());
            assertEquals("gemini-fallback-ok", res.content());
            assertEquals(3, res.attempts());
            assertEquals(List.of("deepseek:deepseek-flash", "openrouter", "gemini"), calls);
        } finally {
            server.stop(0);
        }
    }
}
