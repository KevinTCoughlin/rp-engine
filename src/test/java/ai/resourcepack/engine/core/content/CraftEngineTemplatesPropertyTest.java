package ai.resourcepack.engine.core.content;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Seeded token soups through {@link CraftEngineTemplates}: its arithmetic and
 * its placeholders, both of which an imported pack writes.
 *
 * <p>The rule is the one the loader relies on: expanding a definition either
 * gives a value or throws {@link CraftEngineTemplates.Failure}, which
 * {@link CraftEngine} turns into a warning. Anything else escapes the loader.
 * And it does so in bounded time. The case count is set by
 * {@code -Drpengine.propertyCases}.
 */
class CraftEngineTemplatesPropertyTest {

    private static final int CASES = Integer.getInteger("rpengine.propertyCases", 20_000);
    /** No one case may take this long; a soup is at most a few hundred thousand characters. */
    private static final long CASE_LIMIT_NANOS = Duration.ofSeconds(2).toNanos();

    private static final String[] ARITHMETIC = {
        "0", "1", "7", "42", "3.5", ".5", "5.", ".", "..", "9".repeat(320), "0".repeat(40),
        "+", "-", "*", "/", "%", "(", ")", " ", "\t", "^", "**", "e", "E", "1e309", "x", ",", "${n}",
        "٣", "NaN", "Infinity", "\u0000",
    };
    private static final String[] VALUE_TYPES = {null, "int", "short", "byte", "long", "float", "double",
        "boolean", "INT", "nonsense"};
    private static final String[] PLACEHOLDER = {
        "${", "}", "{", "$", ":-", "^", "^^", "\\", "\\$", "\\{", "n", "c", "e", "missing", "__ID__",
        "__NAMESPACE__", "text", " ", "'", "\"", "1", "1.5", "true", "null",
    };

    @Test
    void anyArithmeticSoupGivesAFiniteNumberOrAFailure() {
        Random random = new Random(0xA417);
        assertTimeoutPreemptively(Duration.ofMinutes(5), () -> {
            for (int n = 0; n < CASES; n++) {
                String expression = arithmeticSoup(random);
                String valueType = VALUE_TYPES[random.nextInt(VALUE_TYPES.length)];
                long start = System.nanoTime();
                Object value;
                try {
                    value = CraftEngineTemplatesTest.evaluate(expression, valueType);
                } catch (CraftEngineTemplates.Failure expected) {
                    continue;
                } catch (Throwable t) {
                    fail("case " + n + " threw " + t + " on " + describe(expression) + " as " + valueType, t);
                    return;
                } finally {
                    checkTime(n, start, expression);
                }
                if (value instanceof Double d) {
                    assertTrue(Double.isFinite(d), () -> d + " from " + describe(expression));
                } else if (value instanceof Float f) {
                    assertTrue(Float.isFinite(f), () -> f + " from " + describe(expression));
                }
            }
        });
    }

    @Test
    void anyPlaceholderSoupExpandsOrFails() {
        Random random = new Random(0x5E1F);
        assertTimeoutPreemptively(Duration.ofMinutes(5), () -> {
            for (int n = 0; n < CASES; n++) {
                String text = placeholderSoup(random);
                Map<String, Object> arguments = new LinkedHashMap<>();
                arguments.put("n", "plain");
                arguments.put("e", Map.of("type", "expression", "expression", "2 * (3 + 4)"));
                arguments.put("c", Map.of("type", "self_increase_int", "from", random.nextInt(),
                        "step", random.nextInt()));
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("template", List.of());
                body.put("arguments", arguments);
                body.put("v", List.of(text, text));
                body.put(text, "key");
                long start = System.nanoTime();
                try {
                    new CraftEngineTemplates().expand(body, "ns", "id");
                } catch (CraftEngineTemplates.Failure expected) {
                    // A warning in the loader.
                } catch (Throwable t) {
                    fail("case " + n + " threw " + t + " on " + describe(text), t);
                    return;
                } finally {
                    checkTime(n, start, text);
                }
            }
        });
    }

    private static void checkTime(int n, long start, String input) {
        long took = System.nanoTime() - start;
        if (took > CASE_LIMIT_NANOS) {
            fail("case " + n + " took " + took / 1_000_000 + " ms on " + describe(input));
        }
    }

    /** Mostly short soups; now and then one with a run of a single token thousands long. */
    private static String arithmeticSoup(Random random) {
        StringBuilder out = new StringBuilder();
        int tokens = random.nextInt(random.nextInt(10) == 0 ? 400 : 24);
        for (int i = 0; i < tokens; i++) {
            String token = ARITHMETIC[random.nextInt(ARITHMETIC.length)];
            int repeat = random.nextInt(50) == 0 ? 1 + random.nextInt(50_000) : 1;
            out.append(token.repeat(repeat));
        }
        return out.toString();
    }

    private static String placeholderSoup(Random random) {
        StringBuilder out = new StringBuilder();
        if (random.nextInt(20) == 0) {
            // Defaults nested inside defaults, as deep as a long line goes.
            int depth = 1 + random.nextInt(20_000);
            out.append("${missing:-".repeat(depth)).append(random.nextBoolean() ? "${n}" : "1")
                    .append("}".repeat(random.nextBoolean() ? depth : random.nextInt(depth + 1)));
            return out.toString();
        }
        int tokens = random.nextInt(30);
        for (int i = 0; i < tokens; i++) {
            out.append(PLACEHOLDER[random.nextInt(PLACEHOLDER.length)]);
        }
        return out.toString();
    }

    private static String describe(String input) {
        return input.length() <= 120 ? "\"" + input + "\"" : "\"" + input.substring(0, 120) + "...\" ("
                + input.length() + " chars)";
    }
}
