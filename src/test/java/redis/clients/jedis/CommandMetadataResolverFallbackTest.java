package redis.clients.jedis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import redis.clients.jedis.Protocol.Command;
import redis.clients.jedis.Protocol.Keyword;
import redis.clients.jedis.args.Rawable;
import redis.clients.jedis.commands.ProtocolCommand;
import redis.clients.jedis.util.SafeEncoder;

public class CommandMetadataResolverFallbackTest {

  private static CommandMetadata metadata(String name, String flag) {
    return new CommandMetadata(name, new HashSet<>(Collections.singletonList(flag)),
        Collections.emptySet(), 1, 1, 1, true);
  }

  private static CommandMetadata container(String name, String... subcommands) {
    CommandMetadata container = metadata(name, "readonly");
    for (String subcommand : subcommands) {
      container.addSubcommand(metadata(subcommand, "readonly"));
    }
    return container;
  }

  private static CommandMetadataResolver resolver(CommandMetadata... entries) {
    Map<Rawable, CommandMetadata> tree = new LinkedHashMap<>();
    for (CommandMetadata entry : entries) {
      tree.put(entry.getName(), entry);
    }
    return new CommandMetadataResolver() {
      @Override
      public CommandMetadata resolve(CommandArguments args) {
        CommandMetadata metadata = tree.get(CommandName.of(args.getCommand()));
        if (metadata == null || args.size() < 2) {
          return metadata;
        }
        CommandMetadata subcommand = metadata.getSubcommand(args.get(1));
        return subcommand != null ? subcommand : metadata;
      }

      @Override
      public Collection<CommandMetadata> allCommandMetadata() {
        return tree.values();
      }
    };
  }

  private static ProtocolCommand command(String name) {
    byte[] raw = SafeEncoder.encode(name);
    return () -> raw;
  }

  private static Set<String> names(Collection<CommandMetadata> all) {
    Set<String> names = new HashSet<>();
    for (CommandMetadata metadata : all) {
      names.add(metadata.getName().toString());
    }
    return names;
  }

  @Test
  public void primaryWinsOverTheFallback() {
    CommandMetadata primaryGet = metadata("GET", "write");
    CommandMetadataResolver chained = resolver(primaryGet)
        .withFallback(resolver(metadata("GET", "readonly")));

    assertSame(primaryGet, chained.resolve(new CommandArguments(Command.GET)));
  }

  @Test
  public void unknownCommandsFallThrough() {
    CommandMetadata fallbackHget = metadata("HGET", "readonly");
    CommandMetadataResolver chained = resolver(metadata("GET", "readonly"))
        .withFallback(resolver(fallbackHget));

    assertSame(fallbackHget, chained.resolve(new CommandArguments(Command.HGET)));
    assertNull(chained.resolve(new CommandArguments(command("NO.SUCH.COMMAND"))));
  }

  @Test
  public void allCommandMetadataIsTheUnionWithThePrimaryTakingPrecedence() {
    CommandMetadata primaryGet = metadata("GET", "write");
    CommandMetadataResolver chained = resolver(primaryGet)
        .withFallback(resolver(metadata("GET", "readonly"), metadata("HGET", "readonly")));

    Collection<CommandMetadata> all = chained.allCommandMetadata();
    assertEquals(new HashSet<>(Arrays.asList("GET", "HGET")), names(all));
    assertEquals(2, all.size());
    assertSame(primaryGet,
      all.stream().filter(m -> m.getName().equals(CommandName.of("GET"))).findFirst().get());
  }

  @Test
  public void primaryIsAskedWithTheSubcommandBeforeTheFallback() {
    CommandMetadata primaryXinfo = container("XINFO", "STREAM");
    CommandMetadata fallbackXinfo = container("XINFO", "STREAM", "GROUPS");
    CommandMetadataResolver chained = resolver(primaryXinfo)
        .withFallback(resolver(fallbackXinfo, container("MEMORY", "USAGE")));

    assertSame(primaryXinfo.getSubcommand(Keyword.STREAM),
      chained.resolve(new CommandArguments(Command.XINFO).add(Keyword.STREAM)));
    // a subcommand the primary lacks comes from the fallback, also below a container it knows
    assertSame(fallbackXinfo.getSubcommand(Keyword.GROUPS),
      chained.resolve(new CommandArguments(Command.XINFO).add(Keyword.GROUPS)));
    assertEquals("USAGE", chained.resolve(new CommandArguments(Command.MEMORY).add(Keyword.USAGE))
        .getName().toString());
    // a subcommand neither knows leaves the container to answer
    assertSame(chained.resolve(new CommandArguments(Command.XINFO)),
      chained.resolve(new CommandArguments(Command.XINFO).add(Keyword.CONSUMERS)));
  }

  @Test
  public void allCommandMetadataMergesTheTwoTreesSubcommandBySubcommand() {
    CommandMetadata primaryXinfo = container("XINFO", "STREAM");
    CommandMetadata fallbackXinfo = container("XINFO", "STREAM", "GROUPS");
    CommandMetadataResolver chained = resolver(primaryXinfo)
        .withFallback(resolver(fallbackXinfo, container("MEMORY", "USAGE")));

    Collection<CommandMetadata> all = chained.allCommandMetadata();
    assertEquals(new HashSet<>(Arrays.asList("XINFO", "MEMORY")), names(all));
    CommandMetadata xinfo = all.stream().filter(m -> m.getName().equals(CommandName.of("XINFO")))
        .findFirst().get();
    assertEquals(new HashSet<>(Arrays.asList("STREAM", "GROUPS")), names(xinfo.getSubcommands()));
    // the listed records are the ones resolve returns
    assertSame(xinfo, chained.resolve(new CommandArguments(Command.XINFO)));
    assertSame(chained.resolve(new CommandArguments(Command.XINFO).add(Keyword.STREAM)),
      xinfo.getSubcommand(Keyword.STREAM));
    assertSame(chained.resolve(new CommandArguments(Command.XINFO).add(Keyword.GROUPS)),
      xinfo.getSubcommand(Keyword.GROUPS));
    // the primary's own record is left as it was
    assertEquals(1, primaryXinfo.getSubcommands().size());
  }

  @Test
  public void primaryRecordsAreListedAsTheyAreWhenTheFallbackAddsNothingBelowThem() {
    CommandMetadata primaryXinfo = container("XINFO", "STREAM", "GROUPS");
    CommandMetadata primaryGet = metadata("GET", "write");
    CommandMetadataResolver chained = resolver(primaryXinfo, primaryGet)
        .withFallback(resolver(container("XINFO", "STREAM"), metadata("GET", "readonly")));

    assertSame(primaryXinfo, chained.resolve(new CommandArguments(Command.XINFO)));
    assertTrue(chained.allCommandMetadata().contains(primaryXinfo));
    assertTrue(chained.allCommandMetadata().contains(primaryGet));
  }

  @Test
  public void fallbacksChain() {
    CommandMetadataResolver chained = resolver(metadata("GET", "readonly"))
        .withFallback(resolver(metadata("HGET", "readonly")))
        .withFallback(resolver(metadata("LLEN", "readonly")));

    assertEquals("GET", chained.resolve(new CommandArguments(Command.GET)).getName().toString());
    assertEquals("HGET", chained.resolve(new CommandArguments(Command.HGET)).getName().toString());
    assertEquals("LLEN", chained.resolve(new CommandArguments(Command.LLEN)).getName().toString());
  }

  @Test
  public void nullFallbackIsRejected() {
    assertThrows(IllegalArgumentException.class,
      () -> resolver(metadata("GET", "readonly")).withFallback(null));
  }

  @Test
  public void namesAreMatchedIgnoringCaseBeforeTheFallbackIsAsked() {
    CommandMetadata primaryGet = CommandMetadata.builder("GET").flags("write").build();
    CommandMetadata fallbackGet = CommandMetadata.builder("GET").flags("readonly").build();
    CommandMetadataResolver resolver = CommandMetadataResolverFactory.of(primaryGet)
        .withFallback(CommandMetadataResolverFactory.of(fallbackGet));

    // a differently cased name is found in the first resolver, not handed to the fallback
    assertSame(primaryGet, resolver.resolve(new CommandArguments(command("get"))));
    assertSame(primaryGet, resolver.resolve(new CommandArguments(command("Get"))));
    CommandMetadataResolver defaults = CommandMetadataResolverFactory.defaultResolver();
    assertNotNull(defaults.resolve(new CommandArguments(command("get"))));
    assertEquals("USAGE",
      defaults.resolve(new CommandArguments(command("memory")).add(command("usage"))).getName()
          .toString());
    assertNull(resolver.resolve(new CommandArguments(command("nosuchcommand"))));
  }
}
