package redis.clients.jedis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.EnumSet;
import java.util.Set;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import redis.clients.jedis.CommandFlagsRegistry.CommandFlag;
import redis.clients.jedis.CommandFlagsRegistry.RequestPolicy;
import redis.clients.jedis.CommandFlagsRegistry.ResponsePolicy;
import redis.clients.jedis.Protocol.Command;
import redis.clients.jedis.Protocol.Keyword;
import redis.clients.jedis.args.Rawable;
import redis.clients.jedis.util.SafeEncoder;

public class CommandMetadataResolverFactoryTest {

  private static final String CUSTOM_METADATA_JSON = "{\n" //
      + "  \"commands\": {\n" //
      + "    \"GET\": {\"flags\": [\"write\"], \"tips\": [], \"firstKey\": 1, \"lastKey\": 1,\n" //
      + "      \"step\": 1, \"keySpecs\": [{\"flags\": [\"rw\"]}]},\n" //
      + "    \"TOUCH\": {\"flags\": [\"fast\", \"readonly\"], \"tips\": [], \"firstKey\": 1,\n" //
      + "      \"lastKey\": -1, \"step\": 1, \"keySpecs\": [{\"flags\": [\"ro\"]}]},\n" //
      + "    \"MEMORY\": {\"flags\": [], \"tips\": [], \"firstKey\": 0, \"lastKey\": 0, \"step\": 0,\n" //
      + "      \"subcommands\": {\"USAGE\": {\"flags\": [\"readonly\"], \"tips\": [],\n" //
      + "        \"firstKey\": 1, \"lastKey\": 1, \"step\": 1}}}\n" //
      + "  }\n" //
      + "}\n";

  @TempDir
  Path tempDir;

  private Path customMetadataFile() throws IOException {
    Path file = tempDir.resolve("custom-metadata.json");
    Files.write(file, CUSTOM_METADATA_JSON.getBytes(StandardCharsets.UTF_8));
    return file;
  }

  @Test
  public void fromFileResolvesOnlyTheGivenFile() throws IOException {
    CommandMetadataResolver resolver = CommandMetadataResolverFactory
        .fromFile(customMetadataFile());

    CommandMetadata get = resolver.resolve(new CommandArguments(Command.GET));
    assertNotNull(get);
    assertTrue(get.hasFlag("write"));
    assertFalse(get.hasFlag("readonly"));

    // a command not in the file is unknown to this resolver, even though the shared metadata has it
    assertNull(resolver.resolve(new CommandArguments(Command.SET)));
  }

  @Test
  public void fromFileResolvesContainerSubcommands() throws IOException {
    CommandMetadataResolver resolver = CommandMetadataResolverFactory
        .fromFile(customMetadataFile());

    CommandMetadata usage = resolver
        .resolve(new CommandArguments(Command.MEMORY).add(Keyword.USAGE));
    assertNotNull(usage);
    assertEquals("USAGE", usage.getName().toString());
    assertTrue(usage.hasFlag("readonly"));

    CommandMetadata memory = resolver.resolve(new CommandArguments(Command.MEMORY));
    assertTrue(memory.getSubcommands().contains(usage));
    assertSame(usage, memory.getSubcommand(Keyword.USAGE));
    assertSame(usage, memory.getSubcommand(() -> SafeEncoder.encode("usage")));
    // a subcommand is reached through its container only, it is no command of its own
    assertNull(resolver.resolve(new CommandArguments(() -> SafeEncoder.encode("USAGE"))));
  }

  @Test
  public void fromFileAppliesKnownServerMetadataFixes() throws IOException {
    CommandMetadataResolver resolver = CommandMetadataResolverFactory
        .fromFile(customMetadataFile());

    CommandMetadata touch = resolver.resolve(new CommandArguments(Command.TOUCH));
    assertTrue(touch.hasTip("dont_cache")); // added by the fix, the file itself carries no tips
    assertTrue(touch.hasFlag("readonly")); // file-provided flags retained
  }

  @Test
  public void fromFileTreeIsSealed() throws IOException {
    CommandMetadataResolver resolver = CommandMetadataResolverFactory
        .fromFile(customMetadataFile());
    assertThrows(UnsupportedOperationException.class,
      () -> resolver.resolve(new CommandArguments(Command.GET)).getFlags().add("readonly"));
    assertThrows(UnsupportedOperationException.class,
      () -> resolver.resolve(new CommandArguments(Command.GET)).getTips().add("dont_cache"));
    assertThrows(UnsupportedOperationException.class,
      () -> resolver.resolve(new CommandArguments(Command.MEMORY)).getSubcommands().clear());
  }

  @Test
  public void fromFileKeepsASubcommandApartFromTheCommandOfTheSameName() throws IOException {
    String sameNames = "{\"commands\": {\"GET\": {\"flags\": [\"readonly\"], \"tips\": [],"
        + " \"firstKey\": 1, \"lastKey\": 1, \"step\": 1}, \"CONFIG\": {\"flags\": [], \"tips\": [],"
        + " \"firstKey\": 0, \"lastKey\": 0, \"step\": 0, \"subcommands\": {\"GET\": {\"flags\":"
        + " [\"admin\"], \"tips\": [], \"firstKey\": 0, \"lastKey\": 0, \"step\": 0}}}}}";
    Path file = tempDir.resolve("same-names.json");
    Files.write(file, sameNames.getBytes(StandardCharsets.UTF_8));
    CommandMetadataResolver resolver = CommandMetadataResolverFactory.fromFile(file);

    assertTrue(resolver.resolve(new CommandArguments(Command.GET)).hasFlag("readonly"));
    assertTrue(
      resolver.resolve(new CommandArguments(Command.CONFIG).add(Keyword.GET)).hasFlag("admin"));
    assertEquals(2, resolver.allCommandMetadata().size());
  }

  @Test
  public void fromFileDoesNotAffectTheDefaultResolver() throws IOException {
    CommandMetadataResolver custom = CommandMetadataResolverFactory.fromFile(customMetadataFile());
    CommandMetadataResolver shared = CommandMetadataResolverFactory.defaultResolver();

    assertTrue(custom.resolve(new CommandArguments(Command.GET)).hasFlag("write"));
    assertTrue(shared.resolve(new CommandArguments(Command.GET)).hasFlag("readonly"));
    assertFalse(shared.resolve(new CommandArguments(Command.GET)).hasFlag("write"));
  }

  @Test
  public void allCommandMetadataEnumeratesCommandsWithTheirSubcommandsNested() throws IOException {
    CommandMetadataResolver resolver = CommandMetadataResolverFactory
        .fromFile(customMetadataFile());

    Set<String> names = resolver.allCommandMetadata().stream()
        .map(metadata -> metadata.getName().toString()).collect(Collectors.toSet());
    assertEquals(3, names.size());
    assertTrue(names.contains("GET"));
    assertTrue(names.contains("TOUCH"));
    assertTrue(names.contains("MEMORY"));
    assertEquals(1, resolver.resolve(new CommandArguments(Command.MEMORY)).getSubcommands().size());
  }

  @Test
  public void fromFileLoadsTheRepositoryMetadataFile() {
    CommandMetadataResolver resolver = CommandMetadataResolverFactory
        .fromFile(Paths.get("CommandMetadata.json"));
    CommandMetadata get = resolver.resolve(new CommandArguments(Command.GET));
    assertEquals(new MetadataResolver().resolve(new CommandArguments(Command.GET)).getFlags(),
      get.getFlags());
    assertFalse(resolver.allCommandMetadata().isEmpty());
  }

  @Test
  public void fromFileFailsFastOnMissingFile() {
    assertThrows(IllegalStateException.class,
      () -> CommandMetadataResolverFactory.fromFile(tempDir.resolve("no-such-file.json")));
  }

  @Test
  public void fromFileFailsFastOnMalformedFile() throws IOException {
    Path malformed = tempDir.resolve("malformed.json");
    Files.write(malformed, "{ not json".getBytes(StandardCharsets.UTF_8));
    assertThrows(IllegalStateException.class,
      () -> CommandMetadataResolverFactory.fromFile(malformed));
  }

  @Test
  public void fromFileRejectsNullPath() {
    assertThrows(IllegalArgumentException.class,
      () -> CommandMetadataResolverFactory.fromFile(null));
  }

  @Test
  public void defaultResolverExposesSharedMetadata() {
    CommandMetadataResolver resolver = CommandMetadataResolverFactory.defaultResolver();
    assertEquals(new MetadataResolver().resolve(new CommandArguments(Command.GET)).getFlags(),
      resolver.resolve(new CommandArguments(Command.GET)).getFlags());
    assertFalse(resolver.allCommandMetadata().isEmpty());
  }

  @Test
  public void ofResolvesTheGivenRecordsOnly() {
    CommandMetadata get = CommandMetadata.builder("get").flags("ReadOnly", "fast")
        .tips("Dont_Cache").keyPositions(1, 1, 1).keyNameSpec(true).build();
    CommandMetadataResolver resolver = CommandMetadataResolverFactory.of(get);

    CommandMetadata resolved = resolver.resolve(new CommandArguments(Command.GET));
    assertNotNull(resolved);
    assertEquals("GET", resolved.getName().toString()); // name upper-cased, flags and tips
                                                        // lower-cased
    assertTrue(resolved.hasFlag("readonly"));
    assertTrue(resolved.hasTip("dont_cache"));
    assertEquals(1, resolved.getFirstKey());
    assertTrue(resolved.hasKeyNameSpec());
    assertNull(resolver.resolve(new CommandArguments(Command.SET)));
    assertEquals(1, resolver.allCommandMetadata().size());
  }

  @Test
  public void ofResolvesSubcommandsOfAContainerRecord() {
    CommandMetadata usage = CommandMetadata.builder("USAGE").flags("readonly").keyPositions(1, 1, 1)
        .build();
    CommandMetadata memory = CommandMetadata.builder("MEMORY").subcommand(usage).build();
    CommandMetadataResolver resolver = CommandMetadataResolverFactory.of(memory);

    assertSame(usage, resolver.resolve(new CommandArguments(Command.MEMORY).add(Keyword.USAGE)));
    assertEquals(1, resolver.resolve(new CommandArguments(Command.MEMORY)).getSubcommands().size());
    assertEquals(1, resolver.allCommandMetadata().size());
  }

  @Test
  public void ofRejectsDuplicateAndNullRecords() {
    CommandMetadata get = CommandMetadata.builder("GET").build();

    assertThrows(IllegalArgumentException.class, () -> CommandMetadataResolverFactory.of(get, get));
    assertThrows(IllegalArgumentException.class,
      () -> CommandMetadataResolverFactory.of((CommandMetadata) null));
  }

  @Test
  public void flagsAndPoliciesAreServedAsConstantsAndKept() {
    CommandMetadata metadata = CommandMetadata.builder("MYCMD")
        .flags("readonly", "fast", "script_runner")
        .tips("request_policy:all_shards", "response_policy:agg_sum", "nondeterministic_output")
        .build();

    // a flag without a constant is left out, and only the policy tips name a policy
    assertEquals(EnumSet.of(CommandFlag.READONLY, CommandFlag.FAST), metadata.getCommandFlags());
    assertEquals(RequestPolicy.ALL_SHARDS, metadata.getRequestPolicy());
    assertEquals(ResponsePolicy.AGG_SUM, metadata.getResponsePolicy());
    // derived once, then kept; handed out unmodifiable
    assertSame(metadata.commandFlags(), metadata.commandFlags());
    assertThrows(UnsupportedOperationException.class,
      () -> metadata.getCommandFlags().add(CommandFlag.WRITE));

    CommandMetadata plain = CommandMetadata.builder("PLAIN").build();
    assertTrue(plain.getCommandFlags().isEmpty());
    assertEquals(RequestPolicy.DEFAULT, plain.getRequestPolicy());
    assertEquals(ResponsePolicy.DEFAULT, plain.getResponsePolicy());

    // a corrected copy derives its own
    CommandMetadata write = metadata.toBuilder().removeFlags("readonly").flags("write")
        .removeTips("request_policy:all_shards").build();
    assertEquals(EnumSet.of(CommandFlag.WRITE, CommandFlag.FAST), write.getCommandFlags());
    assertEquals(RequestPolicy.DEFAULT, write.getRequestPolicy());
    assertEquals(EnumSet.of(CommandFlag.READONLY, CommandFlag.FAST), metadata.getCommandFlags());
  }

  @Test
  public void builtRecordsAreImmutableAndCopiesAreIndependent() {
    CommandMetadata get = CommandMetadataResolverFactory.defaultResolver()
        .resolve(new CommandArguments(Command.GET));
    CommandMetadata denied = get.toBuilder().tips("dont_cache").removeFlags("fast").build();

    assertTrue(denied.hasTip("dont_cache"));
    assertFalse(denied.hasFlag("fast"));
    assertTrue(denied.hasFlag("readonly"));
    assertEquals(get.getFirstKey(), denied.getFirstKey());
    // the source record is untouched
    assertFalse(get.hasTip("dont_cache"));
    assertTrue(get.hasFlag("fast"));
    assertThrows(UnsupportedOperationException.class, () -> denied.getTips().add("x"));
    assertThrows(UnsupportedOperationException.class, () -> denied.getFlags().add("x"));
  }

  @Test
  public void builderKeysSubcommandsByTheirOwnName() {
    CommandMetadata stream = CommandMetadata.builder("stream").flags("readonly").build();
    CommandMetadata replacement = CommandMetadata.builder("STREAM").flags("write").build();
    CommandMetadata xinfo = CommandMetadata.builder("XINFO").subcommand(stream).build();

    assertEquals("STREAM", stream.getName().toString());
    assertSame(stream, xinfo.getSubcommand(Keyword.STREAM));
    assertSame(stream, xinfo.getSubcommand(() -> SafeEncoder.encode("Stream")));
    assertNull(xinfo.getSubcommand(Keyword.GROUPS));
    // a subcommand added under the same name replaces the earlier one, the copy only
    CommandMetadata corrected = xinfo.toBuilder().subcommand(replacement).build();
    assertSame(replacement, corrected.getSubcommand(Keyword.STREAM));
    assertEquals(1, corrected.getSubcommands().size());
    assertSame(stream, xinfo.getSubcommand(Keyword.STREAM));

    assertThrows(IllegalArgumentException.class,
      () -> CommandMetadata.builder("XINFO").subcommand(null));
    assertThrows(IllegalArgumentException.class, () -> CommandMetadata.builder(" "));
  }

  @Test
  public void builderTakesTheNameFromARawable() {
    CommandMetadata get = CommandMetadata.builder(Command.GET).flags("readonly").build();
    CommandMetadata custom = CommandMetadata.builder(() -> SafeEncoder.encode("my.cmd")).build();

    assertEquals("GET", get.getName().toString());
    assertEquals("MY.CMD", custom.getName().toString());
    // names of the same bytes are equal, whatever they were made from
    assertEquals(CommandMetadata.builder("get").build().getName(), get.getName());
    assertEquals(CommandMetadata.builder("get").build().getName().hashCode(),
      get.getName().hashCode());
    assertSame(custom, CommandMetadataResolverFactory.of(custom)
        .resolve(new CommandArguments(() -> SafeEncoder.encode("My.Cmd"))));

    assertThrows(IllegalArgumentException.class, () -> CommandMetadata.builder((Rawable) null));
    assertThrows(IllegalArgumentException.class, () -> CommandMetadata.builder(() -> new byte[0]));
  }
}
