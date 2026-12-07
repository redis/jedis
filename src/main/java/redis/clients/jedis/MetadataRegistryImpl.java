package redis.clients.jedis;

import java.util.Collection;
import java.util.EnumSet;

import redis.clients.jedis.util.JedisAsserts;

class MetadataRegistryImpl implements MetadataRegistry {

  private final CommandMetadataResolver metadataResolver;

  MetadataRegistryImpl(CommandMetadataResolver metadataResolver) {
    JedisAsserts.notNull(metadataResolver, "metadataResolver must not be null");
    this.metadataResolver = metadataResolver;
  }

  @Override
  public CommandMetadata resolve(CommandArguments args) {
    return metadataResolver.resolve(args);
  }

  @Override
  public Collection<CommandMetadata> allCommandMetadata() {
    return metadataResolver.allCommandMetadata();
  }

  @Override
  public CommandMetadataResolver withFallback(CommandMetadataResolver fallback) {
    return metadataResolver.withFallback(fallback);
  }

  @Override
  public EnumSet<CommandFlag> getFlags(CommandArguments commandArguments) {
    CommandMetadata metadata = resolve(commandArguments);
    return metadata == null ? EnumSet.noneOf(CommandFlag.class) : metadata.commandFlags();
  }

  @Override
  public RequestPolicy getRequestPolicy(CommandArguments commandArguments) {
    CommandMetadata metadata = resolve(commandArguments);
    return metadata == null ? RequestPolicy.DEFAULT : metadata.getRequestPolicy();
  }

  @Override
  public ResponsePolicy getResponsePolicy(CommandArguments commandArguments) {
    CommandMetadata metadata = resolve(commandArguments);
    return metadata == null ? ResponsePolicy.DEFAULT : metadata.getResponsePolicy();
  }
}
