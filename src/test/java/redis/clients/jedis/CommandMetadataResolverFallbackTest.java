package redis.clients.jedis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;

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
    return resolver(tree);
  }

  // over the given map as it is, so records put into it later are resolved from then on
  private static CommandMetadataResolver resolver(Map<Rawable, CommandMetadata> tree) {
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
    };
  }

  private static ProtocolCommand command(String name) {
    byte[] raw = SafeEncoder.encode(name);
    return () -> raw;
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
    // the container itself, and a subcommand neither knows, are answered by the primary's record,
    // which is left as it was
    assertSame(primaryXinfo, chained.resolve(new CommandArguments(Command.XINFO)));
    assertSame(primaryXinfo,
      chained.resolve(new CommandArguments(Command.XINFO).add(Keyword.CONSUMERS)));
    assertEquals(1, primaryXinfo.getSubcommands().size());
  }

  @Test
  public void primaryRecordWithoutSubcommandsAnswersForTheWholeCommand() {
    CommandMetadata primaryXinfo = metadata("XINFO", "write");
    CommandMetadataResolver chained = resolver(primaryXinfo)
        .withFallback(resolver(container("XINFO", "STREAM", "GROUPS")));

    assertSame(primaryXinfo, chained.resolve(new CommandArguments(Command.XINFO)));
    assertSame(primaryXinfo,
      chained.resolve(new CommandArguments(Command.XINFO).add(Keyword.STREAM)));
  }

  @Test
  public void metadataThatAppearsAfterTheFirstCallIsFollowed() {
    Map<Rawable, CommandMetadata> primary = new LinkedHashMap<>();
    Map<Rawable, CommandMetadata> fallback = new LinkedHashMap<>();
    CommandMetadata fallbackGet = metadata("GET", "readonly");
    fallback.put(fallbackGet.getName(), fallbackGet);
    CommandMetadataResolver chained = resolver(primary).withFallback(resolver(fallback));

    CommandArguments get = new CommandArguments(Command.GET);
    CommandArguments xinfoGroups = new CommandArguments(Command.XINFO).add(Keyword.GROUPS);
    assertSame(fallbackGet, chained.resolve(get));
    assertNull(chained.resolve(xinfoGroups));

    // the primary starts to know a command the fallback answered for, and a container
    CommandMetadata primaryGet = metadata("GET", "write");
    CommandMetadata primaryXinfo = container("XINFO", "STREAM");
    primary.put(primaryGet.getName(), primaryGet);
    primary.put(primaryXinfo.getName(), primaryXinfo);
    assertSame(primaryGet, chained.resolve(get));
    assertSame(primaryXinfo, chained.resolve(xinfoGroups));

    // the fallback starts to know a subcommand of that container
    CommandMetadata fallbackXinfo = container("XINFO", "GROUPS");
    fallback.put(fallbackXinfo.getName(), fallbackXinfo);
    assertSame(fallbackXinfo.getSubcommand(Keyword.GROUPS), chained.resolve(xinfoGroups));
  }

  @Test
  public void subcommandsAreFoundThroughAChainOfFallbacks() {
    CommandMetadata first = container("XINFO", "STREAM");
    CommandMetadata second = container("XINFO", "GROUPS");
    CommandMetadata third = container("XINFO", "GROUPS", "CONSUMERS");
    CommandMetadataResolver chained = resolver(first).withFallback(resolver(second))
        .withFallback(resolver(third));

    assertSame(first.getSubcommand(Keyword.STREAM),
      chained.resolve(new CommandArguments(Command.XINFO).add(Keyword.STREAM)));
    assertSame(second.getSubcommand(Keyword.GROUPS),
      chained.resolve(new CommandArguments(Command.XINFO).add(Keyword.GROUPS)));
    assertSame(third.getSubcommand(Keyword.CONSUMERS),
      chained.resolve(new CommandArguments(Command.XINFO).add(Keyword.CONSUMERS)));
    assertSame(first, chained.resolve(new CommandArguments(Command.XINFO).add(Keyword.HELP)));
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
