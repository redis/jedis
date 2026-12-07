package redis.clients.jedis;

import java.nio.file.Paths;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import redis.clients.jedis.args.Rawable;

/**
 * Shared command-metadata resolver: a lookup table of normalized Redis {@code COMMAND} metadata,
 * generated from a known Redis release by {@code CommandMetadataUtil} (test sources). The record of
 * a container command holds the records of its subcommands (for example {@code USAGE} under
 * {@code MEMORY}). Records are mapped against the command itself, see {@link CommandMetadataIndex}.
 * <p>
 * The resolver preserves the server-provided metadata as-is and applies no feature policy itself;
 * consumers such as cache eligibility resolvers and feature policy evaluators evaluate the resolved
 * metadata. An optional override table takes precedence over the generated metadata, for commands
 * whose server metadata is known to be wrong or incomplete.
 */
final class MetadataResolver implements CommandMetadataResolver {

  /**
   * Environment variable naming a JSON file with the same layout as {@code CommandMetadata.json}
   * (produced by {@code CommandMetadataUtil}). When set, the command table is read from that file
   * instead of the generated table; the file is read and parsed once, on first use.
   */
  static final String COMMAND_METADATA_PATH_ENV = "JEDIS_COMMAND_METADATA_PATH";

  /** Lazy singleton holder: the table is built on first use and shared by all instances. */
  private static final class CommandIndex {

    private static volatile CommandMetadataIndex INSTANCE;

    static CommandMetadataIndex get() {
      CommandMetadataIndex index = INSTANCE;
      if (index == null) {
        synchronized (CommandIndex.class) {
          index = INSTANCE;
          if (index == null) {
            index = init();
            INSTANCE = index;
          }
        }
      }
      return index;
    }

    private static Map<Rawable, CommandMetadata> load() {
      String path = System.getenv(COMMAND_METADATA_PATH_ENV);
      if (path == null || path.trim().isEmpty()) {
        return BuiltInMetadata.initialize();
      }
      return MetadataReader.read(Paths.get(path.trim()));
    }

    // a failed load is not remembered: every call fails with the cause, the index is never
    // left half-initialized
    private static CommandMetadataIndex init() {
      try {
        return prepareIndex(load());
      } catch (Exception e) {
        throw new IllegalStateException("Command metadata is unavailable because loading it failed"
            + " (typically a bad " + COMMAND_METADATA_PATH_ENV + " file). Client-side caching and"
            + " the command flags registry cannot operate without it.", e);
      }
    }
  }

  /**
   * Tips added on top of the resolved metadata for commands whose server metadata is known to be
   * incomplete. Applied as a later resolution step, so the server-provided flags, tips, and key
   * metadata are otherwise respected. Keep in sync with {@code docs/csc-command-cacheability.md}
   * and {@code CommandMetadataUtil}; remove an entry once the corresponding server metadata is
   * fixed.
   */
  private static final Map<Rawable, String[]> KNOWN_SERVER_METADATA_FIXES = new HashMap<>();
  static {
    // by design: mutates key idle time; reply is an existence count aggregated across shards
    KNOWN_SERVER_METADATA_FIXES.put(CommandName.of("TOUCH"), new String[] { "dont_cache" });
    // random reply, but server metadata lacks the nondeterministic_output tip
    KNOWN_SERVER_METADATA_FIXES.put(CommandName.of("VRANDMEMBER"),
      new String[] { "nondeterministic_output" });
    // BY/GET pattern keys are external to the declared keys ("unknown" key spec), so cached
    // replies can never be invalidated when those keys change; deny until tracking covers them
    KNOWN_SERVER_METADATA_FIXES.put(CommandName.of("SORT_RO"), new String[] { "dont_cache" });
  }

  /**
   * The effective command table, for same-package consumers such as the flags registrar.
   * @throws IllegalStateException when the command metadata failed to load; by design consumers
   *           must fail rather than run with wrong information
   */
  static CommandMetadataIndex commandIndex() {
    return CommandIndex.get();
  }

  /** Applies the known server metadata fixes, seals the records and maps them for lookup. */
  static CommandMetadataIndex prepareIndex(Map<Rawable, CommandMetadata> tree) {
    for (Map.Entry<Rawable, String[]> entry : KNOWN_SERVER_METADATA_FIXES.entrySet()) {
      CommandMetadata metadata = tree.get(entry.getKey());
      if (metadata != null) {
        metadata.additionalTips(entry.getValue());
      }
    }
    tree.values().forEach(CommandMetadata::seal);
    return CommandMetadataIndex.ofCommands(tree.values());
  }

  /**
   * The known server metadata fixes (command name to the tips the fix adds), for same-package
   * consumers such as the metadata tool's obsolescence check.
   */
  static Map<Rawable, String[]> knownServerMetadataFixes() {
    return Collections.unmodifiableMap(KNOWN_SERVER_METADATA_FIXES);
  }

  public MetadataResolver() {
  }

  /**
   * @return metadata for the command, or {@code null} when the command is unknown
   * @throws IllegalStateException when the command metadata failed to load; by design consumers
   *           must fail rather than run with wrong information
   */
  @Override
  public CommandMetadata resolve(CommandArguments args) {
    return commandIndex().resolve(args);
  }

  @Override
  public Collection<CommandMetadata> allCommandMetadata() {
    return commandIndex().records();
  }
}
