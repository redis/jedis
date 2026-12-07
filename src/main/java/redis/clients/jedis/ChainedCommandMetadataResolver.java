package redis.clients.jedis;

import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.Map;

import redis.clients.jedis.args.Rawable;

/**
 * Two resolvers as one: the primary is asked first, with the arguments as given, and the fallback
 * answers what the primary does not know. The metadata listed is the two command trees merged the
 * same way, node by node.
 */
final class ChainedCommandMetadataResolver implements CommandMetadataResolver {

  private final CommandMetadataResolver primary;
  private final CommandMetadataResolver fallback;
  // built on first use: listing the commands of a resolver may load its metadata
  //
  // Limitation: the merged tree is a snapshot of what the two resolvers list at that moment and
  // does not grow. A record the primary or the fallback starts to resolve afterwards is still
  // returned by resolve(), as it is, but it is missing from allCommandMetadata(), and a container
  // among such records is not merged with the subcommands of the fallback.
  private volatile MergedTree merged;

  ChainedCommandMetadataResolver(CommandMetadataResolver primary,
      CommandMetadataResolver fallback) {
    this.primary = primary;
    this.fallback = fallback;
  }

  @Override
  public CommandMetadata resolve(CommandArguments args) {
    CommandMetadata metadata = primary.resolve(args);
    if (metadata == null) {
      return fallback.resolve(args);
    }
    CommandMetadata listed = merged().listed(metadata);
    if (listed != metadata && args.size() > 1) {
      // the primary answered with a container the fallback adds subcommands to, and the
      // subcommand asked for may be one of those
      CommandMetadata subcommand = listed.getSubcommand(args.get(1));
      if (subcommand != null) {
        return subcommand;
      }
    }
    return listed;
  }

  @Override
  public Collection<CommandMetadata> allCommandMetadata() {
    return merged().records;
  }

  private MergedTree merged() {
    MergedTree tree = merged;
    if (tree == null) {
      synchronized (this) {
        tree = merged;
        if (tree == null) {
          tree = new MergedTree(primary.allCommandMetadata(), fallback.allCommandMetadata());
          merged = tree;
        }
      }
    }
    return tree;
  }

  /**
   * The command trees of the primary and the fallback merged node by node. A node both know is the
   * primary's record, and below it the fallback adds the subcommands the primary lacks. Records are
   * immutable, so a primary record that gains subcommands this way is listed as a copy holding
   * them.
   */
  private static final class MergedTree {

    final Collection<CommandMetadata> records;
    // primary record to the copy listed in its place; empty unless the fallback adds subcommands
    // to a command of the primary
    private final Map<CommandMetadata, CommandMetadata> copies = new IdentityHashMap<>();

    MergedTree(Collection<CommandMetadata> primary, Collection<CommandMetadata> fallback) {
      this.records = Collections.unmodifiableCollection(merge(primary, fallback).values());
    }

    /** The record listed for the given record of the primary, so both views hand out the same. */
    CommandMetadata listed(CommandMetadata record) {
      return copies.isEmpty() ? record : copies.getOrDefault(record, record);
    }

    private Map<Rawable, CommandMetadata> merge(Collection<CommandMetadata> primary,
        Collection<CommandMetadata> fallback) {
      Map<Rawable, CommandMetadata> merged = new LinkedHashMap<>();
      for (CommandMetadata record : primary) {
        merged.put(record.getName(), record);
      }
      for (CommandMetadata record : fallback) {
        CommandMetadata own = merged.get(record.getName());
        merged.put(record.getName(), own == null ? record : merge(own, record));
      }
      return merged;
    }

    private CommandMetadata merge(CommandMetadata primary, CommandMetadata fallback) {
      Collection<CommandMetadata> own = primary.getSubcommands();
      if (fallback.getSubcommands().isEmpty()) {
        return primary;
      }
      Collection<CommandMetadata> subcommands = merge(own, fallback.getSubcommands()).values();
      if (subcommands.size() == own.size() && own.containsAll(subcommands)) {
        // the fallback adds nothing below this command
        return primary;
      }
      CommandMetadata.Builder builder = primary.toBuilder();
      subcommands.forEach(builder::subcommand);
      CommandMetadata copy = builder.build();
      copies.put(primary, copy);
      return copy;
    }
  }
}
