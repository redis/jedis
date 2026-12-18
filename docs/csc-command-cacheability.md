# Client-Side Caching: Command Cacheability

This page documents how Jedis decides which commands are eligible for client-side caching
(CSC). The rules are by design aligned across Redis client libraries, so clients given the same
command metadata make the same cacheability decision.

## How it works

Jedis ships normalized Redis `COMMAND` metadata (flags, tips, key positions, and key specs),
generated from a known Redis release and also checked in as `CommandMetadata.json` in the
repository root. The default cacheability policy applies the eligibility rules below to that
metadata and resolves a verdict for every command Jedis can issue, container subcommands included.
In the metadata a subcommand is nested under its container command and named by itself, for
example `USAGE` under `MEMORY`.

The policy is configured through `CacheConfig.Builder`:

- By default, the metadata-derived policy decides every command.
- `intent(Cacheable)` narrows the eligible set with the intent of the caller: the given
  `Cacheable` is asked only about commands the default policy allows, and an invocation it
  reports as not cacheable is not cached. It can exclude a command, for example
  `intent((command, keys) -> command != Protocol.Command.ZUNION)`, or single invocations by key,
  for example `intent((command, keys) -> !keys.contains("session:1"))`. The intent can only
  narrow: a command that is not cacheable by the default policy cannot be made cacheable.
  Excluding a container command this way excludes its subcommands as well (excluding `XINFO`
  also excludes `XINFO STREAM` and `XINFO GROUPS`); to exclude a single subcommand, override
  `Cacheable.isCacheable(CommandObject)`. It combines with a per-client metadata resolver.
- `eligibilityAlgorithm(EligibilityAlgorithm)` replaces the eligibility rules themselves; see
  [Replacing the eligibility algorithm](#replacing-the-eligibility-algorithm).
- Commands with no metadata have no verdict: they are not cacheable and are logged once per
  command name. Metadata for more commands is supplied at the metadata level, not as a caching
  decision — see [Per-client command metadata](#per-client-command-metadata) and
  `CommandMetadataResolver.withFallback(...)`. The eligibility rules always run on the resolved
  metadata.
- `cacheable(...)` (deprecated) replaces the policy with a user-provided `Cacheable`; it cannot
  be combined with `intent(...)`. The custom policy alone decides, preserving pre-8.2 behavior, and
  a command it allows against the default policy is logged once as a warning. A client-level
  metadata resolver does not constrain it. It is deprecated and planned for removal in a future
  major release: provide the intent with `intent(...)` instead, or change the eligibility of a
  command with an
  [override record](#customizing-the-eligibility-decision-with-override-records). Note that
  `CacheConfig.getCacheable()` returns the effective policy, which is an internal implementation
  — do not rely on identity with the instance you supplied or with `DefaultCacheable.INSTANCE`.

`DefaultCacheable` is deprecated; its verdicts now match the default policy.

## Eligibility rules

A command is client-side-cacheable only when **all** of the following hold:

1. It does **not** have the `dont_cache` command tip (an explicit negative override).
2. It has the `readonly` command flag. (The `@read` ACL category is *not* used: a read-only
   command can still be keyless, nondeterministic, blocking, or script-backed.)
3. It does **not** have the `blocking` command flag. Eligibility is resolved by command name, so
   `XREAD` is ineligible even when a particular invocation omits `BLOCK` — caching a timed-out
   reply would make blocking loops spin.
4. Its metadata proves it takes at least one key-name argument: a key spec without the `not_key`
   flag, or legacy metadata with `firstKey > 0` and `step > 0`.
5. It does **not** have the `nondeterministic_output` command tip.
6. It does **not** have the `script_runner` command flag (excludes `EVAL_RO`, `EVALSHA_RO`,
   `FCALL_RO`).

Unknown commands fail closed: no metadata means not cacheable. Module commands (`FT.*`, `TS.*`,
`JSON.*`, probabilistic types, vector sets) are evaluated by the same rules — there are no
prefix- or data-type-based exclusions.

The subcommand of a container command is the argument right after the command
(`new CommandArguments(XINFO).add(STREAM)`), and the command is judged by the metadata of that
subcommand — so `XINFO STREAM` and `XINFO GROUPS` are cacheable while their sibling
`XINFO CONSUMERS` (nondeterministic output) is not, and `MEMORY USAGE` is cacheable. When that
argument names no subcommand the metadata knows, the container command's own verdict applies,
which is not cacheable.

## Overrides for known metadata gaps

These commands match the metadata rules but are denied through fixes applied to the shipped
metadata, because the server metadata is known to be incomplete. Each entry should be removed
once the corresponding server metadata is fixed (regeneration warns when an entry becomes
obsolete).

| Command | Override | Reason |
|---|---|---|
| `TOUCH` | adds `dont_cache` | Excluded by design: mutates key idle time, and its reply is an existence count aggregated across shards. |
| `VRANDMEMBER` | adds `nondeterministic_output` | Returns random elements, but unlike `SRANDMEMBER`, `ZRANDMEMBER` and `HRANDFIELD` it is not tagged. |
| `SORT_RO` | adds `dont_cache` | `BY`/`GET` pattern keys are external to the declared keys, so cached replies could never be invalidated when those keys change. |

`XREAD` no longer needs an override: the `blocking` flag rule excludes it.

## Changes from the hand-maintained allowlist (Jedis 8.0)

The metadata-derived policy changed some default verdicts compared to the allowlist shipped
through Jedis 8.0:

**No longer cached** (previously cacheable by default):

| Command | Reason |
|---|---|
| `TS.INFO` | carries the `dont_cache` command tip |
| `XPENDING` | carries the `nondeterministic_output` command tip |

**Newly cached by default** (previously never cached): commands whose metadata proves they are
read-only, keyed, and deterministic — including `SINTERCARD`, `ZDIFF`, `ZINTER`, `ZUNION`,
`ZINTERCARD`, `EXPIRETIME`/`PEXPIRETIME`, `HEXPIRETIME`/`HPEXPIRETIME`, `PFCOUNT`, `DIGEST`,
`FT.SUGGET`/`FT.SUGLEN`, the vector-set read commands (`VSIM`, `VCARD`, …), and the container
subcommands `XINFO STREAM`, `XINFO GROUPS`, and `MEMORY USAGE`.

If you relied on the old behavior, provide the intent with `CacheConfig.builder().intent(...)`
to stop caching a newly cached command, or introduce an
[override record](#customizing-the-eligibility-decision-with-override-records) to change the
eligibility of a command.

The following APIs are deprecated in favor of the metadata-derived policy:

| Deprecated | Replacement |
|---|---|
| `DefaultCacheable` (class, `INSTANCE`, `isDefaultCacheableCommand`) | the built-in metadata-derived policy used automatically by `CacheConfig` |
| `Cacheable.isCacheable(ProtocolCommand, List)` | `Cacheable.isCacheable(CommandObject)` (default method; sees subcommands) |
| `CacheKey.getRedisCommand()` | `CacheKey.getCommandObject()` |
| `AllowAndDenyListWithStringKeys` | an intent provided with `CacheConfig.builder().intent(Cacheable)`, by command or per invocation (by keys) |
| `CacheConfig.Builder.cacheable(...)` | an intent provided with `CacheConfig.builder().intent(Cacheable)`, by command or per invocation (by keys); a `CommandMetadata` override record to change the eligibility of a command |
| `CacheConfig.Builder.cacheClass(...)`, `CacheConfig.getCacheClass()` | a `CacheFactory` passed to `cacheFactory(...)` on the client builder |
| `CacheFactory.getCache(CacheConfig)` (static) | a `CacheFactory` passed to `cacheFactory(...)` on the client builder |
| `CacheConfig.getEvictionPolicy()` | `CacheConfig.getEvictionPolicySupplier()` |

Existing `Cacheable` implementations keep working unchanged: the new `CommandObject` overload
delegates to the old signature by default, receiving the container command (e.g. `XINFO`) as
before. Override the new method if your policy should judge subcommands such as `XINFO STREAM`
individually.

## Regenerating

Command flags and cluster request/response policies are populated from the same metadata as
cacheability, so regenerate it when targeting a new Redis release.

`CommandMetadataUtil` (test sources, package `redis.clients.jedis.codegen`) needs a live server and
fails without one. It works in three steps:

1. It fetches `COMMAND INFO` from the server.
2. It writes the metadata to `CommandMetadata.json`.
3. It reads that file back and generates `BuiltInMetadata.java` from it. The class is written as a
   whole and builds the built-in command tree.

Run the code formatter on the generated class afterwards. The tool applies its manual overrides to
the server metadata before writing either file: tips the server reports but Jedis cannot honor yet,
currently the `all_shards` request policy of `INFO` and `FUNCTION STATS`. Mismatches between the
Jedis command set and the server metadata are printed as warnings, including metadata fixes that
have become obsolete.

Run from the repository root against a server with all modules loaded:

```sh
mvn -q test-compile exec:java -Dexec.classpathScope=test \
    -Dexec.mainClass=redis.clients.jedis.codegen.CommandMetadataUtil \
    -Dexec.args="-remote:localhost:6379"
```

Optional arguments: `-auth:password`, `-user:username`.

## External metadata file

Setting the `JEDIS_COMMAND_METADATA_PATH` environment variable to a JSON file with the
`CommandMetadata.json` layout makes Jedis load its command metadata from that file instead of the
built-in metadata — for example to apply metadata from a newer Redis release without rebuilding
Jedis. The file is read and parsed lazily, on first use, and kept once it loaded successfully. A
file that cannot be read is an error — an explicitly configured source is never silently replaced
by the built-in metadata. Any use of client-side caching (building a `CacheConfig`, creating a
cache, asking a policy for a verdict) or of the command-flags registry then fails with an
`IllegalStateException` carrying the load failure as its cause, so the application cannot keep
running with a wrong set of command information. The failure is not remembered: every attempt
reads the file again and fails the same way until the file is fixed. When the variable is not
set, the built-in metadata is used.

## Per-client command metadata

The environment variable above replaces the metadata process-wide. To configure metadata per
client instance instead — for example when two clients in the same application target servers
with different command sets — provide a `CommandMetadataResolver` through the client builder:

```java
CommandMetadataResolver resolver =
    CommandMetadataResolverFactory.fromFile(Paths.get("/path/to/CommandMetadata.json"));

RedisClient client = RedisClient.builder()
    .hostAndPort(node)
    .cacheConfig(CacheConfig.builder().build())
    .commandMetadataResolver(resolver)
    .build();
```

The file must have the `CommandMetadata.json` layout and is read eagerly — a missing or
malformed file fails the factory call. The resolver is instance-scoped: it affects only the
clients it is given to and is consulted by every metadata consumer of that client — client-side
caching derives its cacheability verdicts from it, and cluster clients build their command flags
registry (command flags and request/response policies) from it. Clients without a resolver keep
using the shared metadata. `CommandMetadataResolverFactory.defaultResolver()` returns the
resolver over the shared metadata, for delegation or explicit wiring; it is the builders'
default, and `commandMetadataResolver(null)` is rejected.

Resolvers compose with `withFallback(...)`: the first resolver is asked with the command
arguments as given, and what it does not know is looked up in the fallback, for example a file
that only lists the commands it changes, layered over the shared metadata:

```java
CommandMetadataResolver resolver = CommandMetadataResolverFactory
    .fromFile(Paths.get("/path/to/overrides.json"))
    .withFallback(CommandMetadataResolverFactory.defaultResolver());
```

A fallback supplies metadata only. The eligibility rules still run on whatever metadata is
resolved, so a fallback cannot make a command cacheable that the rules deny. The two resolvers
are combined command by command and subcommand by subcommand: for a container command both know,
the first resolver supplies the container's own record and the subcommands it holds, and the
subcommands it lacks are taken from the fallback. A record of the first resolver that holds no
subcommands answers for the whole command, whatever subcommands the fallback knows below it.

The combined resolver keeps nothing between calls, and the built-in eligibility algorithm settles
the verdict of a metadata record when that record is first resolved. A resolver whose metadata
changes over time is therefore followed as it changes: a command it starts to know, or answers
with a new record, is judged from then on, the intent included.

### Customizing the eligibility decision with override records

To change the cacheability of single commands for one client, supply override records: metadata
records that correct one command, or describe a command the bundled metadata does not know. The
eligibility rules stay the same and run on the corrected metadata, so one record also corrects
the command flags and cluster policies derived from it.

```java
CommandMetadataResolver defaults = CommandMetadataResolverFactory.defaultResolver();

// correct an existing record: never cache GET for this client
CommandMetadata get = defaults.resolve(new CommandArguments(Command.GET)).toBuilder()
    .tips("dont_cache").build();

// describe a command the bundled metadata does not know
CommandMetadata custom = CommandMetadata.builder("MYMODULE.READ")
    .flags("readonly").keyPositions(1, 1, 1).build();

RedisClient client = RedisClient.builder()
    .hostAndPort(node)
    .cacheConfig(CacheConfig.builder().build())
    .commandMetadataResolver(
        CommandMetadataResolverFactory.of(get, custom).withFallback(defaults))
    .build();
```

Override records are used as given; the known server metadata fixes are not applied to them. A
subcommand is corrected through its container record
(`defaults.resolve(new CommandArguments(Command.XINFO)).toBuilder().subcommand(...)`): the
override record then stands for the container command itself as well, so derive it from the
existing one. The subcommand record is named by the subcommand alone
(`CommandMetadata.builder("STREAM")`, or `CommandMetadata.builder(Keyword.STREAM)`: a builder
takes the name as text or as the `Rawable` that names the command). `resolve` takes the command
arguments and answers for the subcommand the argument after a container command names, for
example `defaults.resolve(new CommandArguments(Command.XINFO).add(Keyword.STREAM))`; arguments
that hold only the command resolve the command itself. Keep override records narrow and remove
them once the server metadata is fixed.

### Replacing the eligibility algorithm

The eligibility rules are the built-in `EligibilityAlgorithm`. `CacheConfig.Builder` accepts
another one, which then decides alone for every command that has metadata:

```java
CacheConfig config = CacheConfig.builder()
    .eligibilityAlgorithm((metadata, arguments) ->
        metadata.hasFlag("readonly") && !arguments.getKeys().isEmpty())
    .build();
```

- The algorithm receives the resolved `CommandMetadata` record (the record of the subcommand for
  a container command) and the `CommandArguments` of the invocation, so it can decide per
  invocation.
- The built-in rules no longer run. An algorithm that allows a command whose replies the server
  does not track leaves entries in the cache that no invalidation removes; the application
  accepts that. To change single commands, prefer an override record, which keeps the rules.
- The intent still applies after the algorithm and can only narrow its result.
- Commands with no metadata are not passed to the algorithm and stay not cacheable.
- Jedis keeps no verdict of a replacement algorithm: it is asked for every command a client with
  a cache executes, on the calling thread, so it must be thread-safe and fast. The built-in
  algorithm keeps one verdict per metadata record.
- It cannot be combined with the deprecated `cacheable(...)`.

The resolver applies to the cache the builder creates from `cacheConfig(...)`: the builder calls
`CacheFactory.createCache(CacheConfig, CommandMetadataResolver)` with the client's resolver (the
shared default when none is set), and the default policy, the intent and the eligibility
algorithm included, is derived from that resolver. A custom `CacheFactory` set with `cacheFactory(...)` overrides that method and
receives the same two arguments. `CacheConfig.getCacheable()` is always the policy over the
shared default metadata, so a factory that wants the client's metadata applied should delegate
to `super.createCache(...)`. A ready-made cache passed to `cache(...)` keeps its own policy.

For metadata loaded from a file, the same preparation is applied as for the built-in metadata:
the known server metadata fixes are layered on top, and the loaded records are sealed against
modification.

To change the command flags and request/response policies of a cluster client, prefer the
resolver over a `commandFlags(...)` registry: the builder's default registry answers both from
the client's resolver. An explicitly set `commandFlags(...)` registry still takes precedence over
that default. Where a registry is needed, for example for a `ClusterCommandExecutor` created
directly, `CommandFlagsRegistry.of(resolver)` creates one over a resolver's metadata.
`StaticCommandFlagsRegistry` is deprecated.
