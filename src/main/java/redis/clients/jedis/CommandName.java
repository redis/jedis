package redis.clients.jedis;

import java.util.Arrays;
import java.util.Locale;

import redis.clients.jedis.args.Rawable;
import redis.clients.jedis.util.SafeEncoder;

/**
 * The name of a command or subcommand as {@link CommandMetadata} carries it: a {@link Rawable} of
 * the upper-case name. Unlike the command and keyword constants of Jedis, two names of the same
 * bytes are equal, which makes a name the map key for metadata records.
 */
final class CommandName implements Rawable {

  private final byte[] raw;
  private final int hashCode;

  private CommandName(byte[] raw) {
    this.raw = raw;
    this.hashCode = Arrays.hashCode(raw);
  }

  /** The name for the given text: converted to upper case first, then to its bytes. */
  static CommandName of(String name) {
    return new CommandName(SafeEncoder.encode(name.toUpperCase(Locale.ENGLISH)));
  }

  /** The name the given command or keyword goes by; a name is returned as it is. */
  static CommandName of(Rawable rawable) {
    return rawable instanceof CommandName ? (CommandName) rawable
        : new CommandName(SafeEncoder.toUpperCase(rawable.getRaw()));
  }

  @Override
  public byte[] getRaw() {
    return raw;
  }

  @Override
  public int hashCode() {
    return hashCode;
  }

  @Override
  public boolean equals(Object obj) {
    return obj == this
        || (obj instanceof CommandName && Arrays.equals(raw, ((CommandName) obj).raw));
  }

  /** The name as text, for messages. */
  @Override
  public String toString() {
    return SafeEncoder.encode(raw);
  }
}
