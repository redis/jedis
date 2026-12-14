package redis.clients.jedis.csc.util;

import java.util.List;
import java.util.Set;
import redis.clients.jedis.CommandMetadata;
import redis.clients.jedis.commands.ProtocolCommand;
import redis.clients.jedis.csc.CacheConfig;
import redis.clients.jedis.csc.DefaultCacheable;
import redis.clients.jedis.csc.Cacheable;

/**
 * A {@link Cacheable} that allows and denies by command and by String key, within the default
 * cacheable set.
 * @deprecated Provide the intent with {@link CacheConfig.Builder#intent(Cacheable)} instead: a
 *             {@link Cacheable} that tells which commands and keys to cache. To change whether a
 *             command is eligible at all, introduce a {@link CommandMetadata} override through the
 *             client builder's {@code commandMetadataResolver(...)} method.
 */
@Deprecated
public class AllowAndDenyListWithStringKeys implements Cacheable {

  private final Set<ProtocolCommand> allowCommands;
  private final Set<ProtocolCommand> denyCommands;

  private final Set<String> allowKeys;
  private final Set<String> denyKeys;

  @Deprecated
  public AllowAndDenyListWithStringKeys(Set<ProtocolCommand> allowCommands,
      Set<ProtocolCommand> denyCommands, Set<String> allowKeys, Set<String> denyKeys) {
    this.allowCommands = allowCommands;
    this.denyCommands = denyCommands;
    this.allowKeys = allowKeys;
    this.denyKeys = denyKeys;
  }

  @Override
  @Deprecated
  public boolean isCacheable(ProtocolCommand command, List<Object> keys) {
    if (allowCommands != null && !allowCommands.contains(command)) {
      return false;
    }
    if (denyCommands != null && denyCommands.contains(command)) {
      return false;
    }

    for (Object key : keys) {
      if (!(key instanceof String)) {
        return false;
      }
      if (allowKeys != null && !allowKeys.contains((String) key)) {
        return false;
      }
      if (denyKeys != null && denyKeys.contains((String) key)) {
        return false;
      }
    }

    return DefaultCacheable.isDefaultCacheableCommand(command);
  }
}
