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

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AdkJavaDogfoodMaintainerTest {

    @Test
    void sessionEventPersistenceRoundTripIsSymmetric() {
        AdkJavaDogfoodMaintainer maintainer = new AdkJavaDogfoodMaintainer();
        var sessions = new AdkRuntimeModel.InMemorySessionService();
        var agent = new AdkRuntimeModel.LlmAgent(
                "adk-java-maintainer",
                DeepSeekFlashLlmClient.DEFAULT_MODEL,
                "Maintain AIKitLLC/adk-java",
                List.of(new AdkRuntimeModel.FunctionTool("probe", "Probe", args -> Map.of("ok", true)))
        );
        var runner = new AdkRuntimeModel.InMemoryRunner(agent, sessions);
        var session = sessions.createSession(
                "adk-java-maintainer",
                "tuannx",
                "sess-42",
                Map.of("turn", 2L, "problem_id", "PROB-ALL-PERSISTENCE-ASYMMETRY")
        );
        session = runner.invokeTool(session, "inv-1", "probe", Map.of());

        var outcome = maintainer.verifySessionEventSymmetry(session);
        assertEquals(GateEvaluator.GATE_CUSTOM_SESSION_SYMMETRY, outcome.gateId());
        assertTrue(outcome.passed(), outcome.detail());
        assertEquals("probe", session.state().get("last_tool"));
    }

    @Test
    void allJavaSourcesCarryApacheLicenseHeader(@TempDir Path tempDir) throws Exception {
        AdkJavaDogfoodMaintainer maintainer = new AdkJavaDogfoodMaintainer();
        Path realSrc = Path.of("src/main/java").toAbsolutePath().normalize();
        var realResult = maintainer.verifyApacheLicenseHeaders(realSrc);
        assertEquals(GateEvaluator.GATE_CUSTOM_LICENSE_HEADER, realResult.gateId());
        assertTrue(realResult.passed(), realResult.detail());

        Path missingHeader = tempDir.resolve("NoHeader.java");
        Files.writeString(missingHeader, "public class NoHeader {}\n");
        var failResult = maintainer.verifyApacheLicenseHeaders(tempDir);
        assertFalse(failResult.passed());
        assertTrue(failResult.detail().contains("NoHeader.java"));
    }

    @Test
    void forkBridgeAndToolsetMetadataAndEnvScrubbingWork() {
        var bridge = AdkRuntimeModel.inspectForkBridge();
        assertEquals(AdkRuntimeModel.FORK_LLM_AGENT_CLASS, bridge.llmAgentClass());
        assertEquals(AdkRuntimeModel.FORK_RUNNER_CLASS, bridge.runnerClass());
        assertEquals(AdkRuntimeModel.FORK_SESSION_SERVICE_CLASS, bridge.sessionServiceClass());
        assertEquals(
                List.of("rul_graph_blast_radius", "rul_graph_lookup", "rul_semantic_search"),
                AdkCodegraphMcpToolset.declaredToolNames()
        );

        Map<String, String> env = new HashMap<>();
        env.put("HOME", "/home/antigravity");
        env.put("GOOGLE_API_KEY", "dummy-val");
        env.put("GITHUB_TOKEN", "dummy-val");
        env.put("DATABASE_URL", "dummy-val");
        AdkCodegraphMcpToolset.scrubEnvironment(env);
        assertEquals(Map.of("HOME", "/home/antigravity"), env);
    }

    @Test
    void selfRebuildRerunAndRollbackLoop(@TempDir Path tempDir) throws Exception {
        Path watched = tempDir.resolve("core");
        Files.createDirectories(watched);
        Path runnerFile = watched.resolve("InMemoryRunner.java");
        Files.writeString(runnerFile, "class InMemoryRunner { int gen = 1; }\n");
        Path manifest = tempDir.resolve("runtime-manifest.json");

        var r1 = AdkJavaDogfoodMaintainer.runDriftRebuildAndRerun(
                manifest, "adk-sha-1", watched, true, gen -> true, gen -> true);
        assertEquals(0, r1.generationBefore());
        assertEquals(1, r1.generationAfter());
        assertEquals("UNBUILT_GENERATION_0", r1.driftReason());
        assertTrue(r1.rerunPassed());

        Files.writeString(runnerFile, "class InMemoryRunner { int gen = 2; }\n");
        var r2 = AdkJavaDogfoodMaintainer.runDriftRebuildAndRerun(
                manifest, "adk-sha-1", watched, true, gen -> true, gen -> true);
        assertEquals(2, r2.generationAfter());
        assertEquals("WORKING_TREE_PATCHED", r2.driftReason());

        var r3 = AdkJavaDogfoodMaintainer.runDriftRebuildAndRerun(
                manifest, "adk-sha-bad", watched, true, gen -> true, gen -> false);
        assertFalse(r3.rerunPassed());
        assertTrue(r3.rolledBack());
        assertEquals("rolled-back", r3.status());
        assertEquals(2, r3.generationAfter());
        assertEquals("adk-sha-1", r3.activeSha());
    }

    @Test
    void liveRuliteMcpToolsetBlastRadiusAndReceipt(@TempDir Path tempDir) throws Exception {
        Path binary = AdkCodegraphMcpToolset.defaultBinaryPath();
        Assumptions.assumeTrue(Files.isExecutable(binary), "rulite-mcp not installed at " + binary);

        Path srcDir = Path.of("src/main/java").toAbsolutePath().normalize();
        Path receiptPath = tempDir.resolve("codegraph-receipt.json");
        try (AdkCodegraphMcpToolset toolset = AdkCodegraphMcpToolset.start(binary, Duration.ofSeconds(20))) {
            String handle = toolset.ingestJvmDirectory(srcDir);
            assertFalse(handle.isBlank());
            Map<String, Object> blast = toolset.invokeTool(
                    AdkCodegraphMcpToolset.TOOL_BLAST_RADIUS,
                    Map.of("query_text", "AdkSession AdkEvent InMemoryRunner", "k", 5, "hops", 1));
            int affected = MiniJson.asInt(blast.get("node_count"), MiniJson.asList(blast.get("seeds")).size());
            Map<String, Object> lookup = toolset.invokeTool(
                    AdkCodegraphMcpToolset.TOOL_LOOKUP,
                    Map.of("name", "AdkJavaDogfoodMaintainer", "exact", false));
            assertFalse(MiniJson.asList(lookup.get("nodes")).isEmpty(), "Expected lookup hit for AdkJavaDogfoodMaintainer");

            Map<String, Object> receipt = toolset.emitReceipt("adk-java", "jvm-java", affected, 250, 2, receiptPath);
            assertTrue(MiniJson.asBoolean(receipt.get("passed"), false), "Receipt failed: " + receipt);
            assertEquals("1.0", receipt.get("schema_version"));
            assertEquals("adk-java", receipt.get("project"));
            assertTrue(MiniJson.asInt(receipt.get("codegraph_calls"), 0) >= 2);
            assertTrue(Files.exists(receiptPath));
        }
    }
}
