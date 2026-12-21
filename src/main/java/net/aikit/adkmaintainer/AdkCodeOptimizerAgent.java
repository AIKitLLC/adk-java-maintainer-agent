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
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Autonomous batched JSON tool-calling optimizer agent for {@code tuannx/adk-java}.
 *
 * <p>KV-Prefix Cache Optimization invariants (targeting {@code >= 95%} hit rate on DeepSeek Flash):
 * <ul>
 *   <li>All static instructions and output schema live in immutable {@link #STATIC_SYSTEM_PREFIX}.</li>
 *   <li>Task header and append-only {@code ## Execution History} remain byte-identical across turns.</li>
 *   <li>Per-turn dynamic tail is a compact 1-line cursor ({@code Turn T/M | edits=E/F}).</li>
 *   <li>Unchanged {@code read_file} observations are deduplicated into a 1-line
 *       {@code [cache-ref: <path> unchanged since Turn K]} pointer and invalidated on any write.</li>
 * </ul>
 */
public final class AdkCodeOptimizerAgent {

    public static final String STATIC_SYSTEM_PREFIX = """
            You are the ADK Java Maintainer Optimizer Agent for tuannx/adk-java (upstream google/adk-java is 100% read-only).
            Return strictly ONE raw JSON object:
            {"thought":"...","calls":[{"tool":"...","args":{...}}],"finish":false,"summary":""}
            Rules:
            - On Turn 1, invoke rul_graph_blast_radius before any mutating edit.
            - Keep diffs minimal (default 15 files / 400 lines, hard max 35 files / 2000 lines).
            - Preserve Apache License, Version 2.0 headers on every Java file.
            - Never move, rename, or delete META-INF/spring.factories, META-INF/spring/*.imports, or META-INF/services/* classes.
            - Never write secrets or token-like literals.
            - Never repeat identical read_file calls for files marked [cache-ref: <path> unchanged since Turn K].
            - Available workspace tools: list_files, search_code, read_file, edit_file, create_file, delete_file, move_file, revert_file, git_diff_summary.
            - Available codegraph tools: rul_graph_blast_radius, rul_graph_lookup, rul_semantic_search.
            """.strip();

    @FunctionalInterface
    public interface LlmTurnProvider {
        String complete(String systemPrompt, String userPrompt) throws IOException;
    }

    public record ReadCacheEntry(String sha256, int firstTurn) {}

    public record DistilledLesson(
            String lessonId,
            String problemId,
            List<String> gateIds,
            String moduleSubtree,
            String title,
            String invariant,
            String fixPattern,
            String recordedAt
    ) {}

    public record OptimizerResult(
            boolean completed,
            boolean skippedDueToCooldown,
            int turnsExecuted,
            int toolCallsExecuted,
            boolean turn1BlastRadiusSatisfied,
            String summary,
            CodingWorkspaceTools.DiffStats diffStats,
            List<DistilledLesson> distilledLessons,
            List<String> errors
    ) {}

    private final CodingWorkspaceTools workspaceTools;
    private final LlmTurnProvider llmProvider;
    private final Map<String, AdkRuntimeModel.FunctionTool> codegraphTools;
    private final int maxTurns;
    private final int cooldownThreshold;
    private final Map<String, Integer> consecutiveFailuresByModule = new ConcurrentHashMap<>();
    private final List<DistilledLesson> lessons = new ArrayList<>();
    private final Map<String, ReadCacheEntry> readCache = new LinkedHashMap<>();

    public AdkCodeOptimizerAgent(
            CodingWorkspaceTools workspaceTools,
            LlmTurnProvider llmProvider,
            Map<String, AdkRuntimeModel.FunctionTool> codegraphTools,
            int maxTurns,
            int cooldownThreshold
    ) {
        this.workspaceTools = workspaceTools;
        this.llmProvider = llmProvider;
        this.codegraphTools = codegraphTools == null ? Map.of() : new LinkedHashMap<>(codegraphTools);
        this.maxTurns = Math.max(1, maxTurns);
        this.cooldownThreshold = Math.max(1, cooldownThreshold);
    }

    /**
     * Renders a KV-cache-friendly turn prompt: immutable task header + append-only execution history
     * + ultra-compact 1-line dynamic cursor at the very end.
     */
    public static String buildTurnPrompt(
            String moduleSubtree,
            String taskPrompt,
            int turn,
            int maxTurns,
            int editsApplied,
            int maxFiles,
            List<String> history
    ) {
        StringBuilder sb = new StringBuilder();
        sb.append("## Task Context\n");
        sb.append("Module: ").append(normalizeModule(moduleSubtree)).append('\n');
        sb.append("Task: ").append(taskPrompt == null ? "" : taskPrompt.trim()).append('\n');
        sb.append("\n## Execution History\n");
        for (String entry : history) {
            sb.append(entry).append('\n');
        }
        sb.append("\nTurn ").append(turn).append('/').append(maxTurns)
                .append(" | edits=").append(editsApplied).append('/').append(maxFiles);
        return sb.toString();
    }

    /**
     * Deduplicates unchanged {@code read_file} outputs into a compact pointer line so repeated
     * reads never pollute the uncached tail of subsequent turns.
     */
    public String deduplicateReadObservation(String path, String content, int turn) {
        String normPath = path == null ? "" : path.trim().replace('\\', '/');
        String hash = sha256(content == null ? "" : content);
        ReadCacheEntry prev = readCache.get(normPath);
        if (prev != null && prev.sha256().equals(hash)) {
            return "[cache-ref: " + normPath + " unchanged since Turn " + prev.firstTurn() + "]";
        }
        readCache.put(normPath, new ReadCacheEntry(hash, turn));
        return content == null ? "" : content;
    }

    public void invalidateReadCache(String path) {
        if (path != null) {
            readCache.remove(path.trim().replace('\\', '/'));
        }
    }

    public void clearReadCache() {
        readCache.clear();
    }

    public boolean isModuleInCooldown(String moduleSubtree) {
        return consecutiveFailuresByModule.getOrDefault(normalizeModule(moduleSubtree), 0) >= cooldownThreshold;
    }

    public int failureCountFor(String moduleSubtree) {
        return consecutiveFailuresByModule.getOrDefault(normalizeModule(moduleSubtree), 0);
    }

    public List<DistilledLesson> distilledLessons() {
        return List.copyOf(lessons);
    }

    public OptimizerResult runTask(String moduleSubtree, String taskPrompt, boolean requireTurn1BlastRadius) {
        String mod = normalizeModule(moduleSubtree);
        if (isModuleInCooldown(mod)) {
            return new OptimizerResult(
                    false,
                    true,
                    0,
                    0,
                    false,
                    "Skipped module '" + mod + "' due to cooldown (" + failureCountFor(mod)
                            + " consecutive failures >= " + cooldownThreshold + ")",
                    workspaceTools.computeDiffStats(),
                    List.of(),
                    List.of("MODULE_COOLDOWN:" + mod)
            );
        }

        clearReadCache();
        List<String> errors = new ArrayList<>();
        List<DistilledLesson> runLessons = new ArrayList<>();
        List<String> history = new ArrayList<>();

        boolean blastRadiusDone = !requireTurn1BlastRadius;
        int toolCallsExecuted = 0;
        int turnsExecuted = 0;
        int editsApplied = 0;
        boolean finished = false;
        String finalSummary = "";

        for (int turn = 1; turn <= maxTurns; turn++) {
            turnsExecuted = turn;
            String turnPrompt = buildTurnPrompt(
                    mod, taskPrompt, turn, maxTurns, editsApplied,
                    CodingWorkspaceTools.DEFAULT_MAX_CHANGED_FILES, history
            );
            String rawReply;
            try {
                rawReply = llmProvider.complete(STATIC_SYSTEM_PREFIX, turnPrompt);
            } catch (IOException e) {
                errors.add("LLM turn " + turn + " failed: " + e.getMessage());
                recordFailure(mod);
                break;
            }

            Map<String, Object> parsed;
            try {
                parsed = MiniJson.parseObject(extractJsonObject(rawReply));
            } catch (IllegalArgumentException e) {
                errors.add("Turn " + turn + " invalid JSON response: " + e.getMessage());
                history.add("T" + turn + " ERROR: Respond with valid JSON object.");
                continue;
            }

            List<Object> calls = MiniJson.asList(parsed.get("calls"));
            for (Object item : calls) {
                Map<String, Object> call = MiniJson.asObject(item);
                String toolName = MiniJson.asString(call.get("tool"), "").trim();
                Map<String, Object> args = MiniJson.asObject(call.get("args"));
                toolCallsExecuted++;

                if (AdkCodegraphMcpToolset.TOOL_BLAST_RADIUS.equals(toolName)) {
                    blastRadiusDone = true;
                }
                if (isMutatingTool(toolName) && !blastRadiusDone) {
                    String msg = "ERROR: Turn-1 rul_graph_blast_radius required before mutating tool '" + toolName + "'";
                    errors.add(msg);
                    history.add("T" + turn + " " + toolName + " -> " + msg);
                    continue;
                }

                CodingWorkspaceTools.ToolResult result = invokeTool(toolName, args);
                if (!result.ok()) {
                    errors.add(toolName + ": " + result.output());
                } else if (isMutatingTool(toolName)) {
                    editsApplied++;
                    invalidateReadCache(MiniJson.asString(args.get("path"), MiniJson.asString(args.get("source"), "")));
                    if (args.containsKey("destination")) {
                        invalidateReadCache(MiniJson.asString(args.get("destination"), ""));
                    }
                } else if ("revert_file".equals(toolName)) {
                    invalidateReadCache(MiniJson.asString(args.get("path"), ""));
                }

                String observed = result.output();
                if (result.ok() && "read_file".equals(toolName)) {
                    observed = deduplicateReadObservation(MiniJson.asString(args.get("path"), ""), observed, turn);
                }
                history.add("T" + turn + " " + toolName + " ok=" + result.ok() + " " + truncate(observed, 400));
            }

            if (MiniJson.asBoolean(parsed.get("finish"), false)) {
                finalSummary = MiniJson.asString(parsed.get("summary"), "completed");
                finished = true;
                break;
            }
        }

        if (finished && blastRadiusDone && errors.isEmpty()) {
            consecutiveFailuresByModule.put(mod, 0);
            DistilledLesson lesson = distillLesson(mod, taskPrompt, finalSummary);
            lessons.add(lesson);
            runLessons.add(lesson);
        } else {
            recordFailure(mod);
            if (finalSummary.isEmpty()) {
                finalSummary = errors.isEmpty() ? "Max turns reached without finish" : String.join("; ", errors);
            }
        }

        return new OptimizerResult(
                finished && blastRadiusDone && errors.isEmpty(),
                false,
                turnsExecuted,
                toolCallsExecuted,
                blastRadiusDone,
                finalSummary,
                workspaceTools.computeDiffStats(),
                runLessons,
                List.copyOf(errors)
        );
    }

    private CodingWorkspaceTools.ToolResult invokeTool(String toolName, Map<String, Object> args) {
        AdkRuntimeModel.FunctionTool tool = codegraphTools.get(toolName);
        if (tool != null) {
            try {
                return new CodingWorkspaceTools.ToolResult(true, MiniJson.stringify(tool.invoke(args)));
            } catch (Exception e) {
                return new CodingWorkspaceTools.ToolResult(false, "ERROR: " + e.getMessage());
            }
        }
        return workspaceTools.dispatch(toolName, args);
    }

    private DistilledLesson distillLesson(String mod, String taskPrompt, String summary) {
        String slug = mod.toUpperCase().replaceAll("[^A-Z0-9]+", "-").replaceAll("^-|-$", "");
        if (slug.isEmpty()) {
            slug = "CORE";
        }
        int seq = lessons.size() + 1;
        return new DistilledLesson(
                "LESSON-ADK-" + slug + "-" + seq,
                "PROB-JVM-ADK-MAINTENANCE",
                List.of(GateEvaluator.GATE_BUILD_TEST, GateEvaluator.GATE_RUL_CODEGRAPH, GateEvaluator.GATE_CUSTOM_SESSION_SYMMETRY),
                mod,
                truncate(taskPrompt, 80),
                "Run Turn-1 rul_graph_blast_radius and preserve Apache-2.0 headers and META-INF SPI contracts.",
                truncate(summary, 200),
                Instant.now().toString()
        );
    }

    private void recordFailure(String mod) {
        consecutiveFailuresByModule.merge(mod, 1, Integer::sum);
    }

    private static boolean isMutatingTool(String toolName) {
        return switch (toolName) {
            case "edit_file", "create_file", "delete_file", "move_file" -> true;
            default -> false;
        };
    }

    private static String normalizeModule(String moduleSubtree) {
        if (moduleSubtree == null || moduleSubtree.isBlank()) {
            return ".";
        }
        return moduleSubtree.trim().replace('\\', '/').replaceAll("^/+|/+$", "");
    }

    private static String extractJsonObject(String raw) {
        if (raw == null) {
            return "";
        }
        String trimmed = raw.trim();
        if (trimmed.startsWith("```")) {
            int firstNewline = trimmed.indexOf('\n');
            int lastFence = trimmed.lastIndexOf("```");
            if (firstNewline > 0 && lastFence > firstNewline) {
                return trimmed.substring(firstNewline + 1, lastFence).trim();
            }
        }
        return trimmed;
    }

    private static String sha256(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max);
    }
}
