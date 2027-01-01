# Changelog

What each release changed for you, newest first. Each line is a commit's summary, linked to its full description and diff.

## 3.2.0 - 2027-01-01

### Features

- Require internetdata 4.1.0 to handle forwarded ports and log failures ([`c919f5e`](https://github.com/internetdata/sdk-java-spring-boot/commit/c919f5e14310055e8cdf1405101203b97d8f656f))
- Let verified crawlers through with allow-bots ([`0c745e7`](https://github.com/internetdata/sdk-java-spring-boot/commit/0c745e7ab2f27bb1b4200410d71e1ce338659384))

### Fixes

- A block-condition written without its dash fails the start ([`4e14211`](https://github.com/internetdata/sdk-java-spring-boot/commit/4e142116f495be86ea21b1ffb1d8c1f5b758912f))
- A true or false where a block condition holds text fails the start ([`cb4b876`](https://github.com/internetdata/sdk-java-spring-boot/commit/cb4b876f1adaeb9d9d3e00977806ec22957b9283))
- Warn once when client-ip-header receives a list of addresses ([`050beee`](https://github.com/internetdata/sdk-java-spring-boot/commit/050beee0d853f77358c2ccdbaf5bc8d6aa566368))

## 3.1.0 - 2026-12-25

### Features

- Warn of a misspelled property, and read an empty one as unset ([`b4a7101`](https://github.com/internetdata/sdk-java-spring-boot/commit/b4a710120db6dde3909daa533794dde73e809624))

### Fixes

- Read a repeated X-Forwarded-For as one list ([`802636e`](https://github.com/internetdata/sdk-java-spring-boot/commit/802636ea2115475337b2235b0c7840d62b8b1873))
- Conditions: a list mixing true or false with text is refused at start, and the README says to quote country codes ([`d738276`](https://github.com/internetdata/sdk-java-spring-boot/commit/d7382764446e6f4960d0bba313e97915c4972a76))
- skip-paths no longer skips a request whose path only reads like a skipped one, such as `/static/../signup` or `/signup;x.css` ([`a929dfc`](https://github.com/internetdata/sdk-java-spring-boot/commit/a929dfcfceb262dc783895260c06544a3501d368))
- skip-paths: a pattern may name the context path or leave it out ([`c3ffb1f`](https://github.com/internetdata/sdk-java-spring-boot/commit/c3ffb1fc524951951ea5700d0a73f7ee397c182d))

## 3.0.0 - 2026-12-01

### Breaking changes

- Require internetdata 4.0.0: a capped lookup fails open and is logged, and a left-out member reads absent ([`06b1d11`](https://github.com/internetdata/sdk-java-spring-boot/commit/06b1d111917baedab2f576fd08d55dd1f4a58bad))

## 2.0.0 - 2026-11-26

### Breaking changes

- Require internetdata 3.0.0: a keyless answer reads again ([`13c9a49`](https://github.com/internetdata/sdk-java-spring-boot/commit/13c9a49376a24f9e73c912388e60c618e52a57e7))

## 1.0.1 - 2026-11-17

### Features

- Require internetdata 2.10.0: cap_reached, an AS's rank and neighbors, and the plan's name ([`9ffd578`](https://github.com/internetdata/sdk-java-spring-boot/commit/9ffd5780aa75e74fd9c75bcdb2c8d9bec42bed86))

## 1.0.0 - 2026-11-14

### Features

- Attach the visitor's InternetData record to every request, read with `InternetDataFilter.lookup(request)`: the location, the network and the company behind the address, and the anonymity and hosting flags your plan serves ([`46bd30d`](https://github.com/internetdata/sdk-java-spring-boot/commit/46bd30dff93c4f2ccd0d24facacc9dfda466f7cb))
- Refuse a request with a `block-condition` in `application.yml`, written in the shape of the answer, by country, network type, anonymity or any other member, with 403 or a filter bean of your own ([`46bd30d`](https://github.com/internetdata/sdk-java-spring-boot/commit/46bd30dff93c4f2ccd0d24facacc9dfda466f7cb))
- Choose where the client address comes from: `getRemoteAddr` by default, which Spring Boot's `forward-headers-strategy: native` rewrites behind a proxy you trust, `client-ip-header` for a header your edge writes, or a selector bean of your own ([`46bd30d`](https://github.com/internetdata/sdk-java-spring-boot/commit/46bd30dff93c4f2ccd0d24facacc9dfda466f7cb))
- Fail open on any lookup failure unless `fail-closed` is set, with a 2500 ms bound, no retry and a cache by default ([`46bd30d`](https://github.com/internetdata/sdk-java-spring-boot/commit/46bd30dff93c4f2ccd0d24facacc9dfda466f7cb))
