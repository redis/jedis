package redis.clients.jedis;

import redis.clients.jedis.annots.Experimental;

@Experimental
public interface MetadataRegistry extends CommandFlagsRegistry, CommandMetadataResolver {
}
