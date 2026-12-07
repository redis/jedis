package redis.clients.jedis.csc;

import java.util.Collections;
import java.util.List;

import redis.clients.jedis.CommandMetadata;
import redis.clients.jedis.CommandObject;
import redis.clients.jedis.commands.ProtocolCommand;

/**
 * A default {@link Cacheable} implementation that uses the {@link CacheabilityResolver} to
 * determine the cacheability of commands. See csc-command-cacheability.md for more details and
 * other options.
 * @deprecated Will be removed in a future version. {@link CacheConfig} applies the default policy
 *             on its own. Provide the intent with {@link CacheConfig.Builder#intent(Cacheable)}
 *             to tell which invocations to cache, or introduce a {@link CommandMetadata} override
 *             through the client builder's {@code commandMetadataResolver(...)} method to change
 *             the eligibility of a command.
 */
@Deprecated
public class DefaultCacheable implements Cacheable {

  /**
   * @deprecated {@link CacheConfig} applies the default policy without this instance.
   */
  @Deprecated
  public static final DefaultCacheable INSTANCE = new DefaultCacheable();

  @Deprecated
  public DefaultCacheable() {
  }

  /**
   * @deprecated Ask the policy in effect instead, {@link CacheConfig#getCacheable()}.
   */
  @Deprecated
  public static boolean isDefaultCacheableCommand(ProtocolCommand command) {
    return INSTANCE.isCacheable(command, Collections.emptyList());
  }

  @Override
  @Deprecated
  public boolean isCacheable(ProtocolCommand command, List<Object> keys) {
    // resolved per call, not at construction: a metadata-load failure must reach the caller as
    // an IllegalStateException instead of failing this class's static initializer
    return CacheabilityResolver.defaultResolver().isCacheable(command, keys);
  }

  @Override
  public boolean isCacheable(CommandObject<?> commandObject) {
    // a subclass may override only the two-argument method; keep routing through it
    if (getClass() != DefaultCacheable.class) {
      return Cacheable.super.isCacheable(commandObject);
    }
    return CacheabilityResolver.defaultResolver().isCacheable(commandObject);
  }
}
