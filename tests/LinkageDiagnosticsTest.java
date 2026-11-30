package dev.wristkit;

import java.io.File;
import java.nio.file.Files;
import java.util.List;

/** Standalone JVM regression check for event mapping and bounded file rotation. */
public final class LinkageDiagnosticsTest {
    public static void main(String[] args) throws Exception {
        File directory = Files.createTempDirectory("wristtrim-trace-test").toFile();
        File file = new File(directory, "trace-test.log");
        File previous = new File(file + ".prev");
        try {
            LinkageDiagnostics.append(file, 42, List.of("1 PROCESS_ENTRY", "2 PROCESS_ATTACHED"));
            String first = Files.readString(file.toPath());
            if (!first.equals("1 PROCESS_ENTRY pid=42\n2 PROCESS_ATTACHED pid=42\n")) {
                throw new AssertionError("Batch or PID missing");
            }
            Files.writeString(file.toPath(), "x".repeat(96 * 1024 - 2));
            LinkageDiagnostics.append(file, 42, List.of("3 CLOCK_CAPTURED"));
            if (previous.length() != 96 * 1024 - 2 || !Files.readString(file.toPath()).contains("CLOCK_CAPTURED")) {
                throw new AssertionError("Rotation failed");
            }
            System.out.println("PASS: batched writes, PID evidence and bounded rotation");
        } finally {
            Files.deleteIfExists(file.toPath());
            Files.deleteIfExists(previous.toPath());
            Files.deleteIfExists(directory.toPath());
        }
    }
}
