package io.pjacoco.agent.schedule;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import io.pjacoco.agent.store.ClassProbes;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** BSA: the shape of a scheduled run identifies exactly which probes it executed. */
class ShapeHasherTest {

    private static Map<Long, ClassProbes> of(Object... idAndProbes) {
        Map<Long, ClassProbes> m = new LinkedHashMap<Long, ClassProbes>();
        for (int i = 0; i < idAndProbes.length; i += 2) {
            m.put((Long) idAndProbes[i], new ClassProbes("C" + idAndProbes[i], (boolean[]) idAndProbes[i + 1]));
        }
        return m;
    }

    @Test
    void sameProbesGiveTheSameShapeWhateverTheClassOrder() throws Exception {
        String a = ShapeHasher.hash(of(1L, new boolean[] {true, false}, 2L, new boolean[] {false, true}));
        String b = ShapeHasher.hash(of(2L, new boolean[] {false, true}, 1L, new boolean[] {true, false}));
        assertEquals(a, b);
        assertEquals(ShapeHasher.HEX_LENGTH, a.length());
    }

    @Test
    void aDifferentProbeGivesADifferentShape() throws Exception {
        assertNotEquals(ShapeHasher.hash(of(1L, new boolean[] {true, false})),
                ShapeHasher.hash(of(1L, new boolean[] {true, true})));
    }

    @Test
    void aDifferentClassGivesADifferentShape() throws Exception {
        assertNotEquals(ShapeHasher.hash(of(1L, new boolean[] {true})), ShapeHasher.hash(of(2L, new boolean[] {true})));
    }

    @Test
    void probeCountIsPartOfTheShape() throws Exception {
        assertNotEquals(ShapeHasher.hash(of(1L, new boolean[] {true})),
                ShapeHasher.hash(of(1L, new boolean[] {true, false})));
    }
}
