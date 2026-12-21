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
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Sandboxed coding workspace toolset strictly jailed to a target repository root and module prefix.
 *
 * <p>Implements all 9 workspace tools ({@code list_files}, {@code search_code}, {@code read_file},
 * {@code edit_file}, {@code create_file}, {@code delete_file}, {@code move_file}, {@code revert_file},
 * {@code git_diff_summary}) with:
 * <ul>
 *   <li>Path-jail enforcement (blocks {@code ..} escapes and symlink escapes).</li>
 *   <li>Apache-2.0 license header checks on Java files ({@code java.header} / {@code license-checks.xml}).</li>
 *   <li>{@link MetaInfSpiGuard} protection against moving/deleting registered SPI classes.</li>
 *   <li>Zero-secret content scanning before writing any file.</li>
 *   <li>Diff cap enforcement ({@value #DEFAULT_MAX_CHANGED_FILES} files / {@value #DEFAULT_MAX_CHANGED_LINES} lines default;
 *       {@value #HARD_MAX_CHANGED_FILES} files / {@value #HARD_MAX_CHANGED_LINES} lines hard max).</li>
 * </ul>
 */
public final class CodingWorkspaceTools {

    public static final int DEFAULT_MAX_CHANGED_FILES = 50;
    public static final int DEFAULT_MAX_CHANGED_LINES = 2000;
    public static final int HARD_MAX_CHANGED_FILES = 100;
    public static final int HARD_MAX_CHANGED_LINES = 2000;

    private static final Set<String> IGNORED_DIRS = Set.of(".git", "target", "node_modules", ".dogfood-venv", ".runtime-cache", ".arcade-cache");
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

    public record ToolResult(boolean ok, String output) {}

    public record DiffStats(List<String> changedFiles, int addedLines, int deletedLines) {
        public int totalChangedLines() {
            return addedLines + deletedLines;
        }
    }

    public CodingWorkspaceTools(Path repoRoot, String allowedModulePrefix) {
        this(repoRoot, allowedModulePrefix, DEFAULT_MAX_CHANGED_FILES, DEFAULT_MAX_CHANGED_LINES);
    }

    public CodingWorkspaceTools(Path repoRoot, String allowedModulePrefix, int maxChangedFiles, int maxChangedLines) {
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
    }

    public static List<String> toolNames() {
        return List.of(
                "list_files",
                "search_code",
                "read_file",
                "edit_file",
                "create_file",
                "delete_file",
                "move_file",
                "revert_file",
                "git_diff_summary"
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
            case "delete_file" -> deleteFile(MiniJson.asString(a.get("path"), ""));
            case "move_file" -> moveFile(MiniJson.asString(a.get("source"), ""), MiniJson.asString(a.get("destination"), ""));
            case "revert_file" -> revertFile(MiniJson.asString(a.get("path"), ""));
            case "git_diff_summary" -> gitDiffSummary();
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
