package redis.clients.jedis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Collection;
import java.util.Collections;
import java.util.EnumSet;

import org.junit.jupiter.api.Test;

import redis.clients.jedis.CommandFlagsRegistry.CommandFlag;
import redis.clients.jedis.CommandFlagsRegistry.RequestPolicy;
import redis.clients.jedis.CommandFlagsRegistry.ResponsePolicy;
import redis.clients.jedis.Protocol.Command;
import redis.clients.jedis.Protocol.Keyword;
import redis.clients.jedis.commands.ProtocolCommand;
import redis.clients.jedis.util.SafeEncoder;

public class MetadataRegistryImplTest {

  private final CommandMetadataResolver defaults = CommandMetadataResolverFactory.defaultResolver();

  @Test
  public void resolverIsRequired() {
    assertThrows(IllegalArgumentException.class, () -> new MetadataRegistryImpl(null));
  }

  @Test
  public void metadataIsTheMetadataOfTheResolver() {
    MetadataRegistry registry = new MetadataRegistryImpl(defaults);

    assertSame(defaults.allCommandMetadata(), registry.allCommandMetadata());
    assertSame(defaults.resolve(new CommandArguments(Command.GET)),
      registry.resolve(new CommandArguments(Command.GET)));
    assertSame(defaults.resolve(new CommandArguments(Command.XINFO).add(Keyword.STREAM)),
      registry.resolve(new CommandArguments(Command.XINFO).add(Keyword.STREAM)));
    assertNull(registry.resolve(new CommandArguments(command("NOSUCHCOMMAND"))));
  }

  @Test
  public void flagsAndPoliciesAreMappedFromTheRecord() {
    CommandMetadataResolver resolver = CommandMetadataResolverFactory.of(
      CommandMetadata.builder("MYREAD").flags("readonly", "fast", "script_runner").build(),
      CommandMetadata.builder("MYALL").flags("write")
          .tips("request_policy:all_shards", "response_policy:agg_sum", "dont_cache").build());
    MetadataRegistry registry = new MetadataRegistryImpl(resolver);

    CommandArguments read = new CommandArguments(command("MYREAD")).key("k");
    // script_runner has no CommandFlag and is skipped
    assertEquals(EnumSet.of(CommandFlag.READONLY, CommandFlag.FAST), registry.getFlags(read));
    assertEquals(RequestPolicy.DEFAULT, registry.getRequestPolicy(read));
    assertEquals(ResponsePolicy.DEFAULT, registry.getResponsePolicy(read));

    CommandArguments all = new CommandArguments(command("MYALL"));
    assertEquals(EnumSet.of(CommandFlag.WRITE), registry.getFlags(all));
    assertEquals(RequestPolicy.ALL_SHARDS, registry.getRequestPolicy(all));
    assertEquals(ResponsePolicy.AGG_SUM, registry.getResponsePolicy(all));
  }

  @Test
  public void commandIsFoundWhateverItsSpelling() {
    MetadataRegistry registry = new MetadataRegistryImpl(defaults);

    assertTrue(registry.getFlags(new CommandArguments(command("get")).key("k"))
        .contains(CommandFlag.READONLY));
    CommandArguments configSet = new CommandArguments(command("config")).add("set");
    assertEquals(RequestPolicy.ALL_NODES, registry.getRequestPolicy(configSet));
    assertEquals(ResponsePolicy.ALL_SUCCEEDED, registry.getResponsePolicy(configSet));
  }

  @Test
  public void keywordSubcommandIsAnsweredByItsOwnRecord() {
    MetadataRegistry registry = new MetadataRegistryImpl(defaults);

    CommandArguments declared = new CommandArguments(Command.CONFIG).add(Keyword.SET);
    assertEquals(RequestPolicy.ALL_NODES, registry.getRequestPolicy(declared));
    assertEquals(ResponsePolicy.ALL_SUCCEEDED, registry.getResponsePolicy(declared));
  }

  @Test
  public void bundledMetadataCarriesTheManualOverrides() {
    MetadataRegistry registry = new MetadataRegistryImpl(defaults);

    // CommandMetadataUtil removes the all_shards request policy of these two from the metadata it
    // writes; the response policy stays as the server reports it
    CommandArguments info = new CommandArguments(Command.INFO);
    assertEquals(RequestPolicy.DEFAULT, registry.getRequestPolicy(info));
    assertEquals(ResponsePolicy.SPECIAL, registry.getResponsePolicy(info));
    CommandArguments functionStats = new CommandArguments(Command.FUNCTION).add("STATS");
    assertEquals(RequestPolicy.DEFAULT, registry.getRequestPolicy(functionStats));
    assertEquals(ResponsePolicy.SPECIAL, registry.getResponsePolicy(functionStats));
  }

  @Test
  public void unknownCommandHasNoFlagsAndDefaultPolicies() {
    MetadataRegistry registry = new MetadataRegistryImpl(defaults);
    CommandArguments unknown = new CommandArguments(command("NOSUCHCOMMAND")).add("x");

    assertEquals(EnumSet.noneOf(CommandFlag.class), registry.getFlags(unknown));
    assertEquals(RequestPolicy.DEFAULT, registry.getRequestPolicy(unknown));
    assertEquals(ResponsePolicy.DEFAULT, registry.getResponsePolicy(unknown));
  }

  @Test
  public void argumentThatIsNotASubcommandIsAnsweredByTheContainer() {
    CommandMetadataResolver resolver = CommandMetadataResolverFactory
        .of(CommandMetadata.builder("MYBOX").flags("admin").tips("request_policy:all_nodes")
            .subcommand(CommandMetadata.builder("OPEN").flags("fast").build()).build());
    MetadataRegistry registry = new MetadataRegistryImpl(resolver);

    CommandArguments open = new CommandArguments(command("MYBOX")).add("open");
    assertEquals(EnumSet.of(CommandFlag.FAST), registry.getFlags(open));
    assertEquals(RequestPolicy.DEFAULT, registry.getRequestPolicy(open));

    CommandArguments other = new CommandArguments(command("MYBOX")).add("NOSUCH");
    assertEquals(EnumSet.of(CommandFlag.ADMIN), registry.getFlags(other));
    assertEquals(RequestPolicy.ALL_NODES, registry.getRequestPolicy(other));
  }

  @Test
  public void nothingIsKeptBetweenCalls() {
    CommandMetadata[] current = { CommandMetadata.builder("MYCMD").flags("readonly").build() };
    CommandMetadataResolver resolver = new CommandMetadataResolver() {
      @Override
      public CommandMetadata resolve(CommandArguments args) {
        return current[0];
      }

      @Override
      public Collection<CommandMetadata> allCommandMetadata() {
        return Collections.singletonList(current[0]);
      }
    };
    MetadataRegistry registry = new MetadataRegistryImpl(resolver);
    CommandArguments arguments = new CommandArguments(command("MYCMD"));
    assertEquals(EnumSet.of(CommandFlag.READONLY), registry.getFlags(arguments));

    current[0] = CommandMetadata.builder("MYCMD").flags("write").tips("request_policy:all_shards")
        .build();
    assertEquals(EnumSet.of(CommandFlag.WRITE), registry.getFlags(arguments));
    assertEquals(RequestPolicy.ALL_SHARDS, registry.getRequestPolicy(arguments));
  }

  @Test
  public void recordTheResolverDoesNotListIsStillAnswered() {
    CommandMetadata record = CommandMetadata.builder("MYCMD").flags("readonly", "fast")
        .tips("request_policy:all_shards", "response_policy:agg_sum").build();
    // resolves the record, lists nothing
    CommandMetadataResolver resolver = new CommandMetadataResolver() {
      @Override
      public CommandMetadata resolve(CommandArguments args) {
        return record;
      }

      @Override
      public Collection<CommandMetadata> allCommandMetadata() {
        return Collections.emptyList();
      }
    };
    MetadataRegistry registry = new MetadataRegistryImpl(resolver);
    CommandArguments arguments = new CommandArguments(command("MYCMD"));

    assertEquals(EnumSet.of(CommandFlag.READONLY, CommandFlag.FAST), registry.getFlags(arguments));
    assertEquals(RequestPolicy.ALL_SHARDS, registry.getRequestPolicy(arguments));
    assertEquals(ResponsePolicy.AGG_SUM, registry.getResponsePolicy(arguments));
  }

  @Test
  public void overridesOfThePrimaryAreSeenThroughAChainedResolver() {
    CommandMetadataResolver overrides = CommandMetadataResolverFactory
        .of(CommandMetadata.builder("GET").flags("write").build());
    MetadataRegistry registry = new MetadataRegistryImpl(overrides.withFallback(defaults));

    EnumSet<CommandFlag> flags = registry.getFlags(new CommandArguments(Command.GET).key("k"));
    assertEquals(EnumSet.of(CommandFlag.WRITE), flags);
    assertTrue(
      registry.getFlags(new CommandArguments(Command.SET).key("k")).contains(CommandFlag.WRITE));
  }

  private static ProtocolCommand command(String name) {
    byte[] raw = SafeEncoder.encode(name);
    return new ProtocolCommand() {
      @Override
      public byte[] getRaw() {
        return raw;
      }

      @Override
      public String toString() {
        return name;
      }
    };
  }
}
