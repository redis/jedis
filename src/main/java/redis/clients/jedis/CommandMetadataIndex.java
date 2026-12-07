package redis.clients.jedis;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import redis.clients.jedis.Protocol.Keyword;
import redis.clients.jedis.args.Rawable;
import redis.clients.jedis.commands.ProtocolCommands;
import redis.clients.jedis.util.JedisAsserts;

/**
 * Metadata records of commands, or of the subcommands of one container command, mapped against the
 * {@link Rawable} that names them. The command and keyword constants Jedis defines are keys as they
 * are, so resolving one of them is a single map lookup on the given object: nothing is converted or
 * copied. Anything else, typically a command the application defines, misses that lookup and is
 * then found by its {@link CommandName}, the key every record is mapped against as well.
 */
final class CommandMetadataIndex {

  private static final CommandMetadataIndex EMPTY = new CommandMetadataIndex(
      Collections.emptyList(), Collections.emptyMap());

  private final Collection<CommandMetadata> records;
  private final Map<Rawable, CommandMetadata> byRawable;

  private CommandMetadataIndex(Collection<CommandMetadata> records,
      Map<Rawable, CommandMetadata> byRawable) {
    this.records = Collections.unmodifiableCollection(records);
    this.byRawable = byRawable;
  }

  /** Maps command records against the command constants of Jedis and against their names. */
  static CommandMetadataIndex ofCommands(Collection<CommandMetadata> commands) {
    return of(commands, JedisConstants.COMMANDS);
  }

  /**
   * Maps the subcommand records of one container command against the keyword constants of Jedis and
   * against their names.
   */
  static CommandMetadataIndex ofSubcommands(Collection<CommandMetadata> subcommands) {
    return of(subcommands, JedisConstants.KEYWORDS);
  }

  private static CommandMetadataIndex of(Collection<CommandMetadata> records,
      Map<Rawable, List<Rawable>> constants) {
    if (records.isEmpty()) {
      return EMPTY;
    }
    Map<Rawable, CommandMetadata> byRawable = new HashMap<>(records.size() * 4);
    for (CommandMetadata record : records) {
      Rawable name = record.getName();
      byRawable.put(name, record);
      for (Rawable constant : constants.getOrDefault(name, Collections.emptyList())) {
        byRawable.put(constant, record);
      }
    }
    return new CommandMetadataIndex(records, byRawable);
  }

  /**
   * The record of the command of the given arguments, or of its subcommand when the command is a
   * container command and the argument after it names one; null when the command is unknown.
   */
  CommandMetadata resolve(CommandArguments args) {
    JedisAsserts.notNull(args, "args must not be null");
    CommandMetadata metadata = get(args.getCommand());
    if (metadata == null || args.size() < 2 || metadata.getSubcommands().isEmpty()) {
      return metadata;
    }
    // the argument after a container command is not always a subcommand: the container answers
    CommandMetadata subcommand = metadata.getSubcommand(args.get(1));
    return subcommand != null ? subcommand : metadata;
  }

  CommandMetadata get(Rawable rawable) {
    CommandMetadata metadata = byRawable.get(rawable);
    if (metadata == null && rawable != null) {
      // not a constant of Jedis: only this miss pays for the upper-case conversion
      metadata = byRawable.get(CommandName.of(rawable));
    }
    return metadata;
  }

  /** The mapped records, each once. */
  Collection<CommandMetadata> records() {
    return records;
  }

  /** The command and keyword constants of Jedis by name, collected on first use. */
  private static final class JedisConstants {

    static final Map<Rawable, List<Rawable>> COMMANDS = byName(ProtocolCommands.allCommands());
    static final Map<Rawable, List<Rawable>> KEYWORDS = byName(
      Collections.singletonList(Keyword.values()));

    private static Map<Rawable, List<Rawable>> byName(List<? extends Rawable[]> enums) {
      Map<Rawable, List<Rawable>> byName = new HashMap<>();
      for (Rawable[] constants : enums) {
        for (Rawable constant : constants) {
          byName.computeIfAbsent(CommandName.of(constant), name -> new ArrayList<>(1))
              .add(constant);
        }
      }
      return byName;
    }
  }
}
