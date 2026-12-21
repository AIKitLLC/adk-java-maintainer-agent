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
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Autonomous batched JSON tool-calling optimizer agent for {@code tuannx/adk-java}.
 *
 * <p>Features:
 * <ul>
 *   <li>Mandatory Turn-1 {@code rul-codegraph} blast-radius verification before edits.</li>
 *   <li>Batched JSON tool-call execution over {@link CodingWorkspaceTools} and optional codegraph tools.</li>
 *   <li>Module-subtree cooldown after consecutive failures to prevent thrashing.</li>
 *   <li>Structured lesson distillation ({@code LESSON-*}, {@code PROB-*}, {@code GATE-*}).</li>
 * </ul>
 */
public final class AdkCodeOptimizerAgent {

    @FunctionalInterface
    public interface LlmTurnProvider {
        String complete(String systemPrompt, String userPrompt) throws IOException;
    }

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
    private final Map<String, Map<String, Object>> codegraphHandlers;
    private final int maxTurns;
    private final int cooldownThreshold;
    private final Map<String, Integer> consecutiveFailuresByModule = new ConcurrentHashMap<>();
    private final List<DistilledLesson> lessons = new ArrayList<>();

    public AdkCodeOptimizerAgent(
            CodingWorkspaceTools workspaceTools,
            LlmTurnProvider llmProvider,
            Map<String, AdkRuntimeModel.FunctionTool> codegraphTools,
            int maxTurns,
            int cooldownThreshold
    ) {
        this.workspaceTools = workspaceTools;
        this.llmProvider = llmProvider;
        this.codegraphHandlers = new LinkedHashMap<>();
        if (codegraphTools != null) {
            codegraphTools.forEach((name, tool) -> this.codegraphHandlers.put(name, Map.of("tool", tool)));
        }
        this.maxTurns = Math.max(1, maxTurns);
        this.cooldownThreshold = Math.max(1, cooldownThreshold);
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

        List<String> errors = new ArrayList<>();
        List<DistilledLesson> runLessons = new ArrayList<>();
        StringBuilder transcript = new StringBuilder();
        transcript.append("Task for module ").append(mod).append(": ").append(taskPrompt).append('\n');

        boolean blastRadiusDone = !requireTurn1BlastRadius;
        int toolCallsExecuted = 0;
        int turnsExecuted = 0;
        boolean finished = false;
        String finalSummary = "";

        String systemPrompt = """
                You are the ADK Java Maintainer Optimizer Agent for tuannx/adk-java.
                Return a strict JSON object: {"thought":"...","calls":[{"tool":"...","args":{...}}],"finish":false,"summary":""}.
                On Turn 1, invoke rul_graph_blast_radius before any mutating edit.
                Keep changes minimal, preserve Apache-2.0 headers and META-INF SPI registrations.
                """;

        for (int turn = 1; turn <= maxTurns; turn++) {
            turnsExecuted = turn;
            String rawReply;
            try {
                rawReply = llmProvider.complete(systemPrompt, transcript.toString());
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
                transcript.append("ERROR: Respond with valid JSON object.\n");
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
                    transcript.append("TOOL ").append(toolName).append(" -> ").append(msg).append('\n');
                    continue;
                }

                CodingWorkspaceTools.ToolResult result = invokeTool(toolName, args);
                if (!result.ok()) {
                    errors.add(toolName + ": " + result.output());
                }
                transcript.append("TOOL ").append(toolName)
                        .append(" ok=").append(result.ok())
                        .append(" output=").append(truncate(result.output(), 400))
                        .append('\n');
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
        Map<String, Object> entry = codegraphHandlers.get(toolName);
        if (entry != null) {
            try {
                AdkRuntimeModel.FunctionTool tool = (AdkRuntimeModel.FunctionTool) entry.get("tool");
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

    private static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max);
    }
}
