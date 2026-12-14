package redis.clients.jedis;

import java.nio.file.Path;
import java.util.Map;

import redis.clients.jedis.args.Rawable;

/**
 * Test-source bridge that gives the tools under {@code codegen} the package-private metadata
 * internals they build on, so the library does not have to widen them for a maintenance tool.
 */
public final class CommandMetadataHelper {

  private CommandMetadataHelper() {
  }

  /** Reads a metadata file with the reader the library itself uses. */
  public static Map<Rawable, CommandMetadata> readMetadataFile(Path path) {
    return MetadataReader.read(path);
  }

  /** The known server metadata fixes: command name to the tips the fix adds. */
  public static Map<Rawable, String[]> knownServerMetadataFixes() {
    return MetadataResolver.knownServerMetadataFixes();
  }
}
