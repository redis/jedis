package redis.clients.jedis.csc;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import redis.clients.jedis.BuilderFactory;
import redis.clients.jedis.CommandArguments;
import redis.clients.jedis.CommandMetadata;
import redis.clients.jedis.CommandMetadataResolver;
import redis.clients.jedis.CommandMetadataResolverFactory;
import redis.clients.jedis.CommandObject;
import redis.clients.jedis.Protocol.Command;
import redis.clients.jedis.Protocol.Keyword;
import redis.clients.jedis.commands.ProtocolCommand;
import redis.clients.jedis.exceptions.JedisCacheException;
import redis.clients.jedis.util.SafeEncoder;

public class CacheFactoryMetadataResolverTest {

  private static final String CUSTOM_METADATA_JSON = "{\n" //
      + "  \"commands\": {\n" //
      + "    \"GET\": {\"flags\": [\"write\"], \"tips\": [], \"firstKey\": 1, \"lastKey\": 1,\n" //
      + "      \"step\": 1, \"keySpecs\": [{\"flags\": [\"rw\"]}]},\n" //
      + "    \"MGET\": {\"flags\": [\"readonly\", \"fast\"], \"tips\": [], \"firstKey\": 1,\n" //
      + "      \"lastKey\": -1, \"step\": 1, \"keySpecs\": [{\"flags\": [\"ro\"]}]}\n" //
      + "  }\n" //
      + "}\n";

  @TempDir
  Path tempDir;

  private CommandMetadataResolver customResolver() throws IOException {
    Path file = tempDir.resolve("custom-metadata.json");
    Files.write(file, CUSTOM_METADATA_JSON.getBytes(StandardCharsets.UTF_8));
    return CommandMetadataResolverFactory.fromFile(file);
  }

  private static CacheKey<String> cacheKey(ProtocolCommand command) {
    return new CacheKey<>(
        new CommandObject<>(new CommandArguments(command).key("k"), BuilderFactory.STRING));
  }

  private static CacheKey<String> cacheKey(ProtocolCommand command, Keyword subcommand) {
    return new CacheKey<>(new CommandObject<>(
        new CommandArguments(command).add(subcommand).key("k"), BuilderFactory.STRING));
  }

  private static CommandArguments args(ProtocolCommand command) {
    return new CommandArguments(command).key("k");
  }

  private static CommandArguments args(ProtocolCommand command, Keyword subcommand) {
    return new CommandArguments(command).add(subcommand).key("k");
  }

  @Test
  public void resolverDrivesCacheabilityVerdicts() throws IOException {
    Cache cache = new CacheFactory().createCache(CacheConfig.builder().build(), customResolver());

    assertFalse(cache.isCacheable(cacheKey(Command.GET))); // write in the custom metadata
    assertTrue(cache.isCacheable(cacheKey(Command.MGET))); // cacheable read in the custom metadata
    assertFalse(cache.isCacheable(cacheKey(Command.SET))); // unknown: fails closed
  }

  @Test
  public void defaultCacheIsUnaffectedByTheCustomResolver() throws IOException {
    CacheConfig config = CacheConfig.builder().build();
    Cache withResolver = new CacheFactory().createCache(config, customResolver());
    Cache withDefaults = new CacheFactory().createCache(config,
      CommandMetadataResolverFactory.defaultResolver());

    assertFalse(withResolver.isCacheable(cacheKey(Command.GET)));
    assertTrue(withDefaults.isCacheable(cacheKey(Command.GET)));
  }

  @Test
  public void intentStillNarrowsTheResolverVerdicts() throws IOException {
    CacheConfig config = CacheConfig.builder().intent((command, keys) -> command != Command.MGET)
        .build();
    Cache cache = new CacheFactory().createCache(config, customResolver());

    assertFalse(cache.isCacheable(cacheKey(Command.MGET))); // cacheable by metadata, excluded
  }

  @Test
  public void eligibilityAlgorithmJudgesTheRecordsOfTheResolver() throws IOException {
    CacheConfig config = CacheConfig.builder()
        .eligibilityAlgorithm((metadata, arguments) -> metadata.hasFlag("write")).build();
    Cache cache = new CacheFactory().createCache(config, customResolver());

    assertTrue(cache.isCacheable(cacheKey(Command.GET))); // write in the custom metadata
    assertFalse(cache.isCacheable(cacheKey(Command.MGET))); // readonly in the custom metadata
    assertFalse(cache.isCacheable(cacheKey(Command.SET))); // unknown: fails closed
  }

  @Test
  public void metadataFallbackSuppliesMetadataAndTheRulesStillDecide() throws IOException {
    CommandMetadataResolver resolver = customResolver()
        .withFallback(CommandMetadataResolverFactory.defaultResolver());
    Cache cache = new CacheFactory().createCache(CacheConfig.builder().build(), resolver);

    // unknown to the custom metadata: the fallback supplies metadata, the rules judge it
    assertTrue(cache.isCacheable(cacheKey(Command.HGET))); // readonly, keyed
    assertFalse(cache.isCacheable(cacheKey(Command.SET))); // a write stays not cacheable
    // known to the custom metadata: its record wins over the fallback's
    assertFalse(cache.isCacheable(cacheKey(Command.GET)));
  }

  @Test
  public void overrideRecordsCustomizeTheEligibilityDecision() {
    CommandMetadataResolver defaults = CommandMetadataResolverFactory.defaultResolver();
    CommandMetadata getDenied = defaults.resolve(new CommandArguments(Command.GET)).toBuilder()
        .tips("dont_cache").build();
    CommandMetadataResolver resolver = CommandMetadataResolverFactory.of(getDenied)
        .withFallback(defaults);
    Cache cache = new CacheFactory().createCache(CacheConfig.builder().build(), resolver);

    assertFalse(cache.isCacheable(cacheKey(Command.GET))); // corrected by the override record
    assertTrue(cache.isCacheable(cacheKey(Command.HGET))); // untouched default metadata
  }

  /**
   * Sample: a plain command configured through a user resolver in front of the built-in metadata.
   * The user resolver holds one record, derived from the built-in one; every other command is
   * answered by the built-in metadata.
   */
  @Test
  public void plainCommandConfiguredInFrontOfTheBuiltInMetadata() {
    CommandMetadataResolver builtIn = CommandMetadataResolverFactory.defaultResolver();
    CommandMetadata get = builtIn.resolve(args(Command.GET)).toBuilder().tips("dont_cache").build();
    CommandMetadataResolver resolver = CommandMetadataResolverFactory.of(get).withFallback(builtIn);

    assertSame(get, resolver.resolve(args(Command.GET)));
    assertSame(builtIn.resolve(args(Command.MGET)), resolver.resolve(args(Command.MGET)));

    Cache cache = new CacheFactory().createCache(CacheConfig.builder().build(), resolver);
    assertFalse(cache.isCacheable(cacheKey(Command.GET))); // as configured
    assertTrue(cache.isCacheable(cacheKey(Command.MGET))); // built-in
  }

  /**
   * Sample: a container command itself configured, its subcommands left as they are. The record is
   * derived from the built-in one, which carries the built-in subcommand records along, so the
   * subcommands resolve to the very records the built-in metadata holds.
   */
  @Test
  public void containerCommandConfiguredWithoutTouchingItsSubcommands() {
    CommandMetadataResolver builtIn = CommandMetadataResolverFactory.defaultResolver();
    CommandMetadata xinfo = builtIn.resolve(new CommandArguments(Command.XINFO)).toBuilder()
        .flags("stale").build();
    CommandMetadataResolver resolver = CommandMetadataResolverFactory.of(xinfo)
        .withFallback(builtIn);

    // the container answers for itself and for an argument that names none of its subcommands
    assertSame(xinfo, resolver.resolve(new CommandArguments(Command.XINFO)));
    assertSame(xinfo, resolver.resolve(args(Command.XINFO, Keyword.KEYS)));
    assertTrue(resolver.resolve(new CommandArguments(Command.XINFO)).hasFlag("stale"));
    // the subcommands are the built-in records
    assertSame(builtIn.resolve(args(Command.XINFO, Keyword.STREAM)),
      resolver.resolve(args(Command.XINFO, Keyword.STREAM)));
    assertSame(builtIn.resolve(args(Command.XINFO, Keyword.GROUPS)),
      resolver.resolve(args(Command.XINFO, Keyword.GROUPS)));

    Cache cache = new CacheFactory().createCache(CacheConfig.builder().build(), resolver);
    assertTrue(cache.isCacheable(cacheKey(Command.XINFO, Keyword.STREAM)));
    assertTrue(cache.isCacheable(cacheKey(Command.XINFO, Keyword.GROUPS)));
    assertFalse(cache.isCacheable(cacheKey(Command.XINFO, Keyword.CONSUMERS)));

    // not this way: a record that holds no subcommands answers for the whole command, so the
    // built-in subcommands are no longer reached
    CommandMetadata bare = CommandMetadata.builder("XINFO").flags("stale").build();
    CommandMetadataResolver hiding = CommandMetadataResolverFactory.of(bare).withFallback(builtIn);
    assertSame(bare, hiding.resolve(args(Command.XINFO, Keyword.STREAM)));
  }

  /**
   * Sample: one subcommand configured. A subcommand is supplied through the record of its
   * container, so the container record is derived from the built-in one and the corrected
   * subcommand record replaces the built-in one in it; the container itself and the other
   * subcommands stay as the built-in metadata has them.
   */
  @Test
  public void subcommandConfiguredInFrontOfTheBuiltInMetadata() {
    CommandMetadataResolver builtIn = CommandMetadataResolverFactory.defaultResolver();
    CommandMetadata builtInXinfo = builtIn.resolve(new CommandArguments(Command.XINFO));
    CommandMetadata stream = builtInXinfo.getSubcommand(Keyword.STREAM).toBuilder()
        .tips("dont_cache").build();
    CommandMetadata xinfo = builtInXinfo.toBuilder().subcommand(stream).build();
    CommandMetadataResolver resolver = CommandMetadataResolverFactory.of(xinfo)
        .withFallback(builtIn);

    assertSame(stream, resolver.resolve(args(Command.XINFO, Keyword.STREAM)));
    // the other subcommands are the built-in records
    assertSame(builtInXinfo.getSubcommand(Keyword.GROUPS),
      resolver.resolve(args(Command.XINFO, Keyword.GROUPS)));
    // another container is answered by the built-in metadata
    assertSame(builtIn.resolve(args(Command.MEMORY, Keyword.USAGE)),
      resolver.resolve(args(Command.MEMORY, Keyword.USAGE)));

    Cache cache = new CacheFactory().createCache(CacheConfig.builder().build(), resolver);
    assertFalse(cache.isCacheable(cacheKey(Command.XINFO, Keyword.STREAM))); // as configured
    assertTrue(cache.isCacheable(cacheKey(Command.XINFO, Keyword.GROUPS))); // built-in
    assertTrue(cache.isCacheable(cacheKey(Command.MEMORY, Keyword.USAGE))); // built-in
  }

  @Test
  public void overrideRecordCannotBypassTheEligibilityRules() {
    CommandMetadata writeWithKey = CommandMetadata.builder("SET").flags("write")
        .keyPositions(1, 1, 1).build();
    CommandMetadata readWithKey = CommandMetadata.builder("GET").flags("readonly")
        .keyPositions(1, 1, 1).build();
    Cache cache = new CacheFactory().createCache(CacheConfig.builder().build(),
      CommandMetadataResolverFactory.of(writeWithKey, readWithKey));

    assertFalse(cache.isCacheable(cacheKey(Command.SET)));
    assertTrue(cache.isCacheable(cacheKey(Command.GET)));
  }

  @Test
  public void customFactoryReceivesTheConfigBoundToTheResolver() throws IOException {
    AtomicReference<CacheConfig> seen = new AtomicReference<>();
    CacheFactory factory = new CacheFactory() {
      @Override
      public Cache createCache(CacheConfig config, CommandMetadataResolver metadataResolver) {
        seen.set(config);
        return super.createCache(config, metadataResolver);
      }
    };
    CacheConfig config = CacheConfig.builder().maxSize(7).build();
    Cache cache = factory.createCache(config, customResolver());

    assertFalse(cache.isCacheable(cacheKey(Command.GET))); // write in the custom metadata
    assertTrue(cache.isCacheable(cacheKey(Command.MGET)));
    assertTrue(seen.get().getMaxSize() == 7);
    // the config itself keeps the policy over the default metadata
    assertTrue(config.getCacheable().isCacheable(Command.GET, Collections.emptyList()));
  }

  @Test
  public void customCacheableStillWinsOverTheResolver() throws IOException {
    Cacheable cacheNothing = (command, keys) -> false;
    CacheConfig config = CacheConfig.builder().cacheable(cacheNothing).build();
    Cache cache = new CacheFactory().createCache(config, customResolver());

    // current CustomCacheablePolicy behavior: the user-provided Cacheable decides alone
    assertFalse(cache.isCacheable(cacheKey(Command.MGET)));
  }

  @Test
  public void customCacheClassReceivesTheResolverDerivedCacheable() throws IOException {
    CacheConfig config = CacheConfig.builder().cacheClass(TestCache.class).build();
    Cache cache = new CacheFactory().createCache(config, customResolver());

    assertTrue(cache instanceof TestCache);
    assertFalse(cache.isCacheable(cacheKey(Command.GET))); // write in the custom metadata
    assertTrue(cache.isCacheable(cacheKey(Command.MGET)));
  }

  @Test
  public void nullResolverIsRejected() {
    CacheConfig config = CacheConfig.builder().build();
    assertThrows(IllegalArgumentException.class,
      () -> new CacheFactory().createCache(config, null));
  }

  @Test
  public void rawConfigWithoutBuilderIsRejected() throws IOException {
    CommandMetadataResolver resolver = customResolver();
    assertThrows(JedisCacheException.class,
      () -> new CacheFactory().createCache(new CacheConfig(), resolver));
  }

  private static CacheKey<String> cacheKey(ProtocolCommand command, String key) {
    return new CacheKey<>(
        new CommandObject<>(new CommandArguments(command).key(key), BuilderFactory.STRING));
  }

  @Test
  public void intentNarrowsEligibleInvocations() {
    CacheConfig config = CacheConfig.builder()
        .intent((command, keys) -> !keys.contains("session:1")).build();
    Cache cache = new CacheFactory().createCache(config,
      CommandMetadataResolverFactory.defaultResolver());

    assertTrue(cache.isCacheable(cacheKey(Command.GET, "user:1")));
    assertFalse(cache.isCacheable(cacheKey(Command.GET, "session:1")));
  }

  @Test
  public void intentCannotWidenAndIsNotAskedAboutIneligibleCommands() {
    AtomicReference<ProtocolCommand> asked = new AtomicReference<>();
    CacheConfig config = CacheConfig.builder().intent((command, keys) -> {
      asked.set(command);
      return true;
    }).build();
    Cache cache = new CacheFactory().createCache(config,
      CommandMetadataResolverFactory.defaultResolver());

    assertFalse(cache.isCacheable(cacheKey(Command.SET))); // a write stays not cacheable
    assertTrue(asked.get() == null);
  }

  @Test
  public void intentIsKeptForAClientLevelResolver() throws IOException {
    CacheConfig config = CacheConfig.builder()
        .intent((command, keys) -> !keys.contains("session:1")).build();
    Cache cache = new CacheFactory().createCache(config,
      customResolver().withFallback(CommandMetadataResolverFactory.defaultResolver()));

    assertTrue(cache.isCacheable(cacheKey(Command.MGET, "user:1")));
    assertFalse(cache.isCacheable(cacheKey(Command.MGET, "session:1")));
  }

  @Test
  public void intentCannotBeCombinedWithACustomCacheable() {
    assertThrows(IllegalArgumentException.class, () -> CacheConfig.builder()
        .cacheable((command, keys) -> true).intent((command, keys) -> true).build());
  }

  private static ProtocolCommand userCommand(String name) {
    byte[] raw = SafeEncoder.encode(name);
    return () -> raw;
  }

  /** A command Jedis has no enum for is judged by the metadata supplied for it. */
  @Test
  public void overrideRecordMakesACommandWithoutAJedisEnumCacheable() {
    CommandMetadata read = CommandMetadata.builder("MYMODULE.READ").flags("readonly")
        .keyPositions(1, 1, 1).build();
    CommandMetadata write = CommandMetadata.builder("MYMODULE.WRITE").flags("write")
        .keyPositions(1, 1, 1).build();
    CommandMetadataResolver defaults = CommandMetadataResolverFactory.defaultResolver();
    Cache cache = new CacheFactory().createCache(CacheConfig.builder().build(),
      CommandMetadataResolverFactory.of(read, write).withFallback(defaults));

    assertTrue(cache.isCacheable(cacheKey(userCommand("MYMODULE.READ"))));
    assertTrue(cache.isCacheable(cacheKey(userCommand("mymodule.read")))); // by normalized name
    assertFalse(cache.isCacheable(cacheKey(userCommand("MYMODULE.WRITE")))); // rules still apply
    assertFalse(cache.isCacheable(cacheKey(userCommand("MYMODULE.OTHER")))); // no metadata
    // the same command supplied through the fallback
    Cache viaFallback = new CacheFactory().createCache(CacheConfig.builder().build(),
      defaults.withFallback(CommandMetadataResolverFactory.of(read)));
    assertTrue(viaFallback.isCacheable(cacheKey(userCommand("MYMODULE.READ"))));
  }

  /** A user-defined command object is judged by its name. */
  @Test
  public void userDefinedCommandObjectIsJudgedByItsName() {
    CommandMetadataResolver defaults = CommandMetadataResolverFactory.defaultResolver();
    Cache cache = new CacheFactory().createCache(CacheConfig.builder().build(), defaults);
    assertTrue(cache.isCacheable(cacheKey(userCommand("GET"))));
    assertFalse(cache.isCacheable(cacheKey(userCommand("SET"))));
  }
}
