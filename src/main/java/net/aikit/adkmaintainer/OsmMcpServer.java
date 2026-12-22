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

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Inbound stdio JSON-RPC 2.0 MCP server ({@code 2024-11-05}) exposing all 6 deterministic
 * {@code osm.*} tools for the {@code adk-java} pair ({@code google/adk-java} &lt;-&gt; {@code AIKitLLC/adk-java}).
 */
public final class OsmMcpServer {

    public static final String SERVER_NAME = "adk-java-maintainer-mcp";
    public static final String SERVER_VERSION = "0.1.0";
    public static final String PROTOCOL_VERSION = "2024-11-05";

    public static final String TOOL_LIST_PAIRS = "osm.list_pairs";
    public static final String TOOL_DETECT_DRIFT = "osm.detect_drift";
    public static final String TOOL_DOGFOOD_SELFCHECK = "osm.run_dogfood_selfcheck";
    public static final String TOOL_SELF_REBUILD_RERUN = "osm.self_rebuild_rerun";
    public static final String TOOL_CROSS_COMPARE = "osm.cross_compare";
    public static final String TOOL_QUERY_LESSONS = "osm.query_lessons";

    public static final List<String> EXPOSED_TOOLS = List.of(
            TOOL_LIST_PAIRS,
            TOOL_DETECT_DRIFT,
            TOOL_DOGFOOD_SELFCHECK,
            TOOL_SELF_REBUILD_RERUN,
            TOOL_CROSS_COMPARE,
            TOOL_QUERY_LESSONS
    );

    private final Path repoRoot;
    private final AdkJavaDogfoodMaintainer maintainer;

    public OsmMcpServer(Path repoRoot) {
        this(repoRoot, new AdkJavaDogfoodMaintainer());
    }

    public OsmMcpServer(Path repoRoot, AdkJavaDogfoodMaintainer maintainer) {
        this.repoRoot = repoRoot.toAbsolutePath().normalize();
        this.maintainer = maintainer;
    }

    public void serveStdio(InputStream input, OutputStream output) throws IOException {
        BufferedReader reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8));
        BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(output, StandardCharsets.UTF_8));
        String line;
        while ((line = reader.readLine()) != null) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            String response = handleJsonRpcMessage(trimmed);
            if (response != null) {
                writer.write(response);
                writer.newLine();
                writer.flush();
            }
        }
    }

    public String handleJsonRpcMessage(String rawJson) {
        Map<String, Object> req;
        try {
            req = MiniJson.parseObject(rawJson);
        } catch (IllegalArgumentException e) {
            return errorResponse(null, -32700, "Parse error: " + e.getMessage());
        }
        Object id = req.get("id");
        String method = MiniJson.asString(req.get("method"), "");
        Map<String, Object> params = MiniJson.asObject(req.get("params"));

        if (id == null && method.startsWith("notifications/")) {
            return null;
        }
        return switch (method) {
            case "initialize" -> successResponse(id, Map.of(
                    "protocolVersion", PROTOCOL_VERSION,
                    "capabilities", Map.of("tools", Map.of("listChanged", false)),
                    "serverInfo", Map.of("name", SERVER_NAME, "version", SERVER_VERSION),
                    "instructions", "ADK Java Maintainer MCP server exposing 6 osm.* tools for google/adk-java <-> AIKitLLC/adk-java."
            ));
            case "ping" -> successResponse(id, Map.of());
            case "tools/list" -> successResponse(id, Map.of("tools", toolDescriptors()));
            case "tools/call" -> handleToolsCall(id, params);
            default -> errorResponse(id, -32601, "Method not found: " + method);
        };
    }

    private String handleToolsCall(Object id, Map<String, Object> params) {
        String name = MiniJson.asString(params.get("name"), "").trim();
        Map<String, Object> args = MiniJson.asObject(params.get("arguments"));
        if (name.isEmpty()) {
            return errorResponse(id, -32602, "Invalid params: missing tool name");
        }
        if (!EXPOSED_TOOLS.contains(name)) {
            return errorResponse(id, -32602, "Unknown tool '" + name + "'");
        }
        try {
            Map<String, Object> payload = executeTool(name, args);
            return successResponse(id, Map.of(
                    "isError", false,
                    "content", List.of(Map.of("type", "text", "text", MiniJson.stringify(payload))),
                    "structuredContent", payload
            ));
        } catch (Exception e) {
            return successResponse(id, Map.of(
                    "isError", true,
                    "content", List.of(Map.of("type", "text", "text", "ERROR: " + e.getMessage()))
            ));
        }
    }

    private Map<String, Object> executeTool(String name, Map<String, Object> args) throws IOException {
        return switch (name) {
            case TOOL_LIST_PAIRS -> listPairs();
            case TOOL_DETECT_DRIFT -> detectDrift(args);
            case TOOL_DOGFOOD_SELFCHECK -> runSelfcheck();
            case TOOL_SELF_REBUILD_RERUN -> runSelfRebuildPreview(args);
            case TOOL_CROSS_COMPARE -> crossCompare();
            case TOOL_QUERY_LESSONS -> queryLessons(args);
            default -> throw new IllegalArgumentException("Unsupported tool: " + name);
        };
    }

    private Map<String, Object> listPairs() {
        Map<String, Object> pair = new LinkedHashMap<>();
        pair.put("id", "adk-java");
        pair.put("language", "jvm-java");
        pair.put("lang_tag", "JVM");
        pair.put("upstream_repo", ForkPrReviewMergeAgent.UPSTREAM_REPO);
        pair.put("fork_repo", ForkPrReviewMergeAgent.FORK_REPO);
        pair.put("upstream_automation", false);
        pair.put("upstream_approver", ForkPrReviewMergeAgent.UPSTREAM_APPROVER);
        pair.put("guild", List.of("OSS/Agent-Harness Guild (JVM+Cross)"));
        pair.put("vital_gates", GateEvaluator.ALL_VITAL_GATES);
        pair.put("extended_gates", GateEvaluator.EXTENDED_BLOCKING_GATES);
        pair.put("custom_gates", GateEvaluator.CUSTOM_ADK_GATES);
        return Map.of("schema_version", "1.0", "pair_count", 1, "pairs", List.of(pair));
    }

    private Map<String, Object> detectDrift(Map<String, Object> args) throws IOException {
        Path manifestPath = repoRoot.resolve(MiniJson.asString(args.get("manifest_path"), "runtime-manifest.json"));
        Path watchedDir = args.containsKey("fork_dir")
                ? Path.of(MiniJson.asString(args.get("fork_dir"), "."))
                : repoRoot.resolve("src/main/java");
        String liveSha = MiniJson.asString(args.get("live_sha"), "");
        return maintainer.detectDriftReport(manifestPath, liveSha, watchedDir);
    }

    private Map<String, Object> runSelfcheck() throws IOException {
        Path srcDir = Files.isDirectory(repoRoot.resolve("src/main/java"))
                ? repoRoot.resolve("src/main/java")
                : repoRoot;
        return maintainer.runSelfcheckReport(srcDir);
    }

    private Map<String, Object> runSelfRebuildPreview(Map<String, Object> args) throws IOException {
        boolean dryRun = MiniJson.asBoolean(args.get("dry_run"), true);
        Path manifestPath = repoRoot.resolve("runtime-manifest.json");
        Path watchedDir = repoRoot.resolve("src/main/java");
        String liveSha = MiniJson.asString(args.get("live_sha"), "standalone-preview");
        if (dryRun) {
            Map<String, Object> drift = maintainer.detectDriftReport(manifestPath, liveSha, watchedDir);
            Map<String, Object> res = new LinkedHashMap<>(drift);
            res.put("dry_run", true);
            res.put("planned_action", "build_fork_runtime -> link_or_install_runtime -> build_maintainer -> selfcheck");
            return res;
        }
        AdkJavaDogfoodMaintainer.RebuildResult rr = AdkJavaDogfoodMaintainer.runDriftRebuildAndRerun(
                manifestPath, liveSha, watchedDir, true, gen -> true,
                gen -> MiniJson.asBoolean(runSelfcheck().get("all_passed"), false)
        );
        return Map.of(
                "project", "adk-java",
                "dry_run", false,
                "generation_before", rr.generationBefore(),
                "generation_after", rr.generationAfter(),
                "rebuilt", rr.rebuilt(),
                "rerun_passed", rr.rerunPassed(),
                "rolled_back", rr.rolledBack(),
                "status", rr.status(),
                "drift_reason", rr.driftReason()
        );
    }

    private Map<String, Object> crossCompare() {
        return Map.of(
                "schema_version", "1.0",
                "project", "adk-java",
                "guild_channel", "OSS/Agent-Harness Guild (JVM+Cross)",
                "vital_gate_count", GateEvaluator.ALL_VITAL_GATES.size(),
                "extended_gate_count", GateEvaluator.EXTENDED_BLOCKING_GATES.size(),
                "custom_gate_count", GateEvaluator.CUSTOM_ADK_GATES.size(),
                "upstream_automation", false
        );
    }

    private Map<String, Object> queryLessons(Map<String, Object> args) throws IOException {
        Path lessonsFile = repoRoot.resolve("lessons.json");
        if (!Files.isRegularFile(lessonsFile)) {
            return Map.of("schema_version", "1.0", "project", "adk-java", "lessons", List.of());
        }
        Map<String, Object> parsed = MiniJson.parseObject(Files.readString(lessonsFile, StandardCharsets.UTF_8));
        String problemFilter = MiniJson.asString(args.get("problem_id"), "").trim();
        String gateFilter = MiniJson.asString(args.get("gate_id"), "").trim();
        List<Object> filtered = MiniJson.asList(parsed.get("lessons")).stream()
                .filter(item -> {
                    Map<String, Object> l = MiniJson.asObject(item);
                    boolean okProb = problemFilter.isEmpty() || problemFilter.equals(MiniJson.asString(l.get("problem_id"), ""));
                    boolean okGate = gateFilter.isEmpty() || MiniJson.asList(l.get("gate_ids")).stream()
                            .anyMatch(g -> gateFilter.equals(String.valueOf(g)));
                    return okProb && okGate;
                })
                .toList();
        return Map.of("schema_version", "1.0", "project", "adk-java", "lessons", filtered);
    }

    private static List<Map<String, Object>> toolDescriptors() {
        return List.of(
                descriptor(TOOL_LIST_PAIRS, "List registered adk-java pair metadata, vital/extended/custom gates, and governance.", Map.of(), true),
                descriptor(TOOL_DETECT_DRIFT, "Detect runtime manifest drift against live fork SHA and watched source tree.", Map.of(
                        "manifest_path", Map.of("type", "string"),
                        "fork_dir", Map.of("type", "string"),
                        "live_sha", Map.of("type", "string")
                ), true),
                descriptor(TOOL_DOGFOOD_SELFCHECK, "Run ADK Java custom gates (session/event symmetry + Apache-2.0 headers) and readiness checks.", Map.of(), true),
                descriptor(TOOL_SELF_REBUILD_RERUN, "Run or preview gen N -> N+1 self-rebuild and re-run cycle with fail-closed rollback.", Map.of(
                        "dry_run", Map.of("type", "boolean"),
                        "live_sha", Map.of("type", "string")
                ), false),
                descriptor(TOOL_CROSS_COMPARE, "Return deterministic gate and Guild channel comparison metadata for adk-java.", Map.of(), true),
                descriptor(TOOL_QUERY_LESSONS, "Query distilled lessons from lessons.json filtered by problem_id or gate_id.", Map.of(
                        "problem_id", Map.of("type", "string"),
                        "gate_id", Map.of("type", "string")
                ), true)
        );
    }

    private static Map<String, Object> descriptor(String name, String description, Map<String, Object> properties, boolean readOnly) {
        return Map.of(
                "name", name,
                "description", description,
                "inputSchema", Map.of(
                        "type", "object",
                        "properties", properties,
                        "additionalProperties", false
                ),
                "annotations", Map.of(
                        "readOnlyHint", readOnly,
                        "destructiveHint", false,
                        "openWorldHint", false
                )
        );
    }

    private static String successResponse(Object id, Map<String, Object> result) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("jsonrpc", "2.0");
        out.put("id", id);
        out.put("result", result);
        return MiniJson.stringify(out);
    }

    private static String errorResponse(Object id, int code, String message) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("jsonrpc", "2.0");
        out.put("id", id);
        out.put("error", Map.of("code", code, "message", message));
        return MiniJson.stringify(out);
    }
}
