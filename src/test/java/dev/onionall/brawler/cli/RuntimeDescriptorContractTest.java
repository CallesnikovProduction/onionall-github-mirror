package dev.onionall.brawler.cli;

import dev.onionall.brawler.crawl.RuntimeDescriptor;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertThrows;

/**
 * <b>Проверяет общий локальный контракт чтения runtime descriptor.</b>
 *
 * <p>Через Java-фасад исполнения и настоящую команду config proxy show;
 * проверка не создаёт worker и не обращается к сети.
 *
 * @author Stephan Kolesnikov
 * @author GPT-6.3 Astra
 */
public class RuntimeDescriptorContractTest {
    @Rule public final TemporaryFolder temporary = new TemporaryFolder();
    private static final String VALID =
            "{\"socks_host\":\"localhost\",\"socks_port\":9050,\"seconds\":45,\"other\":null}";

    /** Ни исполнитель, ни CLI не выбирают одну из повторных настроек. */
    @Test public void rejectsDuplicateFieldsBeforeUse() throws Exception {
        Path descriptor = sample("{\"socks_host\":\"localhost\",\"socks_port\":9050,\"seconds\":45,\"seconds\":60}");
        rejects(descriptor);
    }

    /** Дополнительное JSON-значение и null не считаются валидной конфигурацией. */
    @Test public void requiresExactlyOneObject() throws Exception {
        rejects(sample(VALID + " {}"));
        rejects(sample("null"));
    }

    /** Оба входа читают ровно 32 КиБ, сохраняя совместимые значения. */
    @Test public void preservesAHealthyDescriptorAtTheByteLimit() throws Exception {
        String atLimit = VALID + " ".repeat(32768 - VALID.length());
        Path descriptor = sample(atLimit);
        var expected = new java.util.HashMap<String,Object>();
        expected.put("socks_host", "localhost");
        expected.put("socks_port", 9050);
        expected.put("seconds", 45);
        expected.put("other", null);
        assertEquals(expected, RuntimeDescriptor.descriptor(descriptor));
        assertEquals(0, proxyShow(descriptor));
        rejects(sample(atLimit + " "));
    }

    private Path sample(String json) throws IOException {
        Path descriptor = temporary.newFolder().toPath().resolve("runtime.json");
        Files.writeString(descriptor, json);
        return descriptor;
    }

    private static void rejects(Path descriptor) throws Exception {
        assertNotEquals("CLI used an invalid descriptor", 0, proxyShow(descriptor));
        assertThrows(IOException.class, () -> RuntimeDescriptor.descriptor(descriptor));
    }

    private static int proxyShow(Path descriptor) {
        return Onionall.execute(new String[]{"--json", "config", "proxy", "show",
                "--runtime", descriptor.toString()},
                new PrintWriter(new StringWriter(), true), new PrintWriter(new StringWriter(), true),
                false, Map.of(), (config, url) -> { throw new AssertionError("Runtime read must not fetch"); });
    }
}
