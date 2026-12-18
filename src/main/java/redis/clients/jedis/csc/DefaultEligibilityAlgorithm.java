package redis.clients.jedis.csc;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import redis.clients.jedis.CommandArguments;
import redis.clients.jedis.CommandMetadata;

/**
 * The built-in {@link EligibilityAlgorithm}. A command is eligible only when all of the following
 * hold: no {@code dont_cache} tip, the {@code readonly} flag, no {@code blocking} flag, a key-name
 * argument, no {@code nondeterministic_output} tip, and no {@code script_runner} flag.
 * <p>
 * The verdict depends on the metadata record alone, not on the invocation. It is settled when a
 * record is first seen and kept from then on, so a record seen later is judged like any other.
 */
final class DefaultEligibilityAlgorithm implements EligibilityAlgorithm {

  // A resolver that replaces its records over time leaves the verdicts of the old ones behind, so
  // the kept verdicts are dropped at this size; far above the records of one set of metadata
  static final int MAX_KEPT_VERDICTS = 8192;

  // Verdict of every record seen so far. Keyed by the record itself: CommandMetadata has identity
  // equality.
  private final Map<CommandMetadata, Boolean> verdicts = new ConcurrentHashMap<>();

  @Override
  public boolean isEligible(CommandMetadata metadata, CommandArguments arguments) {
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

  // for tests
  int keptVerdicts() {
    return verdicts.size();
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
