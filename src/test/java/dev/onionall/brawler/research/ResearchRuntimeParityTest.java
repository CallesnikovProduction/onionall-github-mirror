package dev.onionall.brawler.research;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;

/** <b>Проверяет единый отказ Research при неоднозначном или слишком длинном дескрипторе.</b> */
public final class ResearchRuntimeParityTest {
    @Rule public final TemporaryFolder temporary = new TemporaryFolder();

    @Test
    public void bothResearchEntrypointsRejectBeforeAnyExecution() throws Exception {
        Path directory = temporary.newFolder().toPath();
        var backend = (ResearchWorkflow.Backend) Proxy.newProxyInstance(
                ResearchWorkflow.Backend.class.getClassLoader(), new Class<?>[]{ResearchWorkflow.Backend.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "archiveRoot" -> directory;
                    case "load" -> Map.of("approved", true, "planning_state", "READY");
                    default -> throw new AssertionError("Unexpected operation: " + method.getName());
                });
        var workflow = new ResearchWorkflow(backend,
                (runtime, query, limit) -> { throw new AssertionError("The provider must not run"); });
        String valid = "{\"socks_host\":\"localhost\",\"socks_port\":9050,\"seconds\":45}";
        Path runtime = directory.resolve("runtime.json");
        for (String invalid : List.of(
                "{\"socks_host\":\"localhost\",\"socks_port\":9050,\"seconds\":45,\"seconds\":60}",
                valid + " {}", valid + " ".repeat(32769 - valid.length()))) {
            Files.writeString(runtime, invalid);
            assertThrows(IOException.class, () -> {
                try (var unused = new ResearchTorTransport(runtime)) {
                    // Do not request anything; construction should fail first.
                }
            });
            assertThrows(IOException.class, () -> workflow.run("local", runtime,
                    directory.resolve("unused-token"), 200, 10, 1000, false));
            assertFalse(Files.exists(directory.resolve("research-runs")));
        }
    }
}
