package ai.resourcepack.engine.core.animation;

import ai.resourcepack.engine.api.Keyframe;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Seeded properties over {@link Sampler}, the per-tick interpolation of every
 * emote and rig.
 *
 * <p>Tracks come from emotes.json and rigs.json through Gson, so anything a
 * pushed or hand-edited file can hold reaches it: a {@code null} entry, a key
 * with no value, a value with fewer than three axes. The rule the plugin
 * already states for one such key ({@link SamplerTest}) is that a malformed
 * key reads as the rest pose. These hold it for every place a key is read.
 */
class SamplerPropertyTest {

    private static final float[] REST = {9f, 9f, 9f};
    private static final String[] INTERPOLATIONS = {null, "linear", "step", "smooth", "catmullrom", ""};
    private static final int CASES = Integer.getInteger("rpengine.propertyCases", 20_000);

    private static Keyframe key(double time, float[] value, String interpolation) {
        return new Keyframe(time, value, interpolation);
    }

    private static float[] three(float v) {
        return new float[] {v, v, v};
    }

    @Test
    void anyTrackGivesThreeAxesAtAnyTime() {
        Random random = new Random(0x5A3D1E);
        for (int n = 0; n < CASES; n++) {
            List<Keyframe> track = randomTrack(random, true);
            double time = randomTime(random);
            float[] out;
            try {
                out = Sampler.sample(track, time, REST);
            } catch (RuntimeException e) {
                fail("case " + n + " at " + time + " threw " + e + " on " + describe(track), e);
                return;
            }
            assertNotNull(out, () -> "null at " + time + " on " + describe(track));
            assertTrue(out.length >= 3, () -> "short value at " + time + " on " + describe(track));
        }
    }

    @Test
    void wellFormedTracksStayWithinTheirKeysUnlessSmooth() {
        Random random = new Random(0xBEE5);
        for (int n = 0; n < CASES; n++) {
            List<Keyframe> track = randomTrack(random, false);
            boolean smooth = track.stream().anyMatch(k -> "smooth".equals(k.interpolation));
            double time = randomTime(random);
            float[] out = Sampler.sample(track, time, REST);
            float lo = Float.MAX_VALUE;
            float hi = -Float.MAX_VALUE;
            for (Keyframe k : track) {
                lo = Math.min(lo, k.value[0]);
                hi = Math.max(hi, k.value[0]);
            }
            if (!smooth) {
                float v = out[0];
                float min = lo;
                float max = hi;
                assertTrue(v >= min - 1e-3f && v <= max + 1e-3f,
                        () -> v + " outside [" + min + ", " + max + "] at " + time + " on " + describe(track));
            }
            if (time <= track.get(0).time) {
                assertArrayEquals(track.get(0).value, out);
            }
        }
    }

    @Test
    void aMalformedLastKeyReadsAsRestAfterTheEnd() {
        List<Keyframe> track = List.of(key(0, three(0f), null), key(1, null, null));
        assertArrayEquals(REST, Sampler.sample(track, 2, REST));
    }

    @Test
    void aShortFirstKeyReadsAsRestBeforeTheStart() {
        List<Keyframe> track = List.of(key(1, new float[] {4f, 4f}, null), key(2, three(0f), null));
        assertArrayEquals(REST, Sampler.sample(track, 0, REST));
    }

    @Test
    void aNullEntryReadsAsRest() {
        List<Keyframe> track = new ArrayList<>(Arrays.asList(key(0, three(0f), null), null, key(2, three(2f), null)));
        assertArrayEquals(REST, Sampler.sample(track, 1.5, REST));
        List<Keyframe> leading = new ArrayList<>(Arrays.asList(null, key(1, three(1f), null)));
        assertArrayEquals(REST, Sampler.sample(leading, 0.5, REST));
    }

    @Test
    void aSmoothSegmentBesideAMalformedKeyUsesItsOwnEnds() {
        // The neighbours are only shape: a malformed one is treated like the
        // edge of the track, where the segment's own end stands in for it.
        List<Keyframe> broken = List.of(key(0, three(0f), null), key(0.5, new float[] {1f, 2f}, null),
                key(1, three(0f), "smooth"), key(2, three(10f), null), key(3, null, null));
        List<Keyframe> edge = List.of(key(1, three(0f), "smooth"), key(2, three(10f), null));
        for (double t = 1.125; t <= 2; t += 0.125) {
            assertEquals(Sampler.sample(edge, t, REST)[0], Sampler.sample(broken, t, REST)[0], 1e-5, "t=" + t);
        }
    }

    // ---- generators -----------------------------------------------------------

    private static double randomTime(Random random) {
        switch (random.nextInt(6)) {
            case 0:
                return -random.nextDouble() * 5;
            case 1:
                return random.nextInt(8) * 0.5;
            default:
                return random.nextDouble() * 4;
        }
    }

    private static List<Keyframe> randomTrack(Random random, boolean malformed) {
        int size = 1 + random.nextInt(6);
        List<Keyframe> track = new ArrayList<>(size);
        double time = random.nextDouble() - 0.5;
        for (int i = 0; i < size; i++) {
            // Sorted, as the editor writes them, with some keys at one instant.
            time += random.nextInt(4) == 0 ? 0 : random.nextDouble();
            String interpolation = INTERPOLATIONS[random.nextInt(INTERPOLATIONS.length)];
            if (malformed && random.nextInt(5) == 0) {
                switch (random.nextInt(4)) {
                    case 0:
                        track.add(null);
                        break;
                    case 1:
                        track.add(key(time, null, interpolation));
                        break;
                    case 2:
                        track.add(key(time, new float[random.nextInt(3)], interpolation));
                        break;
                    default:
                        track.add(key(time, new float[] {1f, 2f, 3f, 4f}, interpolation));
                        break;
                }
                continue;
            }
            track.add(key(time, three((float) (random.nextGaussian() * 90)), interpolation));
        }
        return track;
    }

    private static String describe(List<Keyframe> track) {
        StringBuilder out = new StringBuilder("[");
        for (Keyframe k : track) {
            out.append(k == null ? "null" : k.time + "=" + Arrays.toString(k.value) + "/" + k.interpolation).append(", ");
        }
        return out.append(']').toString();
    }
}
