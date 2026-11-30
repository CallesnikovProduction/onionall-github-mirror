// SPDX-License-Identifier: Apache-2.0
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Checks build-tool argument validation and owned subprocess cleanup without opening a database.
 * Compile with FrontierBuild.java into an isolated target directory; run this main with that classpath.
 * @author Стефан Колесников
 * @author GPT-6.1 Sol
 */
public final class FrontierBuildConformance {
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static void invalidArguments() throws Exception {
        for (String[] args : List.of(new String[0], new String[]{"prepare", "input.jar"},
                new String[]{"prepare", "input.jar", "module", "extra"},
                new String[]{"verify"}, new String[]{"verify", "module", "jar", "extra"},
                new String[]{"test"}, new String[]{"test", "module", "extra"},
                new String[]{"package"}, new String[]{"package", "module", "extra"})) {
            try {
                FrontierBuild.main(args);
                throw new AssertionError("Accepted invalid arguments: " + Arrays.toString(args));
            } catch (IllegalStateException expected) {
                check(expected.getMessage().startsWith("Usage:"), "Expected usage, not build side effects");
            }
        }
        try {
            FrontierBuild.main(new String[]{"unknown"});
            throw new AssertionError("Accepted unknown command");
        } catch (IllegalArgumentException expected) {
            check(expected.getMessage().startsWith("Unknown command:"), "Expected unknown command failure");
        }
    }

    private static List<String> child(String... args) {
        var command = new ArrayList<>(List.of(FrontierBuild.jdk("java"), "-cp",
                System.getProperty("java.class.path"), Child.class.getName()));
        command.addAll(List.of(args));
        return command;
    }

    private static void interruptedChild(Path work) throws Exception {
        Path ready = work.resolve("child.pid");
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread launcher = new Thread(() -> {
            try {
                FrontierBuild.run(child(ready.toString()), work.resolve("child.log"));
                failure.set(new AssertionError("Interrupted run returned normally"));
            } catch (InterruptedException expected) {
                if (!Thread.currentThread().isInterrupted()) failure.set(new AssertionError("Lost interrupt status"));
            } catch (Throwable unexpected) {
                failure.set(unexpected);
            }
        });
        launcher.start();
        ProcessHandle child = null;
        try {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (!Files.exists(ready) && System.nanoTime() < deadline) Thread.sleep(10);
            check(Files.exists(ready), "Owned child did not start");
            child = ProcessHandle.of(Long.parseLong(Files.readString(ready))).orElseThrow();
            launcher.interrupt();
            launcher.join(10000);
            check(!launcher.isAlive(), "Interrupted launcher did not terminate within bound");
            check(failure.get() == null, "Unexpected launcher result: " + failure.get());
            check(!child.isAlive(), "Interrupted run left its owned child alive");
        } finally {
            launcher.interrupt();
            if (child != null && child.isAlive()) child.destroyForcibly();
            launcher.join(10000);
        }
    }

    public static void main(String[] args) throws Exception {
        Path target = Path.of(args[0]);
        Files.createDirectories(target);
        Path work = Files.createTempDirectory(target, "build-tool-conformance-");
        invalidArguments();
        FrontierBuild.run(child("success"), work.resolve("success.log"));
        try {
            FrontierBuild.run(child("failure"), work.resolve("failure.log"));
            throw new AssertionError("Ignored nonzero child exit");
        } catch (IllegalStateException expected) {
            check(expected.getMessage().startsWith("Build subprocess exit 7;"), "Lost child exit code");
        }
        interruptedChild(work);
        System.out.println("BUILD_TOOL_CONFORMANCE_PASS " + work);
    }

    public static final class Child {
        public static void main(String[] args) throws Exception {
            if (args[0].equals("success")) return;
            if (args[0].equals("failure")) System.exit(7);
            Path ready = Path.of(args[0]);
            Path pending = ready.resolveSibling(ready.getFileName() + ".pending");
            Files.writeString(pending, Long.toString(ProcessHandle.current().pid()));
            Files.move(pending, ready, StandardCopyOption.ATOMIC_MOVE);
            Thread.sleep(60000);
        }
    }
}
