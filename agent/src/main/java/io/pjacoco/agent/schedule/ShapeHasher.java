package io.pjacoco.agent.schedule;

import io.pjacoco.agent.store.ClassProbes;
import java.security.MessageDigest;
import java.util.Map;
import java.util.TreeMap;

/**
 * Identifies the coverage of one scheduled run: a hash over its classes (by id, in ascending order)
 * and their probe bits. Two runs that executed exactly the same probes have the same shape, so a job
 * that repeats the same work is stored once.
 */
final class ShapeHasher {
    static final int HEX_LENGTH = 12;

    private ShapeHasher() {}

    static String hash(Map<Long, ClassProbes> snapshot) throws Exception {
        MessageDigest sha = MessageDigest.getInstance("SHA-1");
        byte[] header = new byte[12];
        for (Map.Entry<Long, ClassProbes> e : new TreeMap<Long, ClassProbes>(snapshot).entrySet()) {
            long id = e.getKey().longValue();
            boolean[] probes = e.getValue().probes();
            for (int i = 0; i < 8; i++) header[i] = (byte) (id >>> (56 - 8 * i));
            for (int i = 0; i < 4; i++) header[8 + i] = (byte) (probes.length >>> (24 - 8 * i));
            sha.update(header);
            byte[] bits = new byte[(probes.length + 7) / 8];
            for (int i = 0; i < probes.length; i++) {
                if (probes[i]) bits[i >> 3] |= (byte) (1 << (i & 7));
            }
            sha.update(bits);
        }
        byte[] digest = sha.digest();
        StringBuilder hex = new StringBuilder(HEX_LENGTH);
        for (int i = 0; i < HEX_LENGTH / 2; i++) {
            hex.append(Character.forDigit((digest[i] >> 4) & 0xf, 16));
            hex.append(Character.forDigit(digest[i] & 0xf, 16));
        }
        return hex.toString();
    }
}
