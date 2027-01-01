package io.internetdata.spring;

import io.internetdata.middleware.Core;
import io.internetdata.middleware.Options;
import io.internetdata.middleware.RequestView;
import io.internetdata.middleware.Selectors;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.beans.BeanUtils;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesBindHandlerAdvisor;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.AbstractBindHandler;
import org.springframework.boot.context.properties.bind.BindContext;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.source.ConfigurationProperty;
import org.springframework.boot.context.properties.source.ConfigurationPropertyName;
import org.springframework.boot.context.properties.source.ConfigurationPropertySource;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.context.properties.source.IterableConfigurationPropertySource;
import org.springframework.boot.context.properties.source.UnboundElementsSourceFilter;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.Ordered;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.util.AntPathMatcher;
import org.springframework.util.StringUtils;

import java.beans.PropertyDescriptor;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

/**
 * Wires the filter from {@code application.yml}.
 *
 * <p>Every bean is {@code @ConditionalOnMissingBean}, so defining your own selector, core or
 * filter replaces ours rather than colliding with it - which is how anything the YAML cannot
 * express (a callable selector, a custom refusal) is done.
 */
@AutoConfiguration
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Conditional(InternetDataAutoConfiguration.OnEnabled.class)
@EnableConfigurationProperties(InternetDataProperties.class)
public class InternetDataAutoConfiguration {
    private static final System.Logger LOG = System.getLogger("io.internetdata");
    private static final String PREFIX = "internetdata";

    private static final Selectors<HttpServletRequest> SELECTORS =
            new Selectors<>(InternetDataAutoConfiguration::requestView);

    /**
     * What a selector reads of a request. A header sent on several lines is one comma-separated
     * list in order (RFC 9110 section 5.3), where {@code getHeader} returns the first line alone:
     * a visitor's own {@code X-Forwarded-For} line would stand in front of the one a proxy added.
     */
    static RequestView requestView(HttpServletRequest request) {
        return new RequestView(name -> joinedHeader(request, name), request::getRemoteAddr);
    }

    private static String joinedHeader(HttpServletRequest request, String name) {
        Enumeration<String> lines = request.getHeaders(name);
        if (lines == null) {
            return request.getHeader(name);
        }
        List<String> values = Collections.list(lines);
        return values.isEmpty() ? null : String.join(", ", values);
    }

    // On unless internetdata.enabled says otherwise than true. An empty value, as YAML reads
    // `enabled:`, is unset.
    static final class OnEnabled implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            Environment environment = context.getEnvironment();
            String enabled = environment.getProperty(PREFIX + ".enabled");
            return enabled == null || enabled.equalsIgnoreCase("true") || setsNothing(
                    ConfigurationPropertySources.get(environment),
                    ConfigurationPropertyName.of(PREFIX + ".enabled"), environment);
        }
    }

    // An empty property, as YAML reads `retries:` with nothing after it, is unset. Bound as written,
    // an empty one stopped the context starting or left a base URL that no lookup could use. Lists
    // are left to the binder, which reads an empty one.
    @Bean
    static ConfigurationPropertiesBindHandlerAdvisor internetdataEmptyProperties(Environment environment) {
        return next -> new AbstractBindHandler(next) {
            @Override
            public <T> Bindable<T> onStart(
                    ConfigurationPropertyName name, Bindable<T> target, BindContext context) {
                boolean unset = name.getNumberOfElements() == 2
                        && ConfigurationPropertyName.of(PREFIX).isAncestorOf(name)
                        && !Collection.class.isAssignableFrom(target.getType().resolve(Object.class))
                        && setsNothing(context.getSources(), name, environment);
                return unset ? null : super.onStart(name, target, context);
            }
        };
    }

    // Whether every source that names a property leaves it empty. An empty one over a set value is
    // left to Spring, so it never quietly trades that value for the default.
    private static boolean setsNothing(Iterable<ConfigurationPropertySource> sources,
            ConfigurationPropertyName name, Environment environment) {
        boolean named = false;
        for (ConfigurationPropertySource source : sources) {
            ConfigurationProperty property = source.getConfigurationProperty(name);
            if (property != null) {
                if (!isBlank(property, environment)) {
                    return false;
                }
                named = true;
            }
        }
        return named;
    }

    // Read with its placeholders resolved, as `${NAME:}` is empty where NAME is unset.
    private static boolean isBlank(ConfigurationProperty property, Environment environment) {
        return property != null && property.getValue() instanceof String value
                && environment.resolvePlaceholders(value).isBlank();
    }

    // Spring's binder passes over a property it has no setter for, so a misspelled one did nothing
    // without a word. A warning rather than a failed start, which a stray property should not cost.
    @Bean
    SmartInitializingSingleton internetdataUnreadProperties(Environment environment) {
        return () -> unreadProperties(environment).forEach(message -> LOG.log(System.Logger.Level.WARNING, message));
    }

    // A block condition nothing reads is worth a failed start, since the app would block nobody. Not
    // where the application defines its own Core, which reads no property. Declared before the
    // starter's Core, so the condition here sees the application's alone.
    @Bean
    @ConditionalOnMissingBean(Core.class)
    SmartInitializingSingleton internetdataUnlistedConditions(Environment environment) {
        return () -> refuseUnlistedConditions(environment);
    }

    // block-condition is a list, so the binder reads block-condition[0] and on and passes over every
    // other name under it: a condition written without its dash bound to nothing. Every source is
    // read, an environment variable among them, as the binder reads them all.
    static void refuseUnlistedConditions(Environment environment) {
        ConfigurationPropertyName prefix = ConfigurationPropertyName.of(PREFIX);
        for (ConfigurationPropertySource source : ConfigurationPropertySources.get(environment)) {
            if (!(source instanceof IterableConfigurationPropertySource listed)) {
                continue;
            }
            listed.stream().filter(prefix::isAncestorOf).filter(name -> isUnlistedCondition(name)).findFirst()
                    .ifPresent(name -> {
                        StringBuilder written = new StringBuilder(PREFIX);
                        for (int i = 1; i < name.getNumberOfElements(); i++) {
                            written.append('.').append(name.getElement(i, ConfigurationPropertyName.Form.ORIGINAL));
                        }
                        throw new IllegalStateException("internetdata: " + written + " has no list index, so "
                                + "nothing reads it and a condition written there blocks nobody. block-condition "
                                + "is a list: start each condition with a dash in YAML, or write "
                                + "block-condition[0] in a properties file.");
                    });
        }
    }

    private static boolean isUnlistedCondition(ConfigurationPropertyName name) {
        if (name.getNumberOfElements() < 3 || !name.getElement(1, ConfigurationPropertyName.Form.DASHED)
                .replace("-", "").equals("blockcondition")) {
            return false;
        }
        return !name.chop(3).isLastElementIndexed()
                || !name.getElement(2, ConfigurationPropertyName.Form.ORIGINAL).matches("[0-9]+");
    }

    // One message for each name under internetdata that the application's configuration sets and the
    // starter does not read. Environment variables and system properties are left out, as Spring's
    // own strict binding leaves them out: a process carries ones that were never meant for this.
    static Collection<String> unreadProperties(Environment environment) {
        // Each property by its name with no dashes, which is how the binder matches one.
        Map<String, String> read = new TreeMap<>();
        for (PropertyDescriptor property : BeanUtils.getPropertyDescriptors(InternetDataProperties.class)) {
            if (property.getWriteMethod() != null) {
                String dashed = property.getName().replaceAll("([A-Z])", "-$1").toLowerCase(Locale.ROOT);
                read.put(dashed.replace("-", ""), dashed);
            }
        }
        ConfigurationPropertyName prefix = ConfigurationPropertyName.of(PREFIX);
        UnboundElementsSourceFilter fromTheApplication = new UnboundElementsSourceFilter();
        Map<String, String> unread = new LinkedHashMap<>();
        for (ConfigurationPropertySource source : ConfigurationPropertySources.get(environment)) {
            if (!(source instanceof IterableConfigurationPropertySource listed) || !fromTheApplication.apply(source)) {
                continue;
            }
            listed.stream().filter(prefix::isAncestorOf).forEach(name -> {
                String key = name.getElement(1, ConfigurationPropertyName.Form.DASHED).replace("-", "");
                boolean empty = name.getNumberOfElements() == 2
                        && isBlank(source.getConfigurationProperty(name), environment);
                if (!read.containsKey(key) && !empty) {
                    String written = PREFIX + "." + name.getElement(1, ConfigurationPropertyName.Form.ORIGINAL);
                    String nearest = nearest(key, read);
                    unread.put(written, "internetdata: the starter reads no property " + written + ", so it changes "
                            + "nothing. " + (nearest != null
                                    ? "Did you mean " + PREFIX + "." + nearest + "?"
                                    : "Under " + PREFIX + " it reads " + String.join(", ", read.values()) + "."));
                }
            });
        }
        return unread.values();
    }

    // The property a misspelled name is at most two edits from, or null.
    private static String nearest(String key, Map<String, String> read) {
        String nearest = null;
        int closest = 3;
        for (Map.Entry<String, String> property : read.entrySet()) {
            int edits = edits(key, property.getKey());
            if (edits < closest) {
                closest = edits;
                nearest = property.getValue();
            }
        }
        return nearest;
    }

    // Levenshtein's distance: the letters added, dropped or changed to turn one name into the other.
    private static int edits(String from, String to) {
        int[] row = new int[to.length() + 1];
        for (int j = 0; j <= to.length(); j++) {
            row[j] = j;
        }
        for (int i = 1; i <= from.length(); i++) {
            int diagonal = row[0];
            row[0] = i;
            for (int j = 1; j <= to.length(); j++) {
                int above = row[j];
                int changed = diagonal + (from.charAt(i - 1) == to.charAt(j - 1) ? 0 : 1);
                row[j] = Math.min(changed, Math.min(above, row[j - 1]) + 1);
                diagonal = above;
            }
        }
        return row[to.length()];
    }

    /**
     * {@code getRemoteAddr}, the socket peer, unless a header is named.
     *
     * <p>The servlet API has no trusted-proxy setting of its own. Spring Boot's
     * {@code server.forward-headers-strategy=native} is the answer for a chain you trust: on
     * Tomcat it believes {@code X-Forwarded-For} only from an internal proxy, and it rewrites
     * {@code getRemoteAddr} before this ever runs - so setting it makes this default correct
     * rather than being something to work around. {@code framework} takes the header's
     * left-most entry, which the visitor writes.
     */
    @Bean
    @ConditionalOnMissingBean(name = "internetdataIpSelector")
    public Function<HttpServletRequest, String> internetdataIpSelector(
            InternetDataProperties properties) {
        String header = properties.getClientIpHeader();
        if (header == null) {
            return SELECTORS.defaultSelector();
        }
        Function<HttpServletRequest, String> select = SELECTORS.header(header);
        AtomicBoolean warned = new AtomicBoolean();
        return request -> {
            String address = select.apply(request);
            // A proxy chain needs an explicit trust policy. Never guess which entry to look up.
            if (address != null && address.indexOf(',') >= 0 && warned.compareAndSet(false, true)) {
                LOG.log(System.Logger.Level.WARNING, "internetdata: client-ip-header received a list. "
                        + "It needs one address. Set it to a header your proxy overwrites, or use "
                        + "the web server's trusted proxy settings.");
            }
            return address;
        };
    }

    @Bean
    @ConditionalOnMissingBean
    public Core<HttpServletRequest> internetdataCore(
            InternetDataProperties properties,
            Function<HttpServletRequest, String> internetdataIpSelector) {
        Options<HttpServletRequest> options = new Options<HttpServletRequest>()
                .apiKey(apiKey(properties.getApiKey()))
                .baseUrl(properties.getBaseUrl())
                .timeout(properties.getTimeout())
                .retries(properties.getRetries())
                .failClosed(properties.isFailClosed())
                .allowBots(properties.isAllowBots())
                .onMissingField(properties.getOnMissingField())
                .ipSelector(internetdataIpSelector);
        if (properties.getBlockCondition() != null) {
            options.blockCondition(Conditions.typed(properties.getBlockCondition()));
        }
        List<String> skip = properties.getSkipPaths();
        if (!skip.isEmpty()) {
            AntPathMatcher matcher = new AntPathMatcher();
            options.skip(request -> {
                String path = pathInside(request);
                if (path == null) {
                    return false;
                }
                // 3.0.0 matched the URI with the context path in it, so a pattern may still name it. The
                // application's own, never the request's, which X-Forwarded-Prefix can set to a skipped path.
                String whole = request.getServletContext().getContextPath() + path;
                return skip.stream()
                        .anyMatch(pattern -> matcher.match(pattern, path) || matcher.match(pattern, whole));
            });
        }
        return new Core<>(options, SELECTORS.defaultSelector(), request -> joinedHeader(request, "User-Agent"));
    }

    /**
     * The path a skip pattern is matched against: the one the request asks for inside the application,
     * decoded, without path parameters or the context path.
     *
     * <p>Null, which no pattern matches, where the URI as sent holds a {@code .}, {@code ..} or empty
     * segment, an encoded slash, a backslash or a broken percent-escape. Spring MVC routes by the URI
     * as sent and the container by what it resolves to, so {@code /signup/../static/x} is served by a
     * {@code /signup/**} handler under a path that reads as static. The container's own servlet path is
     * no answer either: it names a directory's welcome file, which the visitor did not ask for.
     */
    static String pathInside(HttpServletRequest request) {
        String uri = request.getRequestURI();
        String context = request.getContextPath();
        if (!uri.startsWith(context)) {
            return null;
        }
        String[] segments = uri.substring(context.length()).split("/", -1);
        StringBuilder path = new StringBuilder();
        for (int i = 0; i < segments.length; i++) {
            String name = decoded(segments[i]);
            // Empty before the leading slash and after a trailing one, and a doubled slash elsewhere.
            boolean atAnEnd = i == 0 || i == segments.length - 1;
            if (name == null || name.isEmpty() && !atAnEnd || isAmbiguous(name)) {
                return null;
            }
            path.append(i == 0 ? "" : "/").append(name);
        }
        return path.toString();
    }

    // A segment as the server reads it, without its path parameters, or null for a broken escape.
    private static String decoded(String segment) {
        int parameters = segment.indexOf(';');
        try {
            return StringUtils.uriDecode(
                    parameters < 0 ? segment : segment.substring(0, parameters), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    // Whether a decoded segment lets the path be read as another one.
    private static boolean isAmbiguous(String name) {
        return name.equals(".") || name.equals("..") || name.contains("/") || name.contains("\\")
                || name.toLowerCase(Locale.ROOT).contains("%2f");
    }

    /**
     * The configured key, or none.
     *
     * <p>Spring's binder leaves a placeholder it cannot resolve as written, so
     * {@code ${INTERNETDATA_API_KEY}} with the variable unset arrives as that text, which the API
     * refuses on every lookup while the filter fails open and flags nobody. No key contains
     * {@code ${}, so one that does is an unset variable: it goes out as no key, and startup says
     * which variable. Refusing to start instead would make a missing key the app's outage.
     */
    static String apiKey(String configured) {
        if (configured == null || configured.isBlank()) {
            return null;
        }
        if (configured.contains("${")) {
            LOG.log(System.Logger.Level.WARNING, "internetdata: api-key is " + configured
                    + ", a placeholder nothing resolved, so no key is sent. Set the variable it names");
            return null;
        }
        return configured;
    }

    @Bean
    @ConditionalOnMissingBean
    public InternetDataFilter internetdataFilter(Core<HttpServletRequest> internetdataCore) {
        return new InternetDataFilter(internetdataCore, InternetDataFilter::refuse);
    }

    /**
     * Registered high, so a blocked request is refused before the dispatcher does any work. That is
     * also ahead of Spring Security's filter chain: a blocked visitor gets this filter's 403 before
     * Security sees the request, and a request Security goes on to refuse has been looked up.
     */
    @Bean
    @ConditionalOnMissingBean(name = "internetdataFilterRegistration")
    public FilterRegistrationBean<InternetDataFilter> internetdataFilterRegistration(
            InternetDataFilter internetdataFilter) {
        FilterRegistrationBean<InternetDataFilter> registration =
                new FilterRegistrationBean<>(internetdataFilter);
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 100);
        return registration;
    }
}
