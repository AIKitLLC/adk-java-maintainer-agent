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
import static org.junit.jupiter.api.Assertions.assertTrue;

class MetaMuseLlmClientTest {

    @Test
    void metaPrimarySendsExactWirePayloadAndRespectsPrimaryKey() throws Exception {
        List<String> requestedModels = Collections.synchronizedList(new ArrayList<>());
        AtomicReference<String> lastAuth = new AtomicReference<>("");
        AtomicReference<String> lastBody = new AtomicReference<>("");

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            lastAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            lastBody.set(body);
            requestedModels.add(MiniJson.asString(MiniJson.parseObject(body).get("model"), ""));
            byte[] ok = "{\"choices\":[{\"message\":{\"content\":\"meta-adk-ok\"}}]}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, ok.length);
            try (var os = exchange.getResponseBody()) {
                os.write(ok);
            }
        });
        server.start();
        try {
            String dummyPrimary = "meta-primary" + "-unit-value";
            String dummyAlias = "meta-alias" + "-unit-value";
            Map<String, String> env = Map.of(
                    "META_API_KEY", dummyPrimary,
                    "MODEL_API_KEY", dummyAlias,
                    "OSM_META_BASE_URL", "http://127.0.0.1:" + server.getAddress().getPort() + "/v1"
            );
            Map<String, Object> info = MetaMuseLlmClient.readiness(env);
            assertEquals("meta-model-api", info.get("provider"));
            assertEquals("muse-ember-1.1", info.get("default_model"));
            assertEquals(262_144, info.get("max_output_tokens"));
            assertEquals(true, info.get("omit_json_object_response_format"));
            assertEquals("META_API_KEY", info.get("api_key_source"));
            assertFalse(MiniJson.stringify(info).contains(dummyPrimary));

            var result = MetaMuseLlmClient.fromEnv(env, Duration.ofSeconds(5)).complete("sys", "verify adk");
            assertEquals("meta-model-api", result.provider());
            assertEquals("muse-ember-1.1", result.model());
            assertEquals("meta-adk-ok", result.content());
            assertEquals(1, result.attempts());
            assertEquals(List.of("muse-ember-1.1"), requestedModels);
            assertEquals("Bearer " + dummyPrimary, lastAuth.get());
            assertTrue(lastBody.get().contains("\"max_tokens\":262144"));
            assertFalse(lastBody.get().contains("\"response_format\""));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void fallsBackFromMetaToOpenRouterAndGemini() throws Exception {
        List<String> calls = Collections.synchronizedList(new ArrayList<>());
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/meta/chat/completions", ex -> {
            calls.add("meta:" + MiniJson.asString(MiniJson.parseObject(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)).get("model"), ""));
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
                    "META_API_KEY", "dummy-meta-val",
                    "OPENROUTER_API_KEY", "dummy-or-val",
                    "GEMINI_API_KEY", "dummy-gem-val",
                    "OSM_META_BASE_URL", base + "/meta",
                    "OSM_OPENROUTER_BASE_URL", base + "/openrouter",
                    "OSM_GEMINI_BASE_URL", base + "/gemini"
            );
            var res = MetaMuseLlmClient.fromEnv(env, Duration.ofSeconds(5)).complete("sys", "fallback");
            assertEquals("gemini", res.provider());
            assertEquals("gemini-fallback-ok", res.content());
            assertEquals(4, res.attempts());
            assertEquals(List.of("meta:muse-ember-1.1", "meta:muse-ember-1.0", "openrouter", "gemini"), calls);
        } finally {
            server.stop(0);
        }
    }
}
