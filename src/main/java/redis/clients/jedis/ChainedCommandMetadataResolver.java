package redis.clients.jedis;

/**
 * Two resolvers as one: the primary is asked first, with the arguments as given, and the fallback
 * answers what the primary does not know. Nothing is kept between calls, so a resolver whose
 * metadata changes over time is followed as it changes.
 */
final class ChainedCommandMetadataResolver implements CommandMetadataResolver {

  private final CommandMetadataResolver primary;
  private final CommandMetadataResolver fallback;

  ChainedCommandMetadataResolver(CommandMetadataResolver primary,
      CommandMetadataResolver fallback) {
    this.primary = primary;
    this.fallback = fallback;
  }

  @Override
  public CommandMetadata resolve(CommandArguments args) {
    CommandMetadata own = primary.resolve(args);
    if (own == null) {
      return fallback.resolve(args);
    }
    if (args.size() > 1 && !own.getSubcommands().isEmpty()) {
      // the primary stopped at a container: the subcommand may be one only the fallback knows
      CommandMetadata other = fallback.resolve(args);
      // a record named unlike the container is a subcommand of it
      if (other != null && !other.getName().equals(own.getName())) {
        return other;
      }
    }
    return own;
  }
}
