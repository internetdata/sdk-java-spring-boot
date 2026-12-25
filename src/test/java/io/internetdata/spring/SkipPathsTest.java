package io.internetdata.spring;

import com.sun.net.httpserver.HttpServer;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.web.servlet.ServletRegistrationBean;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * {@code skip-paths} against a running server, with request lines written to a socket so that no
 * client tidies a path first. Each handler answers its name and whether the visitor was looked up.
 */
class SkipPathsTest {
    private static final String PUBLIC_IP = "146.70.116.130";
    private static final Pattern ANSWER = Pattern.compile("(signup|static|other) (looked-up|skipped)");

    private static String answer(String name, HttpServletRequest request) {
        return name + (InternetDataFilter.lookup(request).isPresent() ? " looked-up" : " skipped");
    }

    static class Named extends HttpServlet {
        private final String name;

        Named(String name) {
            this.name = name;
        }

        @Override
        protected void service(HttpServletRequest request, HttpServletResponse response) throws IOException {
            response.getWriter().write(answer(name, request));
        }
    }

    @SpringBootConfiguration
    @EnableAutoConfiguration
    static class Servlets {
        @Bean
        ServletRegistrationBean<Named> signup() {
            ServletRegistrationBean<Named> signup = new ServletRegistrationBean<>(new Named("signup"), "/signup");
            signup.setName("signup");
            return signup;
        }

        @Bean
        ServletRegistrationBean<Named> files() {
            ServletRegistrationBean<Named> files = new ServletRegistrationBean<>(new Named("static"), "/static/*");
            files.setName("files");
            return files;
        }
    }

    @RestController
    static class Pages {
        @RequestMapping({"/signup", "/signup/**"})
        String signup(HttpServletRequest request) {
            return answer("signup", request);
        }

        @RequestMapping("/static/**")
        String files(HttpServletRequest request) {
            return answer("static", request);
        }

        @RequestMapping("/**")
        String other(HttpServletRequest request) {
            return answer("other", request);
        }
    }

    @SpringBootConfiguration
    @EnableAutoConfiguration
    static class Mvc {
        @Bean
        Pages pages() {
            return new Pages();
        }
    }

    @Test
    void aPathThatOnlyReadsAsSkippedIsLookedUp() throws IOException {
        Map<String, String> expected = new LinkedHashMap<>();
        for (String path : List.of("/signup", "/static/../signup", "/static/..;/signup", "/static/%2e%2e/signup",
                "/static/%2E./signup", "/static;x/../signup", "//signup", "/signup;x=1", "/%73ignup")) {
            expected.put(path, "signup looked-up");
        }
        for (String path : List.of("/static/./x", "//static/x", "/static//x")) {
            expected.put(path, "static looked-up");
        }
        assertAnswers(Servlets.class, expected, "/static/**");
    }

    @Test
    void theSkippedPathHoweverItIsSpelledIsSkipped() throws IOException {
        Map<String, String> expected = new LinkedHashMap<>();
        for (String path : List.of("/static/x", "/static/x/", "/%73tatic/x", "/static;v=1/x", "/static/x;jsessionid=1",
                "/static/my%20file?v=../2")) {
            expected.put(path, "static skipped");
        }
        assertAnswers(Servlets.class, expected, "/static/**");
    }

    // Spring MVC routes these by the URI as sent, so the handler for /signup serves them, while the
    // container's normalized path is the skipped one.
    @Test
    void aSpringMvcHandlerIsNotReachedUnderASkippedPath() throws IOException {
        Map<String, String> expected = new LinkedHashMap<>();
        for (String path : List.of("/signup/../static/x", "/signup/..;/static/x", "/signup/%2e%2e/static/x")) {
            expected.put(path, "signup looked-up");
        }
        // No handler under /static takes a doubled slash, so the catch-all answers it.
        expected.put("//static/x", "other looked-up");
        expected.put("/static/x", "static skipped");
        assertAnswers(Mvc.class, expected, "/static/**");
    }

    @Test
    void aPathParameterCannotEarnASuffixPatternsSkip() throws IOException {
        Map<String, String> expected = Map.of("/signup;x.css", "signup looked-up");
        assertAnswers(Servlets.class, expected, "/**/*.css");
        assertAnswers(Mvc.class, expected, "/**/*.css");
    }

    @Test
    void aPatternMayNameTheContextPathOrLeaveItOut() throws IOException {
        Map<String, String> expected = new LinkedHashMap<>();
        expected.put("/app/static/x", "static skipped");
        expected.put("/app/signup", "signup looked-up");
        expected.put("/app/static/../signup", "signup looked-up");
        for (String pattern : List.of("/static/**", "/app/static/**", "/*/static/**")) {
            assertAnswers(Servlets.class, expected, pattern, "--server.servlet.context-path=/app");
        }
    }

    // The container answers a directory's URL under the servlet path of its welcome file.
    @Test
    void aWelcomeFileCannotEarnASkip() {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/");
        request.setServletPath("/index.html");
        assertEquals("/", InternetDataAutoConfiguration.pathInside(request));
    }

    // Under Spring's own forwarded-header handling the request URI starts with whatever
    // X-Forwarded-Prefix says, which a visitor can write.
    @Test
    void aForwardedPrefixCannotEarnASkip() throws IOException {
        for (Class<?> app : List.of(Servlets.class, Mvc.class)) {
            assertAnswers(app, Map.of("/signup", "signup looked-up"), "/static/**",
                    "--server.forward-headers-strategy=framework", "X-Forwarded-Prefix: /static");
        }
    }

    @Test
    void aForwardedPrefixWithABrokenEscapeIsLookedUp() throws IOException {
        assertAnswers(Servlets.class, Map.of("/signup", "signup looked-up"), "/static/**",
                "--server.forward-headers-strategy=framework", "X-Forwarded-Prefix: /%zz");
    }

    // A server with default settings refuses these before any filter, and one configured to take
    // them hands them on.
    @Test
    void anEncodedSlashOrABackslashIsNeverSkipped() {
        for (String uri : List.of("/static/..%2fsignup", "/static/..%2F..%2Fsignup", "/static/a%252fb",
                "/static/..%5csignup", "/static/..\\signup")) {
            MockHttpServletRequest request = new MockHttpServletRequest("GET", uri);
            request.setServletPath("/static/x");
            assertNull(InternetDataAutoConfiguration.pathInside(request), uri);
        }
    }

    // Runs `app` with one skip pattern and asks it for each path. An argument starting "--" is one of
    // the application's, and any other is a header line every request carries.
    private static void assertAnswers(Class<?> app, Map<String, String> expected, String skip, String... more)
            throws IOException {
        HttpServer api = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        byte[] body = StubClients.with(StubClients.answer("free-answer"), "ip", "\"" + PUBLIC_IP + "\"")
                .getBytes(StandardCharsets.UTF_8);
        api.createContext("/", exchange -> {
            exchange.getResponseHeaders().add("content-type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        api.start();
        List<String> arguments = new ArrayList<>(List.of("--server.port=0", "--spring.main.banner-mode=off",
                "--logging.level.root=warn", "--internetdata.api-key=k", "--internetdata.client-ip-header=X-Real-IP",
                "--internetdata.base-url=http://127.0.0.1:" + api.getAddress().getPort(),
                "--internetdata.skip-paths=" + skip));
        StringBuilder headers = new StringBuilder("X-Real-IP: " + PUBLIC_IP + "\r\n");
        for (String argument : more) {
            if (argument.startsWith("--")) {
                arguments.add(argument);
            } else {
                headers.append(argument).append("\r\n");
            }
        }
        try (ConfigurableApplicationContext context = SpringApplication.run(app, arguments.toArray(String[]::new))) {
            int port = Integer.parseInt(context.getEnvironment().getRequiredProperty("local.server.port"));
            Map<String, String> answered = new LinkedHashMap<>();
            for (String path : expected.keySet()) {
                answered.put(path, get(port, path, headers.toString()));
            }
            assertEquals(expected, answered);
        } finally {
            api.stop(0);
        }
    }

    // The handler's answer, or the status line where no handler answered.
    private static String get(int port, String path, String headers) throws IOException {
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(10_000);
            socket.getOutputStream().write(("GET " + path + " HTTP/1.1\r\nHost: localhost\r\n" + headers
                    + "Connection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
            String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            Matcher answer = ANSWER.matcher(response);
            return answer.find() ? answer.group() : response.lines().findFirst().orElse("nothing");
        }
    }
}
