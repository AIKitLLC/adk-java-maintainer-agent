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
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Autonomous batched JSON tool-calling optimizer agent for {@code AIKitLLC/adk-java}
 * and self-dogfooding maintenance of {@code AIKitLLC/adk-java-maintainer-agent}.
 *
 * <p>KV-Prefix Cache Optimization invariants (targeting {@code >= 95%} hit rate on DeepSeek Flash):
 * <ul>
 *   <li>All static instructions and output schema live in immutable {@link #STATIC_SYSTEM_PREFIX}.</li>
 *   <li>Task header and append-only {@code ## Execution History} remain byte-identical across turns.</li>
 *   <li>Per-turn dynamic tail is a compact 1-line cursor ({@code Turn T/M | edits=E/F}).</li>
 *   <li>Unchanged {@code read_file} observations are deduplicated into a 1-line
 *       {@code [cache-ref: <path> unchanged since Turn K]} pointer and invalidated on any write.</li>
 * </ul>
 *
 * <p>Anti-thrashing invariants (Wave 8):
 * <ul>
 *   <li>Deterministic stagnation early-stop after {@value #DEFAULT_MAX_STAGNANT_ATTEMPTS} consecutive
 *       non-improving turns (reverts dirty files and records a structured {@link TargetDiagnosis}).</li>
 *   <li>Target rotation via {@link #runTargetsWithRotation(List)} so one stalled module never blocks the batch.</li>
 *   <li>CLI modes: {@code arcade-improve}, {@code bug-fix}, and {@code dogfood-self}.</li>
 * </ul>
 */
public final class AdkCodeOptimizerAgent {

    public static final int DEFAULT_MAX_STAGNANT_ATTEMPTS = 3;
    public static final String MODE_ARCADE_IMPROVE = "arcade-improve";
    public static final String MODE_BUG_FIX = "bug-fix";
    public static final String MODE_DOGFOOD_SELF = "dogfood-self";

    public static final String STATIC_SYSTEM_PREFIX = """
            You are the ADK Java Maintainer Optimizer Agent.
            Repository Context:
            - upstream_repo: google/adk-java (READ-ONLY; upstream_automation: false; NEVER write, comment, push, or open PRs upstream)
            - fork_repo: AIKitLLC/adk-java (writable target for arcade-improve / bug-fix)
            - self_repo: AIKitLLC/adk-java-maintainer-agent (writable target for dogfood-self)
            - Build & test: mvn -B -ntp test (or ./mvnw -B -ntp test); verify Apache License, Version 2.0 headers on every Java file
            - Diff budget: default 50 files / 2000 lines, hard max 100 files / 2000 lines
            - Governance: PRs allowed only on auto/arcade-*, auto/fix-*, or fix/issue-* (never draft); explicit tuannx approval required for any upstream action
            Output Format (strictly ONE raw JSON object, no markdown prose):
            {"thought":string,"calls":[{"tool":string,"args":object}],"finish":bool,"summary":string}
            Rules:
            - On Turn 1, invoke rul_graph_blast_radius before any mutating edit (edit_file, create_file, write_file, delete_file, move_file).
            - Preserve META-INF/spring.factories, META-INF/spring/*.imports, and META-INF/services/* registered SPI classes.
            - Never write secrets or token-like literals. Never repeat identical read_file calls marked [cache-ref: <path> unchanged since Turn K].
            - Stop and set "finish":true promptly once tests pass; after 3 consecutive stagnant turns the harness reverts dirty files and rotates target.
            Tool Argument Schemas (14 workspace + 3 rul-codegraph = 17 tools):
            - list_files: {"path":string,"max_results":int}
            - search_code: {"query":string,"path":string,"max_results":int}
            - read_file: {"path":string,"start_line":int,"end_line":int}
            - edit_file: {"path":string,"target":string,"replacement":string}
            - create_file: {"path":string,"content":string}
            - write_file: {"path":string,"content":string}
            - delete_file: {"path":string}
            - move_file: {"source":string,"destination":string}
            - revert_file: {"path":string}
            - git_diff_summary: {}
            - run_build_and_test: {"command":string,"timeout_seconds":int}
            - fetch_open_issues: {"repo":string,"limit":int}
            - create_branch_and_commit: {"branch":string,"message":string}
            - open_fork_pr: {"repo":string,"base":string,"head":string,"title":string,"body":string}
            - rul_graph_blast_radius: {"query_text":string,"k":int,"hops":int}
            - rul_graph_lookup: {"name":string,"exact":bool}
            - rul_semantic_search: {"query_text":string,"k":int,"metric":string}
            """.strip();

    @FunctionalInterface
    public interface LlmTurnProvider {
        String complete(String systemPrompt, String userPrompt) throws IOException;
    }

    public record ReadCacheEntry(String sha256, int firstTurn) {}

    public record TargetTask(String moduleSubtree, String taskPrompt, boolean requireTurn1BlastRadius) {}

    public record TargetDiagnosis(
            String moduleSubtree,
            String status,
            String reason,
            int turnsExecuted,
            int stagnantAttempts,
            int revertedFiles,
            List<String> changedFiles,
            List<String> errors
    ) {}

    public record BatchRunReport(
            int totalTargets,
            int completedTargets,
            int stagnantTargets,
            int skippedTargets,
            int failedTargets,
            List<OptimizerResult> results,
            List<TargetDiagnosis> diagnoses
    ) {}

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
            boolean stagnated,
            int turnsExecuted,
            int toolCallsExecuted,
            int stagnantAttempts,
            boolean turn1BlastRadiusSatisfied,
            String summary,
            CodingWorkspaceTools.DiffStats diffStats,
            List<DistilledLesson> distilledLessons,
            TargetDiagnosis diagnosis,
            List<String> errors
    ) {}

    private final CodingWorkspaceTools workspaceTools;
    private final LlmTurnProvider llmProvider;
    private final Map<String, AdkRuntimeModel.FunctionTool> codegraphTools;
    private final int maxTurns;
    private final int cooldownThreshold;
    private final int maxStagnantAttempts;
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
        this(workspaceTools, llmProvider, codegraphTools, maxTurns, cooldownThreshold, DEFAULT_MAX_STAGNANT_ATTEMPTS);
    }

    public AdkCodeOptimizerAgent(
            CodingWorkspaceTools workspaceTools,
            LlmTurnProvider llmProvider,
            Map<String, AdkRuntimeModel.FunctionTool> codegraphTools,
            int maxTurns,
            int cooldownThreshold,
            int maxStagnantAttempts
    ) {
        this.workspaceTools = workspaceTools;
        this.llmProvider = llmProvider;
        this.codegraphTools = codegraphTools == null ? Map.of() : new LinkedHashMap<>(codegraphTools);
        this.maxTurns = Math.max(1, maxTurns);
        this.cooldownThreshold = Math.max(1, cooldownThreshold);
        this.maxStagnantAttempts = Math.max(1, maxStagnantAttempts);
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

    public int maxStagnantAttempts() {
        return maxStagnantAttempts;
    }

    public List<DistilledLesson> distilledLessons() {
        return List.copyOf(lessons);
    }

    /** Runs a batch of targets sequentially, early-stopping and reverting stagnant targets before rotating. */
    public BatchRunReport runTargetsWithRotation(List<TargetTask> targets) {
        List<OptimizerResult> results = new ArrayList<>();
        List<TargetDiagnosis> diagnoses = new ArrayList<>();
        int completed = 0;
        int stagnant = 0;
        int skipped = 0;
        int failed = 0;
        for (TargetTask task : targets) {
            OptimizerResult res = runTask(task.moduleSubtree(), task.taskPrompt(), task.requireTurn1BlastRadius());
            results.add(res);
            diagnoses.add(res.diagnosis());
            if (res.skippedDueToCooldown()) {
                skipped++;
            } else if (res.completed()) {
                completed++;
            } else if (res.stagnated()) {
                stagnant++;
            } else {
                failed++;
            }
        }
        return new BatchRunReport(targets.size(), completed, stagnant, skipped, failed, List.copyOf(results), List.copyOf(diagnoses));
    }

    public OptimizerResult runTask(String moduleSubtree, String taskPrompt, boolean requireTurn1BlastRadius) {
        String mod = normalizeModule(moduleSubtree);
        if (isModuleInCooldown(mod)) {
            String reason = "Skipped module '" + mod + "' due to cooldown (" + failureCountFor(mod)
                    + " consecutive failures >= " + cooldownThreshold + ")";
            TargetDiagnosis diag = new TargetDiagnosis(
                    mod, "COOLDOWN_SKIPPED", reason, 0, 0, 0,
                    workspaceTools.computeDiffStats().changedFiles(),
                    List.of("MODULE_COOLDOWN:" + mod)
            );
            return new OptimizerResult(
                    false, true, false, 0, 0, 0, false, reason,
                    workspaceTools.computeDiffStats(), List.of(), diag, List.of("MODULE_COOLDOWN:" + mod)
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
        int stagnantAttempts = 0;
        boolean stagnated = false;
        boolean finished = false;
        int revertedFiles = 0;
        String finalSummary = "";
        String previousDiffSignature = diffSignature(workspaceTools.computeDiffStats());

        for (int turn = 1; turn <= maxTurns; turn++) {
            turnsExecuted = turn;
            int editsBeforeTurn = editsApplied;
            boolean turnHadError = false;
            boolean turnHadBuildFailure = false;
            boolean turnRanBlastRadius = false;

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
                turnHadError = true;
                errors.add("Turn " + turn + " invalid JSON response: " + e.getMessage());
                history.add("T" + turn + " ERROR: Respond with valid JSON object.");
                stagnantAttempts++;
                if (stagnantAttempts >= maxStagnantAttempts) {
                    stagnated = true;
                    revertedFiles = workspaceTools.revertAll();
                    finalSummary = "Stagnation early-stop on '" + mod + "' after " + stagnantAttempts
                            + " consecutive non-improving turn(s); reverted " + revertedFiles + " file(s).";
                    break;
                }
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
                    turnRanBlastRadius = true;
                }
                if (isMutatingTool(toolName) && !blastRadiusDone) {
                    String msg = "ERROR: Turn-1 rul_graph_blast_radius required before mutating tool '" + toolName + "'";
                    errors.add(msg);
                    turnHadError = true;
                    history.add("T" + turn + " " + toolName + " -> " + msg);
                    continue;
                }

                CodingWorkspaceTools.ToolResult result = invokeTool(toolName, args);
                if (!result.ok()) {
                    errors.add(toolName + ": " + result.output());
                    turnHadError = true;
                    if ("run_build_and_test".equals(toolName)) {
                        turnHadBuildFailure = true;
                    }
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

            String currentDiffSignature = diffSignature(workspaceTools.computeDiffStats());
            boolean madeEditProgress = editsApplied > editsBeforeTurn && !currentDiffSignature.equals(previousDiffSignature);
            previousDiffSignature = currentDiffSignature;

            if (turnHadError || turnHadBuildFailure || (!madeEditProgress && !turnRanBlastRadius)) {
                stagnantAttempts++;
                if (stagnantAttempts >= maxStagnantAttempts) {
                    stagnated = true;
                    revertedFiles = workspaceTools.revertAll();
                    finalSummary = "Stagnation early-stop on '" + mod + "' after " + stagnantAttempts
                            + " consecutive non-improving turn(s); reverted " + revertedFiles + " file(s) and rotated.";
                    break;
                }
            } else {
                stagnantAttempts = 0;
            }
        }

        boolean succeeded = finished && blastRadiusDone && errors.isEmpty() && !stagnated;
        String diagStatus;
        if (succeeded) {
            diagStatus = "COMPLETED";
            consecutiveFailuresByModule.put(mod, 0);
            DistilledLesson lesson = distillLesson(mod, taskPrompt, finalSummary);
            lessons.add(lesson);
            runLessons.add(lesson);
        } else {
            recordFailure(mod);
            diagStatus = stagnated ? "STAGNANT_EARLY_STOP" : "FAILED";
            if (finalSummary.isEmpty()) {
                finalSummary = errors.isEmpty() ? "Max turns reached without finish" : String.join("; ", errors);
            }
        }

        CodingWorkspaceTools.DiffStats finalStats = workspaceTools.computeDiffStats();
        TargetDiagnosis diag = new TargetDiagnosis(
                mod,
                diagStatus,
                truncate(finalSummary, 400),
                turnsExecuted,
                stagnantAttempts,
                revertedFiles,
                finalStats.changedFiles(),
                List.copyOf(errors)
        );

        return new OptimizerResult(
                succeeded,
                false,
                stagnated,
                turnsExecuted,
                toolCallsExecuted,
                stagnantAttempts,
                blastRadiusDone,
                finalSummary,
                finalStats,
                runLessons,
                diag,
                List.copyOf(errors)
        );
    }

    /** Executes CLI modes ({@code arcade-improve}, {@code bug-fix}, {@code dogfood-self}) emitting structured JSON/MD deliverables. */
    public static int runCli(String[] args) throws Exception {
        String mode = MODE_DOGFOOD_SELF;
        Path repoRoot = Path.of(".");
        String targetRepo = "";
        String moduleSubtree = "";
        String taskPrompt = "";
        String issueNumber = "";
        int maxTurns = 12;
        int maxStagnant = DEFAULT_MAX_STAGNANT_ATTEMPTS;
        boolean dryRun = false;
        Path outputJson = null;
        Path outputMd = null;
        Path receiptPath = null;

        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            if ("--dry-run".equals(arg)) {
                dryRun = true;
            } else if ("--mode".equals(arg) && i + 1 < args.length) {
                mode = args[++i];
            } else if ("--repo-root".equals(arg) && i + 1 < args.length) {
                repoRoot = Path.of(args[++i]);
            } else if ("--target-repo".equals(arg) && i + 1 < args.length) {
                targetRepo = args[++i];
            } else if ("--module".equals(arg) && i + 1 < args.length) {
                moduleSubtree = args[++i];
            } else if ("--task".equals(arg) && i + 1 < args.length) {
                taskPrompt = args[++i];
            } else if ("--issue-number".equals(arg) && i + 1 < args.length) {
                issueNumber = args[++i];
            } else if ("--max-turns".equals(arg) && i + 1 < args.length) {
                maxTurns = Integer.parseInt(args[++i]);
            } else if ("--max-stagnant".equals(arg) && i + 1 < args.length) {
                maxStagnant = Integer.parseInt(args[++i]);
            } else if ("--output-json".equals(arg) && i + 1 < args.length) {
                outputJson = Path.of(args[++i]);
            } else if ("--output-md".equals(arg) && i + 1 < args.length) {
                outputMd = Path.of(args[++i]);
            } else if ("--receipt".equals(arg) && i + 1 < args.length) {
                receiptPath = Path.of(args[++i]);
            } else if ("--help".equals(arg) || "-h".equals(arg)) {
                System.out.println("Usage: AdkCodeOptimizerAgent --mode <arcade-improve|bug-fix|dogfood-self> "
                        + "[--repo-root <dir>] [--target-repo <owner/repo>] [--module <path>] [--task <text>] "
                        + "[--issue-number <n>] [--max-turns <n>] [--max-stagnant <n>] [--dry-run] "
                        + "[--output-json <path>] [--output-md <path>] [--receipt <path>]");
                return 0;
            } else {
                System.err.println("Unknown option: " + arg);
                return 2;
            }
        }

        if (!List.of(MODE_ARCADE_IMPROVE, MODE_BUG_FIX, MODE_DOGFOOD_SELF).contains(mode)) {
            System.err.println("Unsupported --mode '" + mode + "'. Expected arcade-improve, bug-fix, or dogfood-self.");
            return 2;
        }

        String effectiveRepo = targetRepo.isBlank()
                ? (MODE_DOGFOOD_SELF.equals(mode) ? CodingWorkspaceTools.SELF_REPO : CodingWorkspaceTools.FORK_REPO)
                : targetRepo.trim();
        if (effectiveRepo.equalsIgnoreCase(CodingWorkspaceTools.UPSTREAM_REPO)) {
            System.err.println("SAFETY ABORT: Upstream repository '" + CodingWorkspaceTools.UPSTREAM_REPO + "' is read-only.");
            return 3;
        }

        String effectiveModule = moduleSubtree.isBlank()
                ? (MODE_DOGFOOD_SELF.equals(mode) ? "src/main/java" : "")
                : moduleSubtree.trim();
        String effectiveTask = taskPrompt.isBlank() ? defaultTaskForMode(mode, effectiveRepo, issueNumber) : taskPrompt.trim();

        Map<String, Object> llmReadiness = DeepSeekFlashLlmClient.readiness(System.getenv());
        boolean hasLlmKey = MiniJson.asBoolean(llmReadiness.get("api_key_present"), false)
                || MiniJson.asBoolean(llmReadiness.get("openrouter_configured"), false)
                || MiniJson.asBoolean(llmReadiness.get("gemini_configured"), false);

        List<String> allDeclaredTools = new ArrayList<>(CodingWorkspaceTools.toolNames());
        allDeclaredTools.addAll(AdkCodegraphMcpToolset.declaredToolNames());

        CodingWorkspaceTools tools = new CodingWorkspaceTools(repoRoot, effectiveModule);
        double kvHitRate = VitalsScorecard.simulatePrefixCacheHitRate(40);
        VitalsScorecard.Scorecard vitals = VitalsScorecard.buildCandidate(mode, System.getenv().getOrDefault("GITHUB_SHA", "local"), kvHitRate, 100.0);

        Map<String, Object> report = new LinkedHashMap<>();
        report.put("schema_version", "1.0");
        report.put("project", "adk-java");
        report.put("mode", mode);
        report.put("target_repo", effectiveRepo);
        report.put("upstream_automation", false);
        report.put("dry_run", dryRun);
        report.put("module", effectiveModule.isEmpty() ? "." : effectiveModule);
        report.put("task", effectiveTask);
        report.put("issue_number", issueNumber.isEmpty() ? null : issueNumber);
        report.put("max_stagnant_attempts", maxStagnant);
        report.put("llm_key_configured", hasLlmKey);
        report.put("kv_prefix_cache_hit_rate_pct", kvHitRate);
        report.put("vitals_composite_score", vitals.compositeScore());
        report.put("tools_available", allDeclaredTools);

        if (!dryRun && hasLlmKey) {
            DeepSeekFlashLlmClient llmClient = DeepSeekFlashLlmClient.fromEnv(System.getenv());
            Path mcpBin = AdkCodegraphMcpToolset.defaultBinaryPath();
            Path scanDir = effectiveModule.isEmpty() ? repoRoot : repoRoot.resolve(effectiveModule);
            if (!Files.isDirectory(scanDir)) {
                scanDir = repoRoot;
            }
            AdkCodegraphMcpToolset toolset = null;
            Map<String, AdkRuntimeModel.FunctionTool> cgTools = new LinkedHashMap<>();
            boolean codegraphAttached = false;
            String codegraphStatus = "unavailable";
            try {
                if (Files.isExecutable(mcpBin) && Files.isDirectory(scanDir)) {
                    try {
                        toolset = AdkCodegraphMcpToolset.start(mcpBin, Duration.ofSeconds(20));
                        toolset.ingestJvmDirectory(scanDir);
                        for (AdkRuntimeModel.FunctionTool ft : toolset.asFunctionTools()) {
                            cgTools.put(ft.name(), ft);
                        }
                        codegraphAttached = true;
                        codegraphStatus = "attached:" + mcpBin;
                    } catch (IOException e) {
                        codegraphStatus = "fallback:" + e.getMessage();
                        if (toolset != null) {
                            toolset.close();
                            toolset = null;
                        }
                    }
                } else {
                    codegraphStatus = "binary-not-installed:" + mcpBin;
                }

                AdkCodeOptimizerAgent agent = new AdkCodeOptimizerAgent(
                        tools,
                        (sys, usr) -> llmClient.complete(sys, usr).content(),
                        cgTools,
                        maxTurns,
                        2,
                        maxStagnant
                );
                OptimizerResult res = agent.runTask(effectiveModule, effectiveTask, codegraphAttached);
                report.put("execution_mode", "live-llm");
                report.put("codegraph_attached", codegraphAttached);
                report.put("codegraph_status", codegraphStatus);
                report.put("completed", res.completed());
                report.put("stagnated", res.stagnated());
                report.put("turns_executed", res.turnsExecuted());
                report.put("tool_calls_executed", res.toolCallsExecuted());
                report.put("changed_files", res.diffStats().changedFiles());
                report.put("total_changed_lines", res.diffStats().totalChangedLines());
                report.put("summary", res.summary());
                report.put("diagnosis", Map.of(
                        "module", res.diagnosis().moduleSubtree(),
                        "status", res.diagnosis().status(),
                        "reason", res.diagnosis().reason(),
                        "stagnant_attempts", res.diagnosis().stagnantAttempts(),
                        "reverted_files", res.diagnosis().revertedFiles()
                ));
                if (toolset != null && receiptPath != null) {
                    Map<String, Object> receipt = toolset.emitReceipt("adk-java", "jvm-java", 0, 160, 0, receiptPath);
                    report.put("codegraph_receipt", receiptPath.toString());
                    report.put("codegraph_receipt_passed", MiniJson.asBoolean(receipt.get("passed"), false));
                }
            } finally {
                if (toolset != null) {
                    toolset.close();
                }
            }
        } else {
            AdkJavaDogfoodMaintainer maintainer = new AdkJavaDogfoodMaintainer();
            Path javaSrc = repoRoot.resolve("src/main/java");
            AdkJavaDogfoodMaintainer.GateOutcome licenseCheck = Files.isDirectory(javaSrc)
                    ? maintainer.verifyApacheLicenseHeaders(javaSrc)
                    : new AdkJavaDogfoodMaintainer.GateOutcome(GateEvaluator.GATE_CUSTOM_LICENSE_HEADER, true, "Skipped (src/main/java absent)");
            CodingWorkspaceTools.ToolResult listed = tools.listFiles(effectiveModule, 50);
            int fileCount = listed.ok() && !listed.output().isBlank() ? listed.output().split("\\R").length : 0;
            String diagStatus = dryRun ? "DIAGNOSTIC_DRY_RUN" : "DIAGNOSTIC_MISSING_API_KEY";
            String diagReason = dryRun
                    ? "dry_run=true requested"
                    : "No LLM API key configured (set DEEPSEEK_API_KEY, OPENROUTER_API_KEY, or GEMINI_API_KEY)";
            report.put("execution_mode", dryRun ? "dry-run-diagnostic" : "missing-api-key-diagnostic");
            report.put("codegraph_attached", false);
            report.put("completed", false);
            report.put("stagnated", false);
            report.put("turns_executed", 0);
            report.put("changed_files", List.of());
            report.put("scanned_file_count", fileCount);
            report.put("license_header_gate_passed", licenseCheck.passed());
            report.put("license_header_gate_detail", licenseCheck.detail());
            report.put("summary", "Structured diagnostic deliverable ready for " + effectiveRepo
                    + " (" + fileCount + " files inspected, KV cache sim=" + kvHitRate + "%, license_ok=" + licenseCheck.passed()
                    + ", reason=" + diagReason + ").");
            report.put("diagnosis", Map.of(
                    "module", effectiveModule.isEmpty() ? "." : effectiveModule,
                    "status", diagStatus,
                    "reason", diagReason,
                    "stagnant_attempts", 0,
                    "reverted_files", 0
            ));
        }

        String json = MiniJson.prettyPrint(report);
        String md = renderCliMarkdown(report);
        writeIfSet(outputJson, json);
        writeIfSet(outputMd, md);
        System.out.print(json);
        return 0;
    }

    public static void main(String[] args) throws Exception {
        int code = runCli(args);
        if (code != 0) {
            System.exit(code);
        }
    }

    private static String defaultTaskForMode(String mode, String repo, String issueNumber) {
        return switch (mode) {
            case MODE_BUG_FIX -> issueNumber.isBlank()
                    ? "Diagnose top open bug issue from google/adk-java (read-only) and prepare minimal tested fix in " + repo
                    : "Reproduce and fix google/adk-java#" + issueNumber + " inside fork " + repo + " with minimal diff and unit tests";
            case MODE_DOGFOOD_SELF -> "Self-dogfood audit and minimal reliability/maintainability improvement on " + repo
                    + " while preserving 100% tests, Apache-2.0 headers, and >=95% KV-prefix cache hit rate";
            default -> "Improve architectural health (0 new cycles, 0 new high smells) on " + repo + " within minimal diff budget";
        };
    }

    private static String renderCliMarkdown(Map<String, Object> report) {
        StringBuilder sb = new StringBuilder();
        sb.append("## ADK Java Optimizer — `").append(report.get("mode")).append("`\n\n");
        sb.append("- **Target repo:** `").append(report.get("target_repo")).append("` (upstream automation: `false`)\n");
        sb.append("- **Execution mode:** `").append(report.get("execution_mode")).append("` | **dry_run:** `").append(report.get("dry_run")).append("`\n");
        sb.append("- **Module:** `").append(report.get("module")).append("` | **Max stagnant attempts:** `").append(report.get("max_stagnant_attempts")).append("`\n");
        sb.append("- **KV Cache Sim (`V05`):** **`").append(report.get("kv_prefix_cache_hit_rate_pct")).append("%`** | **20-Vital Composite:** **`")
                .append(report.get("vitals_composite_score")).append("`**\n");
        sb.append("- **Summary:** ").append(report.get("summary")).append('\n');
        return sb.toString();
    }

    private static void writeIfSet(Path path, String content) throws IOException {
        if (path != null) {
            Path parent = path.toAbsolutePath().normalize().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(path, content, StandardCharsets.UTF_8);
        }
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

    private static String diffSignature(CodingWorkspaceTools.DiffStats stats) {
        return stats.changedFiles() + "|" + stats.addedLines() + "|" + stats.deletedLines();
    }

    private void recordFailure(String mod) {
        consecutiveFailuresByModule.merge(mod, 1, Integer::sum);
    }

    private static boolean isMutatingTool(String toolName) {
        return switch (toolName) {
            case "edit_file", "create_file", "write_file", "delete_file", "move_file" -> true;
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
