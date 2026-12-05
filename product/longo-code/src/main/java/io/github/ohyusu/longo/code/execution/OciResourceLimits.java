package io.github.ohyusu.longo.code.execution;

import java.util.Locale;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Bounded resource profile applied to each OCI command container.
 */
public record OciResourceLimits(String cpus, String memory, int pids) {
    private static final Pattern MEMORY = Pattern.compile("([1-9][0-9]{0,11})([kKmMgG]?)");

    public OciResourceLimits {
        Objects.requireNonNull(cpus, "cpus");
        Objects.requireNonNull(memory, "memory");
        if (!cpus.matches("[0-9]{1,3}(?:\\.[0-9]{1,6})?")) {
            throw new IllegalArgumentException("OCI cpus must be a positive decimal");
        }
        BigDecimal cpuCount = new BigDecimal(cpus);
        if (cpuCount.compareTo(new BigDecimal("0.1")) < 0 || cpuCount.compareTo(new BigDecimal("128")) > 0) {
            throw new IllegalArgumentException("OCI cpus must be within 0.1..128");
        }
        Matcher matched = MEMORY.matcher(memory);
        if (!matched.matches()) {
            throw new IllegalArgumentException("OCI memory must be bytes or use k/m/g suffix");
        }
        long factor = switch (matched.group(2).toLowerCase(Locale.ROOT)) {
            case "k" -> 1024L;
            case "m" -> 1024L * 1024;
            case "g" -> 1024L * 1024 * 1024;
            default -> 1L;
        };
        BigDecimal bytes = new BigDecimal(matched.group(1)).multiply(BigDecimal.valueOf(factor));
        if (bytes.compareTo(BigDecimal.valueOf(256L * 1024 * 1024)) < 0
                || bytes.compareTo(BigDecimal.valueOf(512L * 1024 * 1024 * 1024)) > 0) {
            throw new IllegalArgumentException("OCI memory must be within 256m..512g");
        }
        if (pids < 16 || pids > 32768) {
            throw new IllegalArgumentException("OCI pids must be within 16..32768");
        }
    }

    public static OciResourceLimits defaults() {
        return new OciResourceLimits("4", "12g", 1024);
    }

    List<String> arguments() {
        return List.of("--pids-limit=" + pids, "--memory=" + memory, "--cpus=" + cpus);
    }

    Map<String, Object> evidence() {
        return Map.of("cpus", cpus, "memory", memory, "pids", pids);
    }
}
