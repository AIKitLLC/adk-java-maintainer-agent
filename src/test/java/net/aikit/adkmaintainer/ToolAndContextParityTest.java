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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Deterministic Wave 9 parity test proving:
 * 1. STATIC_SYSTEM_PREFIX tool schemas match CodingWorkspaceTools + AdkCodegraphMcpToolset 1:1 (names & arg keys).
 * 2. Every declared tool dispatches cleanly through AdkCodeOptimizerAgent without "Unknown workspace tool".
 * 3. System prompt is immutable, carries accurate repo/fork/upstream/stagnation context, and preserves >=95% KV cache.
 * 4. Zero stale references (tuannx/agents, muse-ember, META_API_KEY, MODEL_API_KEY) remain in repo sources/docs/config.
 */
class ToolAndContextParityTest {

    private static final Pattern TOOL_SCHEMA_LINE = Pattern.compile("^- ([a-z0-9_]+): (\\{.*\\})$", Pattern.MULTILINE);
    private static final Pattern ISO_TIMESTAMP = Pattern.compile("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}");
    private static final Pattern UUID_PATTERN = Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");

    private static final Map<String, Set<String>> DISPATCHER_ARG_KEYS = Map.ofEntries(
            Map.entry("list_files", Set.of("path", "max_results")),
            Map.entry("search_code", Set.of("query", "path", "max_results")),
            Map.entry("read_file", Set.of("path", "start_line", "end_line")),
            Map.entry("edit_file", Set.of("path", "target", "replacement")),
            Map.entry("create_file", Set.of("path", "content")),
            Map.entry("write_file", Set.of("path", "content")),
            Map.entry("delete_file", Set.of("path")),
            Map.entry("move_file", Set.of("source", "destination")),
            Map.entry("revert_file", Set.of("path")),
            Map.entry("git_diff_summary", Set.of()),
            Map.entry("run_build_and_test", Set.of("command", "timeout_seconds")),
            Map.entry("fetch_open_issues", Set.of("repo", "limit")),
            Map.entry("create_branch_and_commit", Set.of("branch", "message")),
            Map.entry("open_fork_pr", Set.of("repo", "base", "head", "title", "body")),
            Map.entry("rul_graph_blast_radius", Set.of("query_text", "k", "hops")),
            Map.entry("rul_graph_lookup", Set.of("name", "exact")),
            Map.entry("rul_semantic_search", Set.of("query_text", "k", "metric"))
    );

    private static final Set<String> STALE_TOKENS = Set.of(
            "tuannx/adk-java",
            "tuannx/agents",
            "muse-ember",
            "META_API_KEY",
            "MODEL_API_KEY"
    );

    @Test
    void promptToolSchemasMatchDispatcherNamesAndArgKeysOneToOne() {
        Map<String, Set<String>> promptTools = parsePromptToolSchemas(AdkCodeOptimizerAgent.STATIC_SYSTEM_PREFIX);

        Set<String> expectedNames = new LinkedHashSet<>(CodingWorkspaceTools.toolNames());
        expectedNames.addAll(AdkCodegraphMcpToolset.declaredToolNames());

        assertEquals(14, CodingWorkspaceTools.toolNames().size());
        assertEquals(3, AdkCodegraphMcpToolset.declaredToolNames().size());
        assertEquals(expectedNames, promptTools.keySet(), "Prompt tool list must match dispatcher 1:1");
        assertEquals(DISPATCHER_ARG_KEYS, promptTools, "Every tool's documented arg keys must match dispatcher reads 1:1");
    }

    @Test
    void staticPromptCarriesAccurateContextIsImmutableAndPreservesKvCache() {
        String p = AdkCodeOptimizerAgent.STATIC_SYSTEM_PREFIX;
        assertTrue(p.contains("google/adk-java"));
        assertTrue(p.contains("READ-ONLY"));
        assertTrue(p.contains("upstream_automation: false"));
        assertTrue(p.contains("AIKitLLC/adk-java"));
        assertTrue(p.contains("AIKitLLC/adk-java-maintainer-agent"));
        assertTrue(p.contains("mvn -B -ntp test"));
        assertTrue(p.contains("rul_graph_blast_radius"));
        assertTrue(p.contains("3 consecutive stagnant turns"));
        assertTrue(p.contains("\"finish\":bool"));
        assertTrue(p.contains("default 50 files / 2000 lines, hard max 100 files / 2000 lines"));
        assertFalse(ISO_TIMESTAMP.matcher(p).find(), "Static prompt must not embed timestamps");
        assertFalse(UUID_PATTERN.matcher(p).find(), "Static prompt must not embed UUIDs");

        double hitRate = VitalsScorecard.simulatePrefixCacheHitRate(40);
        assertTrue(hitRate >= 95.0, "KV-prefix cache hit rate must stay >= 95%, got " + hitRate);
    }

    @Test
    void optimizerDispatchesEveryDeclaredToolWithoutUnknownErrors(@TempDir Path tempDir) {
        CodingWorkspaceTools tools = new CodingWorkspaceTools(tempDir, "", 50, 2000,
                (cmd, dir, timeout, scrub) -> new CodingWorkspaceTools.CommandOutput(0, "ok", false));
        List<String> invokedCodegraph = new ArrayList<>();
        Map<String, AdkRuntimeModel.FunctionTool> cgTools = new LinkedHashMap<>();
        for (String cgName : AdkCodegraphMcpToolset.declaredToolNames()) {
            cgTools.put(cgName, new AdkRuntimeModel.FunctionTool(cgName, "mock " + cgName, args -> {
                invokedCodegraph.add(cgName);
                return Map.of("ok", true);
            }));
        }

        List<String> allTools = new ArrayList<>(CodingWorkspaceTools.toolNames());
        allTools.addAll(AdkCodegraphMcpToolset.declaredToolNames());
        AtomicInteger idx = new AtomicInteger();
        AdkCodeOptimizerAgent agent = new AdkCodeOptimizerAgent(
                tools,
                (sys, usr) -> {
                    int i = idx.getAndIncrement();
                    if (i < allTools.size()) {
                        String t = allTools.get(i);
                        return "{\"calls\":[{\"tool\":\"" + t + "\",\"args\":{}}],\"finish\":false}";
                    }
                    return "{\"calls\":[],\"finish\":true,\"summary\":\"dispatched all\"}";
                },
                cgTools,
                allTools.size() + 2,
                5,
                allTools.size() + 2
        );

        var res = agent.runTask(".", "Dispatch smoke test", false);
        assertEquals(allTools.size(), res.toolCallsExecuted());
        assertTrue(res.errors().stream().noneMatch(e -> e.contains("Unknown workspace tool")),
                "Unexpected unknown tool error: " + res.errors());
        assertEquals(AdkCodegraphMcpToolset.declaredToolNames(), invokedCodegraph);
    }

    @Test
    void repositoryContainsZeroStaleFrameworkOrLlmReferences() throws Exception {
        Path root = Path.of(".");
        List<String> hits = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(root)) {
            List<Path> files = walk
                    .filter(Files::isRegularFile)
                    .filter(p -> {
                        String s = p.toString().replace('\\', '/');
                        return !s.contains("/.git/") && !s.contains("/target/") && !s.endsWith("ToolAndContextParityTest.java");
                    })
                    .filter(p -> {
                        String s = p.toString();
                        return s.endsWith(".java") || s.endsWith(".yaml") || s.endsWith(".yml")
                                || s.endsWith(".md") || s.endsWith(".json") || s.endsWith(".xml") || s.endsWith(".sh");
                    })
                    .toList();
            for (Path file : files) {
                String text = Files.readString(file, StandardCharsets.UTF_8);
                for (String token : STALE_TOKENS) {
                    if (text.contains(token)) {
                        hits.add(root.relativize(file) + " contains stale token '" + token + "'");
                    }
                }
            }
        }
        assertTrue(hits.isEmpty(), "Stale references found:\n" + String.join("\n", hits));
    }

    private static Map<String, Set<String>> parsePromptToolSchemas(String prompt) {
        Map<String, Set<String>> out = new LinkedHashMap<>();
        Matcher m = TOOL_SCHEMA_LINE.matcher(prompt);
        Pattern keyPattern = Pattern.compile("\"([a-z0-9_]+)\"\\s*:");
        while (m.find()) {
            String name = m.group(1);
            String schemaObj = m.group(2);
            Set<String> keys = new LinkedHashSet<>();
            Matcher km = keyPattern.matcher(schemaObj);
            while (km.find()) {
                keys.add(km.group(1));
            }
            out.put(name, keys);
        }
        return out;
    }
}
