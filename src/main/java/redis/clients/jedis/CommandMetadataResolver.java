package redis.clients.jedis;

import java.util.Collection;

import redis.clients.jedis.annots.Experimental;
import redis.clients.jedis.util.JedisAsserts;

/**
 * Source of {@link CommandMetadata} for one client. Client-side caching derives the cacheability of
 * a command from the metadata resolved here, and cluster clients build their command flags and
 * request/response policies from it.
 * <p>
 * Obtain resolvers from {@link CommandMetadataResolverFactory}, combine them with
 * {@link #withFallback(CommandMetadataResolver)}, and give one to a client through the client
 * builder's {@code commandMetadataResolver(...)} method.
 * @since 8.2
 */
@Experimental
public interface CommandMetadataResolver {

  /**
   * Returns the metadata of the command the given arguments are built for. The command is the first
   * of the arguments. When it is a container command and the argument after it names one of its
   * subcommands, the metadata of that subcommand is returned; in every other case the metadata of
   * the command itself is, so arguments that hold only a container command resolve the container.
   * Commands and subcommands are identified by their names, ignoring case; the arguments after them
   * are not looked at.
   * @param args the arguments of the command, for example {@code new CommandArguments(GET)}, or of
   *          the subcommand of a container command, for example
   *          {@code new CommandArguments(XINFO).add(STREAM)}
   * @return the metadata of the subcommand the arguments name, otherwise of the command;
   *         {@code null} when this resolver does not know the command
   * @throws IllegalArgumentException if the arguments are null
   * @since 8.2
   */
  CommandMetadata resolve(CommandArguments args);

  /**
   * Returns the metadata of every command this resolver knows. Subcommands are not listed on their
   * own; each is held by the record of its container command, see
   * {@link CommandMetadata#getSubcommands()}. These are the same records
   * {@link #resolve(CommandArguments)} returns.
   * @return the metadata records of all commands of this resolver
   * @since 8.2
   */
  Collection<CommandMetadata> allCommandMetadata();

  /**
   * Returns a resolver that asks this resolver first, with the arguments as they are given, and the
   * given fallback for what this resolver does not know. The two are combined command by command
   * and subcommand by subcommand: a container command both resolvers know keeps the record and the
   * subcommands of this resolver, and takes from the fallback the subcommands this resolver lacks.
   * @param fallback the resolver asked for commands and subcommands this resolver does not know
   * @return the combined resolver
   * @throws IllegalArgumentException if the fallback is null
   * @since 8.2
   */
  default CommandMetadataResolver withFallback(CommandMetadataResolver fallback) {
    JedisAsserts.notNull(fallback, "fallback must not be null");
    return new ChainedCommandMetadataResolver(this, fallback);
  }
}
