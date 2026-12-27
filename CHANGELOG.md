# Changelog

All notable changes to this project will be documented in this file.

The format is based on Keep a Changelog and this project follows Semantic Versioning.

## [Unreleased]

## [1.2.1] - 2026-12-27

### Changed
- Updated Jackson (`jackson-databind` and `jackson-datatype-jsr310`) from 2.23.0 to 2.23.1. No SDK API changes.

## [1.2.0] - 2026-12-20

### Added
- The SDK now matches hashed identifiers. When a rules file carries an `identifier_hash` marker, the context and segment rules in it list digests instead of raw identifiers, and the SDK hashes the identifier of the context you evaluate for (SHA-256 of the salt, a colon and the identifier, as lowercase hex) before it compares. A file without the marker is evaluated as before. Rollouts still bucket on the raw identifier. A marker the SDK can't use (another algorithm, or no usable salt) makes every context and segment rule not match, `notequal` and `notin` included, and logs one warning; attribute rules, rollouts and flag values still work. Without this, identifier rules stop matching once Zenmanage serves hashed rules files to this SDK. (ZEN-2250)
- `RuleEngine.evaluate(rules, context, identifierHash)` and the `IdentifierHash` class. `RulesResponse` has a new `identifierHash` property.

### Changed
- The SDK stores its cached rules under the key `zenmanage_rules_v2` instead of `zenmanage_rules`, and keeps the `identifier_hash` marker with the flags in that entry. A rules file cached by an earlier release is no longer read, so the first load after the upgrade fetches the rules again. An earlier release never reads the new entry, so downgrading is safe. If you use a custom `Cache`, nothing changes in its interface.
- Updated the build plugin `maven-surefire-plugin` (3.6.1 to 3.7.0) that runs the tests, and the `crazy-max/ghaction-import-gpg` action (7.0.0 to 7.1.0) that signs releases. No changes to the public API or to the dependencies you get.

### Deprecated
- N/A

### Removed
- N/A

### Fixed
- A flag whose value the SDK can't read is now treated as missing, also when the value is in a rule or a rollout. A string flag whose rule has the value `{"duration": "PT5S"}` made `single()` serve the next rule or the flag's own value, and `all()` list the flag, for the context that matches the rule. Now `single()` serves your default and `all()` leaves the flag out. The value is checked after the rollout and the rules have chosen it: a context that is served such a value gets the flag as missing, is not served the rule after it or the flag's own value, and every other context is served as before. A value of another type counts as unreadable too, where a rule or rollout holding one used to be skipped. A rule with nothing in its value is still skipped. A flag with an unreadable own value still serves a readable value from a matching rule or rollout. A value of the wrong shape under a key the SDK knows, such as an object under `string`, is unreadable too and no longer stops the rest of the rules file from loading. The flag's key is logged at debug level. (ZEN-2732)

### Security
- N/A

## [1.1.5] - 2026-12-14

### Fixed
- One odd flag no longer breaks the rules file. A flag the SDK can't read is treated as missing: `single()` serves your default, `all()` leaves it out, and every other flag still evaluates. This covers:
  - A flag with `"target": []`, which the API sends for a flag with no published value. It made the whole file fail to load. A flag that has a value only in a rollout still serves the contexts inside the rollout.
  - A flag with no `target` or no `type`. It was served as an empty value, or as its real value with a null type, instead of your default.
  - A flag of a type, or with a value, that this release doesn't know. `all()` included a flag of an unknown type, and a value of an unknown kind, or of another type than the flag's, was served as empty.
- A rule or rollout with no value this release can serve is skipped. A deleted value made the whole rules file fail to load.
- A cached rules file with a field this release doesn't know is kept, and the field is ignored. The file was thrown away, and with the API unreachable every flag fell back to its default.
- A rollout percentage outside 0 to 100 no longer throws `IllegalArgumentException`. Below 0 includes nobody, and above 100 includes everyone with an identifier. This also applies to `RolloutBucketer.isInBucket()`.

## [1.1.4] - 2026-12-13

### Fixed
- A rules request that answers 401, 403 or 404 is no longer retried. The SDK made 3 requests; it now makes one, then serves your defaults. 429, 5xx and network errors still get 3 attempts.
- `FetchRulesException.getStatusCode()` now holds the HTTP status when the last attempt failed on it. It was always `null` on the exception `getRules()` threw.

## [1.1.3] - 2026-12-04

### Changed
- Updated the optional Spring Boot dependencies (`spring-boot-autoconfigure` and `spring-boot-configuration-processor`) from 4.1.2 to 4.2.0, and the test dependencies `spring-boot-test` (4.2.0) and `mockito` (5.25.0). No changes to the public API.

### Fixed
- Negated targeting rules are now the exact opposite of their positive form. This can change which rule a context matches:
  - Attribute rules: `notequal`, `notin`, `notcontains`, `notstartswith` and `notendswith` now match a context that doesn't have the attribute, and so does `isnull`. Before, a rule on a missing attribute never matched.
  - `context` rules: `notequal` and `notin` now match when none of the rule's targets applies to the context's type. For example, "not in user `alice`" now matches an organization. A context without an identifier, and a rule without targets, still match nothing.

## [1.1.2] - 2026-11-29

### Fixed
- `segment` rules now count every member of the segment. `equal` matched only the first member, and `notequal` matched every other member of the segment. `notequal` and `notin` now also match when the segment is empty or has no member of the context's type. A rule whose member list is missing or can't be read matches nothing. `context` rules are unchanged.

## [1.1.1] - 2026-11-21

### Changed
- Updated Jackson from 2.22.4 to 2.23.0. No SDK API changes.
- Pinned GitHub Actions to commit SHAs. No SDK behavior changes.

## [1.1.0] - 2026-10-30

### Changed
- Added Dependabot version updates for Maven dependencies and GitHub Actions (weekly).
- Upgraded Spring Boot from 3.3.5 to 4.1.2. The Spring Boot dependencies (`spring-boot-autoconfigure` and `spring-boot-configuration-processor`) are optional, so they only affect apps that also use Spring Boot. Spring Boot 4 still requires Java 17+.

## [1.0.0] - 2026-09-27

### Added
- Java SDK initial package scaffold
- Config builder, API client, rule engine, rollouts, and cache backends
- Example scripts matching PHP/JavaScript SDK example set
- Test suite and JaCoCo reporting
- CI and release workflows for public publishing
- `json` flag type support: `FlagType.JSON`, a `json` value wrapper on `RawFlagValue`, and a `Flag.asJson()` accessor returning a Jackson `JsonNode` (both JSON objects and JSON arrays decode correctly; `MissingNode.getInstance()` is returned as the safe fallback for non-`json` flags). `FlagManager.createFlagFromDefault()` now types a `Map`/`List`/`JsonNode` default value as `json` instead of coercing it to a string.

### Changed
- Renamed `X-API-Key`, `X-ZENMANAGE-CONTEXT`, and `X-DEFAULT-VALUE` headers to `X-ZEN-API-KEY`, `X-ZEN-CONTEXT`, and `X-ZEN-DEFAULT-VALUE` for consistency with the JavaScript/PHP SDKs
- Minimum supported Java version raised from 11 to 17 (`pom.xml`'s `maven.compiler.release`/README requirements) — this module bundles the optional Spring Boot auto-configuration, which pulls in Spring Boot 3.x, and Spring Boot 3.x requires Java 17 as its own floor. The module never actually compiled on 11 (its `spring-boot-configuration-processor` annotation processor can't be loaded by a JDK 11 `javac`); this corrects the previously-inaccurate advertised floor to match reality.
- CI now builds/tests across a Java 17/21 matrix instead of only 21
- Maven Central publishing switched from the retired Sonatype OSSRH host/`nexus-staging-maven-plugin` to the Central Publisher Portal via `central-publishing-maven-plugin`

### Deprecated
- N/A

### Removed
- N/A

### Fixed
- Filesystem cache serialization stability for tests
- `FlagManager.single()` now reports the effective default value (inline parameter, falling back to a `DefaultsCollection` entry) on every usage report, including when the flag is found and evaluated normally, not just on fallback paths
- `FlagType.fromWireValue()` no longer throws on an unrecognized wire value (e.g. a future flag type such as `json`). It now resolves to an `UNKNOWN` sentinel that `FlagManager` treats like a missing flag, falling back to the caller-provided default instead of throwing or dropping the entire rules payload. A warning is logged once per rules load when this occurs.
- (ZEN-1755) `Flag.asBool()` now returns `true` for every non-boolean-typed flag regardless of the underlying value (a `json` flag, a `number` flag set to `0`, or a `string` flag set to `""`/`"false"`), matching the documented cross-SDK coercion contract. Previously it fell through to `Boolean.parseBoolean(String.valueOf(value))` (or a numeric zero-check for `number` flags), which returned `false` in these cases.
- (ZEN-1757) `FlagManager.single()` now falls back to the caller-provided default (inline parameter or `DefaultsCollection` entry) when the rules fetch fails outright (e.g. an unreachable API or an invalid/unauthorized environment key), instead of letting the fetch exception propagate out of `single()` even when a default was supplied.
- (ZEN-406) `Flag.asString()`/`asNumber()` now only recognize their own value wrapper and fall back to the safe zero value (`""`/`0`) for every other type, instead of best-effort stringifying/parsing whatever wrapper was present — e.g. `asString()` on a boolean flag now returns `""` instead of `"true"`, matching the documented cross-SDK coercion contract.
- (ZEN-406) `RuleEngine` no longer matches negated operators (`notequal`/`notin`/`notcontains`/`notstartswith`/`notendswith`) or `isnull` when an attribute is entirely absent from the context, matching the reference PHP SDK's behavior exactly.
- (ZEN-406) Fixed a thread-safety bug where `FlagManager` instances created via `withContext()`/`withDefaults()` shared rules state but synchronized on separate instance monitors, giving no real mutual exclusion between them.
- (ZEN-406) Fixed a file-descriptor leak in `FileSystemCache.clear()`.

### Security
- N/A

## [0.1.0] - 2026-05-07

### Added
- Initial public release of `com.zenmanage:zenmanage-java`
