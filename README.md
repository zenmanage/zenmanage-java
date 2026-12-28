# Zenmanage Java SDK

[![CI](https://github.com/zenmanage/zenmanage-java/actions/workflows/ci.yml/badge.svg)](https://github.com/zenmanage/zenmanage-java/actions/workflows/ci.yml) [![Version](https://img.shields.io/maven-central/v/com.zenmanage/zenmanage-java)](https://search.maven.org/artifact/com.zenmanage/zenmanage-java) [![License](https://img.shields.io/github/license/zenmanage/zenmanage-java)](LICENSE) [![Codacy Badge](https://app.codacy.com/project/badge/Grade/da4331a5841c4e21b425a4f741340d9f)](https://app.codacy.com/gh/zenmanage/zenmanage-java/dashboard)

Add feature flags to your Java application in minutes. Control feature rollouts, run A/B tests, and manage runtime configuration without redeploying.

## Why Zenmanage?

- Fast evaluations with local caching
- Context-aware targeting for users and organizations
- Deterministic percentage rollouts (CRC32 bucketing)
- Graceful defaults and error handling
- Designed for testability and observability

## Requirements

- Java 17+ (Spring Boot 4.x, used by the optional Spring Boot auto-configuration, requires 17 as its own floor)
- Maven 3.9+ (for build/test)

For local build/test with JaCoCo in this repository, Java 21 is recommended.

## Installation

```xml
<dependency>
  <groupId>com.zenmanage</groupId>
  <artifactId>zenmanage-java</artifactId>
  <version>1.2.1</version>
</dependency>
```

## Get Started

```java
import com.zenmanage.sdk.Zenmanage;
import com.zenmanage.sdk.config.Config;
import com.zenmanage.sdk.config.ConfigBuilder;

Config config = ConfigBuilder.create()
    .withEnvironmentToken("srv_your_server_key_here")
    .build();

Zenmanage zenmanage = new Zenmanage(config);

boolean enabled = zenmanage.flags()
    .single("new-dashboard", false)
    .isEnabled();
```

## Common Use Cases

### Simple Flags

```java
boolean enabled = zenmanage.flags().single("feature-x", false).isEnabled();
String variant = zenmanage.flags().single("checkout-flow", "control").asString();
double timeout = zenmanage.flags().single("api-timeout", 5000).asNumber();
```

### JSON Configuration

```java
import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Map;

// Structured configuration values (JSON objects and JSON arrays both decode
// to a Jackson JsonNode — ObjectNode/ArrayNode respectively)
JsonNode theme = zenmanage.flags()
    .single("theme-config", Map.of("mode", "light", "accent", "#4f46e5"))
    .asJson();

JsonNode rolloutPlan = zenmanage.flags()
    .single("rollout-plan", List.of())
    .asJson();
```

### Context-Based Evaluation

```java
import com.zenmanage.sdk.context.Attribute;
import com.zenmanage.sdk.context.Context;

Context context = Context.single("user", "user-123", "Alice")
    .addAttribute(new Attribute("country").addValue("US"));

boolean premium = zenmanage.flags()
    .withContext(context)
    .single("premium-feature", false)
    .isEnabled();
```

### Defaults Collection

```java
import com.zenmanage.sdk.flags.DefaultsCollection;

DefaultsCollection defaults = new DefaultsCollection()
    .set("new-ui", true)
    .set("api-version", "v2")
    .set("max-items", 100);

String version = zenmanage.flags()
    .withDefaults(defaults)
    .single("api-version")
    .asString();
```

### Percentage Rollouts

```java
Context context = Context.single("user", "user-999");

boolean inRollout = zenmanage.flags()
    .withContext(context)
    .single("new-checkout-flow", false)
    .isEnabled();
```

### Spring Boot Auto-Configuration

If your application uses Spring Boot, the SDK can auto-configure itself from application properties.

```properties
zenmanage.environment-token=srv_your_server_key_here
zenmanage.cache-ttl-seconds=3600
zenmanage.cache-backend=memory
zenmanage.usage-reporting=true
zenmanage.api-endpoint=https://api.zenmanage.com
```

Then inject the SDK anywhere:

```java
import com.zenmanage.sdk.Zenmanage;

@Service
public final class CheckoutService {
    private final Zenmanage zenmanage;

    public CheckoutService(Zenmanage zenmanage) {
        this.zenmanage = zenmanage;
    }
}
```

Auto-configured Spring beans:

- `Zenmanage`
- `Config`
- `FlagManager`

You can override the cache by defining your own Spring `Cache` bean of type `com.zenmanage.sdk.cache.Cache`. See [What the Cache Keeps](#what-the-cache-keeps) for what it gets.

## Configuration

```java
Config config = ConfigBuilder.create()
    .withEnvironmentToken("srv_your_server_key_here")
    .withCacheBackend("memory")
    .withCacheTtlSeconds(3600)
    .withUsageReporting(true)
    .withApiEndpoint("https://api.zenmanage.com")
    .build();
```

Environment-based setup:

```java
Config config = ConfigBuilder.fromEnvironment().build();
```

Supported environment variables:

- `ZENMANAGE_ENVIRONMENT_TOKEN`
- `ZENMANAGE_CACHE_TTL`
- `ZENMANAGE_CACHE_BACKEND`
- `ZENMANAGE_CACHE_DIR`
- `ZENMANAGE_ENABLE_USAGE_REPORTING`
- `ZENMANAGE_API_ENDPOINT`

## Value Types & Cross-Type Coercion

A flag's `type` is one of `boolean`, `string`, `number`, or `json`. Each type has a matching accessor (`asBool()`, `asString()`, `asNumber()`, `asJson()`), plus `isEnabled()` for boolean flags specifically.

**`asJson()`** returns the decoded value as a Jackson `JsonNode`. Both JSON objects (`{"a": 1}`) and JSON arrays (`[1, 2, 3]`) decode to their natural `JsonNode` subtype (`ObjectNode`/`ArrayNode` respectively) — the SDK never forces one shape onto the other. Calling it on a non-`json` flag, or on a `json` flag whose value is missing or malformed, returns `MissingNode.getInstance()` rather than `null` or a thrown exception, so it is always safe to call further `JsonNode` methods (`.isObject()`, `.isArray()`, `.get(...)`, `.size()`, etc.) on the result.

**Calling the "wrong" accessor for a flag's type never throws.** This is the reference contract other Zenmanage SDKs mirror (from `zenmanage-php`'s README), so the rules below are intentionally exact — not just "reasonable defaults." Each accessor only recognizes its own value wrapper (`{"boolean": …}`, `{"string": …}`, `{"number": …}`, `{"json": …}`) and falls back to a safe zero value for every other type — it never attempts a lossy conversion between types (no stringifying a boolean, no parsing a string as a number):

| Called on →<br>Flag type ↓ | `asBool()` | `asString()` | `asNumber()` | `asJson()` |
|---|---|---|---|---|
| `boolean` | the bool | `""` | `0` | `MissingNode.getInstance()` |
| `string` | `true` | the string | `0` | `MissingNode.getInstance()` |
| `number` | `true` | `""` | the number | `MissingNode.getInstance()` |
| `json` | `true` | `""` | `0` | the decoded `JsonNode` |

**`asBool()` returns `true` for every non-boolean type, regardless of the underlying value** (including a `number` flag set to `0`, or a `string` flag set to `""`) — the value is wrapped in a non-`null` value object, and only the absence of any wrapper at all makes it `false`. Use `isEnabled()`, not `asBool()`, when you specifically mean "is this boolean flag on" — `isEnabled()` returns `false` outright for any non-boolean flag instead.

**Default values** passed to `single(key, default)` or `DefaultsCollection` are typed from the Java value itself: a `Map<String, Object>` or `List<?>` default becomes a `json`-typed synthesized flag (not a stringified fallback), so `asJson()` on a missing flag with a `Map`/`List` default returns that structure decoded back into a `JsonNode`. A `com.fasterxml.jackson.databind.JsonNode` passed directly as a default is also accepted and typed as `json`.

## Loading the Rules

The first evaluation loads the rules, and the first one after the cache TTL loads them again. The TTL is an hour unless you set it with `withCacheTtlSeconds()`. Rules that come from the cache are used for the rest of their TTL.

The call that loads the rules waits for them. During a reload, all other calls use the old rules and don't wait. There is never more than one load at a time.

A manager and every copy made from it with `withContext()` or `withDefaults()` share the rules, so one load or refresh serves them all. Making a copy for each request costs no request to the API.

`refreshRules()` always asks the API, with a request made after you called it. If a load is in progress, it waits for that one first. Calls that wait at the same time share one request.

```java
zenmanage.flags().refreshRules();
```

### When the API Can't Be Reached

- Flags keep the values they had. If there are no rules yet, `single()` serves your default and `all()` returns the entries of your defaults collection, or an empty list without one. Only `single()` for a flag with no default throws `EvaluationException`, as it does for any missing flag. Its message says why the rules failed to load, and `getCause()` returns that error.
- After a failed load, no evaluation asks the API again for 30 seconds, or for the cache TTL if that is shorter. `refreshRules()` doesn't wait. If it fails it throws `FetchRulesException`, your flags keep the rules they had, and the 30 seconds start again.
- Each failed load logs one warning to your `Logger`. It gives the reason, and says if the old rules or your defaults are served. Each of its attempts also logs `Failed to fetch rules`.
- An app that restarts uses the rules it last saved, also if they are older than the cache TTL. The API is still asked first. This needs a cache that survives a restart, such as `filesystem`. The default `memory` cache is empty after a restart.
- The call that tries again waits for the result. If the API accepts connections but never answers, that takes about 30 seconds: three tries of 10 seconds.

### Interrupts

A load runs on the thread of the call that needs it. If that thread is interrupted, `single()` and `all()` return with the old rules or your defaults, and `refreshRules()` throws `FetchRulesException`. The same goes for a thread that waits for another one's load. The thread's interrupt flag stays set. An interrupt is not a failed load: nothing is logged, there is no wait, and the next call, or one that was waiting, loads the rules.

## Caching Backends

- `memory`: in-process cache (default)
- `filesystem`: cache persisted to disk. Several processes can share a directory
- `null`: disables caching. The rules stay in memory, and each new process loads them from the API
- custom: provide your own `Cache` implementation

### What the Cache Keeps

The cache keeps the rules for 30 days past the TTL, for a restart while the API can't be reached. A custom `Cache` gets that longer time as the `ttlSeconds` of `set()`. It doesn't have to check how old the rules are, because the entry says when the API was asked for them, in the field `zenmanage_asked_at`. An entry without that field, such as a file you put there yourself, counts as new.

**Memcached reads a lifetime of more than 30 days as a date**, and the entry is gone at once. If your cache calls Memcached, pass it the current Unix time plus `ttlSeconds`.

Rules are stored under the key `zenmanage_rules_v3`. Versions 1.2.0 and 1.2.1 used `zenmanage_rules_v2`, and those before them `zenmanage_rules`. The SDK doesn't read the old keys, so the first load after upgrading fetches the rules once. An app that goes back to an older version doesn't read the new key, so it never gets rules that were kept past the TTL.

When several processes share a cache, a slow load in one of them never puts older rules back over newer ones that another has saved.

A cache that throws doesn't break an evaluation. The SDK logs a warning and goes on without it. A cache or `Logger` that evaluates a flag while the rules are being loaded gets the old rules, or your default. If it calls `refreshRules()` then, that throws.

## Examples

See [examples/README.md](examples/README.md) for runnable sample programs:

- `simple_flags.java`
- `context_based_flags.java`
- `defaults.java`
- `caching.java`
- `ab_testing.java`
- `percentage_rollouts.java`

## Quality and Coverage

Run tests and coverage report:

```bash
mvn clean verify
```

Coverage report output:

- `target/site/jacoco/index.html`

