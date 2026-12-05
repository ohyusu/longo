package io.github.ohyusu.longo.code.execution;

import io.github.ohyusu.longo.code.evidence.CodeDigests;
import io.github.ohyusu.longo.code.workspace.ProjectBaseline.VerificationCandidate;
import io.github.ohyusu.longo.code.workspace.WorkspacePaths;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.DefaultHandler;

/** A deferred failure requires both a Maven aggregate from this process and a matching rewritten report. */
final class MavenFailsafeEvidence {
    private static final String SUMMARY = "target/failsafe-reports/failsafe-summary.xml";
    private static final int MAX_MODULES = 128;
    private static final int MAX_POM_BYTES = 256 * 1024;
    private static final int MAX_SUMMARY_BYTES = 16 * 1024;
    private final WorkspacePaths paths;
    private final Map<Path, Stamp> before = new LinkedHashMap<>();
    private final DocumentBuilder xml;

    private MavenFailsafeEvidence(WorkspacePaths paths) throws ParserConfigurationException {
        this.paths = paths;
        var factory = DocumentBuilderFactory.newDefaultInstance();
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        xml = factory.newDocumentBuilder();
        xml.setErrorHandler(new DefaultHandler());
    }

    static MavenFailsafeEvidence observe(WorkspacePaths paths, VerificationCandidate candidate, List<String> argv) {
        if (!candidate.kind().equals("MAVEN") || !(candidate.qualified()
                || candidate.reasonCode().equals("VALIDATION_PARTIAL_TEST_SELECTION"))) return null;
        try {
            var evidence = new MavenFailsafeEvidence(paths);
            boolean recursive = argv.stream().skip(1).noneMatch(value -> value.startsWith("-pl")
                    || value.equals("--projects") || value.startsWith("--projects="));
            var pending = new ArrayDeque<Path>();
            for (String scope : candidate.scopePaths()) pending.add(paths.resolve(scope));
            Set<Path> visited = new HashSet<>();
            while (!pending.isEmpty() && visited.size() < MAX_MODULES) {
                Path module = pending.removeFirst();
                if (!visited.add(module)) continue;
                Path report = module.resolve(SUMMARY);
                try {
                    evidence.before.put(report, evidence.stamp(report));
                    if (recursive) evidence.addModules(module, pending);
                } catch (IOException | IllegalArgumentException | SecurityException | SAXException ignored) {
                    // Unavailable paths and dynamic/external reactors do not supply a contradictory receipt.
                }
            }
            return evidence;
        } catch (ParserConfigurationException unavailable) {
            return null;
        }
    }

    private void addModules(Path module, ArrayDeque<Path> pending) throws IOException, SAXException {
        Path pom = module.resolve("pom.xml");
        paths.rejectSymlinks(pom);
        Element project = readXml(pom, MAX_POM_BYTES);
        if (!project.getTagName().equals("project")) return;
        for (Node group = project.getFirstChild(); group != null; group = group.getNextSibling()) {
            if (!group.getNodeName().equals("modules")) continue;
            for (Node item = group.getFirstChild(); item != null && pending.size() < MAX_MODULES; item = item.getNextSibling()) {
                if (!item.getNodeName().equals("module")) continue;
                String name = item.getTextContent().strip();
                if (name.isEmpty() || name.contains("${") || Path.of(name).isAbsolute()) continue;
                Path child = module.resolve(name).normalize();
                if (child.startsWith(paths.root())) pending.add(child);
            }
        }
    }

    String failure(Output stdout, Output stderr) {
        if (stdout.summaries.isEmpty() && stderr.summaries.isEmpty()) return "";
        for (var entry : before.entrySet()) {
            Path path = entry.getKey();
            try {
                Stamp after = stamp(path);
                if (after.equals(Stamp.MISSING) || after.equals(entry.getValue())) continue;
                Element summary = readXml(path, MAX_SUMMARY_BYTES);
                if (!summary.getTagName().equals("failsafe-summary") || !"255".equals(summary.getAttribute("result"))) continue;
                String counts = "Tests run: " + count(summary, "completed") + ", Failures: " + count(summary, "failures")
                        + ", Errors: " + count(summary, "errors") + ", Skipped: " + count(summary, "skipped");
                if ((stdout.summaries.contains(counts) || stderr.summaries.contains(counts)) && stamp(path).equals(after))
                    return "Maven reported " + counts + " and wrote the matching Failsafe failure in " + paths.relative(path);
            } catch (IOException | IllegalArgumentException | SecurityException | SAXException ignored) {
                // Changed, malformed or unreadable evidence cannot establish a test failure.
            }
        }
        return "";
    }

    private Stamp stamp(Path path) throws IOException {
        paths.rejectSymlinks(path);
        try {
            var a = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!a.isRegularFile() || a.size() > MAX_SUMMARY_BYTES) throw new IOException("Unavailable summary");
            // A replacement can preserve the timestamp; a same-byte rewrite can preserve the digest.
            return new Stamp(a.fileKey(), a.lastModifiedTime(), CodeDigests.sha256(readBytes(path, MAX_SUMMARY_BYTES)));
        } catch (NoSuchFileException absent) {
            return Stamp.MISSING;
        }
    }

    private Element readXml(Path path, int limit) throws IOException, SAXException {
        return xml.parse(new ByteArrayInputStream(readBytes(path, limit))).getDocumentElement();
    }

    private static byte[] readBytes(Path path, int limit) throws IOException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Unavailable XML");
        try (var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = input.readNBytes(limit + 1);
            if (bytes.length > limit) throw new IOException("XML exceeds observation limit");
            return bytes;
        }
    }

    private static int count(Element summary, String name) {
        var values = summary.getElementsByTagName(name);
        if (values.getLength() != 1 || values.item(0).getParentNode() != summary) throw new IllegalArgumentException();
        return Integer.parseInt(values.item(0).getTextContent().strip());
    }

    private record Stamp(Object key, FileTime modified, String digest) {
        private static final Stamp MISSING = new Stamp(null, null, "");
    }

    /** Independent bounded parser per pipe; a renderer preview may omit the actual Maven summary. */
    static final class Output {
        private static final Pattern COUNTS = Pattern.compile(
                "\\[ERROR] (Tests run: [0-9]{1,9}, Failures: ([0-9]{1,9}), Errors: ([0-9]{1,9}), Skipped: [0-9]{1,9})(?:, Flakes: [0-9]{1,9})?\\s*");
        private static final Pattern COLOR = Pattern.compile("\u001b\\[[0-9;]*m");
        private final Set<String> summaries = new HashSet<>();
        private final byte[] line = new byte[512];
        private int size;

        void append(byte[] bytes, int length) {
            for (int i = 0; i < length; i++) {
                if (bytes[i] == '\n') {
                    finishLine();
                } else if (size < line.length) {
                    line[size++] = bytes[i];
                }
            }
        }

        void finishLine() {
            if (size > 0 && size < line.length && summaries.size() < MAX_MODULES && (line[0] == '[' || line[0] == 27)) {
                String text = new String(line, 0, size, StandardCharsets.US_ASCII);
                var match = COUNTS.matcher(text.indexOf(27) < 0 ? text : COLOR.matcher(text).replaceAll(""));
                if (match.matches() && (!match.group(2).equals("0") || !match.group(3).equals("0"))) summaries.add(match.group(1));
            }
            size = 0;
        }
    }
}
