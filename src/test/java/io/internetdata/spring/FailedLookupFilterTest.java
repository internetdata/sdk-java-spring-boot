package io.internetdata.spring;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.internetdata.middleware.Lookup;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The corpus's {@code middleware.failedLookups} and {@code middleware.noKey} through the filter as
 * application.yml wires it.
 */
class FailedLookupFilterTest {
    private final List<LogRecord> logged = new CopyOnWriteArrayList<>();
    private final Logger jul = Logger.getLogger("io.internetdata");
    private final Handler handler = new Handler() {
        @Override
        public void publish(LogRecord record) {
            logged.add(record);
        }

        @Override
        public void flush() {}

        @Override
        public void close() {}
    };

    @BeforeEach
    void capture() {
        jul.addHandler(handler);
    }

    @AfterEach
    void release() {
        jul.removeHandler(handler);
    }

    private static JsonNode middleware() throws IOException {
        return new ObjectMapper().readTree(Path.of("testdata", "testdata.json").toFile()).get("middleware");
    }

    @Test
    void corpusFailedLookupsAreSaidOnceAMinuteThroughTheFilter() throws Exception {
        JsonNode section = middleware().get("failedLookups");
        assertTrue(section.get("cases").size() > 0);
        for (JsonNode c : section.get("cases")) {
            for (boolean failClosed : new boolean[] {false, true}) {
                String why = c.get("name").asText() + (failClosed ? " (fail-closed)" : "");
                HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
                server.createContext("/", exchange -> {
                    byte[] body = c.get("body").toString().getBytes(StandardCharsets.UTF_8);
                    c.get("headers").properties().forEach(header ->
                            exchange.getResponseHeaders().add(header.getKey(), header.getValue().asText()));
                    exchange.getResponseHeaders().add("content-type", "application/json");
                    exchange.sendResponseHeaders(c.get("status").asInt(), body.length);
                    exchange.getResponseBody().write(body);
                    exchange.close();
                });
                server.start();
                logged.clear();
                try {
                    new WebApplicationContextRunner()
                            .withConfiguration(AutoConfigurations.of(InternetDataAutoConfiguration.class))
                            .withPropertyValues("internetdata.api-key=k",
                                    "internetdata.base-url=http://127.0.0.1:" + server.getAddress().getPort(),
                                    "internetdata.client-ip-header=X-Real-IP",
                                    "internetdata.fail-closed=" + failClosed,
                                    "internetdata.block-condition[0].is_vpn=true")
                            .run(context -> {
                                InternetDataFilter filter = context.getBean(InternetDataFilter.class);
                                for (int i = 0; i < 25; i++) {
                                    MockHttpServletRequest request = new MockHttpServletRequest("GET", "/");
                                    request.addHeader("X-Real-IP", "146.70.116." + i);
                                    MockHttpServletResponse response = new MockHttpServletResponse();
                                    filter.doFilter(request, response, new MockFilterChain());
                                    assertEquals(failClosed ? 403 : 200, response.getStatus(), why);
                                    Lookup lookup = InternetDataFilter.lookup(request).orElseThrow();
                                    assertTrue(lookup.result().isEmpty(), why);
                                    assertEquals(c.get("status").asInt(),
                                            lookup.error().orElseThrow().statusCode().orElseThrow(), why);
                                }
                            });
                } finally {
                    server.stop(0);
                }
                JsonNode log = c.get("log");
                if (log.isNull()) {
                    assertEquals(List.of(), logged, why);
                    continue;
                }
                assertEquals(1, logged.size(), why);
                assertEquals(log.get("level").asText().equals("error") ? Level.SEVERE : Level.WARNING,
                        logged.get(0).getLevel(), why);
                assertTrue(logged.get(0).getMessage().contains("a lookup raised " + log.get("names").asText()), why);
                assertTrue(logged.get(0).getMessage().contains(failClosed ? "refused" : "let through"), why);
            }
        }
    }

    @Test
    void corpusWarnsOnceOfNoKey() throws Exception {
        JsonNode c = middleware().get("noKey");
        assertTrue(c.get("keys").size() > 0);
        for (JsonNode key : c.get("keys")) {
            logged.clear();
            WebApplicationContextRunner runner = new WebApplicationContextRunner()
                    .withConfiguration(AutoConfigurations.of(InternetDataAutoConfiguration.class));
            if (!key.isNull()) {
                runner = runner.withPropertyValues("internetdata.api-key=" + key.asText());
            }
            runner.run(context -> context.getBean(InternetDataFilter.class));
            assertEquals(c.get("warnings").asInt(), logged.size(), key.toString());
            assertTrue(logged.get(0).getMessage().contains(c.get("names").asText()), logged.get(0).getMessage());
        }
    }
}
