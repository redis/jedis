package redis.clients.jedis.csc;

import redis.clients.jedis.CommandArguments;
import redis.clients.jedis.CommandMetadata;

/**
 * Decides whether the reply of a command is safe to keep in the client-side cache, from the
 * metadata of the command and the invocation at hand. The intent of the caller, set with
 * {@link CacheConfig.Builder#intent(Cacheable)}, is applied after this decision and can only narrow
 * it.
 * <p>
 * Jedis applies a built-in algorithm unless another one is set with
 * {@link CacheConfig.Builder#eligibilityAlgorithm(EligibilityAlgorithm)}. The built-in algorithm
 * allows a command only when all of the following hold: no {@code dont_cache} tip, the
 * {@code readonly} flag, no {@code blocking} flag, a key-name argument, no
 * {@code nondeterministic_output} tip, and no {@code script_runner} flag. A replacement decides
 * alone: the built-in rules no longer run, so it can allow a command whose replies the server does
 * not track, and no invalidation then removes such a reply from the cache.
 * <p>
 * The algorithm is asked on the calling thread, for every command a client with a cache executes.
 * Jedis keeps no verdict of an algorithm, so an implementation must be thread-safe and fast; one
 * that decides by the metadata alone may keep its own verdicts. A command without metadata is never
 * passed to the algorithm: it is not cached.
 * @since 8.2
 */
@FunctionalInterface
public interface EligibilityAlgorithm {

  /**
   * Decides whether the reply of the given invocation may be cached.
   * @param metadata the metadata record the invocation resolves to, which is the record of the
   *          subcommand when the arguments name a subcommand of a container command; never null
   * @param arguments the invocation: the command and its arguments
   * @return true if the reply of this invocation may be cached
   */
  boolean isEligible(CommandMetadata metadata, CommandArguments arguments);
}
