package redis.clients.jedis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import redis.clients.jedis.Protocol.Keyword;
import redis.clients.jedis.args.Rawable;

public class MetadataReaderTest {

  /** The repository CommandMetadata.json parses into the normalized metadata shape. */
  @Test
  public void parsesCommandMetadataJsonLayout() {
    Map<Rawable, CommandMetadata> parsed = MetadataReader.read(Paths.get("CommandMetadata.json"));

    CommandMetadata get = parsed.get(CommandName.of("GET"));
    assertTrue(get.hasFlag("readonly"));
    assertEquals(1, get.getFirstKey());
    assertTrue(get.hasKeyNameSpec());

    // key-name evidence available only through key specs (firstKey == 0)
    CommandMetadata sdiffcard = parsed.get(CommandName.of("SDIFFCARD"));
    assertEquals(0, sdiffcard.getFirstKey());
    assertTrue(sdiffcard.hasKeyNameSpec());

    assertTrue(parsed.get(CommandName.of("XPENDING")).hasTip("nondeterministic_output"));
    assertTrue(parsed.size() > 400);
  }

  /** Subcommands are nested in the record of their container command, named by themselves. */
  @Test
  public void subcommandsAreNestedUnderTheirContainer() {
    Map<Rawable, CommandMetadata> parsed = MetadataReader.read(Paths.get("CommandMetadata.json"));
    CommandMetadata memoryUsage = parsed.get(CommandName.of("MEMORY")).getSubcommand(Keyword.USAGE);
    assertNotNull(memoryUsage);
    assertEquals("USAGE", memoryUsage.getName().toString());
    assertTrue(memoryUsage.hasFlag("readonly"));
    assertNotNull(parsed.get(CommandName.of("XINFO")).getSubcommand(Keyword.STREAM));
    assertNotNull(parsed.get(CommandName.of("OBJECT")).getSubcommand(Keyword.ENCODING));
    // a subcommand is no top-level entry of its own
    assertNull(parsed.get(CommandName.of("USAGE")));
    // the same subcommand name under two containers stays two records
    assertTrue(parsed.get(CommandName.of("CONFIG")).getSubcommand(Keyword.GET).hasFlag("admin"));
    assertTrue(parsed.get(CommandName.of("GET")).hasFlag("readonly"));
  }

  /** Names are upper-cased on the way into the records, whatever their spelling in the file. */
  @Test
  public void namesAreConvertedToUpperCase(@TempDir Path dir) throws IOException {
    Path file = dir.resolve("lower-case.json");
    Files.write(file,
      ("{\"commands\": {\"memory\": {\"flags\": [], \"tips\": [], \"firstKey\": 0,"
          + " \"lastKey\": 0, \"step\": 0, \"subcommands\": {\"usage\": {\"flags\":"
          + " [\"readonly\"], \"tips\": [], \"firstKey\": 1, \"lastKey\": 1, \"step\": 1}}}}}")
              .getBytes(StandardCharsets.UTF_8));

    Map<Rawable, CommandMetadata> parsed = MetadataReader.read(file);
    CommandMetadata memory = parsed.get(CommandName.of("MEMORY"));
    assertEquals("MEMORY", memory.getName().toString());
    assertEquals("USAGE", memory.getSubcommand(Keyword.USAGE).getName().toString());
  }

  @Test
  public void missingMetadataFileFailsFast(@TempDir Path dir) {
    Path missing = dir.resolve("no-such-file.json");
    assertThrows(IllegalStateException.class, () -> MetadataReader.read(missing));
  }

  @Test
  public void malformedMetadataFileFailsFast(@TempDir Path dir) throws IOException {
    Path malformed = dir.resolve("malformed.json");
    Files.write(malformed, "{ not json".getBytes(StandardCharsets.UTF_8));
    assertThrows(IllegalStateException.class, () -> MetadataReader.read(malformed));
  }
}
