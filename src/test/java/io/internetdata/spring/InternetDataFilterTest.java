package io.internetdata.spring;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.internetdata.middleware.Bound;
import io.internetdata.middleware.Condition;
import io.internetdata.middleware.Core;
import io.internetdata.middleware.Lookup;
import io.internetdata.middleware.Options;
import io.internetdata.middleware.Selectors;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The filter, driven through a real servlet filter chain, plus the shared corpus.
 *
 * <p>A MockHttpServletRequest reports 127.0.0.1, which is a bogon and is answered locally without
 * a request. Anything that needs a served answer therefore has to arrive wearing a public address,
 * through a selector.
 */
class InternetDataFilterTest {
    // Served answers from the corpus's lookup cases, about its own public address.
    private static final String FREE = StubClients.answer("free-answer");
    private static final String PAID = StubClients.answer("paid-full-shape");
    private static final String PUBLIC_IP = "146.70.116.130";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Set<String> BOUND_KEYS = Set.of("gte", "gt", "lte", "lt");
    private static JsonNode middleware;

    @BeforeAll
    static void loadCorpus() throws IOException {
        middleware = MAPPER.readTree(
                Files.readString(Path.of("testdata", "testdata.json"))).get("middleware");
    }

    private static final Selectors<HttpServletRequest> SELECTORS =
            new Selectors<>(InternetDataAutoConfiguration::requestView);

    private static Core<HttpServletRequest> coreServing(String body, String ip) {
        Options<HttpServletRequest> options = new Options<HttpServletRequest>()
                .client(StubClients.serving(body, ip))
                .ipSelector(request -> ip);
        return new Core<>(options, SELECTORS.defaultSelector());
    }

    private static MockHttpServletResponse run(InternetDataFilter filter, MockHttpServletRequest request)
            throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        filter.doFilter(request, response, chain);
        return response;
    }

    private static MockHttpServletRequest request() {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/");
        request.setRemoteAddr("127.0.0.1");
        return request;
    }

    @Test
    void enrichesTheRequestAndLeavesTheDecisionToTheApp() throws Exception {
        Core<HttpServletRequest> core = coreServing(FREE, PUBLIC_IP);
        InternetDataFilter filter = new InternetDataFilter(core, InternetDataFilter::refuse);
        MockHttpServletRequest request = request();

        assertEquals(200, run(filter, request).getStatus());
        Lookup lookup = InternetDataFilter.lookup(request).orElseThrow();
        assertEquals("AT", lookup.result().orElseThrow().location().getCountry());
        assertTrue(lookup.result().orElseThrow().isVpn().isEmpty(),
                "The free answer leaves is_vpn out, and absent is not false");
        assertEquals(PUBLIC_IP, lookup.ip().orElseThrow());
    }

    @Test
    void blocksOnACountryConditionAndTheChainNeverRuns() throws Exception {
        Options<HttpServletRequest> options = new Options<HttpServletRequest>()
                .client(StubClients.serving(FREE, PUBLIC_IP))
                .ipSelector(request -> PUBLIC_IP)
                .blockCondition(Map.of("location", Map.of("country", List.of("DE", "AT"))));
        InternetDataFilter filter = new InternetDataFilter(
                new Core<>(options, SELECTORS.defaultSelector()), InternetDataFilter::refuse);

        AtomicBoolean reached = new AtomicBoolean();
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain() {
            @Override
            public void doFilter(jakarta.servlet.ServletRequest req, jakarta.servlet.ServletResponse res) {
                reached.set(true);
            }
        };
        filter.doFilter(request(), response, chain);

        assertEquals(403, response.getStatus());
        assertEquals("{\"error\":\"access denied\"}", response.getContentAsString());
        assertFalse(reached.get(), "the chain answered a blocked request");
    }

    @Test
    void anotherCountryPasses() throws Exception {
        assertEquals(200, statusFor(FREE, Map.of("location", Map.of("country", "DE"))));
    }

    @Test
    void blocksOnANetworkTypeAndOnAnonymityAndPassesACleanAnswer() throws Exception {
        assertEquals(403, statusFor(PAID, Map.of("asn", Map.of("type", "hosting"))));

        List<Map<String, Object>> anonymity = List.of(Map.of("is_tor", true), Map.of("is_vpn", true));
        assertEquals(403, statusFor(PAID, anonymity));
        assertEquals(200, statusFor(StubClients.with(PAID, "is_vpn", "false", "vpn", "{}"), anonymity));
    }

    @Test
    void aPrivateClientAddressIsAnsweredLocallyAndNeverBlocks() throws Exception {
        Options<HttpServletRequest> options = new Options<HttpServletRequest>()
                .client(StubClients.serving(FREE, PUBLIC_IP))
                .blockCondition(Map.of("is_vpn", true))
                .onWarn(message -> { });
        InternetDataFilter filter = new InternetDataFilter(
                new Core<>(options, SELECTORS.defaultSelector()), InternetDataFilter::refuse);
        MockHttpServletRequest request = request();

        assertEquals(200, run(filter, request).getStatus(),
                "local development must not lock you out of your own app");
        assertTrue(InternetDataFilter.lookup(request).orElseThrow().result().orElseThrow().isBogon());
    }

    private static InternetDataFilter behindProxy(List<String> warnings, List<String> paths) {
        Options<HttpServletRequest> options = new Options<HttpServletRequest>()
                .client(StubClients.recording(FREE, "8.8.8.8", paths))
                .ipSelector(SELECTORS.header("X-Real-IP"))
                .blockCondition(Map.of("is_hosting", true))
                .onWarn(warnings::add);
        return new InternetDataFilter(new Core<>(options, SELECTORS.defaultSelector()), InternetDataFilter::refuse);
    }

    @Test
    void privateAddressesInTheHeaderWarnOnceWithoutHidingAMissingField() throws Exception {
        JsonNode c = middleware.get("bogonWarning");
        List<String> paths = new CopyOnWriteArrayList<>();
        List<String> warnings = new ArrayList<>();
        InternetDataFilter filter = behindProxy(warnings, paths);
        for (JsonNode ip : c.get("ips")) {
            MockHttpServletRequest request = request();
            request.addHeader("X-Real-IP", ip.asText());
            assertEquals(200, run(filter, request).getStatus());
            assertTrue(InternetDataFilter.lookup(request).orElseThrow().result().orElseThrow().isBogon());
        }
        int expected = c.get("warnings").asInt();
        assertEquals(expected, warnings.size(), warnings.toString());
        assertEquals(List.of(), paths);

        MockHttpServletRequest request = request();
        request.addHeader("X-Real-IP", "8.8.8.8");
        assertEquals(200, run(filter, request).getStatus());
        assertEquals(List.of("/8.8.8.8"), paths);
        assertEquals(expected + 1, warnings.size(), warnings.toString());
        assertTrue(warnings.get(expected).contains("is_hosting"), warnings.toString());
    }

    @Test
    void theWarningLeavesOutTheZoneFromTheHeader() throws Exception {
        JsonNode zoned = middleware.get("bogonWarning").get("zoned");
        List<String> paths = new CopyOnWriteArrayList<>();
        List<String> warnings = new ArrayList<>();
        MockHttpServletRequest request = request();
        request.addHeader("X-Real-IP", zoned.get("ip").asText());
        assertEquals(200, run(behindProxy(warnings, paths), request).getStatus());
        assertEquals(List.of(), paths);
        assertEquals(1, warnings.size());
        String warning = warnings.get(0);
        assertTrue(warning.contains(zoned.get("names").asText() + ", which is not a public address"), warning);
        assertFalse(warning.contains("forged"));
        assertTrue(warning.chars().noneMatch(Character::isISOControl));
    }

    private static Lookup zonedPeer(String peer, List<String> paths) throws Exception {
        Options<HttpServletRequest> options = new Options<HttpServletRequest>()
                .client(StubClients.recording(FREE, "2606:4700:4700::1111", paths))
                .failClosed(true)
                .blockCondition(Map.of("is_vpn", true));
        InternetDataFilter filter = new InternetDataFilter(
                new Core<>(options, SELECTORS.defaultSelector()), InternetDataFilter::refuse);
        MockHttpServletRequest request = request();
        request.setRemoteAddr(peer);
        assertEquals(200, run(filter, request).getStatus());
        return InternetDataFilter.lookup(request).orElseThrow();
    }

    @Test
    void aLinkLocalPeerKeepsItsZoneAndPassesWithoutALookup() throws Exception {
        List<String> paths = new CopyOnWriteArrayList<>();
        Lookup lookup = zonedPeer("fe80::1%eth0", paths);
        assertEquals("fe80::1%eth0", lookup.ip().orElseThrow());
        assertTrue(lookup.result().orElseThrow().isBogon());
        assertEquals(List.of(), paths);
    }

    @Test
    void aPublicPeerIsLookedUpWithoutItsZone() throws Exception {
        List<String> paths = new CopyOnWriteArrayList<>();
        Lookup lookup = zonedPeer("2606:4700:4700::1111%eth0", paths);
        assertEquals("2606:4700:4700::1111", lookup.ip().orElseThrow());
        assertEquals(List.of("/2606:4700:4700::1111"), paths);
    }

    // The servlet API has no trusted-proxy setting, so the default really is the socket peer and
    // a forwarded header is a forgery until something upstream rewrote getRemoteAddr.
    @Test
    void aForgedXForwardedForIsIgnoredByDefault() throws Exception {
        Options<HttpServletRequest> options = new Options<HttpServletRequest>()
                .client(StubClients.serving(FREE, PUBLIC_IP))
                .onWarn(message -> { });
        InternetDataFilter filter = new InternetDataFilter(
                new Core<>(options, SELECTORS.defaultSelector()), InternetDataFilter::refuse);

        MockHttpServletRequest request = request();
        request.addHeader("X-Forwarded-For", PUBLIC_IP);
        run(filter, request);
        assertEquals("127.0.0.1", InternetDataFilter.lookup(request).orElseThrow().ip().orElseThrow());

        Options<HttpServletRequest> viaHeader = new Options<HttpServletRequest>()
                .client(StubClients.serving(FREE, PUBLIC_IP))
                .ipSelector(SELECTORS.forwardedFor(0));
        InternetDataFilter explicit = new InternetDataFilter(
                new Core<>(viaHeader, SELECTORS.defaultSelector()), InternetDataFilter::refuse);
        MockHttpServletRequest forged = request();
        forged.addHeader("X-Forwarded-For", PUBLIC_IP);
        run(explicit, forged);
        assertEquals(PUBLIC_IP, InternetDataFilter.lookup(forged).orElseThrow().ip().orElseThrow());
    }

    // A proxy that adds a line of its own rather than appending to the visitor's leaves two
    // X-Forwarded-For lines, which are one list (RFC 9110 section 5.3): getHeader returns the first,
    // the visitor's, so a forged line chose the address looked up. A MockHttpServletRequest carries
    // two lines as a container does, and getHeader returns the first of them here too. 203.0.113.9 is
    // a documentation address, a bogon, so the proxy's own entry is a public one beside it.
    @Test
    void aRepeatedXForwardedForIsOneListAndDepthOnePicksTheProxysEntry() throws Exception {
        List<String> asked = new java.util.concurrent.CopyOnWriteArrayList<>();
        Options<HttpServletRequest> options = new Options<HttpServletRequest>()
                .client(StubClients.recording(FREE, "8.8.8.8", asked))
                .ipSelector(new Selectors<>(InternetDataAutoConfiguration::requestView).forwardedFor(1));
        InternetDataFilter filter = new InternetDataFilter(
                new Core<>(options, SELECTORS.defaultSelector()), InternetDataFilter::refuse);

        MockHttpServletRequest request = request();
        request.addHeader("X-Forwarded-For", "6.6.6.6");
        request.addHeader("X-Forwarded-For", "203.0.113.9, 8.8.8.8");
        assertEquals("6.6.6.6", request.getHeader("X-Forwarded-For"), "the mock carries two lines");
        assertEquals(2, java.util.Collections.list(request.getHeaders("X-Forwarded-For")).size());
        run(filter, request);

        assertEquals(List.of("/8.8.8.8"), asked, "the proxy's entry is the address looked up");
        assertEquals("8.8.8.8", InternetDataFilter.lookup(request).orElseThrow().ip().orElseThrow());
    }

    @Test
    void skipLeavesTheRequestUntouched() throws Exception {
        Options<HttpServletRequest> options = new Options<HttpServletRequest>()
                .client(StubClients.serving(FREE, PUBLIC_IP))
                .ipSelector(request -> PUBLIC_IP)
                .blockCondition(Map.of("is_vpn", true))
                .skip(request -> true);
        InternetDataFilter filter = new InternetDataFilter(
                new Core<>(options, SELECTORS.defaultSelector()), InternetDataFilter::refuse);
        MockHttpServletRequest request = request();

        assertEquals(200, run(filter, request).getStatus());
        assertTrue(InternetDataFilter.lookup(request).isEmpty());
    }

    @Test
    void aFailingLookupLetsTheVisitorThrough() throws Exception {
        Options<HttpServletRequest> options = new Options<HttpServletRequest>()
                .client(StubClients.failing())
                .ipSelector(request -> PUBLIC_IP)
                .blockCondition(Map.of("is_vpn", true));
        InternetDataFilter filter = new InternetDataFilter(
                new Core<>(options, SELECTORS.defaultSelector()), InternetDataFilter::refuse);
        MockHttpServletRequest request = request();

        assertEquals(200, run(filter, request).getStatus());
        assertTrue(InternetDataFilter.lookup(request).orElseThrow().error().isPresent());
    }

    // The corpus's capped answer: a lookup that raises quota_exceeded is a failed one, so the visitor
    // goes through with nothing attached, or is refused under failClosed.
    @Test
    void aCappedLookupLetsTheVisitorThroughWithNothingAttached() throws Exception {
        String capped = middleware.get("capped").get("body").toString();
        Options<HttpServletRequest> options = new Options<HttpServletRequest>()
                .client(StubClients.serving(capped, PUBLIC_IP))
                .ipSelector(request -> PUBLIC_IP)
                .blockCondition(Map.of("is_vpn", true));
        InternetDataFilter filter = new InternetDataFilter(
                new Core<>(options, SELECTORS.defaultSelector()), InternetDataFilter::refuse);
        MockHttpServletRequest request = request();

        assertEquals(200, run(filter, request).getStatus());
        Lookup lookup = InternetDataFilter.lookup(request).orElseThrow();
        assertTrue(lookup.result().isEmpty(), "the capped answer's basics are not attached");
        assertEquals(io.internetdata.ErrorKind.QUOTA_EXCEEDED, lookup.error().orElseThrow().kind());
    }

    @Test
    void aCappedLookupIsRefusedUnderFailClosed() throws Exception {
        String capped = middleware.get("capped").get("body").toString();
        Options<HttpServletRequest> options = new Options<HttpServletRequest>()
                .client(StubClients.serving(capped, PUBLIC_IP))
                .ipSelector(request -> PUBLIC_IP)
                .blockCondition(Map.of("is_vpn", true))
                .failClosed(true);
        InternetDataFilter filter = new InternetDataFilter(
                new Core<>(options, SELECTORS.defaultSelector()), InternetDataFilter::refuse);
        MockHttpServletRequest request = request();

        assertEquals(403, run(filter, request).getStatus());
        assertTrue(InternetDataFilter.lookup(request).orElseThrow().result().isEmpty());
    }

    private static int statusFor(String body, Map<String, Object> condition) throws Exception {
        return statusFor(body, List.of(condition));
    }

    private static int statusFor(String body, List<Map<String, Object>> condition) throws Exception {
        Options<HttpServletRequest> options = new Options<HttpServletRequest>()
                .client(StubClients.serving(body, PUBLIC_IP))
                .ipSelector(request -> PUBLIC_IP)
                .blockCondition(condition);
        InternetDataFilter filter = new InternetDataFilter(
                new Core<>(options, SELECTORS.defaultSelector()), InternetDataFilter::refuse);
        return run(filter, request()).getStatus();
    }

    @Test
    void corpusConditionsThroughTheFilter() throws Exception {
        for (JsonNode c : middleware.get("conditions")) {
            String why = c.get("name").asText() + ": " + c.get("why").asText();
            String ip = c.has("bogon") ? c.get("bogon").asText() : c.get("body").get("ip").asText();
            String body = c.has("bogon") ? "{}" : MAPPER.writeValueAsString(c.get("body"));

            List<String> warnings = new ArrayList<>();
            Options<HttpServletRequest> options = new Options<HttpServletRequest>()
                    .client(StubClients.serving(body, ip))
                    .ipSelector(request -> ip)
                    .blockCondition(toConditions(c.get("condition")))
                    .onWarn(warnings::add);
            InternetDataFilter filter = new InternetDataFilter(
                    new Core<>(options, SELECTORS.defaultSelector()), InternetDataFilter::refuse);

            MockHttpServletRequest request = request();
            int status = run(filter, request).getStatus();
            assertEquals(c.get("expect").get("blocked").asBoolean() ? 403 : 200, status, why);
            // A case expecting no block is also what a filter that did nothing leaves: so the answer
            // it attached has to be there, for the address that was looked up.
            Lookup attached = InternetDataFilter.lookup(request).orElseThrow(
                    () -> new AssertionError(why + ": the filter attached no answer"));
            assertEquals(ip, attached.ip().orElseThrow(), why);

            long reported = warnings.stream().filter(w -> w.contains("does not include")).count();
            assertEquals(c.get("expect").get("missing").isEmpty() ? 0 : 1, reported, why);
        }
    }

    @Test
    void corpusRefusesAConditionThatConstrainsNothing() {
        for (JsonNode c : middleware.get("invalidConditions")) {
            String why = c.get("name").asText() + ": " + c.get("why").asText();
            assertThrows(IllegalArgumentException.class,
                    () -> Condition.validate(toConditions(c.get("condition"))), why);
        }
    }

    private static List<Map<String, Object>> toConditions(JsonNode raw) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (raw.isArray()) {
            raw.forEach(entry -> out.add(toCondition(entry)));
        } else {
            out.add(toCondition(raw));
        }
        return out;
    }

    private static Map<String, Object> toCondition(JsonNode raw) {
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        raw.fields().forEachRemaining(e -> out.put(e.getKey(), toValue(e.getValue())));
        return out;
    }

    private static Object toValue(JsonNode raw) {
        if (raw.isArray()) {
            List<Object> any = new ArrayList<>();
            raw.forEach(entry -> any.add(toValue(entry)));
            return any;
        }
        if (raw.isObject()) {
            if (isBound(raw)) {
                Bound bound = null;
                var names = raw.fieldNames();
                while (names.hasNext()) {
                    String key = names.next();
                    double value = raw.get(key).asDouble();
                    bound = switch (key) {
                        case "gte" -> bound == null ? Bound.gte(value) : bound.andGte(value);
                        case "gt" -> bound == null ? Bound.gt(value) : bound.andGt(value);
                        case "lte" -> bound == null ? Bound.lte(value) : bound.andLte(value);
                        default -> bound == null ? Bound.lt(value) : bound.andLt(value);
                    };
                }
                return bound;
            }
            return toCondition(raw);
        }
        if (raw.isBoolean()) {
            return raw.asBoolean();
        }
        if (raw.isNumber()) {
            return raw.numberValue();
        }
        if (raw.isNull()) {
            return null;
        }
        return raw.asText();
    }

    private static boolean isBound(JsonNode raw) {
        if (raw.isEmpty()) {
            return false;
        }
        var names = raw.fieldNames();
        while (names.hasNext()) {
            if (!BOUND_KEYS.contains(names.next())) {
                return false;
            }
        }
        return true;
    }
}
