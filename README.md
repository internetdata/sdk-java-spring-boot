# [<img src="https://s3.internetdata.io/internetdata-public/brand/mark.svg" alt="InternetData" height="28"/>](https://internetdata.io/?utm_source=readme&utm_medium=referral&utm_campaign=sdk-java-spring-boot) InternetData Spring Boot Starter

[![Maven Central](https://img.shields.io/maven-central/v/io.internetdata/internetdata-spring-boot-starter.svg)](https://central.sonatype.com/artifact/io.internetdata/internetdata-spring-boot-starter)
[![license](https://img.shields.io/github/license/internetdata/sdk-java-spring-boot.svg)](LICENSE)

The official Spring Boot starter for the [InternetData](https://internetdata.io/?utm_source=readme&utm_medium=referral&utm_campaign=sdk-java-spring-boot) API.

It looks up the visitor behind each request, where they are, which network they come from and whether it's a VPN, a proxy, Tor or a hosting server, and hands the answer to your controllers. Blocking is opt-in.

## Getting Started

```xml
<dependency>
    <groupId>io.internetdata</groupId>
    <artifactId>internetdata-spring-boot-starter</artifactId>
    <version>3.2.0</version>
</dependency>
```

Requires Java 17 or newer and Spring Boot 3 or 4.

**Start with a free API key**, no card needed: create one in the [console](https://app.internetdata.io/?utm_source=readme&utm_medium=referral&utm_campaign=sdk-java-spring-boot) and pass it in. A free key answers the basics on its organization's quota: the Tor, relay and anycast flags, the hostname, `location` to the country and `asn` without its `type`. Past the quota, each lookup fails (below) until the quota resets. A paid plan answers more, the company and its abuse contact, the VPN and proxy flags, the city, WHOIS, the services and more, at the volume you need ([pricing](https://internetdata.io/pricing?utm_source=readme&utm_medium=referral&utm_campaign=sdk-java-spring-boot)).

```yaml
# application.yml
internetdata:
  api-key: ${INTERNETDATA_API_KEY}
```

If `INTERNETDATA_API_KEY` is unset, Spring leaves `${INTERNETDATA_API_KEY}` as written. The starter leaves the key out and warns at startup, naming the variable. A blank or missing key also gets a warning.

The starter warns at startup if it doesn't recognize a property under `internetdata`. An empty setting such as `timeout:` uses its default. To let everyone through, omit `block-condition`. The app won't start if you leave `block-condition:` blank or write `block-condition: []`.

The filter auto-configures itself. Read the answer anywhere downstream:

```java
@GetMapping("/")
String index(HttpServletRequest request) {
    return InternetDataFilter.lookup(request)
            .flatMap(Lookup::result)
            .map(r -> "Hello, visitor from " + r.location().getCountryName())
            .orElse("Hello");
}
```

By default nothing is blocked. Every request gets an answer and your own code decides what it means: a currency to show, a sign-up to review, a page to keep from some countries.

## Blocking

Set a `block-condition` and a matching request is answered with `403` and never reaches your controllers.

The filter runs before Spring Security's filter chain: a blocked visitor gets its `403` before Security sees the request, and a request that Security goes on to refuse has been looked up.

```yaml
internetdata:
  api-key: ${INTERNETDATA_API_KEY}
  block-condition:
    - location: { country: [CU, IR, KP] }
```

A condition is written in the shape of a served answer, keyed by the same names the API uses, and only the members you name are considered, so it can refuse on anything in the answer. The country works on every plan, and so does anycast; a member your plan leaves out is reported as missing, and blocks nobody:

```yaml
block-condition:
  - asn: { type: education }          # the network's type, on a paid plan
  - is_anycast: true                  # anycast
  - is_satellite: true                # satellite space, on a paid plan
  - is_cdn: true
  - is_vpn: true                      # anonymity: VPN and Tor
  - is_tor: true
  - is_vpn: true
    vpn: { provider: nordvpn }        # one provider
  - is_dcproxy: true
    dcproxy: { hits: { gte: 5 } }     # a numeric threshold
```

The list is OR: any one entry blocking is enough. Values are matched by equality, strings without regard to case. A list *value* means any-of. A map of `gte`/`gt`/`lte`/`lt` compares numbers, and every bound you give must hold, so two of them are a range. Members set to `false` or `null` are ignored, so a condition states the signals you act on; one that constrains nothing would match every request, and is refused when the context starts rather than silently blocking all your traffic.

A rule on residential proxies or on hosting also refuses people on iCloud Private Relay, Apple's service for iPhone and Mac users, because its addresses are often seen as both. To act on either and still let those people in, decide in your own code and ask `isRelay()` first:

```java
@PostMapping("/signup")
String signup(HttpServletRequest request) {
    boolean review = InternetDataFilter.lookup(request)
            .flatMap(Lookup::result)
            .map(r -> !r.isRelay() && (r.isResproxy().orElse(false) || r.isHosting().orElse(false)))
            .orElse(false);
    return review ? "signup-review" : "signup";
}
```

Quote country and region codes in YAML. An unquoted `NO` (Norway) becomes `false`, so write `country: ["NO", "SE"]`. The app won't start if a condition puts `true` or `false` where text belongs, whether on its own or in a list. It also won't start if you leave out the dash before a condition in `block-condition`.

In Java, build conditions with `Bound.gte(5).andLt(100)` and define your own `Core` bean, so a typo in a bound is a compile error rather than a silently ignored key.

Replace the refusal by defining your own `InternetDataFilter` bean; the auto-configuration backs off to it.

## Let verified crawlers through

Set `allow-bots: true` to let a verified crawler through even if it matches a block condition. For example, to keep a hosting rule from blocking a search engine that indexes your site, use this in `application.yml`.

```yaml
internetdata:
  api-key: ${INTERNETDATA_API_KEY}
  allow-bots: true
  block-condition:
    - is_hosting: true
```

By default the filter sends no `User-Agent`. With `allow-bots` on, it sends up to 1,024 bytes of the header if it names a crawler. On a paid plan that includes the verdict, a `verified` answer lets the request through. You can still read the answer in your controller. A crawler name alone gives the visitor no exemption.

If the filter sends a crawler header and your plan omits `user_agent`, the filter warns once. With `on-missing-field: throw`, that request fails even when the answer includes every field your block condition names.

The filter checks up to four distinct crawler headers per address each hour. After that it can still let the crawler through if the address itself has `bot.verified` set to `true`. Check `lookup.isAgentWithheld()` to tell when the filter left a crawler's header out of the lookup.

## Where the client address comes from

This is the setting that decides whether any of the above works, and it is the one thing only you can get right.

By default the filter uses `HttpServletRequest#getRemoteAddr`, the socket peer. **The servlet API has no trusted-proxy setting of its own.** Behind nginx, a load balancer, or a CDN, every visitor arrives wearing your proxy's address, and that is the address that gets looked up: every visitor gets your proxy's country and network, and if it is a hosting address, a hosting rule blocks everyone. nginx on the same machine is `127.0.0.1` and a load balancer usually has a private address, which the filter answers locally without a lookup, as an address with no country, and logs a warning.

Let the web server rewrite `getRemoteAddr` before the filter runs. On [Spring Boot 4.2 or newer](https://docs.spring.io/spring-boot/how-to/webserver.html), use this setting.

```yaml
server:
  request:
    header:
      forwarded:
        strategy: web-server
```

On earlier versions of Spring Boot, use the older name.

```yaml
server:
  forward-headers-strategy: native
```

On Tomcat, Spring Boot's default server, the `RemoteIpValve` reads `X-Forwarded-For` from the right. Restrict `server.tomcat.remoteip.internal-proxies` to the proxies you trust. Avoid the `framework` strategy when a proxy appends to this header. Spring's `ForwardedHeaderFilter` reads the leftmost entry, which can come from the visitor.

Use `client-ip-header` only for a header your edge overwrites with one address. A proxy that appends to `X-Forwarded-For` can leave a list there. The filter can't look up a list, so it warns once and lets the request through by default. For that setup, use the web server's proxy settings above.

For an edge that sets `CF-Connecting-IP`, use this setting.

```yaml
internetdata:
  client-ip-header: CF-Connecting-IP
```

That header is read from every connection, whatever your proxy settings, so name it only when your edge is the one way in: let only its published address ranges reach the app, or have your own proxy drop the header from every other connection. Otherwise a visitor who reaches the app directly picks the address that gets looked up.

A callable cannot live in YAML, so anything more exotic, a chain depth or your own logic, means defining a `Function<HttpServletRequest, String>` bean named `internetdataIpSelector`. Every bean here is `@ConditionalOnMissingBean`, so yours replaces ours rather than colliding with it.

A selector of your own that reads a header should read every line of it: a proxy that adds a line of its own leaves `X-Forwarded-For` twice, and `request.getHeader(name)` returns only the first, which the visitor may have written. `String.join(", ", Collections.list(request.getHeaders(name)))` reads them as the one list they are, in order.

If the address arrives with a port, the filter looks up the address alone. If the address resolves to a private one, the filter says so once. That is expected locally and is the signal to fix your configuration anywhere else.

## When a lookup fails

The request is let through, and the reason is on `lookup.error()`. Our outage should not become yours, so a network failure, a rate limit or a rejected key all fail open. Set `fail-closed: true` to block instead. Private addresses are answered locally and never fail, so this will not lock you out in development.

The API refuses a key past its organization's quota with a `429`, which the client raises as `quota_exceeded`. A rejected key or a spent quota is logged at error level, and a network failure, server error or rate limit as a warning, each at most once a minute.

## Cost and latency

Answers are cached for an hour, so a returning visitor costs nothing, and private addresses never leave the process. A cache miss is one request to our API, bounded at 2500 ms by default and not retried: on a request path, failing open quickly beats holding a visitor while we try again.

Skip what you do not care about:

```yaml
internetdata:
  skip-paths: ["/actuator/**", "/static/**"]
```

A pattern is matched against the path the visitor asked for: decoded, and without path parameters such as `;jsessionid=1`. Under a context path it may name it or leave it out: with `server.servlet.context-path: /app`, both `/static/**` and `/app/static/**` cover `/app/static/site.css`. A request whose URL holds a `.` or `..` segment, a doubled slash, an encoded slash or a backslash is never skipped.

Beyond a few million distinct visitors a day, stop calling the API per request: look addresses up locally in [our databases](https://internetdata.io/databases?utm_source=readme&utm_medium=referral&utm_campaign=sdk-java-spring-boot) instead.

## Absent is not false

The basics, which a free key answers, leave out `isVpn()`, `isHosting()`, `isCdn()`, the five proxy flags, the bot, carrier, satellite and service flags, the detail behind them, the company, the abuse contact and the paid members inside `location()` and `asn()`, such as `location().getCity()`. A member your plan does not include is an empty `Optional`, or null inside those two objects (`asn().getType()` too), which means "not in your plan" rather than "checked, and no". A `block-condition` on any of them reports it as missing.

```java
result.isVpn().orElse(false)   // when you only want the flag
```

A `block-condition` naming a member your plan does not serve, `location.city` in the basics included, can never match, so the filter warns once instead of failing silently. Set `on-missing-field: throw` to make it an error.

## Other Libraries

There are official InternetData client libraries available for many languages including PHP, Python, Go, Java, and Ruby. See our GitHub at https://github.com/internetdata for more.

## About InternetData

Geolocation, anonymity, ownership, network, service and domain data for any IP address, AS or domain, by API or as databases you download.

[<picture><source media="(prefers-color-scheme: dark)" srcset="https://s3.internetdata.io/internetdata-public/brand/logo-dark.svg"><img src="https://s3.internetdata.io/internetdata-public/brand/logo.svg" alt="InternetData" height="40"/></picture>](https://internetdata.io/?utm_source=readme&utm_medium=referral&utm_campaign=sdk-java-spring-boot)

## License

This project is licensed under the [MIT License](LICENSE).
