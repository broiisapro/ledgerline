package dev.ledgerline.load;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * The machine's load average, printed with every load run (FR-1.28 evidence). A p99 measured while
 * several agents, a CI runner and Docker share the Mac is a pipeline check, not a product number;
 * recording the load average in the run output is what lets the reader tell the two apart.
 *
 * <p>macOS has no {@code /proc/loadavg}; {@code sysctl -n vm.loadavg} returns all three averages.
 * When that is unavailable the JDK's one-minute average is the fallback, and an unsupported
 * platform reports {@code unavailable} rather than inventing a number.
 */
public final class LoadEnvironment {

    private LoadEnvironment() {
    }

    /** {@code { 3.24 4.14 4.52 }} on macOS, a one-minute value elsewhere, or {@code unavailable}. */
    public static String loadAverage() {
        String sysctl = sysctlLoadAverage();
        if (sysctl != null) {
            return sysctl;
        }
        double average = ManagementFactory.getOperatingSystemMXBean().getSystemLoadAverage();
        return average < 0 ? "unavailable" : String.format(Locale.ROOT, "%.2f (1m)", average);
    }

    /** Prints one labelled {@code LOAD AVERAGE} line for the current moment. */
    public static void print(String moment) {
        System.out.printf(Locale.ROOT, "LOAD AVERAGE: %s %s%n", moment, loadAverage());
    }

    private static String sysctlLoadAverage() {
        if (!System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("mac")) {
            return null;
        }
        try {
            Process process = new ProcessBuilder("sysctl", "-n", "vm.loadavg")
                    .redirectErrorStream(true)
                    .start();
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
            return process.waitFor() == 0 && !output.isEmpty() ? output : null;
        } catch (IOException failure) {
            return null;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return null;
        }
    }
}
