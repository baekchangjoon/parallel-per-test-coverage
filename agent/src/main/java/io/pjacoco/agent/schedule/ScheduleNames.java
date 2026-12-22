package io.pjacoco.agent.schedule;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Turns a job name ({@code com.foo.Job#tick}, {@code quartz-GROUP.name}) into a file-name stem.
 *
 * <p>The readable part is lossy (characters replaced, cut at {@value #MAX_READABLE} characters), so the
 * stem ends with a hash of the name: two different jobs never share a stem. Runtime proxy suffixes
 * (Spring CGLIB) are dropped first, because their generated part changes between runs of the same job.
 * The result is plain ASCII, has no path separator and no {@code ..}, and is at most 89 characters.
 */
public final class ScheduleNames {
    static final int MAX_READABLE = 80;
    private static final int MAX_CACHED = 4096;

    private static final Pattern GENERATED_PROXY = Pattern.compile(
            "\\$\\$(?:SpringCGLIB|EnhancerBySpringCGLIB|EnhancerByCGLIB|FastClassBySpringCGLIB)\\$\\$[0-9A-Za-z]*");

    /** Job names repeat on every execution; bounded so that generated job keys cannot grow it. */
    private static final ConcurrentHashMap<String, String> CACHE = new ConcurrentHashMap<String, String>();

    private ScheduleNames() {}

    public static String stem(String jobName) {
        String name = (jobName == null || jobName.trim().isEmpty()) ? "unknown" : jobName.trim();
        String cached = CACHE.get(name);
        if (cached != null) return cached;
        String stem = compute(name);
        if (CACHE.size() < MAX_CACHED) CACHE.put(name, stem);
        return stem;
    }

    private static String compute(String name) {
        String stable = GENERATED_PROXY.matcher(name).replaceAll("");
        if (stable.isEmpty()) stable = "unknown";
        StringBuilder readable = new StringBuilder(Math.min(stable.length(), MAX_READABLE));
        for (int i = 0; i < stable.length() && readable.length() < MAX_READABLE; i++) {
            char c = stable.charAt(i);
            boolean plain = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                    || c == '_' || c == '$' || c == '#' || c == '-';
            // a dot is kept only between two other characters: no leading dot, no ".."
            boolean dot = c == '.' && readable.length() > 0 && readable.charAt(readable.length() - 1) != '.';
            readable.append(plain || dot ? c : '_');
        }
        return readable.append('-').append(hash8(stable)).toString();
    }

    private static String hash8(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-1").digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(8);
            for (int i = 0; i < 4; i++) {
                hex.append(Character.forDigit((digest[i] >> 4) & 0xf, 16));
                hex.append(Character.forDigit(digest[i] & 0xf, 16));
            }
            return hex.toString();
        } catch (Exception e) {
            return String.format("%08x", Integer.valueOf(text.hashCode()));   // SHA-1 is always present
        }
    }
}
