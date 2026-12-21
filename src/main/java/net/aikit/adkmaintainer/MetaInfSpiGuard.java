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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Protects reflective {@code META-INF/spring.factories}, {@code META-INF/spring/*.imports}, and
 * Java {@code ServiceLoader} ({@code META-INF/services/<spi>}) registrations from relocation,
 * renaming, or deletion during autonomous refactoring.
 */
public final class MetaInfSpiGuard {

    private static final Pattern FQN_PATTERN =
            Pattern.compile("^[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_$]*)+$");
    private static final Pattern PACKAGE_PATTERN =
            Pattern.compile("^\\s*package\\s+([A-Za-z_][A-Za-z0-9_.]*)\\s*;?", Pattern.MULTILINE);
    private static final Pattern TYPE_DECL_PATTERN =
            Pattern.compile("\\b(?:class|interface|enum|record)\\s+([A-Za-z_][A-Za-z0-9_]*)");

    private MetaInfSpiGuard() {}

    public record RegisteredSpi(String fqn, String descriptorPath) {}

    public static Map<String, String> discoverRegistrations(Path repoRoot) {
        Path normalized = repoRoot.toAbsolutePath().normalize();
        if (!Files.isDirectory(normalized)) {
            return Map.of();
        }
        Map<String, String> out = new LinkedHashMap<>();
        try (Stream<Path> walk = Files.walk(normalized)) {
            List<Path> files = walk
                    .filter(Files::isRegularFile)
                    .filter(p -> {
                        String rel = toPosix(normalized, p);
                        return !rel.contains("/target/") && !rel.contains("/.git/") && isReflectiveDescriptor(rel);
                    })
                    .sorted()
                    .toList();
            for (Path descriptor : files) {
                String rel = toPosix(normalized, descriptor);
                String text = Files.readString(descriptor, StandardCharsets.UTF_8);
                for (String fqn : parseDescriptorFqns(rel, text)) {
                    out.putIfAbsent(fqn, rel);
                }
            }
        } catch (IOException ignored) {
            return out;
        }
        return out;
    }

    public static boolean isReflectiveDescriptor(String relPath) {
        String norm = relPath.replace('\\', '/');
        String marker = "META-INF/";
        int idx = norm.indexOf(marker);
        if (idx < 0) {
            return false;
        }
        String sub = norm.substring(idx + marker.length());
        return sub.equals("spring.factories")
                || (sub.startsWith("spring/") && sub.endsWith(".imports"))
                || (sub.startsWith("services/") && !sub.endsWith("/"));
    }

    public static List<String> parseDescriptorFqns(String relPath, String content) {
        String joined = content.replaceAll("\\\\\\r?\\n", "");
        boolean isSpringFactories = relPath.replace('\\', '/').endsWith("META-INF/spring.factories");
        Set<String> fqns = new LinkedHashSet<>();
        for (String rawLine : joined.split("\\R")) {
            int hashIdx = rawLine.indexOf('#');
            String line = (hashIdx >= 0 ? rawLine.substring(0, hashIdx) : rawLine).trim();
            if (line.isEmpty()) {
                continue;
            }
            String[] candidates = isSpringFactories && line.contains("=")
                    ? line.substring(line.indexOf('=') + 1).split(",")
                    : new String[]{line};
            for (String candidate : candidates) {
                String token = candidate.trim();
                if (FQN_PATTERN.matcher(token).matches()) {
                    fqns.add(token);
                }
            }
        }
        return new ArrayList<>(fqns);
    }

    public static Optional<RegisteredSpi> findProtectedSymbol(
            Map<String, String> registrations,
            Path filePath,
            String sourceContent
    ) {
        if (registrations.isEmpty() || sourceContent == null) {
            return Optional.empty();
        }
        Matcher pkgMatcher = PACKAGE_PATTERN.matcher(sourceContent);
        if (!pkgMatcher.find()) {
            return Optional.empty();
        }
        String pkg = pkgMatcher.group(1);
        Set<String> symbols = new LinkedHashSet<>();
        Matcher symMatcher = TYPE_DECL_PATTERN.matcher(sourceContent);
        while (symMatcher.find()) {
            symbols.add(symMatcher.group(1));
        }
        if (symbols.isEmpty()) {
            String fileName = filePath.getFileName() == null ? "" : filePath.getFileName().toString();
            int dot = fileName.lastIndexOf('.');
            if (dot > 0) {
                symbols.add(fileName.substring(0, dot));
            }
        }
        for (String sym : symbols) {
            String fqn = pkg + "." + sym;
            String desc = registrations.get(fqn);
            if (desc != null) {
                return Optional.of(new RegisteredSpi(fqn, desc));
            }
            for (Map.Entry<String, String> entry : registrations.entrySet()) {
                if (entry.getKey().startsWith(fqn + "$")) {
                    return Optional.of(new RegisteredSpi(entry.getKey(), entry.getValue()));
                }
            }
        }
        return Optional.empty();
    }

    private static String toPosix(Path root, Path target) {
        return root.relativize(target).toString().replace('\\', '/');
    }
}
