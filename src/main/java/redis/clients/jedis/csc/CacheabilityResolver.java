package redis.clients.jedis.csc;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import redis.clients.jedis.CommandArguments;
import redis.clients.jedis.CommandMetadata;
import redis.clients.jedis.CommandMetadataResolver;
import redis.clients.jedis.CommandMetadataResolverFactory;
import redis.clients.jedis.CommandObject;
import redis.clients.jedis.commands.ProtocolCommand;
import redis.clients.jedis.util.SafeEncoder;

/**
 * A {@link Cacheable} that decides by the metadata of the command. A command is cacheable only when
 * all of the following hold: no {@code dont_cache} tip, the {@code readonly} flag, no
 * {@code blocking} flag, a key-name argument, no {@code nondeterministic_output} tip, and no
 * {@code script_runner} flag.
 * <p>
 * The metadata comes from the {@link CommandMetadataResolver} (which itself applies the known
 * server metadata fixes), asked with the arguments of the command as they are. The verdict of a
 * metadata record is settled when the record is first resolved and kept from then on, so deciding
 * on a command is a metadata lookup followed by a verdict lookup, and a record the resolver starts
 * to answer with later is judged like any other. The intent of the caller, a {@link Cacheable}
 * naming the invocations it does not want cached, is asked only about commands the rules allow, so
 * it can only narrow the eligible set. A command without metadata has no verdict: it fails closed
 * and is logged once per command name. Metadata for more commands is supplied through the resolver
 * itself, see {@link CommandMetadataResolver#withFallback(CommandMetadataResolver)}.
 */
class CacheabilityResolver implements Cacheable {

  private static final Logger logger = LoggerFactory.getLogger(CacheabilityResolver.class);

  // Shared default policy, built on first use rather than in a static initializer so a
  // metadata-load failure surfaces to the caller instead of poisoning this class
  private static volatile CacheabilityResolver DEFAULT_RESOLVER;

  /**
   * The shared default policy over the shared command metadata, built on first use.
   * @throws IllegalStateException when the command metadata failed to load, carrying the load
   *           failure as its cause; thrown on every call, the policy never runs on wrong metadata
   */
  static CacheabilityResolver defaultResolver() {
    CacheabilityResolver resolver = DEFAULT_RESOLVER;
    if (resolver == null) {
      synchronized (CacheabilityResolver.class) {
        resolver = DEFAULT_RESOLVER;
        if (resolver == null) {
          resolver = new CacheabilityResolver(CommandMetadataResolverFactory.defaultResolver());
          DEFAULT_RESOLVER = resolver;
        }
      }
    }
    return resolver;
  }

  // A resolver that replaces its records over time leaves the verdicts of the old ones behind, so
  // the kept verdicts are dropped at this size; far above the records of one set of metadata
  static final int MAX_KEPT_VERDICTS = 8192;

  private final CommandMetadataResolver metadataResolver;
  // Verdict of every record resolved so far. Keyed by the record itself: CommandMetadata has
  // identity equality.
  private final Map<CommandMetadata, Boolean> verdicts = new ConcurrentHashMap<>();
  // user intent: consulted only for commands the rules allow, so it can narrow but never widen;
  // null for none
  private final Cacheable intentCacheable;

  /** Unknown command names already warned about, so the hot path logs each name only once. */
  private final Set<String> unknownWarned = ConcurrentHashMap.newKeySet();

  CacheabilityResolver(CommandMetadataResolver metadataResolver) {
    this(metadataResolver, null);
  }

  private CacheabilityResolver(CommandMetadataResolver metadataResolver,
      Cacheable intentCacheable) {
    this.intentCacheable = intentCacheable;
    this.metadataResolver = Objects.requireNonNull(metadataResolver, "metadataResolver");
  }

  /**
   * This policy narrowed by the intent of the caller.
   * @param intentCacheable decides which eligible invocations stay cacheable; may be null for none
   */
  CacheabilityResolver withIntent(Cacheable intentCacheable) {
    return intentCacheable == null ? this
        : new CacheabilityResolver(metadataResolver, intentCacheable);
  }

  // same intent over another metadata source; the shared default policy is reused as is
  CacheabilityResolver withMetadataResolver(CommandMetadataResolver metadataResolver) {
    return metadataResolver == this.metadataResolver ? this
        : new CacheabilityResolver(metadataResolver, intentCacheable);
  }

  /**
   * Judges by the given command only; the subcommand of a container command is not visible through
   * this signature. Prefer {@link #isCacheable(CommandObject)}, which judges container subcommands
   * by their own metadata.
   */
  @Override
  public boolean isCacheable(ProtocolCommand command, List<Object> keys) {
    Boolean verdict = verdict(new CommandArguments(command));
    if (verdict == null) {
      logUnknownCommand(command);
      return false;
    }
    return verdict && (intentCacheable == null || intentCacheable.isCacheable(command, keys));
  }

  @Override
  public boolean isCacheable(CommandObject<?> commandObject) {
    CommandArguments arguments = commandObject.getArguments();
    Boolean verdict = verdict(arguments);
    if (verdict == null) {
      logUnknownCommand(arguments.getCommand());
      return false;
    }
    return verdict && (intentCacheable == null || intentCacheable.isCacheable(commandObject));
  }

  boolean isEligible(CommandArguments arguments) {
    return Boolean.TRUE.equals(verdict(arguments));
  }

  // null when the command has no metadata
  private Boolean verdict(CommandArguments arguments) {
    CommandMetadata metadata = metadataResolver.resolve(arguments);
    if (metadata == null) {
      return null;
    }
    Boolean verdict = verdicts.get(metadata);
    if (verdict == null) {
      // first sight of this record
      verdict = isClientSideCacheable(metadata);
      if (verdicts.size() >= MAX_KEPT_VERDICTS) {
        verdicts.clear();
      }
      verdicts.put(metadata, verdict);
    }
    return verdict;
  }

  // only a command without metadata is unknown; a container command answers for the arguments
  // after it that name none of its subcommands
  private void logUnknownCommand(ProtocolCommand command) {
    String name = SafeEncoder.encode(command.getRaw());
    if (unknownWarned.add(name)) {
      logger.warn("Command {} is unknown to the client-side caching policy; not caching it.", name);
    }
  }

  /**
   * The command of the given arguments as it is written, for log messages: {@code XINFO STREAM}
   * when the arguments resolve to a subcommand.
   */
  String displayName(CommandArguments arguments) {
    String name = SafeEncoder.encode(arguments.getCommand().getRaw());
    CommandMetadata metadata = metadataResolver.resolve(arguments);
    if (metadata != null) {
      // a record that is not named as the command is belongs to a subcommand of it
      String resolved = metadata.getName().toString();
      if (!resolved.equalsIgnoreCase(name)) {
        return name + ' ' + resolved;
      }
    }
    return name;
  }

  static boolean isClientSideCacheable(CommandMetadata m) {
    return !m.hasTip("dont_cache") //
        && m.hasFlag("readonly") //
        && !m.hasFlag("blocking") //
        && hasKeyArgument(m) //
        && !m.hasTip("nondeterministic_output") //
        && !m.hasFlag("script_runner");
  }

  private static boolean hasKeyArgument(CommandMetadata m) {
    return m.hasKeyNameSpec() || (m.getFirstKey() > 0 && m.getStep() > 0);
  }
}
