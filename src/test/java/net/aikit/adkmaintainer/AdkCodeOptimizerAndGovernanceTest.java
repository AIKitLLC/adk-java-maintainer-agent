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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AdkCodeOptimizerAndGovernanceTest {

    private static final String APACHE_HEADER = """
            /*
             * Copyright 2026 AI Kit LLC.
             * Licensed under the Apache License, Version 2.0
             */
            """;

    @Test
    void optimizerEnforcesTurn1BlastRadiusEditsAndDistillsLesson(@TempDir Path tempDir) throws Exception {
        Path modDir = tempDir.resolve("core/src/main/java/com/example");
        Files.createDirectories(modDir);
        Path target = modDir.resolve("Runner.java");
        Files.writeString(target, APACHE_HEADER + "package com.example;\nclass Runner { int x = 1; }\n", StandardCharsets.UTF_8);

        CodingWorkspaceTools tools = new CodingWorkspaceTools(tempDir, "core");
        var cgTool = new AdkRuntimeModel.FunctionTool(
                AdkCodegraphMcpToolset.TOOL_BLAST_RADIUS,
                "mock blast radius",
                args -> Map.of("node_count", 2)
        );
        AtomicInteger turn = new AtomicInteger();
        AdkCodeOptimizerAgent agent = new AdkCodeOptimizerAgent(
                tools,
                (sys, usr) -> switch (turn.incrementAndGet()) {
                    case 1 -> """
                            {"thought":"check blast radius first","calls":[{"tool":"rul_graph_blast_radius","args":{"query_text":"Runner"}}],"finish":false,"summary":""}
                            """;
                    default -> """
                            {"thought":"apply minimal edit","calls":[{"tool":"edit_file","args":{"path":"core/src/main/java/com/example/Runner.java","target":"int x = 1;","replacement":"int x = 2;"}}],"finish":true,"summary":"updated Runner x=2"}
                            """;
                },
                Map.of(AdkCodegraphMcpToolset.TOOL_BLAST_RADIUS, cgTool),
                4,
                2
        );

        var res = agent.runTask("core", "Update Runner constant", true);
        assertTrue(res.completed(), res.summary());
        assertTrue(res.turn1BlastRadiusSatisfied());
        assertEquals(2, res.turnsExecuted());
        assertEquals(2, res.toolCallsExecuted());
        assertEquals(1, res.distilledLessons().size());
        assertTrue(res.distilledLessons().getFirst().lessonId().startsWith("LESSON-ADK-CORE-"));
        assertTrue(Files.readString(target, StandardCharsets.UTF_8).contains("int x = 2;"));
    }

    @Test
    void optimizerAppliesModuleSubtreeCooldownAfterConsecutiveFailures(@TempDir Path tempDir) {
        CodingWorkspaceTools tools = new CodingWorkspaceTools(tempDir, "core");
        AdkCodeOptimizerAgent agent = new AdkCodeOptimizerAgent(
                tools,
                (sys, usr) -> "{\"calls\":[{\"tool\":\"edit_file\",\"args\":{\"path\":\"core/missing.java\",\"target\":\"a\",\"replacement\":\"b\"}}],\"finish\":false}",
                Map.of(),
                1,
                2
        );

        assertFalse(agent.runTask("core", "fail 1", true).completed());
        assertFalse(agent.isModuleInCooldown("core"));
        assertFalse(agent.runTask("core", "fail 2", true).completed());
        assertTrue(agent.isModuleInCooldown("core"));
        var skipped = agent.runTask("core", "should skip", true);
        assertTrue(skipped.skippedDueToCooldown());
        assertFalse(skipped.completed());
    }

    @Test
    void optimizerStopsEarlyOnStagnationRevertsDirtyEditsAndRotatesToNextTarget(@TempDir Path tempDir) throws Exception {
        Path modDir = tempDir.resolve("core/src/main/java/com/example");
        Files.createDirectories(modDir);
        Path stalledFile = modDir.resolve("Stalled.java");
        Path healthyFile = modDir.resolve("Healthy.java");
        Files.writeString(stalledFile, APACHE_HEADER + "package com.example;\nclass Stalled { int v = 1; }\n", StandardCharsets.UTF_8);
        Files.writeString(healthyFile, APACHE_HEADER + "package com.example;\nclass Healthy { int v = 1; }\n", StandardCharsets.UTF_8);

        CodingWorkspaceTools tools = new CodingWorkspaceTools(tempDir, "core");
        AtomicInteger call = new AtomicInteger();
        AdkCodeOptimizerAgent agent = new AdkCodeOptimizerAgent(
                tools,
                (sys, usr) -> {
                    int c = call.incrementAndGet();
                    if (usr.contains("Module: stalled")) {
                        // Turn 1 makes a speculative edit, turns 2-4 fail/repeat with zero progress -> early-stop at 3 stagnant turns
                        if (c == 1) {
                            return "{\"calls\":[{\"tool\":\"edit_file\",\"args\":{\"path\":\"core/src/main/java/com/example/Stalled.java\",\"target\":\"int v = 1;\",\"replacement\":\"int v = 99;\"}}],\"finish\":false}";
                        }
                        return "{\"calls\":[{\"tool\":\"search_code\",\"args\":{\"query\":\"Stalled\",\"path\":\"core\"}}],\"finish\":false}";
                    }
                    return "{\"calls\":[{\"tool\":\"edit_file\",\"args\":{\"path\":\"core/src/main/java/com/example/Healthy.java\",\"target\":\"int v = 1;\",\"replacement\":\"int v = 2;\"}}],\"finish\":true,\"summary\":\"fixed Healthy\"}";
                },
                Map.of(),
                10,
                2,
                3
        );

        var batch = agent.runTargetsWithRotation(List.of(
                new AdkCodeOptimizerAgent.TargetTask("stalled", "Try stalled refactor", false),
                new AdkCodeOptimizerAgent.TargetTask("healthy", "Fix Healthy class", false)
        ));
        assertEquals(2, batch.totalTargets());
        assertEquals(1, batch.stagnantTargets());
        assertEquals(1, batch.completedTargets());
        assertEquals("STAGNANT_EARLY_STOP", batch.diagnoses().get(0).status());
        assertTrue(batch.diagnoses().get(0).revertedFiles() >= 1);
        assertEquals("COMPLETED", batch.diagnoses().get(1).status());
        assertTrue(batch.results().get(0).turnsExecuted() < 10, "Must stop early well before maxTurns=10");
        assertTrue(Files.readString(stalledFile, StandardCharsets.UTF_8).contains("int v = 1;"), "Stagnant target edits must be reverted");
        assertTrue(Files.readString(healthyFile, StandardCharsets.UTF_8).contains("int v = 2;"), "Rotated target must succeed");
    }

    @Test
    void cliSupportsDogfoodSelfArcadeImproveBugFixAndBlocksUpstream(@TempDir Path tempDir) throws Exception {
        Path outJson = tempDir.resolve("report.json");
        Path outMd = tempDir.resolve("report.md");

        int rcDogfood = AdkCodeOptimizerAgent.runCli(new String[]{
                "--mode", "dogfood-self",
                "--repo-root", ".",
                "--dry-run",
                "--output-json", outJson.toString(),
                "--output-md", outMd.toString()
        });
        assertEquals(0, rcDogfood);
        var report = MiniJson.parseObject(Files.readString(outJson, StandardCharsets.UTF_8));
        assertEquals("dogfood-self", report.get("mode"));
        assertEquals("AIKitLLC/adk-java-maintainer-agent", report.get("target_repo"));
        assertEquals(false, report.get("upstream_automation"));
        assertTrue(Files.readString(outMd, StandardCharsets.UTF_8).contains("dogfood-self"));

        // Upstream google/adk-java target MUST hard-abort (exit code 3)
        int rcUpstream = AdkCodeOptimizerAgent.runCli(new String[]{
                "--mode", "bug-fix",
                "--target-repo", "google/adk-java",
                "--dry-run"
        });
        assertEquals(3, rcUpstream);
    }

    @Test
    void forkPrReviewMergeAgentEnforcesStrictForkOnlyAndTwelvePlusTwoPlusTwoGates() {
        var mergeAgent = new ForkPrReviewMergeAgent();
        var allGreen = GateEvaluator.allPassingSample();
        assertEquals(12, GateEvaluator.ALL_VITAL_GATES.size());
        assertEquals(2, GateEvaluator.EXTENDED_BLOCKING_GATES.size());
        assertEquals(2, GateEvaluator.CUSTOM_ADK_GATES.size());

        // Allowed on fork auto/arcade-* with 100% pass
        var okArcade = mergeAgent.evaluate("AIKitLLC/adk-java", "auto/arcade-session-cycle", allGreen);
        assertTrue(okArcade.autoMergeAllowed());
        assertFalse(okArcade.requiresOwnerApproval());

        // Allowed on fork auto/fix-* with 100% pass
        var okFix = mergeAgent.evaluate("AIKitLLC/adk-java", "auto/fix-header-check", allGreen);
        assertTrue(okFix.autoMergeAllowed());

        // Rejected on upstream google/adk-java even when 100% pass
        var upstream = mergeAgent.evaluate("google/adk-java", "auto/fix-anything", allGreen);
        assertFalse(upstream.autoMergeAllowed());
        assertTrue(upstream.requiresOwnerApproval());
        assertEquals("tuannx", upstream.approver());

        // Rejected on non-auto branch on fork
        var manualBranch = mergeAgent.evaluate("AIKitLLC/adk-java", "fix/issue-123-manual", allGreen);
        assertFalse(manualBranch.autoMergeAllowed());

        // Rejected when any single Vital, Extended, or Custom gate fails
        Map<String, Boolean> oneFail = new LinkedHashMap<>(allGreen);
        oneFail.put(GateEvaluator.GATE_CUSTOM_SESSION_SYMMETRY, false);
        var blocked = mergeAgent.evaluate("AIKitLLC/adk-java", "auto/arcade-check", oneFail);
        assertFalse(blocked.autoMergeAllowed());
        assertTrue(blocked.gateSummary().failedGates().contains(GateEvaluator.GATE_CUSTOM_SESSION_SYMMETRY));
    }
}
