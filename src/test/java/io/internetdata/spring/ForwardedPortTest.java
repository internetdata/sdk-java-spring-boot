package io.internetdata.spring;

import com.sun.net.httpserver.HttpServer;
import io.internetdata.middleware.Selectors;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** An address a proxy wrote with its port, through a real server, is looked up without it. */
class ForwardedPortTest {
    private static final String ADDRESS = "45.83.91.1";

    @SpringBootConfiguration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    static class App {
        @Bean
        Seen seen() {
            return new Seen();
        }
    }

    @RestController
    static class Seen {
        @GetMapping("/")
        String seen(HttpServletRequest request) {
            return InternetDataFilter.lookup(request).orElseThrow().ip().orElseThrow();
        }
    }

    static class XffSelector {
        @Bean
        Function<HttpServletRequest, String> internetdataIpSelector() {
            return new Selectors<HttpServletRequest>(InternetDataAutoConfiguration::requestView)
                    .forwardedFor(0);
        }
    }

    @Test
    void anAddressForwardedWithItsPortIsLookedUpAndRefusedWithoutIt() throws Exception {
        List<String> asked = new CopyOnWriteArrayList<>();
        HttpServer api = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        byte[] answer = StubClients.with(StubClients.answer("paid-full-shape"), "ip", "\"" + ADDRESS + "\"")
                .getBytes(StandardCharsets.UTF_8);
        api.createContext("/", exchange -> {
            asked.add(exchange.getRequestURI().getPath());
            exchange.sendResponseHeaders(200, answer.length);
            exchange.getResponseBody().write(answer);
            exchange.close();
        });
        api.start();
        try {
            for (String mount : List.of("xff selector", "client-ip-header", "default native", "default framework")) {
                for (boolean blocking : new boolean[] {false, true}) {
                    asked.clear();
                    String why = mount + " blocking=" + blocking;
                    HttpResponse<String> response = request(api, mount, blocking);
                    assertEquals(List.of("/" + ADDRESS), asked, why);
                    assertEquals(blocking ? 403 : 200, response.statusCode(), why);
                    if (!blocking) {
                        assertEquals(ADDRESS, response.body(), why);
                    }
                }
            }
        } finally {
            api.stop(0);
        }
    }

    private static HttpResponse<String> request(HttpServer api, String mount, boolean blocking)
            throws IOException, InterruptedException {
        List<String> args = new ArrayList<>(List.of("--server.port=0", "--internetdata.api-key=k",
                "--internetdata.base-url=http://127.0.0.1:" + api.getAddress().getPort()));
        if (blocking) {
            args.add("--internetdata.block-condition[0].is_vpn=true");
        }
        if (mount.equals("client-ip-header")) {
            args.add("--internetdata.client-ip-header=X-Forwarded-For");
        }
        if (mount.startsWith("default ")) {
            args.add("--server.forward-headers-strategy=" + mount.substring("default ".length()));
        }
        Class<?>[] sources = mount.equals("xff selector")
                ? new Class<?>[] {App.class, XffSelector.class} : new Class<?>[] {App.class};
        try (ConfigurableApplicationContext context =
                new SpringApplicationBuilder(sources).run(args.toArray(String[]::new))) {
            URI uri = URI.create("http://127.0.0.1:" + context.getEnvironment().getProperty("local.server.port") + "/");
            return HttpClient.newHttpClient().send(
                    HttpRequest.newBuilder(uri).header("X-Forwarded-For", ADDRESS + ":51234").build(),
                    HttpResponse.BodyHandlers.ofString());
        }
    }
}
