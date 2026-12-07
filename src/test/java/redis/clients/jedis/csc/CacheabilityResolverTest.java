package redis.clients.jedis.csc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Collections;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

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
      CacheabilityResolver.isClientSideCacheable(metadata("fast readonly", "", 1, 1, true)));
  }

  @Test
  public void dontCacheTipWinsOverEverything() {
    assertFalse(CacheabilityResolver
        .isClientSideCacheable(metadata("fast readonly", "dont_cache", 1, 1, true)));
  }

  @Test
  public void nonReadonlyIsNotCacheable() {
    assertFalse(
      CacheabilityResolver.isClientSideCacheable(metadata("write denyoom", "", 1, 1, true)));
  }

  @Test
  public void blockingIsNotCacheable() {
    assertFalse(
      CacheabilityResolver.isClientSideCacheable(metadata("readonly blocking", "", 1, 1, true)));
  }

  @Test
  public void keylessIsNotCacheable() {
    assertFalse(CacheabilityResolver.isClientSideCacheable(metadata("readonly", "", 0, 0, false)));
  }

  @Test
  public void legacyKeyMetadataProvesKeyArgument() {
    assertTrue(CacheabilityResolver.isClientSideCacheable(metadata("readonly", "", 1, 1, false)));
  }

  @Test
  public void keyNameSpecProvesKeyArgumentWithoutLegacyMetadata() {
    // movablekeys commands report firstKey == 0 but still name keys via key specs
    assertTrue(
      CacheabilityResolver.isClientSideCacheable(metadata("readonly movablekeys", "", 0, 0, true)));
  }

  @Test
  public void nondeterministicOutputIsNotCacheable() {
    assertFalse(CacheabilityResolver
        .isClientSideCacheable(metadata("readonly", "nondeterministic_output", 1, 1, true)));
  }

  @Test
  public void scriptRunnerIsNotCacheable() {
    assertFalse(CacheabilityResolver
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
  public void overridesWinOverFixesAndMetadata() {
    Set<ProtocolCommand> overrides = new HashSet<>();
    overrides.add(Command.TOUCH); // already denied by the metadata fix; stays denied
    overrides.add(Command.GET); // excluded despite a cacheable metadata verdict
    Cacheable cacheable = new CacheabilityResolver(CommandMetadataResolverFactory.defaultResolver(),
        overrides);

    assertFalse(cacheable.isCacheable(Command.TOUCH, Collections.emptyList()));
    assertFalse(cacheable.isCacheable(Command.GET, Collections.emptyList()));
    // commands not overridden keep their metadata verdict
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
    assertTrue(CacheabilityResolver.isClientSideCacheable(
      metadataResolver.resolve(new CommandArguments(Command.MEMORY).add(Keyword.USAGE))));
    assertTrue(CacheabilityResolver.isClientSideCacheable(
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
    assertTrue(CacheabilityResolver.isClientSideCacheable(
      metadataResolver.resolve(new CommandArguments(Command.XINFO).add(Keyword.STREAM))));
    assertTrue(CacheabilityResolver.isClientSideCacheable(
      metadataResolver.resolve(new CommandArguments(Command.MEMORY).add(Keyword.USAGE))));
    // nondeterministic_output sibling stays ineligible
    assertFalse(CacheabilityResolver.isClientSideCacheable(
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

  /**
   * Excluding a container command excludes its subcommands as well, and nothing else. A
   * {@code PARENT|CHILD} name is no command, so it excludes nothing.
   */
  @Test
  public void excludingAContainerExcludesItsSubcommands() {
    CacheabilityResolver containerExcluded = new CacheabilityResolver(
        CommandMetadataResolverFactory.defaultResolver(), Collections.singleton(Command.XINFO));
    assertFalse(isCacheable(containerExcluded,
      cacheKey(new CommandArguments(Command.XINFO).add(Keyword.STREAM).key("k"))));
    assertFalse(isCacheable(containerExcluded,
      cacheKey(new CommandArguments(Command.XINFO).add(Keyword.GROUPS).key("k"))));
    // another container keeps the verdicts of its subcommands
    assertTrue(isCacheable(containerExcluded,
      cacheKey(new CommandArguments(Command.MEMORY).add(Keyword.USAGE).key("k"))));

    ProtocolCommand pipeNamed = () -> SafeEncoder.encode("XINFO|STREAM");
    CacheabilityResolver pipeNameExcluded = new CacheabilityResolver(
        CommandMetadataResolverFactory.defaultResolver(), Collections.singleton(pipeNamed));
    assertTrue(isCacheable(pipeNameExcluded,
      cacheKey(new CommandArguments(Command.XINFO).add(Keyword.STREAM).key("k"))));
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

  /** The metadata finds an excluded command by its name, so custom ProtocolCommands work. */
  @Test
  public void exclusionsWorkForCustomProtocolCommandInstances() {
    ProtocolCommand rawGet = () -> SafeEncoder.encode("GET");
    Cacheable cacheable = new CacheabilityResolver(CommandMetadataResolverFactory.defaultResolver(),
        Collections.singleton(rawGet));
    assertFalse(cacheable.isCacheable(Command.GET, Collections.emptyList()));
    // other commands keep their metadata verdict
    assertTrue(cacheable.isCacheable(Command.MGET, Collections.emptyList()));
  }

  /**
   * Guards the container subcommands the bundled metadata makes cacheable: each is judged by its
   * own metadata because its command builder sends the subcommand right after the command.
   * <p>
   * When regenerated metadata makes another subcommand eligible, this test fails: check that
   * caching it is intended, then add its command builder to the map below.
   */
  @Test
  public void everyCacheableSubcommandIsCachedThroughItsCommandBuilder() {
    CommandObjects objects = new CommandObjects(RedisProtocol.RESP3);
    Map<String, CommandObject<?>> builders = new TreeMap<>();
    builders.put("MEMORY USAGE", objects.memoryUsage("k"));
    builders.put("XINFO GROUPS", objects.xinfoGroups("k"));
    builders.put("XINFO STREAM", objects.xinfoStream("k"));

    CommandMetadataResolver metadataResolver = CommandMetadataResolverFactory.defaultResolver();
    Set<String> cacheableSubcommands = new TreeSet<>();
    for (CommandMetadata metadata : metadataResolver.allCommandMetadata()) {
      for (CommandMetadata subcommand : metadata.getSubcommands()) {
        if (CacheabilityResolver.isClientSideCacheable(subcommand)) {
          cacheableSubcommands.add(metadata.getName() + " " + subcommand.getName());
        }
      }
    }
    assertEquals(builders.keySet(), cacheableSubcommands,
      "the cacheable subcommands in the metadata changed; list the builder of each new one here");

    // each listed builder really sends its subcommand after the command, so it is cached as listed
    CacheabilityResolver resolver = new CacheabilityResolver(metadataResolver);
    for (Map.Entry<String, CommandObject<?>> entry : builders.entrySet()) {
      CommandArguments arguments = entry.getValue().getArguments();
      assertEquals(entry.getKey(), SafeEncoder.encode(arguments.getCommand().getRaw()) + " "
          + SafeEncoder.encode(arguments.get(1).getRaw()));
      assertTrue(resolver.isCacheable(entry.getValue()), entry.getKey() + " is not cacheable");
    }
  }

  /**
   * An exclusion given as a custom ProtocolCommand matches by name whatever its case, so it also
   * excludes the command issued through the Jedis enum.
   */
  @Test
  public void exclusionsMatchCustomProtocolCommandNamesIgnoringCase() {
    ProtocolCommand lowerCaseGet = () -> SafeEncoder.encode("get");
    ProtocolCommand mixedCaseXinfo = () -> SafeEncoder.encode("Xinfo");
    CacheabilityResolver resolver = new CacheabilityResolver(
        CommandMetadataResolverFactory.defaultResolver(),
        new java.util.HashSet<>(java.util.Arrays.asList(lowerCaseGet, mixedCaseXinfo)));

    assertFalse(resolver.isCacheable(Command.GET, Collections.emptyList()));
    assertFalse(isCacheable(resolver, cacheKey(new CommandArguments(Command.GET).key("k"))));
    assertFalse(isCacheable(resolver,
      cacheKey(new CommandArguments(Command.XINFO).add(Keyword.STREAM).key("k"))));
    // commands not excluded keep their metadata verdict
    assertTrue(resolver.isCacheable(Command.MGET, Collections.emptyList()));
    assertTrue(isCacheable(resolver,
      cacheKey(new CommandArguments(Command.MEMORY).add(Keyword.USAGE).key("k"))));
  }

  /** SORT_RO replies depend on BY/GET pattern keys that invalidation cannot track. */
  @Test
  public void sortRoDeniedByMetadataFix() {
    Cacheable resolver = new CacheabilityResolver(CommandMetadataResolverFactory.defaultResolver());
    assertFalse(resolver.isCacheable(Command.SORT_RO, Collections.emptyList()));
  }

  @Test
  public void nullMetadataResolverRejected() {
    assertThrows(NullPointerException.class, () -> new CacheabilityResolver(null));
    // null overrides means "no overrides" and behaves like the default policy
    Cacheable cacheable = new CacheabilityResolver(CommandMetadataResolverFactory.defaultResolver(),
        null);
    assertTrue(cacheable.isCacheable(Command.GET, Collections.emptyList()));
  }
}
