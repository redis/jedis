package redis.clients.jedis;

import java.util.EnumSet;

import redis.clients.jedis.util.JedisAsserts;

/**
 * Answers the command flags and the cluster request and response policies from the records of a
 * {@link CommandMetadataResolver}, asking it on every call. Created through
 * {@link CommandFlagsRegistry#of(CommandMetadataResolver)}.
 */
class RoutingRegistryImpl implements CommandFlagsRegistry {

  private final CommandMetadataResolver metadataResolver;

  RoutingRegistryImpl(CommandMetadataResolver metadataResolver) {
    JedisAsserts.notNull(metadataResolver, "metadataResolver must not be null");
    this.metadataResolver = metadataResolver;
  }

  @Override
  public EnumSet<CommandFlag> getFlags(CommandArguments commandArguments) {
    CommandMetadata metadata = metadataResolver.resolve(commandArguments);
    return metadata == null ? EnumSet.noneOf(CommandFlag.class) : metadata.commandFlags();
  }

  @Override
  public RequestPolicy getRequestPolicy(CommandArguments commandArguments) {
    CommandMetadata metadata = metadataResolver.resolve(commandArguments);
    return metadata == null ? RequestPolicy.DEFAULT : metadata.getRequestPolicy();
  }

  @Override
  public ResponsePolicy getResponsePolicy(CommandArguments commandArguments) {
    CommandMetadata metadata = metadataResolver.resolve(commandArguments);
    return metadata == null ? ResponsePolicy.DEFAULT : metadata.getResponsePolicy();
  }
}
