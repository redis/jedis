package redis.clients.jedis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import redis.clients.jedis.Protocol.Command;
import redis.clients.jedis.Protocol.Keyword;
import redis.clients.jedis.args.Rawable;
import redis.clients.jedis.bloom.RedisBloomProtocol.BloomFilterCommand;
import redis.clients.jedis.bloom.RedisBloomProtocol.CountMinSketchCommand;
import redis.clients.jedis.bloom.RedisBloomProtocol.CuckooFilterCommand;
import redis.clients.jedis.bloom.RedisBloomProtocol.TDigestCommand;
import redis.clients.jedis.bloom.RedisBloomProtocol.TopKCommand;
import redis.clients.jedis.commands.ProtocolCommand;
import redis.clients.jedis.json.JsonProtocol.JsonCommand;
import redis.clients.jedis.search.SearchProtocol.SearchCommand;
import redis.clients.jedis.timeseries.TimeSeriesProtocol.TimeSeriesCommand;
import redis.clients.jedis.util.SafeEncoder;

public class MetadataResolverTest {

  @Test
  public void resolvesGeneratedMetadata() {
    MetadataResolver resolver = new MetadataResolver();
    CommandMetadata get = resolver.resolve(new CommandArguments(Command.GET));
    assertNotNull(get);
    assertTrue(get.hasFlag("readonly"));
    assertFalse(get.hasFlag("write"));
    assertEquals(1, get.getFirstKey());
  }

  @Test
  public void resolvesContainerSubcommandsByCommandAndSubcommand() {
    MetadataResolver resolver = new MetadataResolver();
    CommandMetadata usage = resolver
        .resolve(new CommandArguments(Command.MEMORY).add(Keyword.USAGE));
    assertNotNull(usage);
    assertEquals("USAGE", usage.getName().toString());
    assertTrue(usage.hasFlag("readonly"));
    assertTrue(
      resolver.resolve(new CommandArguments(Command.MEMORY)).getSubcommands().contains(usage));
  }

  /** Fixes only add tips; the server-provided flags, tips, and key metadata are respected. */
  @Test
  public void knownServerMetadataFixesAppliedAsLaterStep() {
    MetadataResolver resolver = new MetadataResolver();

    CommandMetadata touch = resolver.resolve(new CommandArguments(Command.TOUCH));
    assertTrue(touch.hasTip("dont_cache")); // added by the fix
    assertTrue(touch.hasFlag("readonly")); // server metadata retained
    assertTrue(touch.hasFlag("fast"));
    assertTrue(touch.hasTip("request_policy:multi_shard"));

    CommandMetadata vrandmember = resolver.resolve(new CommandArguments(Command.VRANDMEMBER));
    assertTrue(vrandmember.hasTip("nondeterministic_output"));
    assertTrue(vrandmember.hasFlag("readonly"));
    assertTrue(vrandmember.hasFlag("module"));
  }

  /** The argument after a container command resolves the metadata of the subcommand it names. */
  @Test
  public void resolvesContainerSubcommandsFromTheArgumentAfterTheCommand() {
    MetadataResolver resolver = new MetadataResolver();

    CommandArguments xinfoStream = new CommandArguments(Command.XINFO).add(Keyword.STREAM).key("k");
    CommandMetadata streamInfo = resolver.resolve(xinfoStream);
    assertEquals("STREAM", streamInfo.getName().toString());

    // arguments that hold only the container command resolve the container itself
    CommandMetadata xinfo = resolver.resolve(new CommandArguments(Command.XINFO));
    assertEquals("XINFO", xinfo.getName().toString());
    assertSame(streamInfo, xinfo.getSubcommand(Keyword.STREAM));

    // a command that is no container resolves by its own name, whatever follows it
    CommandArguments get = new CommandArguments(Command.GET).key("some-key");
    assertEquals("GET", resolver.resolve(get).getName().toString());
  }

  @Test
  public void unknownCommandResolvesToNull() {
    assertNull(new MetadataResolver()
        .resolve(new CommandArguments(() -> SafeEncoder.encode("NO.SUCH.COMMAND"))));
  }

  /**
   * The constants of Jedis are table keys as they are. A command in any other form, such as one the
   * application defines, is found by its name, whatever its case.
   */
  @Test
  public void customCommandsResolveByNameIgnoringCase() {
    MetadataResolver resolver = new MetadataResolver();

    CommandMetadata get = resolver.resolve(new CommandArguments(Command.GET));
    assertSame(get, resolver.resolve(new CommandArguments(() -> SafeEncoder.encode("GET"))));
    assertSame(get, resolver.resolve(new CommandArguments(() -> SafeEncoder.encode("get"))));
    assertEquals("JSON.GET",
      resolver.resolve(new CommandArguments(JsonCommand.GET)).getName().toString());

    CommandMetadata stream = resolver
        .resolve(new CommandArguments(Command.XINFO).add(Keyword.STREAM));
    assertSame(stream, resolver
        .resolve(new CommandArguments(() -> SafeEncoder.encode("xinfo")).add(Keyword.STREAM)));
    assertSame(stream, resolver.resolve(new CommandArguments(() -> SafeEncoder.encode("xinfo"))
        .add((Rawable) () -> SafeEncoder.encode("Stream"))));
    assertSame(stream, resolver.resolve(new CommandArguments(Command.XINFO).add("stream")));
    // a subcommand Jedis has no keyword constant for
    assertEquals("COUNT-FAILURE-REPORTS",
      resolver.resolve(new CommandArguments(Command.CLUSTER).add("count-failure-reports")).getName()
          .toString());
  }

  @Test
  public void argumentThatNamesNoSubcommandResolvesTheCommand() {
    MetadataResolver resolver = new MetadataResolver();
    // GET is not a container command, and XINFO has no USAGE subcommand
    assertSame(resolver.resolve(new CommandArguments(Command.GET)),
      resolver.resolve(new CommandArguments(Command.GET).add(Keyword.STREAM)));
    assertSame(resolver.resolve(new CommandArguments(Command.XINFO)),
      resolver.resolve(new CommandArguments(Command.XINFO).add(Keyword.USAGE)));
  }

  @Test
  public void nullArgumentsAreRejected() {
    assertThrows(IllegalArgumentException.class, () -> new MetadataResolver().resolve(null));
  }

  @Test
  public void metadataCarriesSetsAndSubcommands() {
    CommandMetadata m = new CommandMetadata("X", new HashMap<String, String>().keySet(), // empty
                                                                                         // set
        java.util.Collections.singleton("dont_cache"), 1, -1, 2, false);
    assertFalse(m.hasFlag("readonly"));
    assertTrue(m.hasTip("dont_cache"));
    assertEquals(-1, m.getLastKey());
    assertEquals(2, m.getStep());
    assertFalse(m.hasKeyNameSpec());

    CommandMetadata sub = new CommandMetadata("Y", java.util.Collections.singleton("readonly"),
        java.util.Collections.emptySet(), 2, 2, 1, true);
    m.addSubcommand(sub);
    assertTrue(m.getSubcommands().contains(sub));
    assertSame(sub, m.getSubcommand(() -> SafeEncoder.encode("Y")));
    assertSame(sub, m.getSubcommand(() -> SafeEncoder.encode("y")));
    assertNull(m.getSubcommand(() -> SafeEncoder.encode("Z")));
  }

  /**
   * Every command Jedis can issue has metadata in the resolver, except the documented gaps. A
   * failure here means a protocol enum gained a command without regenerated metadata.
   */
  @Test
  public void allJedisCommandsAreCoveredByMetadata() {
    // commands the metadata source does not describe; keep in sync with regeneration warnings
    List<String> knownGaps = Collections.singletonList("SENTINEL");

    List<ProtocolCommand[]> protocolEnums = Arrays.asList(Command.values(), JsonCommand.values(),
      SearchCommand.values(), TimeSeriesCommand.values(), BloomFilterCommand.values(),
      CuckooFilterCommand.values(), CountMinSketchCommand.values(), TopKCommand.values(),
      TDigestCommand.values());
    MetadataResolver resolver = new MetadataResolver();
    List<String> missing = new ArrayList<>();
    for (ProtocolCommand[] values : protocolEnums) {
      for (ProtocolCommand command : values) {
        String name = SafeEncoder.encode(command.getRaw());
        if (resolver.resolve(new CommandArguments(command)) == null && !knownGaps.contains(name)) {
          missing.add(name);
        }
      }
    }
    assertEquals(Collections.emptyList(), missing);
    // keep the gap list honest: remove SENTINEL from it once metadata covers it
    assertNull(resolver.resolve(new CommandArguments(Command.SENTINEL)));
  }

  /**
   * Resolver equivalence: the generated table and a file-backed table parsed from
   * {@code CommandMetadata.json} must carry the same effective metadata for every command, which
   * guarantees the same cacheability decision for both sources.
   */
  @Test
  public void generatedAndFileBackedMetadataAreEquivalent() {
    Map<Rawable, CommandMetadata> generated = BuiltInMetadata.initialize();
    Map<Rawable, CommandMetadata> parsed = MetadataReader
        .read(java.nio.file.Paths.get("CommandMetadata.json"));

    assertEquivalent(generated, parsed, "the command tree");
  }

  private static void assertEquivalent(Map<Rawable, CommandMetadata> generated,
      Map<Rawable, CommandMetadata> parsed, String where) {
    assertEquals(generated.keySet(), parsed.keySet(), "names differ in " + where);
    for (Rawable name : generated.keySet()) {
      CommandMetadata g = generated.get(name);
      CommandMetadata f = parsed.get(name);
      String label = where + " > " + name;
      assertEquals(g.getFlags(), f.getFlags(), "flags differ for " + label);
      assertEquals(g.getTips(), f.getTips(), "tips differ for " + label);
      assertEquals(g.getFirstKey(), f.getFirstKey(), "firstKey differs for " + label);
      assertEquals(g.getLastKey(), f.getLastKey(), "lastKey differs for " + label);
      assertEquals(g.getStep(), f.getStep(), "step differs for " + label);
      assertEquals(g.hasKeyNameSpec(), f.hasKeyNameSpec(), "keySpec evidence differs for " + label);
      assertEquivalent(byName(g), byName(f), label);
    }
  }

  private static Map<Rawable, CommandMetadata> byName(CommandMetadata container) {
    Map<Rawable, CommandMetadata> subcommands = new HashMap<>();
    for (CommandMetadata subcommand : container.getSubcommands()) {
      subcommands.put(subcommand.getName(), subcommand);
    }
    return subcommands;
  }

}
