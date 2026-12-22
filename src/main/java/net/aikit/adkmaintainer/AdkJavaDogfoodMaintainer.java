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
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Main entrypoint and self-dogfooding orchestrator for {@code AIKitLLC/adk-java-maintainer-agent}
 * (target fork: {@code AIKitLLC/adk-java}; upstream: {@code google/adk-java}, 100% read-only).
 *
 * <p>Supports CLI modes:
 * <ul>
 *   <li>{@code --selfcheck}: run custom ADK gates + fork bridge + LLM readiness</li>
 *   <li>{@code --detect-drift}: check {@code runtime-manifest.json} against watched tree hash &amp; SHA</li>
 *   <li>{@code --rebuild-and-rerun [--dry-run]}: run {@code gen N -> N+1} rebuild/re-run with rollback</li>
 *   <li>{@code --codegraph-scan <dir> [--receipt <path>]}: run live {@code rulite-mcp} JVM blast radius &amp; receipt</li>
 *   <li>{@code --mcp-stdio}: serve inbound {@code osm.*} MCP server over stdio</li>
 * </ul>
 */
public final class AdkJavaDogfoodMaintainer {

    public record GateOutcome(String gateId, boolean passed, String detail) {}

    public record RebuildResult(
            int generationBefore,
            int generationAfter,
            boolean rebuilt,
            boolean rerunPassed,
            boolean rolledBack,
            String status,
            String driftReason,
            String activeSha
    ) {}

    @FunctionalInterface
    public interface RuntimeStep {
        boolean run(int generation) throws IOException;
    }

    public GateOutcome verifySessionEventSymmetry(AdkRuntimeModel.AdkSession original) {
        String encoded = original.serialize();
        AdkRuntimeModel.AdkSession restored = AdkRuntimeModel.AdkSession.deserialize(encoded);
        boolean ok = original.sessionId().equals(restored.sessionId())
                && original.appName().equals(restored.appName())
                && original.userId().equals(restored.userId())
                && original.lastUpdateEpochMs() == restored.lastUpdateEpochMs()
                && original.state().equals(restored.state())
                && original.events().equals(restored.events())
                && encoded.equals(restored.serialize());
        return new GateOutcome(
                GateEvaluator.GATE_CUSTOM_SESSION_SYMMETRY,
                ok,
                ok ? "Symmetric round-trip for " + original.events().size() + " events and "
                        + original.state().size() + " state keys"
                        : "Session/event asymmetry detected after deserialize"
        );
    }

    public GateOutcome verifyApacheLicenseHeaders(Path sourceRoot) throws IOException {
        if (!Files.isDirectory(sourceRoot)) {
            return new GateOutcome(GateEvaluator.GATE_CUSTOM_LICENSE_HEADER, false,
                    "Source root missing: " + sourceRoot);
        }
        List<String> offending = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(sourceRoot)) {
            List<Path> javaFiles = walk
                    .filter(Files::isRegularFile)
                    .filter(p -> p.toString().endsWith(".java"))
                    .filter(p -> !p.toString().contains("/target/"))
                    .sorted()
                    .toList();
            for (Path file : javaFiles) {
                String content = Files.readString(file, StandardCharsets.UTF_8);
                String head = content.substring(0, Math.min(content.length(), 800));
                if (!head.contains("Apache License, Version 2.0")) {
                    offending.add(sourceRoot.relativize(file).toString());
                }
            }
        }
        boolean ok = offending.isEmpty();
        return new GateOutcome(
                GateEvaluator.GATE_CUSTOM_LICENSE_HEADER,
                ok,
                ok ? "All Java sources under " + sourceRoot.getFileName() + " carry Apache-2.0 headers"
                        : "Missing Apache-2.0 header in: " + String.join(", ", offending)
        );
    }

    public Map<String, Object> runSelfcheckReport(Path srcDir) throws IOException {
        AdkRuntimeModel.InMemorySessionService sessions = new AdkRuntimeModel.InMemorySessionService();
        AdkRuntimeModel.LlmAgent agent = new AdkRuntimeModel.LlmAgent(
                "adk-java-maintainer",
                DeepSeekFlashLlmClient.DEFAULT_MODEL,
                "Maintain AIKitLLC/adk-java safely; never write upstream.",
                List.of(new AdkRuntimeModel.FunctionTool(
                        "ping", "Self-host health check", args -> Map.of("ok", true)))
        );
        AdkRuntimeModel.InMemoryRunner runner = new AdkRuntimeModel.InMemoryRunner(agent, sessions);
        AdkRuntimeModel.AdkSession session = sessions.createSession(
                "adk-java-maintainer", "tuannx", "sess-adk-1",
                Map.of("generation", 1L, "project", "adk-java"));
        session = runner.invokeTool(session, "inv-1", "ping", Map.of());

        GateOutcome g1 = verifySessionEventSymmetry(session);
        GateOutcome g2 = verifyApacheLicenseHeaders(srcDir);
        AdkRuntimeModel.ForkBridgeStatus bridge = AdkRuntimeModel.inspectForkBridge();

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("project", "adk-java");
        out.put("upstream_repo", ForkPrReviewMergeAgent.UPSTREAM_REPO);
        out.put("fork_repo", ForkPrReviewMergeAgent.FORK_REPO);
        out.put("tools", AdkCodegraphMcpToolset.declaredToolNames());
        out.put("fork_llm_agent_linked", bridge.llmAgentLinked());
        out.put("fork_runner_linked", bridge.runnerLinked());
        out.put("fork_session_service_linked", bridge.sessionServiceLinked());
        out.put("llm_provider", DeepSeekFlashLlmClient.readiness(System.getenv()));
        out.put("gates", List.of(
                Map.of("id", g1.gateId(), "passed", g1.passed(), "detail", g1.detail()),
                Map.of("id", g2.gateId(), "passed", g2.passed(), "detail", g2.detail())
        ));
        out.put("all_passed", g1.passed() && g2.passed());
        return out;
    }

    public Map<String, Object> detectDriftReport(Path manifestPath, String liveSha, Path watchedDir) throws IOException {
        Map<String, Object> manifest = Files.exists(manifestPath)
                ? new LinkedHashMap<>(MiniJson.parseObject(Files.readString(manifestPath, StandardCharsets.UTF_8)))
                : defaultManifest();
        int gen = MiniJson.asInt(manifest.get("generation"), 0);
        String installedSha = MiniJson.asString(manifest.get("installed_fork_sha"), "");
        String installedHash = MiniJson.asString(manifest.get("installed_source_hash"), "");
        String liveHash = computeTreeHash(watchedDir);
        String effectiveSha = (liveSha == null || liveSha.isBlank()) ? installedSha : liveSha;

        String reason = classifyDrift(gen, installedSha, installedHash, effectiveSha, liveHash);
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("project", "adk-java");
        report.put("generation", gen);
        report.put("status", MiniJson.asString(manifest.get("status"), "unbuilt"));
        report.put("drift_reason", reason);
        report.put("has_drift", !"UP_TO_DATE".equals(reason));
        report.put("live_source_hash", liveHash);
        report.put("installed_fork_sha", installedSha.isEmpty() ? null : installedSha);
        return report;
    }

    public static String computeTreeHash(Path rootDir) throws IOException {
        if (!Files.exists(rootDir)) {
            return "missing";
        }
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            try (Stream<Path> walk = Files.walk(rootDir)) {
                List<Path> files = walk
                        .filter(Files::isRegularFile)
                        .filter(p -> !p.toString().contains("/target/") && !p.toString().contains("/.git/"))
                        .sorted(Comparator.comparing(p -> rootDir.relativize(p).toString()))
                        .toList();
                for (Path file : files) {
                    md.update(rootDir.relativize(file).toString().getBytes(StandardCharsets.UTF_8));
                    md.update((byte) 0);
                    md.update(Files.readAllBytes(file));
                    md.update((byte) 0);
                }
            }
            return "sha256:" + HexFormat.of().formatHex(md.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    public static RebuildResult runDriftRebuildAndRerun(
            Path manifestPath,
            String liveSha,
            Path watchedDir,
            boolean rollbackOnFailure,
            RuntimeStep buildStep,
            RuntimeStep selfcheckStep
    ) throws IOException {
        Map<String, Object> manifest = Files.exists(manifestPath)
                ? new LinkedHashMap<>(MiniJson.parseObject(Files.readString(manifestPath, StandardCharsets.UTF_8)))
                : defaultManifest();

        int genBefore = MiniJson.asInt(manifest.get("generation"), 0);
        int lkgGen = MiniJson.asInt(manifest.get("last_known_good_generation"), 0);
        Object lkgSha = manifest.get("last_known_good_sha");
        String installedSha = MiniJson.asString(manifest.get("installed_fork_sha"), "");
        String installedHash = MiniJson.asString(manifest.get("installed_source_hash"), "");
        String liveHash = computeTreeHash(watchedDir);

        String driftReason = classifyDrift(genBefore, installedSha, installedHash, liveSha, liveHash);
        if ("UP_TO_DATE".equals(driftReason)) {
            boolean ok = selfcheckStep.run(genBefore);
            return new RebuildResult(genBefore, genBefore, false, ok, false,
                    ok ? "ready" : "failed", driftReason, liveSha);
        }

        int nextGen = genBefore + 1;
        boolean built = buildStep.run(nextGen);
        boolean ok = built && selfcheckStep.run(nextGen);
        if (!ok) {
            boolean rolledBack = rollbackOnFailure && lkgGen > 0 && lkgSha != null;
            manifest.put("status", rolledBack ? "rolled-back" : "failed");
            manifest.put("last_built_at", Instant.now().toString());
            if (rolledBack) {
                manifest.put("generation", lkgGen);
                manifest.put("installed_fork_sha", lkgSha);
            }
            writeManifest(manifestPath, manifest);
            return new RebuildResult(genBefore, rolledBack ? lkgGen : nextGen, built, false, rolledBack,
                    rolledBack ? "rolled-back" : "failed", driftReason,
                    rolledBack ? String.valueOf(lkgSha) : liveSha);
        }

        manifest.put("generation", nextGen);
        manifest.put("installed_fork_sha", liveSha);
        manifest.put("installed_source_hash", liveHash);
        manifest.put("last_built_at", Instant.now().toString());
        manifest.put("status", "ready");
        manifest.put("last_known_good_sha", liveSha);
        manifest.put("last_known_good_generation", nextGen);
        writeManifest(manifestPath, manifest);
        return new RebuildResult(genBefore, nextGen, true, true, false, "ready", driftReason, liveSha);
    }

    private static String classifyDrift(int gen, String installedSha, String installedHash, String liveSha, String liveHash) {
        if (gen == 0 || installedSha.isBlank()) {
            return "UNBUILT_GENERATION_0";
        }
        if (liveSha != null && !liveSha.isBlank() && !liveSha.equals(installedSha)) {
            return "FORK_HEAD_ADVANCED";
        }
        if (!liveHash.equals(installedHash)) {
            return "WORKING_TREE_PATCHED";
        }
        return "UP_TO_DATE";
    }

    public static Map<String, Object> defaultManifest() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("schema_version", "1.0");
        m.put("project", "adk-java");
        m.put("runtime_name", "google-adk");
        m.put("generation", 0);
        m.put("installed_fork_sha", null);
        m.put("installed_source_hash", null);
        m.put("upstream_head_sha", null);
        m.put("last_built_at", null);
        m.put("status", "unbuilt");
        m.put("last_known_good_sha", null);
        m.put("last_known_good_generation", 0);
        return m;
    }

    private static void writeManifest(Path path, Map<String, Object> manifest) throws IOException {
        Path parent = path.toAbsolutePath().normalize().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Files.writeString(path, MiniJson.prettyPrint(manifest), StandardCharsets.UTF_8);
    }

    public static void main(String[] args) throws Exception {
        AdkJavaDogfoodMaintainer maintainer = new AdkJavaDogfoodMaintainer();
        String mode = args.length == 0 ? "--selfcheck" : args[0];

        if ("--mcp-stdio".equals(mode)) {
            new OsmMcpServer(Path.of("."), maintainer).serveStdio(System.in, System.out);
            return;
        }
        if ("--selfcheck".equals(mode)) {
            Path srcDir = Path.of("src/main/java");
            Map<String, Object> report = maintainer.runSelfcheckReport(srcDir);
            System.out.print(MiniJson.prettyPrint(report));
            if (!MiniJson.asBoolean(report.get("all_passed"), false)) {
                System.exit(1);
            }
            return;
        }
        if ("--detect-drift".equals(mode)) {
            Path manifestPath = Path.of("runtime-manifest.json");
            Path watched = Path.of("src/main/java");
            System.out.print(MiniJson.prettyPrint(maintainer.detectDriftReport(manifestPath, "", watched)));
            return;
        }
        if ("--rebuild-and-rerun".equals(mode)) {
            boolean dryRun = List.of(args).contains("--dry-run");
            Path manifestPath = Path.of("runtime-manifest.json");
            Path watched = Path.of("src/main/java");
            if (dryRun) {
                Map<String, Object> report = maintainer.detectDriftReport(manifestPath, "", watched);
                report.put("dry_run", true);
                System.out.print(MiniJson.prettyPrint(report));
                return;
            }
            RebuildResult rr = runDriftRebuildAndRerun(
                    manifestPath, "local-dev", watched, true, gen -> true,
                    gen -> MiniJson.asBoolean(maintainer.runSelfcheckReport(watched).get("all_passed"), false));
            System.out.print(MiniJson.prettyPrint(Map.of(
                    "generation_before", rr.generationBefore(),
                    "generation_after", rr.generationAfter(),
                    "rebuilt", rr.rebuilt(),
                    "rerun_passed", rr.rerunPassed(),
                    "rolled_back", rr.rolledBack(),
                    "status", rr.status(),
                    "drift_reason", rr.driftReason()
            )));
            if (!rr.rerunPassed()) {
                System.exit(1);
            }
            return;
        }
        if ("--codegraph-scan".equals(mode) && args.length >= 2) {
            Path scanDir = Path.of(args[1]);
            Path receiptPath = null;
            for (int i = 2; i + 1 < args.length; i++) {
                if ("--receipt".equals(args[i])) {
                    receiptPath = Path.of(args[i + 1]);
                }
            }
            try (AdkCodegraphMcpToolset toolset = AdkCodegraphMcpToolset.start(
                    AdkCodegraphMcpToolset.defaultBinaryPath(), Duration.ofSeconds(20))) {
                toolset.ingestJvmDirectory(scanDir);
                Map<String, Object> blast = toolset.invokeTool(
                        AdkCodegraphMcpToolset.TOOL_BLAST_RADIUS,
                        Map.of("query_text", "LlmAgent InMemoryRunner Session Event", "k", 5, "hops", 2));
                int affected = MiniJson.asInt(blast.get("node_count"), MiniJson.asList(blast.get("seeds")).size());
                toolset.invokeTool(
                        AdkCodegraphMcpToolset.TOOL_LOOKUP,
                        Map.of("name", "AdkJavaDogfoodMaintainer", "exact", false));
                Map<String, Object> receipt = toolset.emitReceipt("adk-java", "jvm-java", affected, 160, 2, receiptPath);
                System.out.print(MiniJson.prettyPrint(receipt));
                if (!MiniJson.asBoolean(receipt.get("passed"), false)) {
                    System.exit(1);
                }
            }
            return;
        }
        System.err.println("Usage: AdkJavaDogfoodMaintainer --selfcheck | --detect-drift | --rebuild-and-rerun [--dry-run] | --codegraph-scan <dir> [--receipt <path>] | --mcp-stdio");
        System.exit(2);
    }
}
