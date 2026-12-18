package redis.clients.jedis.csc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Collections;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import redis.clients.jedis.BuilderFactory;
import redis.clients.jedis.CommandArguments;
import redis.clients.jedis.CommandMetadata;
import redis.clients.jedis.CommandMetadataResolver;
import redis.clients.jedis.CommandMetadataResolverFactory;
import redis.clients.jedis.CommandObject;
import redis.clients.jedis.CommandObjects;
import redis.clients.jedis.Protocol.Command;
import redis.clients.jedis.Protocol.Keyword;
import redis.clients.jedis.RedisProtocol;
import redis.clients.jedis.commands.ProtocolCommand;
import redis.clients.jedis.util.SafeEncoder;

/**
 * Unit tests for the eligibility rules, rule by rule, and for the verdict precedence: overrides,
 * then known server metadata fixes, then resolved metadata.
 */
public class CacheabilityResolverTest {

  private static CommandMetadata metadata(String flags, String tips, long firstKey, long step,
      boolean hasKeyNameSpec) {
    return redis.clients.jedis.CommandMetadataTestFactory.create("X", toSet(flags), toSet(tips),
      firstKey, -1, step, hasKeyNameSpec);
  }

  private static java.util.Set<String> toSet(String spaceSeparated) {
    return spaceSeparated.isEmpty() ? Collections.emptySet()
        : new java.util.HashSet<>(java.util.Arrays.asList(spaceSeparated.split(" ")));
  }

  @Test
  public void eligibleCommandIsCacheable() {
    assertTrue(
      DefaultEligibilityAlgorithm.isClientSideCacheable(metadata("fast readonly", "", 1, 1, true)));
  }

  @Test
  public void dontCacheTipWinsOverEverything() {
    assertFalse(DefaultEligibilityAlgorithm
        .isClientSideCacheable(metadata("fast readonly", "dont_cache", 1, 1, true)));
  }

  @Test
  public void nonReadonlyIsNotCacheable() {
    assertFalse(
      DefaultEligibilityAlgorithm.isClientSideCacheable(metadata("write denyoom", "", 1, 1, true)));
  }

  @Test
  public void blockingIsNotCacheable() {
    assertFalse(DefaultEligibilityAlgorithm
        .isClientSideCacheable(metadata("readonly blocking", "", 1, 1, true)));
  }

  @Test
  public void keylessIsNotCacheable() {
    assertFalse(
      DefaultEligibilityAlgorithm.isClientSideCacheable(metadata("readonly", "", 0, 0, false)));
  }

  @Test
  public void legacyKeyMetadataProvesKeyArgument() {
    assertTrue(
      DefaultEligibilityAlgorithm.isClientSideCacheable(metadata("readonly", "", 1, 1, false)));
  }

  @Test
  public void keyNameSpecProvesKeyArgumentWithoutLegacyMetadata() {
    // movablekeys commands report firstKey == 0 but still name keys via key specs
    assertTrue(DefaultEligibilityAlgorithm
        .isClientSideCacheable(metadata("readonly movablekeys", "", 0, 0, true)));
  }

  @Test
  public void nondeterministicOutputIsNotCacheable() {
    assertFalse(DefaultEligibilityAlgorithm
        .isClientSideCacheable(metadata("readonly", "nondeterministic_output", 1, 1, true)));
  }

  @Test
  public void scriptRunnerIsNotCacheable() {
    assertFalse(DefaultEligibilityAlgorithm
        .isClientSideCacheable(metadata("readonly script_runner", "", 0, 0, true)));
  }

  /** Well-known alignment cases, resolved over the real generated metadata table. */
  @Test
  public void alignmentCasesOverGeneratedMetadata() {
    CacheabilityResolver resolver = new CacheabilityResolver(
        CommandMetadataResolverFactory.defaultResolver());
    assertTrue(resolver.isEligible(new CommandArguments(Command.GET)));
    assertFalse(resolver.isEligible(new CommandArguments(Command.KEYS))); // no key-name argument
    assertFalse(resolver.isEligible(new CommandArguments(Command.XPENDING))); // nondeterministic_output
    assertFalse(resolver.isEligible(new CommandArguments(Command.EVAL_RO))); // script_runner
    assertFalse(resolver.isEligible(new CommandArguments(Command.EVALSHA_RO))); // script_runner
    assertFalse(resolver.isEligible(new CommandArguments(Command.FCALL_RO))); // script_runner
    assertFalse(resolver.isEligible(new CommandArguments(Command.XREADGROUP))); // not readonly
    assertFalse(resolver.isEligible(new CommandArguments(Command.XREAD))); // blocking
  }

  /** Server metadata says TOUCH and VRANDMEMBER are cacheable; the built-in fixes deny them. */
  @Test
  public void knownServerMetadataFixesWinOverMetadata() {
    CacheabilityResolver resolver = new CacheabilityResolver(
        CommandMetadataResolverFactory.defaultResolver());
    assertFalse(resolver.isEligible(new CommandArguments(Command.TOUCH)));
    assertFalse(resolver.isEligible(new CommandArguments(Command.VRANDMEMBER)));
  }

  @Test
  public void intentNarrowsTheMetadataVerdict() {
    // TOUCH is already denied by the metadata fix; GET is denied despite a cacheable verdict
    Cacheable cacheable = new CacheabilityResolver(CommandMetadataResolverFactory.defaultResolver())
        .withIntent((command, keys) -> command != Command.TOUCH && command != Command.GET);

    assertFalse(cacheable.isCacheable(Command.TOUCH, Collections.emptyList()));
    assertFalse(cacheable.isCacheable(Command.GET, Collections.emptyList()));
    // commands the intent allows keep their metadata verdict
    assertTrue(cacheable.isCacheable(Command.MGET, Collections.emptyList()));
  }

  /** Commands without metadata get no verdict, so lookups on them fail closed. */
  @Test
  public void commandsWithoutMetadataGetNoVerdict() {
    CommandMetadataResolver metadataResolver = CommandMetadataResolverFactory.defaultResolver();
    assertNull(metadataResolver.resolve(new CommandArguments(Command.SENTINEL)));
    assertFalse(new CacheabilityResolver(metadataResolver)
        .isEligible(new CommandArguments(Command.SENTINEL)));
  }

  /** Commands with no verdict fail closed at lookup time. */
  @Test
  public void unknownCommandFailsClosed() {
    Cacheable cacheable = new CacheabilityResolver(
        CommandMetadataResolverFactory.defaultResolver());
    ProtocolCommand unknown = () -> SafeEncoder.encode("NO.SUCH.COMMAND");
    assertFalse(cacheable.isCacheable(unknown, Collections.emptyList()));
    // and again, exercising the warn-once path
    assertFalse(cacheable.isCacheable(unknown, Collections.emptyList()));
  }

  /** A cacheable subcommand of a container command is evaluated as eligible. */
  @Test
  public void cacheableSubcommandIsEligible() {
    CommandMetadataResolver metadataResolver = CommandMetadataResolverFactory.defaultResolver();
    // eligible by the metadata rules, resolved by their container command and subcommand
    assertTrue(DefaultEligibilityAlgorithm.isClientSideCacheable(
      metadataResolver.resolve(new CommandArguments(Command.MEMORY).add(Keyword.USAGE))));
    assertTrue(DefaultEligibilityAlgorithm.isClientSideCacheable(
      metadataResolver.resolve(new CommandArguments(Command.XINFO).add(Keyword.GROUPS))));
  }

  /**
   * The metadata resolves a container subcommand by its command and subcommand, and the eligibility
   * rules judge it. That holds for a user-defined {@link ProtocolCommand} as well, whatever the
   * case of its name. A {@code PARENT|CHILD} name is no command and has no verdict.
   */
  @Test
  public void subcommandsAreJudgedByCommandAndSubcommand() {
    CommandMetadataResolver metadataResolver = CommandMetadataResolverFactory.defaultResolver();
    assertTrue(DefaultEligibilityAlgorithm.isClientSideCacheable(
      metadataResolver.resolve(new CommandArguments(Command.XINFO).add(Keyword.STREAM))));
    assertTrue(DefaultEligibilityAlgorithm.isClientSideCacheable(
      metadataResolver.resolve(new CommandArguments(Command.MEMORY).add(Keyword.USAGE))));
    // nondeterministic_output sibling stays ineligible
    assertFalse(DefaultEligibilityAlgorithm.isClientSideCacheable(
      metadataResolver.resolve(new CommandArguments(Command.XINFO).add(Keyword.CONSUMERS))));

    Cacheable resolver = new CacheabilityResolver(metadataResolver);
    assertTrue(resolver.isCacheable(new CommandObject<>(
        new CommandArguments(Command.XINFO).add(Keyword.STREAM).key("k"), BuilderFactory.STRING)));
    // a user-defined ProtocolCommand is no constant of Jedis: the metadata finds it by its name
    ProtocolCommand customXinfo = () -> SafeEncoder.encode("xinfo");
    assertTrue(resolver.isCacheable(new CommandObject<>(
        new CommandArguments(customXinfo).add(Keyword.STREAM).key("k"), BuilderFactory.STRING)));
    assertFalse(resolver.isCacheable(new CommandObject<>(
        new CommandArguments(customXinfo).add(Keyword.CONSUMERS).key("k"), BuilderFactory.STRING)));
    // without the subcommand the container's own verdict applies
    assertFalse(resolver.isCacheable(customXinfo, Collections.emptyList()));
    ProtocolCommand pipeCommand = () -> SafeEncoder.encode("XINFO|STREAM");
    assertFalse(resolver.isCacheable(pipeCommand, Collections.emptyList()));
  }

  private static CacheKey<?> cacheKey(redis.clients.jedis.CommandArguments args) {
    return new CacheKey<>(new CommandObject<>(args, redis.clients.jedis.BuilderFactory.STRING));
  }

  private static boolean isCacheable(Cacheable cacheable, CacheKey<?> cacheKey) {
    // what AbstractCache does: the command object carries the command and its subcommand
    return cacheable.isCacheable(cacheKey.getCommandObject());
  }

  /** Container subcommands are judged by their own metadata. */
  @Test
  public void containerSubcommandsResolveViaFullCommand() {
    CacheabilityResolver resolver = new CacheabilityResolver(
        CommandMetadataResolverFactory.defaultResolver());
    redis.clients.jedis.Protocol.Keyword stream = redis.clients.jedis.Protocol.Keyword.STREAM;
    redis.clients.jedis.Protocol.Keyword groups = redis.clients.jedis.Protocol.Keyword.GROUPS;
    redis.clients.jedis.Protocol.Keyword consumers = redis.clients.jedis.Protocol.Keyword.CONSUMERS;
    redis.clients.jedis.Protocol.Keyword usage = redis.clients.jedis.Protocol.Keyword.USAGE;

    assertTrue(
      isCacheable(resolver, cacheKey(new CommandArguments(Command.XINFO).add(stream).key("k"))));
    assertTrue(
      isCacheable(resolver, cacheKey(new CommandArguments(Command.XINFO).add(groups).key("k"))));
    assertTrue(
      isCacheable(resolver, cacheKey(new CommandArguments(Command.MEMORY).add(usage).key("k"))));
    // nondeterministic sibling stays denied
    assertFalse(isCacheable(resolver,
      cacheKey(new CommandArguments(Command.XINFO).add(consumers).key("k").add("g"))));
    // and the cached-verdict path returns the same answer
    assertTrue(
      isCacheable(resolver, cacheKey(new CommandArguments(Command.XINFO).add(stream).key("k"))));
    // an argument that names no subcommand leaves the container to answer, which is not cacheable
    assertFalse(
      isCacheable(resolver, cacheKey(new CommandArguments(Command.XINFO).add("NOSUCH").key("k"))));
  }

  /** An intent that denies a container command denies its subcommands as well, and nothing else. */
  @Test
  public void intentOnAContainerCoversItsSubcommands() {
    CacheabilityResolver containerDenied = new CacheabilityResolver(
        CommandMetadataResolverFactory.defaultResolver())
            .withIntent((command, keys) -> command != Command.XINFO);
    assertFalse(isCacheable(containerDenied,
      cacheKey(new CommandArguments(Command.XINFO).add(Keyword.STREAM).key("k"))));
    assertFalse(isCacheable(containerDenied,
      cacheKey(new CommandArguments(Command.XINFO).add(Keyword.GROUPS).key("k"))));
    // another container keeps the verdicts of its subcommands
    assertTrue(isCacheable(containerDenied,
      cacheKey(new CommandArguments(Command.MEMORY).add(Keyword.USAGE).key("k"))));
  }

  /** Commands that are no container commands keep the fast per-command verdict. */
  @Test
  public void nonContainerCommandsKeepVerdictThroughCacheKeyPath() {
    CacheabilityResolver resolver = new CacheabilityResolver(
        CommandMetadataResolverFactory.defaultResolver());
    assertTrue(isCacheable(resolver, cacheKey(new CommandArguments(Command.GET).key("k"))));
    assertFalse(
      isCacheable(resolver, cacheKey(new CommandArguments(Command.SET).key("k").add("v"))));
  }

  /**
   * The container subcommands known to be cacheable are cached through their command builders: each
   * is judged by its own metadata because its builder sends the subcommand right after the command.
   * Other subcommands are not looked at.
   */
  @Test
  public void cacheableSubcommandsAreCachedThroughTheirCommandBuilders() {
    CommandObjects objects = new CommandObjects(RedisProtocol.RESP3);
    Map<String, CommandObject<?>> builders = new TreeMap<>();
    builders.put("MEMORY USAGE", objects.memoryUsage("k"));
    builders.put("XINFO GROUPS", objects.xinfoGroups("k"));
    builders.put("XINFO STREAM", objects.xinfoStream("k"));

    // each listed builder really sends its subcommand after the command, so it is cached as listed
    CacheabilityResolver resolver = new CacheabilityResolver(
        CommandMetadataResolverFactory.defaultResolver());
    for (Map.Entry<String, CommandObject<?>> entry : builders.entrySet()) {
      CommandArguments arguments = entry.getValue().getArguments();
      assertEquals(entry.getKey(), SafeEncoder.encode(arguments.getCommand().getRaw()) + " "
          + SafeEncoder.encode(arguments.get(1).getRaw()));
      assertTrue(resolver.isCacheable(entry.getValue()), entry.getKey() + " is not cacheable");
    }
  }

  /**
   * A record the resolver has not handed out before is judged when it is resolved: here every call
   * resolves a new record, more of them than verdicts are kept.
   */
  @Test
  public void recordsFirstResolvedLaterAreJudged() {
    CommandMetadataResolver defaults = CommandMetadataResolverFactory.defaultResolver();
    CommandMetadataResolver freshRecords = new CommandMetadataResolver() {
      @Override
      public CommandMetadata resolve(CommandArguments args) {
        CommandMetadata metadata = defaults.resolve(args);
        return metadata == null ? null : metadata.toBuilder().build();
      }
    };
    CacheabilityResolver resolver = new CacheabilityResolver(freshRecords);

    CommandArguments get = new CommandArguments(Command.GET).key("k");
    CommandArguments mget = new CommandArguments(Command.MGET).key("k");
    CommandArguments set = new CommandArguments(Command.SET).key("k").add("v");
    CommandArguments xinfoStream = new CommandArguments(Command.XINFO).add(Keyword.STREAM).key("k");
    CommandArguments memoryUsage = new CommandArguments(Command.MEMORY).add(Keyword.USAGE).key("k");
    for (int i = 0; i <= DefaultEligibilityAlgorithm.MAX_KEPT_VERDICTS / 4; i++) {
      assertTrue(resolver.isEligible(get));
      assertTrue(resolver.isEligible(xinfoStream));
      assertFalse(resolver.isEligible(set));
      assertTrue(resolver.isEligible(mget));
      assertTrue(resolver.isEligible(memoryUsage));
    }
  }

  /** The verdict belongs to the record, so a command is judged anew once its record is replaced. */
  @Test
  public void verdictFollowsTheRecordTheResolverAnswersWith() {
    CommandMetadata cacheableGet = CommandMetadata.builder("GET").flags("readonly")
        .keyPositions(1, 1, 1).build();
    AtomicReference<CommandMetadataResolver> current = new AtomicReference<>(
        CommandMetadataResolverFactory.of());
    CommandMetadataResolver changing = new CommandMetadataResolver() {
      @Override
      public CommandMetadata resolve(CommandArguments args) {
        return current.get().resolve(args);
      }
    };
    CacheabilityResolver resolver = new CacheabilityResolver(changing);
    CommandArguments get = new CommandArguments(Command.GET).key("k");

    // unknown when the policy is created
    assertFalse(resolver.isEligible(get));
    current.set(CommandMetadataResolverFactory.of(cacheableGet));
    assertTrue(resolver.isEligible(get));
    current.set(
      CommandMetadataResolverFactory.of(cacheableGet.toBuilder().tips("dont_cache").build()));
    assertFalse(resolver.isEligible(get));
  }

  /** SORT_RO replies depend on BY/GET pattern keys that invalidation cannot track. */
  @Test
  public void sortRoDeniedByMetadataFix() {
    Cacheable resolver = new CacheabilityResolver(CommandMetadataResolverFactory.defaultResolver());
    assertFalse(resolver.isCacheable(Command.SORT_RO, Collections.emptyList()));
  }

  /** A configured algorithm replaces the built-in rules and sees the record and the invocation. */
  @Test
  public void customAlgorithmDecidesByTheRecordAndTheInvocation() {
    CommandMetadataResolver defaults = CommandMetadataResolverFactory.defaultResolver();
    AtomicReference<CommandMetadata> seen = new AtomicReference<>();
    CacheabilityResolver resolver = new CacheabilityResolver(defaults)
        .withEligibilityAlgorithm((metadata, arguments) -> {
          seen.set(metadata);
          return arguments.getKeys().contains("hot");
        });

    CommandArguments hotGet = new CommandArguments(Command.GET).key("hot");
    assertTrue(resolver.isEligible(hotGet));
    assertSame(defaults.resolve(hotGet), seen.get());
    assertFalse(resolver.isEligible(new CommandArguments(Command.GET).key("cold")));
    // the built-in rules no longer run: a write is eligible when the algorithm says so
    assertTrue(resolver.isEligible(new CommandArguments(Command.SET).key("hot").add("v")));

    CommandArguments xinfoStream = new CommandArguments(Command.XINFO).add(Keyword.STREAM)
        .key("hot");
    assertTrue(resolver.isEligible(xinfoStream));
    assertSame(defaults.resolve(xinfoStream), seen.get()); // the record of the subcommand
  }

  /** The policy keeps no verdict of its own: an algorithm may decide by the invocation. */
  @Test
  public void customAlgorithmIsAskedOnEveryCall() {
    AtomicInteger asked = new AtomicInteger();
    CacheabilityResolver resolver = new CacheabilityResolver(
        CommandMetadataResolverFactory.defaultResolver())
            .withEligibilityAlgorithm((metadata, arguments) -> asked.incrementAndGet() % 2 == 1);
    CommandArguments get = new CommandArguments(Command.GET).key("k");

    assertTrue(resolver.isEligible(get));
    assertFalse(resolver.isEligible(get));
    assertTrue(resolver.isEligible(get));
    assertEquals(3, asked.get());
  }

  @Test
  public void commandWithoutMetadataIsNotPassedToTheAlgorithm() {
    AtomicInteger asked = new AtomicInteger();
    Cacheable resolver = new CacheabilityResolver(CommandMetadataResolverFactory.of())
        .withEligibilityAlgorithm((metadata, arguments) -> {
          asked.incrementAndGet();
          return true;
        });

    assertFalse(resolver.isCacheable(
      new CommandObject<>(new CommandArguments(Command.GET).key("k"), BuilderFactory.STRING)));
    assertEquals(0, asked.get());
  }

  @Test
  public void intentNarrowsACustomAlgorithm() {
    Cacheable resolver = new CacheabilityResolver(CommandMetadataResolverFactory.defaultResolver())
        .withEligibilityAlgorithm((metadata, arguments) -> true)
        .withIntent((command, keys) -> command != Command.GET);

    assertFalse(resolver.isCacheable(
      new CommandObject<>(new CommandArguments(Command.GET).key("k"), BuilderFactory.STRING)));
    assertTrue(resolver.isCacheable(new CommandObject<>(
        new CommandArguments(Command.SET).key("k").add("v"), BuilderFactory.STRING)));
  }

  @Test
  public void customAlgorithmIsKeptOverAnotherMetadataSource() {
    CacheabilityResolver resolver = new CacheabilityResolver(
        CommandMetadataResolverFactory.defaultResolver())
            .withEligibilityAlgorithm((metadata, arguments) -> true);
    CacheabilityResolver rebound = resolver.withMetadataResolver(CommandMetadataResolverFactory
        .of(CommandMetadata.builder("SET").flags("write").keyPositions(1, 1, 1).build()));

    assertTrue(rebound.isEligible(new CommandArguments(Command.SET).key("k").add("v")));
    // unknown to the new source: fails closed whatever the algorithm would say
    assertFalse(rebound.isEligible(new CommandArguments(Command.GET).key("k")));
    // no algorithm given: the policy is unchanged
    assertSame(resolver, resolver.withEligibilityAlgorithm(null));
  }

  @Test
  public void nullMetadataResolverRejected() {
    assertThrows(NullPointerException.class, () -> new CacheabilityResolver(null));
    // no intent behaves like the default policy
    Cacheable cacheable = new CacheabilityResolver(CommandMetadataResolverFactory.defaultResolver())
        .withIntent(null);
    assertTrue(cacheable.isCacheable(Command.GET, Collections.emptyList()));
  }
}
