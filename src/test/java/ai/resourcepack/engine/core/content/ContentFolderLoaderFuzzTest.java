package ai.resourcepack.engine.core.content;

import ai.resourcepack.engine.api.ContentSource;
import ai.resourcepack.engine.api.LoadReport;
import ai.resourcepack.engine.core.registry.ContentRegistryImpl;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Seeded mutations of the repo's own example content through
 * {@link ContentFolderLoader}.
 *
 * <p>The examples are the YAML blocks of FORMAT.md and the packs the importer
 * tests write (CraftEngine, ItemsAdder, Nexo and Oraxen). Each case writes a
 * few of them, mutated line by line, and loads the folder. The loader's
 * contract is that it never throws: a file it cannot read is a
 * {@link ai.resourcepack.engine.api.Diagnostic} in the report. So any
 * exception or error here, or a load that does not finish in bounded time, is
 * a bug. The case count is {@code -Drpengine.propertyCases} / 40.
 *
 * <p>Cases are written under {@code build/tmp}, never the system temp folder.
 */
class ContentFolderLoaderFuzzTest {

    private static final int CASES = Math.max(1, Integer.getInteger("rpengine.propertyCases", 20_000) / 40);
    private static final long CASE_LIMIT_SECONDS = 20;

    private static final String CONTENT_TESTS = "src/test/java/ai/resourcepack/engine/core/content/";
    private static final Pattern TEXT_BLOCK = Pattern.compile("write\\(\"([^\"]+)\",\\s*\"\"\"\\n(.*?)\"\"\"",
            Pattern.DOTALL);
    private static final Pattern STRING = Pattern.compile("write\\(\"([^\"]+)\",\\s*\"((?:[^\"\\\\]|\\\\.)*)\"\\)");
    private static final Pattern FORMAT_BLOCK = Pattern.compile("```yaml\\n(.*?)```", Pattern.DOTALL);
    private static final Pattern HEADER = Pattern.compile("^# ([a-z0-9_-]+/[a-z0-9_./-]+\\.yml)");

    private static final String[] HEADERLESS_FOLDERS = {"items", "items", "items", "blocks", "entities",
        "vehicles", "dialogs", "fonts", "recipes", "sounds", "configuration", ""};

    private static final String[] VALUES = {
        "", "~", "null", "-1", "0", "-0", "2147483648", "-2147483649", "99999999999999999999999", "1e999",
        ".nan", ".inf", "-.inf", "NaN", "[]", "{}", "[[[[[[[[]]]]]]]]", "'${x}'", "\"${__ID__}\"",
        "\"${a:-${b:-1}}\"", "{type: expression, expression: '1/0'}",
        "{type: expression, expression: '" + "(".repeat(3000) + "1" + ")".repeat(3000) + "'}",
        "{type: self_increase_int, from: 2147483647, step: 2147483647}", "!!binary AAAA",
        "!!timestamp 2001-12-14", "!!set {a, b}", "true", "\"\\u0000\"", "x".repeat(5000),
        "../../../etc/passwd", "a:b:c", "UPPER:Case", "/", "-", "?", "0x7FFFFFFF", "0o17", "1_000",
        "2001-12-14", "\"\uD83D\uDE00\"", "minecraft:", ":", "#", "'\\'", "[1, 2, 3]", "{0: 1}",
        "[0.0, -1e308, 1e308]", "{x: 1, y: 2, z: 3}", "!!str 1", "!!int 99999999999999999999",
        "!!float NaN", "\"\u202Eevil\"",
    };
    private static final String[] KEYS = {
        "template", "templates", "arguments", "overrides", "merges", "type", "material", "model", "texture",
        "textures", "id", "namespace", "name", "", "~", "<<", "?", "enable", "$$>=1.21.4", "$$<1.20",
        "items", "blocks", "furniture", "states", "behavior", "settings", "lang", "translations",
        "Pack", "Mechanics", "Components", "graphics", "resource", "font_images", "sound",
    };
    private static final String[] INSERTS = {":", "-", "[", "]", "{", "}", "&", "*", "!", "'", "\"", "#", "\t",
        "|", ">", "%", "@", "`", ",", "?", "\u0000", "\uFEFF", "\\", "${", "$$"};
    private static final String[] APPENDIX = {
        "\nzz_a: &a {x: [1, 2], y: {z: 3}}\nzz_b: *a\nzz_c:\n  <<: *a\n  w: 4\n",
        "\nzz_r: &r [*r]\n",
        "\nzz_m: &m {k: *m}\n",
        "\nzz_l: &l [a, b]\nzz_n: &n [*l, *l, *l, *l]\nzz_o: &o [*n, *n, *n, *n]\nzz_p: [*o, *o, *o, *o]\n",
        "\n---\nsecond: document\n",
        "\n" + "  ".repeat(40) + "deep: 1\n",
        "\n" + "- ".repeat(200) + "1\n",
        "\n" + "[".repeat(500) + "]".repeat(500) + "\n",
    };

    private static List<List<Example>> groups;
    private static Path base;
    private static ExecutorService worker;

    record Example(String path, String text) { }

    @BeforeAll
    static void readExamples() throws IOException {
        groups = new ArrayList<>();
        for (String test : List.of("CraftEnginePackTest", "ItemsAdderPackTest", "NexoOraxenPackTest",
                "ContentFolderLoaderTest")) {
            String source = Files.readString(Path.of(CONTENT_TESTS + test + ".java"), StandardCharsets.UTF_8);
            for (String segment : source.split("@Test")) {
                List<Example> group = new ArrayList<>();
                Matcher block = TEXT_BLOCK.matcher(segment);
                while (block.find()) {
                    group.add(new Example(block.group(1), block.group(2).stripIndent().translateEscapes()));
                }
                Matcher string = STRING.matcher(segment);
                while (string.find()) {
                    group.add(new Example(string.group(1), string.group(2).translateEscapes()));
                }
                if (!group.isEmpty()) groups.add(group);
            }
        }
        int fromTests = groups.size();

        String format = Files.readString(Path.of("FORMAT.md"), StandardCharsets.UTF_8);
        Matcher block = FORMAT_BLOCK.matcher(format);
        Random random = new Random(0xF0);
        int n = 0;
        while (block.find()) {
            String text = block.group(1);
            Matcher header = HEADER.matcher(text);
            String file;
            if (header.find()) {
                file = header.group(1);
            } else if (text.startsWith("name:")) {
                file = "pack.yml";
            } else {
                String folder = HEADERLESS_FOLDERS[random.nextInt(HEADERLESS_FOLDERS.length)];
                file = folder.isEmpty() ? "loose.yml" : folder + "/example.yml";
            }
            String pack = "format" + n++;
            groups.add(List.of(new Example(pack + "/pack.yml", "namespace: " + pack + "\n"),
                    new Example(pack + "/" + file, text)));
        }
        assertFalse(fromTests < 40 || n < 40, "found " + fromTests + " test packs and " + n + " FORMAT.md blocks");

        Path tmp = Path.of("build", "tmp");
        Files.createDirectories(tmp);
        base = Files.createTempDirectory(tmp, "content-fuzz");
        worker = Executors.newSingleThreadExecutor(r -> {
            // The size a server thread gets, so an unbounded recursion shows as it would there.
            Thread thread = new Thread(null, r, "content-fuzz", 1 << 20);
            thread.setDaemon(true);
            return thread;
        });
    }

    @AfterAll
    static void cleanUp() throws IOException {
        if (worker != null) worker.shutdownNow();
        if (base != null) delete(base);
    }

    @Test
    void mutatedExamplesLoadWithoutThrowing() throws Exception {
        Random random = new Random(0xC0FFEE);
        for (int n = 0; n < CASES; n++) {
            Path root = base.resolve("case");
            delete(root);
            Files.createDirectories(root);
            Map<String, String> files = new LinkedHashMap<>();
            int packs = 1 + random.nextInt(3);
            for (int p = 0; p < packs; p++) {
                for (Example example : groups.get(random.nextInt(groups.size()))) {
                    files.put(example.path(), example.text());
                }
            }
            for (Map.Entry<String, String> file : files.entrySet()) {
                if (random.nextInt(10) < 7) file.setValue(mutate(file.getValue(), random));
                Path path = root.resolve(file.getKey()).normalize();
                if (!path.startsWith(root)) continue;
                Files.createDirectories(path.getParent());
                // getBytes, not writeString: a cut can split a surrogate pair, which getBytes replaces.
                Files.write(path, file.getValue().getBytes(StandardCharsets.UTF_8));
            }

            int number = n;
            Future<LoadReport> load = worker.submit(() ->
                    new ContentFolderLoader(new ContentRegistryImpl()).load(root, ContentSource.AUTHORED));
            try {
                assertNotNull(load.get(CASE_LIMIT_SECONDS, TimeUnit.SECONDS));
            } catch (TimeoutException e) {
                load.cancel(true);
                fail("case " + number + " did not load within " + CASE_LIMIT_SECONDS + " s: " + files.keySet());
            } catch (ExecutionException e) {
                Throwable cause = e.getCause();
                fail("case " + number + " threw " + cause + " loading " + describe(files), cause);
            }
        }
    }

    /** Loads a folder of just these files, given as path, text, path, text... */
    private LoadReport loadOne(String... pathsAndTexts) throws IOException {
        Path root = base.resolve("single");
        delete(root);
        for (int i = 0; i < pathsAndTexts.length; i += 2) {
            Path file = root.resolve(pathsAndTexts[i]);
            Files.createDirectories(file.getParent());
            Files.writeString(file, pathsAndTexts[i + 1], StandardCharsets.UTF_8);
        }
        return new ContentFolderLoader(new ContentRegistryImpl()).load(root, ContentSource.AUTHORED);
    }

    private static boolean saysAnchor(LoadReport report) {
        return report.diagnostics().stream().anyMatch(d -> d.message().contains("YAML anchor"));
    }

    @Test
    void anAnchorInsideItselfIsAnErrorNotAStackOverflow() throws IOException {
        for (String body : List.of("r: &r [*r]\n", "m: &m {k: *m}\n", "l: &l [a, [b, *l]]\n")) {
            LoadReport report = loadOne("pack/pack.yml", "namespace: pack\n", "pack/items/loop.yml", "ruby:\n  material: DIAMOND\n" + body);
            assertTrue(saysAnchor(report), body + ": " + report.diagnostics());
        }
        // The same in a CraftEngine pack, whose version keys walk the file first.
        LoadReport report = loadOne("gems/pack.yml", "namespace: gems\n", "gems/configuration/items.yml", "items:\n  gems:ruby: &r\n    - *r\n");
        assertTrue(saysAnchor(report), report.diagnostics().toString());
    }

    @Test
    void anchorsThatRepeatIntoMillionsOfValuesAreAnError() throws IOException {
        // Ten levels of five aliases: the fifty SnakeYAML allows, and ten million values.
        StringBuilder text = new StringBuilder("ruby:\n  material: DIAMOND\nl0: &l0 [a, b, c, d, e]\n");
        for (int level = 1; level <= 10; level++) {
            String below = "*l" + (level - 1);
            text.append('l').append(level).append(": &l").append(level).append(" [")
                    .append(String.join(", ", java.util.Collections.nCopies(5, below))).append("]\n");
        }
        LoadReport report = loadOne("pack/pack.yml", "namespace: pack\n", "pack/items/laughs.yml", text.toString());
        assertTrue(saysAnchor(report), report.diagnostics().toString());

        // Anchors used a sensible number of times still load.
        LoadReport fine = loadOne("pack/pack.yml", "namespace: pack\n", "pack/items/shared.yml", """
                base: &base
                  material: DIAMOND
                ruby:
                  <<: *base
                sapphire: *base
                """);
        assertFalse(saysAnchor(fine), fine.diagnostics().toString());
        assertEquals(3, fine.definitions().size(), fine.diagnostics().toString());
    }

    @Test
    void aTagWhoseValueDoesNotFitIsAParseErrorNotAThrow() throws IOException {
        for (String value : List.of("!!binary A?AAA", "!!binary ABC", "!!int abc", "!!float x1", "!!int 0x",
                "!!set", "!!set abc", "!!omap abc", "!!pairs abc", "!!timestamp abc")) {
            LoadReport report = loadOne("pack/pack.yml", "namespace: pack\n",
                    "pack/items/tagged.yml", "ruby:\n  material: " + value + "\n");
            assertTrue(report.diagnostics().stream().anyMatch(d -> d.message().contains("parsed as YAML")),
                    value + ": " + report.diagnostics());
            // And in pack.yml itself.
            report = loadOne("pack/pack.yml", "namespace: " + value + "\n");
            assertNotNull(report);
        }
    }

    static String mutate(String text, Random random) {
        List<String> lines = new ArrayList<>(Arrays.asList(text.split("\n", -1)));
        int mutations = 1 + random.nextInt(4);
        for (int m = 0; m < mutations && !lines.isEmpty(); m++) {
            int at = random.nextInt(lines.size());
            String line = lines.get(at);
            switch (random.nextInt(10)) {
                case 0 -> lines.remove(at);
                case 1 -> lines.add(at, line);
                case 2 -> {
                    if (at + 1 < lines.size()) {
                        lines.set(at, lines.get(at + 1));
                        lines.set(at + 1, line);
                    }
                }
                case 3 -> lines.set(at, random.nextBoolean() ? " ".repeat(1 + random.nextInt(4)) + line
                        : line.replaceFirst("^ {1,2}", ""));
                case 4, 5 -> {
                    int colon = line.indexOf(": ");
                    String value = VALUES[random.nextInt(VALUES.length)];
                    lines.set(at, colon >= 0 ? line.substring(0, colon + 2) + value
                            : line.replaceFirst("^(\\s*- ).*", "$1" + Matcher.quoteReplacement(value)));
                }
                case 6 -> {
                    int colon = line.indexOf(':');
                    if (colon > 0) {
                        String indent = line.substring(0, line.length() - line.stripLeading().length());
                        lines.set(at, indent + KEYS[random.nextInt(KEYS.length)] + line.substring(colon));
                    }
                }
                case 7 -> {
                    int position = random.nextInt(line.length() + 1);
                    lines.set(at, line.substring(0, position) + INSERTS[random.nextInt(INSERTS.length)]
                            + line.substring(position));
                }
                case 8 -> {
                    String whole = String.join("\n", lines);
                    return whole.substring(0, random.nextInt(whole.length() + 1));
                }
                default -> lines.add(APPENDIX[random.nextInt(APPENDIX.length)]);
            }
        }
        return String.join("\n", lines);
    }

    private static String describe(Map<String, String> files) {
        StringBuilder out = new StringBuilder();
        for (Map.Entry<String, String> file : files.entrySet()) {
            String text = file.getValue();
            out.append("\n--- ").append(file.getKey()).append('\n')
                    .append(text.length() > 4000 ? text.substring(0, 4000) + "\n..." : text);
        }
        return out.toString();
    }

    private static void delete(Path path) throws IOException {
        if (!Files.exists(path)) return;
        try (Stream<Path> walk = Files.walk(path)) {
            for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(p);
            }
        }
    }
}
