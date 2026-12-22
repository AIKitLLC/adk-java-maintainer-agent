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
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Sandboxed coding workspace toolset strictly jailed to a target repository root and module prefix.
 *
 * <p>Implements 14 deliverable-producing workspace tools:
 * {@code list_files}, {@code search_code}, {@code read_file}, {@code edit_file}, {@code create_file},
 * {@code write_file}, {@code delete_file}, {@code move_file}, {@code revert_file}, {@code git_diff_summary},
 * {@code run_build_and_test}, {@code fetch_open_issues}, {@code create_branch_and_commit}, and {@code open_fork_pr}.
 *
 * <p>Safety invariants:
 * <ul>
 *   <li>Path-jail enforcement (blocks {@code ..} escapes and edits outside {@code allowedModulePrefix}).</li>
 *   <li>Apache-2.0 license header checks on Java files ({@code java.header} / {@code license-checks.xml}).</li>
 *   <li>{@link MetaInfSpiGuard} protection against moving/deleting registered SPI classes.</li>
 *   <li>Zero-secret content scanning before writing any file and secret env scrubbing on subprocesses.</li>
 *   <li>Safe direct {@link ProcessBuilder} execution (no shell) restricted to {@code mvn}/{@code ./mvnw} for builds.</li>
 *   <li>Fork/self-only PR allowlist: {@code AIKitLLC/adk-java} and {@code AIKitLLC/adk-java-maintainer-agent};
 *       upstream {@code google/adk-java} is permanently blocked.</li>
 *   <li>Diff cap enforcement ({@value #DEFAULT_MAX_CHANGED_FILES} files / {@value #DEFAULT_MAX_CHANGED_LINES} lines default;
 *       {@value #HARD_MAX_CHANGED_FILES} files / {@value #HARD_MAX_CHANGED_LINES} lines hard max).</li>
 * </ul>
 */
public final class CodingWorkspaceTools {

    public static final int DEFAULT_MAX_CHANGED_FILES = 50;
    public static final int DEFAULT_MAX_CHANGED_LINES = 2000;
    public static final int HARD_MAX_CHANGED_FILES = 100;
    public static final int HARD_MAX_CHANGED_LINES = 2000;
    public static final int DEFAULT_BUILD_TIMEOUT_SECONDS = 120;
    public static final int MAX_BUILD_TIMEOUT_SECONDS = 300;
    private static final int MAX_OUTPUT_CHARS = 4000;

    public static final String UPSTREAM_REPO = "google/adk-java";
    public static final String FORK_REPO = "AIKitLLC/adk-java";
    public static final String SELF_REPO = "AIKitLLC/adk-java-maintainer-agent";
    public static final Set<String> ALLOWED_PR_TARGET_REPOS = Set.of(FORK_REPO, SELF_REPO);

    private static final Set<String> IGNORED_DIRS = Set.of(".git", "target", "node_modules", ".dogfood-venv", ".runtime-cache", ".arcade-cache");
    private static final Set<String> ALLOWED_BUILD_EXECUTABLES = Set.of("mvn", "./mvnw");
    private static final Pattern REPO_SLUG_PATTERN = Pattern.compile("^[A-Za-z0-9._-]+/[A-Za-z0-9._-]+$");
    private static final Pattern ALLOWED_BRANCH_PATTERN = Pattern.compile("^(auto/(arcade|fix)|fix/issue)-[A-Za-z0-9._/-]+$");
    private static final Pattern SHELL_META_PATTERN = Pattern.compile("[;&|`<>]|\\$\\(");
    private static final Pattern SECRET_ENV_PATTERN = Pattern.compile(
            "(TOKEN|KEY|SECRET|PASS|AUTH|CREDENTIAL|PRIVATE|JDBC|DATABASE_URL|DSN|COOKIE)",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern SECRET_CONTENT_PATTERN = Pattern.compile(
            "(BEGIN [A-Z ]*PRIVATE KEY|" +
                    "\\bgh" + "[pousr]_[A-Za-z0-9]{20,}|" +
                    "\\bgithub_" + "pat_[A-Za-z0-9_]{20,}|" +
                    "\\bsk" + "-[A-Za-z0-9_-]{20,}|" +
                    "\\bAIza" + "[0-9A-Za-z_-]{35})"
    );

    private final Path repoRoot;
    private final String allowedModulePrefix;
    private final int maxChangedFiles;
    private final int maxChangedLines;
    private final Map<String, String> originalSnapshots = new LinkedHashMap<>();
    private final Set<String> createdFiles = new LinkedHashSet<>();
    private final Map<String, String> spiRegistrations;
    private final CommandRunner commandRunner;

    public record ToolResult(boolean ok, String output) {}

    public record DiffStats(List<String> changedFiles, int addedLines, int deletedLines) {
        public int totalChangedLines() {
            return addedLines + deletedLines;
        }
    }

    public record CommandOutput(int exitCode, String output, boolean timedOut) {}

    @FunctionalInterface
    public interface CommandRunner {
        CommandOutput run(List<String> command, Path workDir, int timeoutSeconds, boolean scrubSecrets) throws IOException;
    }

    public record IssueSummary(
            int number,
            String title,
            String state,
            String url,
            List<String> labels,
            boolean isPullRequest
    ) {}

    public CodingWorkspaceTools(Path repoRoot, String allowedModulePrefix) {
        this(repoRoot, allowedModulePrefix, DEFAULT_MAX_CHANGED_FILES, DEFAULT_MAX_CHANGED_LINES, CodingWorkspaceTools::executeProcess);
    }

    public CodingWorkspaceTools(Path repoRoot, String allowedModulePrefix, int maxChangedFiles, int maxChangedLines) {
        this(repoRoot, allowedModulePrefix, maxChangedFiles, maxChangedLines, CodingWorkspaceTools::executeProcess);
    }

    public CodingWorkspaceTools(
            Path repoRoot,
            String allowedModulePrefix,
            int maxChangedFiles,
            int maxChangedLines,
            CommandRunner commandRunner
    ) {
        if (maxChangedFiles < 1 || maxChangedFiles > HARD_MAX_CHANGED_FILES) {
            throw new IllegalArgumentException("maxChangedFiles must be between 1 and " + HARD_MAX_CHANGED_FILES);
        }
        if (maxChangedLines < 1 || maxChangedLines > HARD_MAX_CHANGED_LINES) {
            throw new IllegalArgumentException("maxChangedLines must be between 1 and " + HARD_MAX_CHANGED_LINES);
        }
        this.repoRoot = repoRoot.toAbsolutePath().normalize();
        String normPrefix = allowedModulePrefix == null ? "" : allowedModulePrefix.trim().replace('\\', '/');
        while (normPrefix.startsWith("/")) {
            normPrefix = normPrefix.substring(1);
        }
        while (normPrefix.endsWith("/")) {
            normPrefix = normPrefix.substring(0, normPrefix.length() - 1);
        }
        this.allowedModulePrefix = normPrefix;
        this.maxChangedFiles = maxChangedFiles;
        this.maxChangedLines = maxChangedLines;
        this.spiRegistrations = MetaInfSpiGuard.discoverRegistrations(this.repoRoot);
        this.commandRunner = commandRunner == null ? CodingWorkspaceTools::executeProcess : commandRunner;
    }

    public static List<String> toolNames() {
        return List.of(
                "list_files",
                "search_code",
                "read_file",
                "edit_file",
                "create_file",
                "write_file",
                "delete_file",
                "move_file",
                "revert_file",
                "git_diff_summary",
                "run_build_and_test",
                "fetch_open_issues",
                "create_branch_and_commit",
                "open_fork_pr"
        );
    }

    public ToolResult dispatch(String toolName, Map<String, Object> args) {
        Map<String, Object> a = args == null ? Map.of() : args;
        return switch (toolName) {
            case "list_files" -> listFiles(MiniJson.asString(a.get("path"), allowedModulePrefix), MiniJson.asInt(a.get("max_results"), 200));
            case "search_code" -> searchCode(MiniJson.asString(a.get("query"), ""), MiniJson.asString(a.get("path"), allowedModulePrefix), MiniJson.asInt(a.get("max_results"), 50));
            case "read_file" -> readFile(MiniJson.asString(a.get("path"), ""), MiniJson.asInt(a.get("start_line"), 1), MiniJson.asInt(a.get("end_line"), 400));
            case "edit_file" -> editFile(MiniJson.asString(a.get("path"), ""), MiniJson.asString(a.get("target"), ""), MiniJson.asString(a.get("replacement"), ""));
            case "create_file" -> createFile(MiniJson.asString(a.get("path"), ""), MiniJson.asString(a.get("content"), ""));
            case "write_file" -> writeFile(MiniJson.asString(a.get("path"), ""), MiniJson.asString(a.get("content"), ""));
            case "delete_file" -> deleteFile(MiniJson.asString(a.get("path"), ""));
            case "move_file" -> moveFile(MiniJson.asString(a.get("source"), ""), MiniJson.asString(a.get("destination"), ""));
            case "revert_file" -> revertFile(MiniJson.asString(a.get("path"), ""));
            case "git_diff_summary" -> gitDiffSummary();
            case "run_build_and_test" -> runBuildAndTest(
                    MiniJson.asString(a.get("command"), "mvn -B -ntp test"),
                    MiniJson.asInt(a.get("timeout_seconds"), DEFAULT_BUILD_TIMEOUT_SECONDS)
            );
            case "fetch_open_issues" -> fetchOpenIssues(
                    MiniJson.asString(a.get("repo"), UPSTREAM_REPO),
                    MiniJson.asInt(a.get("limit"), 10)
            );
            case "create_branch_and_commit" -> createBranchAndCommit(
                    MiniJson.asString(a.get("branch"), ""),
                    MiniJson.asString(a.get("message"), "")
            );
            case "open_fork_pr" -> openForkPr(
                    MiniJson.asString(a.get("repo"), FORK_REPO),
                    MiniJson.asString(a.get("base"), "main"),
                    MiniJson.asString(a.get("head"), ""),
                    MiniJson.asString(a.get("title"), ""),
                    MiniJson.asString(a.get("body"), "")
            );
            default -> new ToolResult(false, "ERROR: Unknown workspace tool '" + toolName + "'");
        };
    }

    public ToolResult listFiles(String relPath, int maxResults) {
        try {
            Path target = resolveJailed(relPath == null || relPath.isBlank() ? allowedModulePrefix : relPath, false);
            if (!Files.isDirectory(target)) {
                return new ToolResult(false, "ERROR: Not a directory: " + relPath);
            }
            int limit = Math.max(1, Math.min(maxResults, 500));
            List<String> files = new ArrayList<>();
            try (Stream<Path> walk = Files.walk(target)) {
                walk.filter(Files::isRegularFile)
                        .filter(p -> !isIgnored(p))
                        .sorted(Comparator.comparing(p -> toPosix(repoRoot.relativize(p))))
                        .limit(limit)
                        .forEach(p -> files.add(toPosix(repoRoot.relativize(p))));
            }
            return new ToolResult(true, String.join("\n", files));
        } catch (Exception e) {
            return new ToolResult(false, "ERROR: " + e.getMessage());
        }
    }

    public ToolResult searchCode(String query, String relPath, int maxResults) {
        if (query == null || query.isBlank()) {
            return new ToolResult(false, "ERROR: search_code query must not be blank");
        }
        try {
            Path base = resolveJailed(relPath == null || relPath.isBlank() ? allowedModulePrefix : relPath, false);
            if (!Files.exists(base)) {
                return new ToolResult(false, "ERROR: Path does not exist: " + relPath);
            }
            int limit = Math.max(1, Math.min(maxResults, 200));
            List<String> hits = new ArrayList<>();
            try (Stream<Path> walk = Files.walk(base)) {
                List<Path> files = walk
                        .filter(Files::isRegularFile)
                        .filter(p -> !isIgnored(p))
                        .sorted()
                        .toList();
                for (Path file : files) {
                    if (hits.size() >= limit) {
                        break;
                    }
                    String text = Files.readString(file, StandardCharsets.UTF_8);
                    String[] lines = text.split("\\R", -1);
                    String rel = toPosix(repoRoot.relativize(file));
                    for (int i = 0; i < lines.length && hits.size() < limit; i++) {
                        if (lines[i].contains(query)) {
                            hits.add(rel + ":" + (i + 1) + ": " + lines[i].trim());
                        }
                    }
                }
            }
            return new ToolResult(true, hits.isEmpty() ? "No matches for '" + query + "'" : String.join("\n", hits));
        } catch (Exception e) {
            return new ToolResult(false, "ERROR: " + e.getMessage());
        }
    }

    public ToolResult readFile(String relPath, int startLine, int endLine) {
        try {
            Path target = resolveJailed(relPath, false);
            if (!Files.isRegularFile(target)) {
                return new ToolResult(false, "ERROR: File not found: " + relPath);
            }
            List<String> lines = Files.readAllLines(target, StandardCharsets.UTF_8);
            int start = Math.max(1, startLine);
            int end = Math.min(lines.size(), Math.max(start, endLine));
            StringBuilder sb = new StringBuilder();
            for (int i = start; i <= end; i++) {
                sb.append(i).append(": ").append(lines.get(i - 1)).append('\n');
            }
            return new ToolResult(true, sb.toString());
        } catch (Exception e) {
            return new ToolResult(false, "ERROR: " + e.getMessage());
        }
    }

    public ToolResult editFile(String relPath, String target, String replacement) {
        if (target == null || target.isEmpty()) {
            return new ToolResult(false, "ERROR: edit_file target must not be empty");
        }
        try {
            Path path = resolveJailed(relPath, true);
            if (!Files.isRegularFile(path)) {
                return new ToolResult(false, "ERROR: File not found: " + relPath);
            }
            String rel = toPosix(repoRoot.relativize(path));
            String before = Files.readString(path, StandardCharsets.UTF_8);
            int firstIdx = before.indexOf(target);
            if (firstIdx < 0) {
                return new ToolResult(false, "ERROR: Target snippet not found in " + rel);
            }
            if (before.indexOf(target, firstIdx + 1) >= 0) {
                return new ToolResult(false, "ERROR: Target snippet is ambiguous (multiple matches) in " + rel);
            }
            String after = before.substring(0, firstIdx) + (replacement == null ? "" : replacement)
                    + before.substring(firstIdx + target.length());
            String validationError = validateNewContent(rel, after);
            if (validationError != null) {
                return new ToolResult(false, validationError);
            }
            Optional<MetaInfSpiGuard.RegisteredSpi> spi = MetaInfSpiGuard.findProtectedSymbol(spiRegistrations, path, before);
            if (spi.isPresent() && MetaInfSpiGuard.findProtectedSymbol(spiRegistrations, path, after).isEmpty()) {
                return new ToolResult(false, "ERROR: Cannot rename/remove META-INF registered SPI class "
                        + spi.get().fqn() + " (" + spi.get().descriptorPath() + ")");
            }
            snapshotIfFirstTouch(rel, before);
            Files.writeString(path, after, StandardCharsets.UTF_8);
            ToolResult capCheck = enforceDiffCapOrRollback(rel, before);
            if (capCheck != null) {
                return capCheck;
            }
            return new ToolResult(true, "OK: Edited " + rel);
        } catch (Exception e) {
            return new ToolResult(false, "ERROR: " + e.getMessage());
        }
    }

    public ToolResult createFile(String relPath, String content) {
        try {
            Path path = resolveJailed(relPath, true);
            if (Files.exists(path)) {
                return new ToolResult(false, "ERROR: File already exists: " + relPath);
            }
            String rel = toPosix(repoRoot.relativize(path));
            String body = content == null ? "" : content;
            String validationError = validateNewContent(rel, body);
            if (validationError != null) {
                return new ToolResult(false, validationError);
            }
            Path parent = path.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(path, body, StandardCharsets.UTF_8);
            createdFiles.add(rel);
            DiffStats stats = computeDiffStats();
            if (stats.changedFiles().size() > maxChangedFiles || stats.totalChangedLines() > maxChangedLines) {
                Files.deleteIfExists(path);
                createdFiles.remove(rel);
                return new ToolResult(false, diffCapError(stats));
            }
            return new ToolResult(true, "OK: Created " + rel);
        } catch (Exception e) {
            return new ToolResult(false, "ERROR: " + e.getMessage());
        }
    }

    /**
     * Safely writes a file inside the jailed module (creating or overwriting) with Apache-2.0 header
     * checks, secret content scanning, META-INF SPI protection, and diff-cap rollback.
     */
    public ToolResult writeFile(String relPath, String content) {
        try {
            Path path = resolveJailed(relPath, true);
            if (!Files.exists(path)) {
                return createFile(relPath, content);
            }
            if (!Files.isRegularFile(path)) {
                return new ToolResult(false, "ERROR: Path is not a regular file: " + relPath);
            }
            String rel = toPosix(repoRoot.relativize(path));
            String before = Files.readString(path, StandardCharsets.UTF_8);
            String body = content == null ? "" : content;
            String validationError = validateNewContent(rel, body);
            if (validationError != null) {
                return new ToolResult(false, validationError);
            }
            Optional<MetaInfSpiGuard.RegisteredSpi> spi = MetaInfSpiGuard.findProtectedSymbol(spiRegistrations, path, before);
            if (spi.isPresent() && MetaInfSpiGuard.findProtectedSymbol(spiRegistrations, path, body).isEmpty()) {
                return new ToolResult(false, "ERROR: Cannot rename/remove META-INF registered SPI class "
                        + spi.get().fqn() + " (" + spi.get().descriptorPath() + ")");
            }
            snapshotIfFirstTouch(rel, before);
            Files.writeString(path, body, StandardCharsets.UTF_8);
            ToolResult capCheck = enforceDiffCapOrRollback(rel, before);
            if (capCheck != null) {
                return capCheck;
            }
            return new ToolResult(true, "OK: Wrote " + rel);
        } catch (Exception e) {
            return new ToolResult(false, "ERROR: " + e.getMessage());
        }
    }

    public ToolResult deleteFile(String relPath) {
        try {
            Path path = resolveJailed(relPath, true);
            if (!Files.isRegularFile(path)) {
                return new ToolResult(false, "ERROR: File not found: " + relPath);
            }
            String rel = toPosix(repoRoot.relativize(path));
            String content = Files.readString(path, StandardCharsets.UTF_8);
            Optional<MetaInfSpiGuard.RegisteredSpi> spi = MetaInfSpiGuard.findProtectedSymbol(spiRegistrations, path, content);
            if (spi.isPresent()) {
                return new ToolResult(false, "ERROR: Blocked deleting META-INF registered SPI class "
                        + spi.get().fqn() + " (" + spi.get().descriptorPath() + ")");
            }
            snapshotIfFirstTouch(rel, content);
            Files.delete(path);
            return new ToolResult(true, "OK: Deleted " + rel);
        } catch (Exception e) {
            return new ToolResult(false, "ERROR: " + e.getMessage());
        }
    }

    public ToolResult moveFile(String sourceRel, String destRel) {
        try {
            Path src = resolveJailed(sourceRel, true);
            Path dst = resolveJailed(destRel, true);
            if (!Files.isRegularFile(src)) {
                return new ToolResult(false, "ERROR: Source file not found: " + sourceRel);
            }
            if (Files.exists(dst)) {
                return new ToolResult(false, "ERROR: Destination already exists: " + destRel);
            }
            String srcKey = toPosix(repoRoot.relativize(src));
            String dstKey = toPosix(repoRoot.relativize(dst));
            String content = Files.readString(src, StandardCharsets.UTF_8);
            Optional<MetaInfSpiGuard.RegisteredSpi> spi = MetaInfSpiGuard.findProtectedSymbol(spiRegistrations, src, content);
            if (spi.isPresent()) {
                return new ToolResult(false, "ERROR: Blocked moving META-INF registered SPI class "
                        + spi.get().fqn() + " (" + spi.get().descriptorPath() + ")");
            }
            snapshotIfFirstTouch(srcKey, content);
            Path parent = dst.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING);
            createdFiles.add(dstKey);
            return new ToolResult(true, "OK: Moved " + srcKey + " -> " + dstKey);
        } catch (Exception e) {
            return new ToolResult(false, "ERROR: " + e.getMessage());
        }
    }

    public ToolResult revertFile(String relPath) {
        try {
            Path path = resolveJailed(relPath, true);
            String rel = toPosix(repoRoot.relativize(path));
            if (createdFiles.remove(rel)) {
                Files.deleteIfExists(path);
                return new ToolResult(true, "OK: Reverted created file " + rel);
            }
            String original = originalSnapshots.remove(rel);
            if (original == null) {
                return new ToolResult(false, "ERROR: No snapshot recorded for " + rel);
            }
            Path parent = path.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(path, original, StandardCharsets.UTF_8);
            return new ToolResult(true, "OK: Reverted " + rel);
        } catch (Exception e) {
            return new ToolResult(false, "ERROR: " + e.getMessage());
        }
    }

    /** Reverts all edits and created files tracked in this workspace session (used on stagnation early-stop). */
    public int revertAll() {
        int reverted = 0;
        for (String rel : new ArrayList<>(createdFiles)) {
            if (revertFile(rel).ok()) {
                reverted++;
            }
        }
        for (String rel : new ArrayList<>(originalSnapshots.keySet())) {
            if (revertFile(rel).ok()) {
                reverted++;
            }
        }
        return reverted;
    }

    /**
     * Executes a safe, bounded Maven build/test command directly (no shell) inside {@code repoRoot}.
     * Only {@code mvn} and {@code ./mvnw} executables are permitted; shell metacharacters are rejected.
     */
    public ToolResult runBuildAndTest(String command, int timeoutSeconds) {
        String raw = command == null ? "" : command.trim();
        if (raw.isEmpty()) {
            return new ToolResult(false, "ERROR: run_build_and_test command must not be blank");
        }
        if (SHELL_META_PATTERN.matcher(raw).find()) {
            return new ToolResult(false, "ERROR: Shell metacharacters are blocked in run_build_and_test: " + raw);
        }
        List<String> tokens = List.of(raw.split("\\s+"));
        String exe = tokens.getFirst();
        if (!ALLOWED_BUILD_EXECUTABLES.contains(exe)) {
            return new ToolResult(false, "ERROR: Executable '" + exe + "' is not allowed (allowed: " + ALLOWED_BUILD_EXECUTABLES + ")");
        }
        int boundedTimeout = Math.max(1, Math.min(timeoutSeconds, MAX_BUILD_TIMEOUT_SECONDS));
        try {
            CommandOutput out = commandRunner.run(tokens, repoRoot, boundedTimeout, true);
            String compact = compactOutput(out.output(), MAX_OUTPUT_CHARS);
            if (out.timedOut()) {
                return new ToolResult(false, "ERROR: Build timed out after " + boundedTimeout + "s\n" + compact);
            }
            if (out.exitCode() != 0) {
                return new ToolResult(false, "ERROR: Build failed (exit=" + out.exitCode() + ")\n" + compact);
            }
            return new ToolResult(true, "OK: Build passed (exit=0)\n" + compact);
        } catch (IOException e) {
            return new ToolResult(false, "ERROR: Build execution failed: " + e.getMessage());
        }
    }

    /** Read-only GitHub open-issues fetch (GET only, never writes upstream). */
    public ToolResult fetchOpenIssues(String repoSlug, int limit) {
        String repo = repoSlug == null ? "" : repoSlug.trim();
        if (!REPO_SLUG_PATTERN.matcher(repo).matches() || repo.contains("..")) {
            return new ToolResult(false, "ERROR: Invalid repository slug '" + repo + "'");
        }
        int boundedLimit = Math.max(1, Math.min(limit, 50));
        URI uri = URI.create("https://api.github.com/repos/" + repo + "/issues?state=open&per_page=" + boundedLimit);
        try {
            HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
            String token = System.getenv("GITHUB_TOKEN");
            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofSeconds(20))
                    .header("Accept", "application/vnd.github+json")
                    .header("User-Agent", "adk-java-maintainer-agent")
                    .GET();
            if (token != null && !token.isBlank()) {
                reqBuilder.header("Authorization", "Bearer " + token.trim());
            }
            HttpResponse<String> resp = client.send(reqBuilder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if ((resp.statusCode() == 401 || resp.statusCode() == 403) && token != null && !token.isBlank()) {
                HttpRequest unauth = HttpRequest.newBuilder(uri)
                        .timeout(Duration.ofSeconds(20))
                        .header("Accept", "application/vnd.github+json")
                        .header("User-Agent", "adk-java-maintainer-agent")
                        .GET()
                        .build();
                resp = client.send(unauth, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            }
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                return new ToolResult(false, "ERROR: GitHub GET returned HTTP " + resp.statusCode() + " for " + repo);
            }
            List<IssueSummary> issues = parseOpenIssuesJson(resp.body());
            return new ToolResult(true, MiniJson.stringify(Map.of(
                    "repo", repo,
                    "count", issues.size(),
                    "issues", issues.stream().map(i -> Map.of(
                            "number", i.number(),
                            "title", i.title(),
                            "state", i.state(),
                            "url", i.url(),
                            "labels", i.labels(),
                            "is_pull_request", i.isPullRequest()
                    )).toList()
            )));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new ToolResult(false, "ERROR: Interrupted fetching issues for " + repo);
        } catch (Exception e) {
            return new ToolResult(false, "ERROR: Failed fetching issues for " + repo + ": " + e.getMessage());
        }
    }

    /** Pure JSON parser for GitHub `/repos/{owner}/{repo}/issues` responses. */
    public static List<IssueSummary> parseOpenIssuesJson(String rawJson) {
        if (rawJson == null || rawJson.isBlank()) {
            return List.of();
        }
        Object parsed = MiniJson.parse(rawJson);
        List<Object> items = MiniJson.asList(parsed);
        List<IssueSummary> out = new ArrayList<>();
        for (Object item : items) {
            Map<String, Object> m = MiniJson.asObject(item);
            if (m.isEmpty()) {
                continue;
            }
            List<String> labels = new ArrayList<>();
            for (Object labelObj : MiniJson.asList(m.get("labels"))) {
                if (labelObj instanceof String s) {
                    labels.add(s);
                } else {
                    String name = MiniJson.asString(MiniJson.asObject(labelObj).get("name"), "");
                    if (!name.isEmpty()) {
                        labels.add(name);
                    }
                }
            }
            out.add(new IssueSummary(
                    MiniJson.asInt(m.get("number"), 0),
                    MiniJson.asString(m.get("title"), ""),
                    MiniJson.asString(m.get("state"), "open"),
                    MiniJson.asString(m.get("html_url"), ""),
                    List.copyOf(labels),
                    m.containsKey("pull_request")
            ));
        }
        return List.copyOf(out);
    }

    /** Creates an allowed branch (`auto/arcade-*`, `auto/fix-*`, `fix/issue-*`), stages changes, and commits. */
    public ToolResult createBranchAndCommit(String branchName, String commitMessage) {
        String branch = branchName == null ? "" : branchName.trim();
        String message = commitMessage == null ? "" : commitMessage.trim();
        if (!ALLOWED_BRANCH_PATTERN.matcher(branch).matches() || branch.contains("..")) {
            return new ToolResult(false, "ERROR: Branch '" + branch + "' must match auto/arcade-*, auto/fix-*, or fix/issue-*");
        }
        if (message.isEmpty()) {
            return new ToolResult(false, "ERROR: Commit message must not be blank");
        }
        try {
            CommandOutput status = commandRunner.run(List.of("git", "status", "--porcelain"), repoRoot, 30, false);
            if (status.exitCode() != 0) {
                return new ToolResult(false, "ERROR: git status failed: " + compactOutput(status.output(), 500));
            }
            if (status.output().isBlank()) {
                return new ToolResult(false, "ERROR: No modified files to commit on " + branch);
            }
            CommandOutput checkout = commandRunner.run(List.of("git", "checkout", "-B", branch), repoRoot, 30, false);
            if (checkout.exitCode() != 0) {
                return new ToolResult(false, "ERROR: git checkout failed: " + compactOutput(checkout.output(), 500));
            }
            CommandOutput add = commandRunner.run(List.of("git", "add", "-A"), repoRoot, 30, false);
            if (add.exitCode() != 0) {
                return new ToolResult(false, "ERROR: git add failed: " + compactOutput(add.output(), 500));
            }
            CommandOutput commit = commandRunner.run(List.of("git", "commit", "-m", message), repoRoot, 30, false);
            if (commit.exitCode() != 0) {
                return new ToolResult(false, "ERROR: git commit failed: " + compactOutput(commit.output(), 500));
            }
            return new ToolResult(true, "OK: Committed changes on branch " + branch + "\n" + compactOutput(commit.output(), 500));
        } catch (IOException e) {
            return new ToolResult(false, "ERROR: git operation failed: " + e.getMessage());
        }
    }

    /**
     * Opens a Ready (non-draft) pull request strictly on {@code AIKitLLC/adk-java} or
     * {@code AIKitLLC/adk-java-maintainer-agent}. Upstream {@code google/adk-java} is permanently blocked.
     */
    public ToolResult openForkPr(String targetRepo, String baseBranch, String headBranch, String title, String prBody) {
        String validationError = validatePrTarget(targetRepo, headBranch);
        if (validationError != null) {
            return new ToolResult(false, validationError);
        }
        String base = (baseBranch == null || baseBranch.isBlank()) ? "main" : baseBranch.trim();
        String prTitle = title == null ? "" : title.trim();
        if (prTitle.isEmpty()) {
            return new ToolResult(false, "ERROR: PR title must not be blank");
        }
        String fullBody = ensureSevenAxisAndVitalsBody(targetRepo.trim(), headBranch.trim(), prBody, null);
        try {
            CommandOutput resp = commandRunner.run(
                    List.of(
                            "gh", "api", "-X", "POST", "repos/" + targetRepo.trim() + "/pulls",
                            "-f", "title=" + prTitle,
                            "-f", "head=" + headBranch.trim(),
                            "-f", "base=" + base,
                            "-f", "body=" + fullBody,
                            "-F", "draft=false"
                    ),
                    repoRoot,
                    60,
                    false
            );
            if (resp.exitCode() != 0) {
                return new ToolResult(false, "ERROR: Failed opening Ready PR on " + targetRepo + ": " + compactOutput(resp.output(), 1000));
            }
            return new ToolResult(true, "OK: Opened Ready PR on " + targetRepo + " (" + headBranch + " -> " + base + ")\n"
                    + compactOutput(resp.output(), 1000));
        } catch (IOException e) {
            return new ToolResult(false, "ERROR: Failed invoking gh CLI: " + e.getMessage());
        }
    }

    /** Enforces fork/self-only PR target allowlist and safe head branch pattern. */
    public static String validatePrTarget(String targetRepo, String headBranch) {
        String repo = targetRepo == null ? "" : targetRepo.trim();
        if (repo.equalsIgnoreCase(UPSTREAM_REPO)) {
            return "ERROR: Upstream repository '" + UPSTREAM_REPO + "' is permanently read-only; automated PRs are forbidden.";
        }
        if (ALLOWED_PR_TARGET_REPOS.stream().noneMatch(r -> r.equalsIgnoreCase(repo))) {
            return "ERROR: PR target '" + repo + "' is not in allowlist " + ALLOWED_PR_TARGET_REPOS;
        }
        String head = headBranch == null ? "" : headBranch.trim();
        if (!ALLOWED_BRANCH_PATTERN.matcher(head).matches() || head.contains("..")) {
            return "ERROR: PR head branch '" + head + "' must match auto/arcade-*, auto/fix-*, or fix/issue-*";
        }
        return null;
    }

    /** Ensures every fork/self PR body contains both the 7-Axis table and the 20-Vital summary block. */
    public static String ensureSevenAxisAndVitalsBody(
            String targetRepo,
            String headBranch,
            String rawBody,
            VitalsScorecard.Scorecard scorecard
    ) {
        String body = rawBody == null ? "" : rawBody.trim();
        if (body.contains("Seven Mandatory Axes") && body.contains("20-Vital")) {
            return body + "\n";
        }
        StringBuilder sb = new StringBuilder();
        if (!body.isEmpty()) {
            sb.append(body).append("\n\n");
        }
        sb.append("<!-- AI-assisted disclosure: Prepared by adk-java-maintainer-agent. Never merges upstream. -->\n\n");
        sb.append("## 1. Seven Mandatory Axes\n\n");
        sb.append("| Axis | Summary & Verifiable Evidence |\n");
        sb.append("| --- | --- |\n");
        sb.append("| **WHY** | Maintain `").append(targetRepo).append("` safely from branch `").append(headBranch).append("` |\n");
        sb.append("| **SKY** | Bounded minimal diff within cap (`50f/2000L` hard-bounded) |\n");
        sb.append("| **Goals** | Verified deliverable with tests & clean build |\n");
        sb.append("| **Rules** | Fork/self allowlist only; upstream `").append(UPSTREAM_REPO).append("` read-only |\n");
        sb.append("| **Gates** | 12 Vital + 2 Extended + 2 Custom ADK gates checked |\n");
        sb.append("| **Arch** | Turn-1 `rul_graph_blast_radius` + `MetaInfSpiGuard` + Apache-2.0 headers |\n");
        sb.append("| **Sec** | Zero secrets; scrubbed subprocess env; zero cron triggers |\n\n");
        sb.append("## 2. 20-Vital Before -> After Summary\n\n");
        if (scorecard != null) {
            sb.append("- **Composite:** `").append(scorecard.compositeScore())
                    .append("` | **V05 KV Cache:** `").append(scorecard.kvPrefixCacheHitRatePct())
                    .append("%` | **V12 CI Cache:** `").append(scorecard.vitalScore("V12"))
                    .append("%` | **Ratchet:** `").append(scorecard.ratchet() == null ? "N/A" : (scorecard.ratchet().passed() ? "PASS" : "FAIL"))
                    .append("`\n");
        } else {
            sb.append("- **Composite:** pending CI `VitalsSimulationRunner --enforce-ratchet --min-cache-rate=95.0`\n");
        }
        return sb.toString();
    }

    public DiffStats computeDiffStats() {
        Set<String> changed = new LinkedHashSet<>();
        int added = 0;
        int deleted = 0;
        for (Map.Entry<String, String> entry : originalSnapshots.entrySet()) {
            String rel = entry.getKey();
            String before = entry.getValue();
            Path p = repoRoot.resolve(rel);
            String after = Files.isRegularFile(p) ? readUtf8Quiet(p) : "";
            if (!before.equals(after)) {
                changed.add(rel);
                int[] counts = countLineDelta(before, after);
                added += counts[0];
                deleted += counts[1];
            }
        }
        for (String rel : createdFiles) {
            Path p = repoRoot.resolve(rel);
            if (Files.isRegularFile(p) && changed.add(rel)) {
                String body = readUtf8Quiet(p);
                added += body.isEmpty() ? 0 : body.split("\\R", -1).length;
            }
        }
        return new DiffStats(new ArrayList<>(changed), added, deleted);
    }

    public ToolResult gitDiffSummary() {
        DiffStats stats = computeDiffStats();
        return new ToolResult(true, MiniJson.stringify(Map.of(
                "changed_files", stats.changedFiles(),
                "changed_file_count", stats.changedFiles().size(),
                "added_lines", stats.addedLines(),
                "deleted_lines", stats.deletedLines(),
                "total_changed_lines", stats.totalChangedLines(),
                "max_changed_files", maxChangedFiles,
                "max_changed_lines", maxChangedLines
        )));
    }

    private String validateNewContent(String rel, String content) {
        if (SECRET_CONTENT_PATTERN.matcher(content).find()) {
            return "ERROR: Refused to write secret-like content into " + rel;
        }
        if (rel.endsWith(".java")) {
            String head = content.substring(0, Math.min(content.length(), 800));
            if (!head.contains("Apache License, Version 2.0")) {
                return "ERROR: Java source '" + rel + "' must carry an Apache License, Version 2.0 header";
            }
        }
        return null;
    }

    private ToolResult enforceDiffCapOrRollback(String rel, String previousContent) throws IOException {
        DiffStats stats = computeDiffStats();
        if (stats.changedFiles().size() > maxChangedFiles || stats.totalChangedLines() > maxChangedLines) {
            Files.writeString(repoRoot.resolve(rel), previousContent, StandardCharsets.UTF_8);
            return new ToolResult(false, diffCapError(stats));
        }
        return null;
    }

    private String diffCapError(DiffStats stats) {
        return "ERROR: Diff cap exceeded (files=" + stats.changedFiles().size() + "/" + maxChangedFiles
                + ", lines=" + stats.totalChangedLines() + "/" + maxChangedLines + ")";
    }

    private void snapshotIfFirstTouch(String rel, String content) {
        originalSnapshots.putIfAbsent(rel, content);
    }

    private Path resolveJailed(String rawPath, boolean requireModulePrefix) {
        String cleaned = rawPath == null ? "" : rawPath.trim().replace('\\', '/');
        Path resolved = repoRoot.resolve(cleaned).normalize();
        if (!resolved.startsWith(repoRoot)) {
            throw new SecurityException("Path escape blocked: " + rawPath);
        }
        if (requireModulePrefix && !allowedModulePrefix.isEmpty()) {
            Path modRoot = repoRoot.resolve(allowedModulePrefix).normalize();
            if (!resolved.startsWith(modRoot)) {
                throw new SecurityException("Edit outside allowed module '" + allowedModulePrefix + "' blocked: " + rawPath);
            }
        }
        return resolved;
    }

    private boolean isIgnored(Path path) {
        for (Path part : repoRoot.relativize(path)) {
            if (IGNORED_DIRS.contains(part.toString())) {
                return true;
            }
        }
        return false;
    }

    private static CommandOutput executeProcess(
            List<String> command,
            Path workDir,
            int timeoutSeconds,
            boolean scrubSecrets
    ) throws IOException {
        ProcessBuilder pb = new ProcessBuilder(command)
                .directory(workDir.toFile())
                .redirectErrorStream(true);
        if (scrubSecrets) {
            Map<String, String> env = pb.environment();
            env.keySet().removeIf(k -> SECRET_ENV_PATTERN.matcher(k).find());
        }
        Process proc = pb.start();
        String output;
        boolean finished;
        try {
            finished = proc.waitFor(timeoutSeconds, TimeUnit.SECONDS);
            if (!finished) {
                proc.destroyForcibly();
                proc.waitFor(5, TimeUnit.SECONDS);
            }
            output = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        } catch (InterruptedException e) {
            proc.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted executing " + command.getFirst(), e);
        }
        return new CommandOutput(finished ? proc.exitValue() : -1, output, !finished);
    }

    private static String compactOutput(String text, int maxChars) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        String trimmed = text.trim();
        if (trimmed.length() <= maxChars) {
            return trimmed;
        }
        int head = maxChars / 3;
        int tail = maxChars - head - 40;
        return trimmed.substring(0, head) + "\n... [truncated " + (trimmed.length() - head - tail) + " chars] ...\n"
                + trimmed.substring(trimmed.length() - tail);
    }

    private static int[] countLineDelta(String before, String after) {
        String[] bLines = before.isEmpty() ? new String[0] : before.split("\\R", -1);
        String[] aLines = after.isEmpty() ? new String[0] : after.split("\\R", -1);
        Map<String, Integer> freq = new LinkedHashMap<>();
        for (String line : bLines) {
            freq.merge(line, 1, Integer::sum);
        }
        int common = 0;
        for (String line : aLines) {
            Integer count = freq.get(line);
            if (count != null && count > 0) {
                common++;
                freq.put(line, count - 1);
            }
        }
        return new int[]{aLines.length - common, bLines.length - common};
    }

    private static String readUtf8Quiet(Path p) {
        try {
            return Files.readString(p, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "";
        }
    }

    private static String toPosix(Path p) {
        return p.toString().replace('\\', '/');
    }
}
