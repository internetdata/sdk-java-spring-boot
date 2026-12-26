package io.internetdata.spring;

import com.sun.net.httpserver.HttpServer;
import io.internetdata.middleware.Core;
import io.internetdata.middleware.Options;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Block conditions as application.yml writes them, for a VPN visitor from Austria. */
class YamlConditionTest {
    private static final String IP = "146.70.116.130";
    private static HttpServer server;

    @BeforeAll
    static void serve() throws IOException {
        byte[] body = StubClients.with(StubClients.answer("paid-full-shape"), "ip", "\"" + IP + "\"",
                "is_vpn", "true").getBytes(StandardCharsets.UTF_8);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            exchange.getResponseHeaders().add("content-type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
    }

    @AfterAll
    static void stop() {
        server.stop(0);
    }

    // Without its dash a condition is read by nothing, and the app started blocking nobody.
    @Test
    void aConditionWrittenWithoutItsDashFailsTheStart() {
        for (String yaml : List.of("block-condition:\n    is_vpn: true", "block-condition: {is_vpn: true}",
                "blockCondition:\n    location:\n      country: [AT]", "block-condition:\n    is_vpn:",
                "block-condition.is_vpn: true", "block-condition.0.is_vpn: true")) {
            yaml(yaml).run(context -> {
                assertNotNull(context.getStartupFailure(), yaml);
                String message = rootCause(context.getStartupFailure()).getMessage();
                assertTrue(message.contains("has no list index"), yaml + ": " + message);
            });
        }
        yaml("block-condition:\n    - is_vpn: true").run(context -> assertEquals(403, status(context.getBean(
                InternetDataFilter.class))));
    }

    // An application's own Core reads no property, so a stray one costs it nothing.
    @Test
    void anApplicationsOwnCoreStartsWhateverThePropertiesSay() {
        yaml("block-condition:\n    is_vpn: true").withBean(Core.class,
                () -> new Core<HttpServletRequest>(new Options<HttpServletRequest>().apiKey("k"),
                        HttpServletRequest::getRemoteAddr))
                .run(context -> assertNull(context.getStartupFailure()));
    }

    @Test
    void anEnvironmentVariableIsHeldToTheSameShape() {
        fromEnvironment("INTERNETDATA_BLOCKCONDITION_ISVPN").run(context ->
                assertNotNull(context.getStartupFailure()));
        fromEnvironment("INTERNETDATA_BLOCKCONDITION_0_ISANYCAST").run(context ->
                assertNull(context.getStartupFailure()));
    }

    // YAML reads an unquoted NO as false, which the core ignores: the country was dropped, and every
    // VPN visitor refused.
    @Test
    void aTrueOrFalseWhereTheAnswerHoldsTextFailsTheStartAndSaysToQuoteIt() {
        for (String term : List.of("location: { country: NO }", "location:\n        country: [NO]",
                "location: { region_code: ON }", "asn: { type: off }", "hostname: yes",
                "vpn: { provider: [nordvpn, on] }", "user_agent: { verdict: no }")) {
            yaml("block-condition:\n    - is_vpn: true\n      " + term).run(context -> {
                assertNotNull(context.getStartupFailure(), term);
                String message = rootCause(context.getStartupFailure()).getMessage();
                assertTrue(message.contains("quote"), term + ": " + message);
            });
        }
        // Quoted, it is Norway, and this visitor is from Austria. A flag set to false is still ignored.
        yaml("block-condition:\n    - is_vpn: true\n      location: { country: \"NO\" }").run(context ->
                assertEquals(200, status(context.getBean(InternetDataFilter.class))));
        yaml("block-condition:\n    - is_vpn: true\n      is_tor: no").run(context ->
                assertEquals(403, status(context.getBean(InternetDataFilter.class))));
    }

    private static WebApplicationContextRunner runner() {
        return new WebApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(InternetDataAutoConfiguration.class))
                .withPropertyValues("internetdata.api-key=k", "internetdata.client-ip-header=X-Real-IP",
                        "internetdata.base-url=http://127.0.0.1:" + server.getAddress().getPort());
    }

    // The runner with a property of the application.yml beside it, read by Boot's own loader.
    private static WebApplicationContextRunner yaml(String property) {
        byte[] file = ("internetdata:\n  " + property + "\n").getBytes(StandardCharsets.UTF_8);
        return runner().withInitializer(context -> {
            try {
                for (PropertySource<?> source : new YamlPropertySourceLoader()
                        .load("application.yml", new ByteArrayResource(file))) {
                    context.getEnvironment().getPropertySources().addLast(source);
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
    }

    private static WebApplicationContextRunner fromEnvironment(String name) {
        return runner().withInitializer(context -> context.getEnvironment().getPropertySources().replace(
                StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, new SystemEnvironmentPropertySource(
                        StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, Map.of(name, "true"))));
    }

    private static int status(InternetDataFilter filter) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/");
        request.setRemoteAddr("127.0.0.1");
        request.addHeader("X-Real-IP", IP);
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, new MockFilterChain());
        return response.getStatus();
    }

    private static Throwable rootCause(Throwable failure) {
        Throwable cause = failure;
        while (cause.getCause() != null) {
            cause = cause.getCause();
        }
        return cause;
    }
}
