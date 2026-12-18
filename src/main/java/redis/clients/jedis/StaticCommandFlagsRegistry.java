package redis.clients.jedis;

import java.util.EnumSet;

import redis.clients.jedis.annots.Experimental;
import redis.clients.jedis.annots.Internal;

/**
 * Static implementation of CommandFlagsRegistry.
 * @deprecated Flags and policies are read from command metadata. To give a cluster client its own,
 *             pass a {@link CommandMetadataResolver} to the client builder's
 *             {@code commandMetadataResolver(...)} method instead of creating a registry. Where a
 *             registry is needed, create it with
 *             {@link CommandFlagsRegistry#of(CommandMetadataResolver)}.
 */
@Deprecated
@Internal
public class StaticCommandFlagsRegistry implements CommandFlagsRegistry {

  // Empty flags constant for commands with no flags
  public static final EnumSet<CommandFlag> EMPTY_FLAGS = EnumSet.noneOf(CommandFlag.class);

  // Default request policy for commands without a specific policy
  public static final RequestPolicy DEFAULT_REQUEST_POLICY = RequestPolicy.DEFAULT;

  // Default response policy for commands without a specific policy
  public static final ResponsePolicy DEFAULT_RESPONSE_POLICY = ResponsePolicy.DEFAULT;

  // over the shared command metadata (MetadataResolver)
  private static final StaticCommandFlagsRegistry REGISTRY = new StaticCommandFlagsRegistry(
      new MetadataResolver());

  private final CommandFlagsRegistry delegate;

  private StaticCommandFlagsRegistry(CommandMetadataResolver metadataResolver) {
    this.delegate = CommandFlagsRegistry.of(metadataResolver);
  }

  /**
   * Get the singleton instance of the static command flags registry.
   * <p>
   * DO NOT USE THIS METHOD UNLESS YOU KNOW WHAT YOU ARE DOING.
   * </p>
   * @return StaticCommandFlagsRegistry
   * @throws IllegalStateException when the command metadata failed to load, carrying the load
   *           failure as its cause; thrown on every call, the registry never runs on wrong
   *           information
   */
  public static StaticCommandFlagsRegistry registry() {
    return REGISTRY;
  }

  /**
   * Creates a command flags registry from the metadata of the given resolver: the command flags and
   * the cluster request and response policies of every command the resolver knows. Each call builds
   * a new registry; {@link #registry()} returns the shared one over the default metadata.
   * @param metadataResolver the source of the command metadata
   * @return a new registry over the resolver's metadata
   * @throws IllegalArgumentException if the resolver is null
   * @throws IllegalStateException if the resolver's metadata failed to load
   * @since 8.2
   */
  @Experimental
  public static StaticCommandFlagsRegistry create(CommandMetadataResolver metadataResolver) {
    return new StaticCommandFlagsRegistry(metadataResolver);
  }

  @Override
  public EnumSet<CommandFlag> getFlags(CommandArguments commandArguments) {
    return delegate.getFlags(commandArguments);
  }

  @Override
  public RequestPolicy getRequestPolicy(CommandArguments commandArguments) {
    return delegate.getRequestPolicy(commandArguments);
  }

  @Override
  public ResponsePolicy getResponsePolicy(CommandArguments commandArguments) {
    return delegate.getResponsePolicy(commandArguments);
  }
}
