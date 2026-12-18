package redis.clients.jedis.csc;

import java.util.List;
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
 * A {@link Cacheable} that decides by the metadata of the command: it resolves the metadata record
 * of an invocation and passes both to an {@link EligibilityAlgorithm}. Unless the caller configured
 * its own algorithm, that is the built-in one, see {@link DefaultEligibilityAlgorithm} for its
 * rules.
 * <p>
 * The metadata comes from the {@link CommandMetadataResolver} (which itself applies the known
 * server metadata fixes), asked with the arguments of the command as they are. This class keeps no
 * verdict: the algorithm is asked on every call, since an algorithm may decide by the invocation.
 * The built-in algorithm keeps the verdict of every metadata record it has seen. The intent of the
 * caller, a {@link Cacheable} naming the invocations it does not want cached, is asked only about
 * commands the algorithm allows, so it can only narrow the eligible set. A command without metadata
 * has no verdict: it fails closed without the algorithm being asked, and is logged once per command
 * name. Metadata for more commands is supplied through the resolver itself, see
 * {@link CommandMetadataResolver#withFallback(CommandMetadataResolver)}.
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

  private final CommandMetadataResolver metadataResolver;
  // the algorithm in effect: the configured one, or the built-in one. A policy derived from this
  // one holds the same instance, so the verdicts a built-in algorithm keeps are shared between them
  private final EligibilityAlgorithm eligibilityAlgorithm;
  // user intent: consulted only for commands the algorithm allows, so it can narrow but never
  // widen; null for none
  private final Cacheable intentCacheable;

  /** Unknown command names already warned about, so the hot path logs each name only once. */
  private final Set<String> unknownWarned = ConcurrentHashMap.newKeySet();

  CacheabilityResolver(CommandMetadataResolver metadataResolver) {
    this(metadataResolver, null, null);
  }

  private CacheabilityResolver(CommandMetadataResolver metadataResolver, Cacheable intentCacheable,
      EligibilityAlgorithm eligibilityAlgorithm) {
    this.intentCacheable = intentCacheable;
    this.metadataResolver = Objects.requireNonNull(metadataResolver, "metadataResolver");
    this.eligibilityAlgorithm = eligibilityAlgorithm != null ? eligibilityAlgorithm
        : new DefaultEligibilityAlgorithm();
  }

  /**
   * This policy narrowed by the intent of the caller.
   * @param intentCacheable decides which eligible invocations stay cacheable; may be null for none
   */
  CacheabilityResolver withIntent(Cacheable intentCacheable) {
    return intentCacheable == null ? this
        : new CacheabilityResolver(metadataResolver, intentCacheable, eligibilityAlgorithm);
  }

  /**
   * This policy deciding by the given algorithm in place of the built-in one.
   * @param eligibilityAlgorithm decides which commands are eligible; may be null for the built-in
   */
  CacheabilityResolver withEligibilityAlgorithm(EligibilityAlgorithm eligibilityAlgorithm) {
    return eligibilityAlgorithm == null ? this
        : new CacheabilityResolver(metadataResolver, intentCacheable, eligibilityAlgorithm);
  }

  // same intent and algorithm over another metadata source; the shared default policy is reused
  // as is
  CacheabilityResolver withMetadataResolver(CommandMetadataResolver metadataResolver) {
    return metadataResolver == this.metadataResolver ? this
        : new CacheabilityResolver(metadataResolver, intentCacheable, eligibilityAlgorithm);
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
    return metadata == null ? null : eligibilityAlgorithm.isEligible(metadata, arguments);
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
}
