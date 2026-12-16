package ai.resourcepack.engine.core.content;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The edges of CraftEngine's typed template arguments: the numbers they count
 * and the arithmetic they evaluate. Both come from imported packs, so every
 * input here is one a pack can hold.
 */
class CraftEngineTemplatesTest {

    /** {@code ${n}} read {@code times} times, in order, with {@code n} the typed argument given. */
    static List<?> read(Map<String, Object> argument, int times) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("template", List.of());
        body.put("arguments", Map.of("n", argument));
        body.put("v", Collections.nCopies(times, "${n}"));
        Object expanded = new CraftEngineTemplates().expand(body, "ns", "id");
        return (List<?>) ((Map<?, ?>) expanded).get("v");
    }

    static Object evaluate(String expression, String valueType) {
        Map<String, Object> argument = new LinkedHashMap<>();
        argument.put("type", "expression");
        argument.put("expression", expression);
        if (valueType != null) argument.put("value_type", valueType);
        return read(argument, 1).get(0);
    }

    private static Map<String, Object> counter(Object from, Object step) {
        Map<String, Object> argument = new LinkedHashMap<>();
        argument.put("type", "self_increase_int");
        argument.put("from", from);
        argument.put("step", step);
        return argument;
    }

    @Test
    void selfIncreaseIntSaturatesAtTheTopInsteadOfWrapping() {
        List<?> values = read(counter(Integer.MAX_VALUE - 5, Integer.MAX_VALUE), 4);
        assertEquals(List.of(String.valueOf(Integer.MAX_VALUE - 5), String.valueOf(Integer.MAX_VALUE),
                String.valueOf(Integer.MAX_VALUE), String.valueOf(Integer.MAX_VALUE)), values);
    }

    @Test
    void selfIncreaseIntSaturatesAtTheBottomWithANegativeStep() {
        List<?> values = read(counter(Integer.MIN_VALUE + 5, Integer.MIN_VALUE), 3);
        assertEquals(List.of(String.valueOf(Integer.MIN_VALUE + 5), String.valueOf(Integer.MIN_VALUE),
                String.valueOf(Integer.MIN_VALUE)), values);
    }

    @Test
    void selfIncreaseIntStillCountsAndStopsAtTo() {
        Map<String, Object> argument = counter(1, 2);
        argument.put("to", 6);
        assertEquals(List.of("1", "3", "5", "6", "6"), read(argument, 5));
    }

    @Test
    void arithmeticStillEvaluates() {
        assertEquals(14, evaluate("2 * (3 + 4)", "int"));
        assertEquals(-1.5, evaluate("-(3 / 2)", null));
        assertEquals(5.0, evaluate("----5", null));
        assertEquals(1.0, evaluate("7 % 3", "double"));
        assertEquals(0.5, evaluate(".5", null));
    }

    @Test
    void thousandsOfParenthesesAreAParseErrorNotAStackOverflow() {
        String deep = "(".repeat(100_000) + "1" + ")".repeat(100_000);
        CraftEngineTemplates.Failure failure =
                assertThrows(CraftEngineTemplates.Failure.class, () -> evaluate(deep, "int"));
        assertTrue(failure.getMessage().contains("more than 256 deep"), failure.getMessage());
        assertTrue(failure.getMessage().length() < 300, "the expression is cut short in the message");

        // So are thousands of opening ones that never close, and a minus before each.
        assertThrows(CraftEngineTemplates.Failure.class, () -> evaluate("(".repeat(100_000), null));
        assertThrows(CraftEngineTemplates.Failure.class, () -> evaluate("-(".repeat(100_000) + "1", null));
    }

    @Test
    void parenthesesUpToTheLimitStillEvaluate() {
        assertEquals(7, evaluate("(".repeat(256) + "7" + ")".repeat(256), "int"));
        assertThrows(CraftEngineTemplates.Failure.class,
                () -> evaluate("(".repeat(257) + "7" + ")".repeat(257), "int"));
    }

    @Test
    void aLongRunOfMinusesIsReadInALoop() {
        assertEquals(3.0, evaluate("-".repeat(200_000) + "3", null));
    }

    @Test
    void divisionByZeroIsRefusedRatherThanInfinity() {
        for (String expression : List.of("1/0", "1%0", "0/0", "1/(2-2)", "1/(1/0)", "5 % -0")) {
            CraftEngineTemplates.Failure failure =
                    assertThrows(CraftEngineTemplates.Failure.class, () -> evaluate(expression, "int"), expression);
            assertTrue(failure.getMessage().contains("divides by zero"), failure.getMessage());
        }
    }

    @Test
    void aResultThatIsNotFiniteIsRefused() {
        String huge = "9".repeat(400);
        for (String expression : List.of(huge, huge + "-" + huge, "1" + "0".repeat(200) + "*1" + "0".repeat(200))) {
            CraftEngineTemplates.Failure failure =
                    assertThrows(CraftEngineTemplates.Failure.class, () -> evaluate(expression, null));
            assertTrue(failure.getMessage().contains("not come to a finite number"), failure.getMessage());
        }
        // A huge literal whose result is finite still evaluates.
        assertEquals(0.0, evaluate("1/" + huge, null));
    }

    @Test
    void anIntResultOutsideAnIntsRangeSaturatesLikeEveryOtherNumberHere() {
        assertEquals(Integer.MAX_VALUE, evaluate("99999999999", "int"));
        assertEquals(Integer.MIN_VALUE, evaluate("-99999999999", "int"));
        assertEquals(Float.MAX_VALUE, evaluate("1" + "0".repeat(300), "float"));
    }

    @Test
    void malformedNumbersAreNotArithmetic() {
        for (String expression : List.of("1.2.3", ".", "-", "()", "1+", "2^3", "1e5", "(1", "1)", "")) {
            CraftEngineTemplates.Failure failure =
                    assertThrows(CraftEngineTemplates.Failure.class, () -> evaluate(expression, null), expression);
            assertTrue(failure.getMessage().contains("not plain arithmetic"), failure.getMessage());
        }
    }

    @Test
    void defaultsNestedThousandsDeepAreAFailureNotAStackOverflow() {
        Map<String, Supplier<Object>> arguments = Map.of("n", () -> "given");
        String deep = "${missing:-".repeat(20_000) + "1" + "}".repeat(20_000);
        CraftEngineTemplates.Failure failure = assertThrows(CraftEngineTemplates.Failure.class,
                () -> CraftEngineTemplates.substitute(deep, arguments));
        assertTrue(failure.getMessage().contains("more than 64 deep"), failure.getMessage());

        String fine = "${missing:-".repeat(64) + "${n}" + "}".repeat(64);
        assertEquals("given", CraftEngineTemplates.substitute(fine, arguments));
        assertEquals("given", CraftEngineTemplates.substitute("${missing:-'${n}'}", arguments));
    }

    @Test
    void aVeryLongFlatExpressionIsOnePass() {
        List<String> terms = new ArrayList<>(Collections.nCopies(500_000, "1"));
        String expression = String.join("+", terms);
        assertEquals(500_000, assertTimeoutPreemptively(Duration.ofSeconds(10),
                () -> evaluate(expression, "int")));
    }
}
