package redis.clients.jedis.util;

import java.io.UnsupportedEncodingException;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import redis.clients.jedis.HostAndPort;
import redis.clients.jedis.Protocol;
import redis.clients.jedis.RedisProtocol;

/**
 * Utility class for handling Redis URIs.
 * This class provides methods to extract various components from a Redis URI,
 * such as host, port, user, password, database index, and protocol.
 * It also includes methods to validate the URI and check its scheme.
 *
 * <h2>URI syntax</h2>
 *
 * <blockquote>
 * <i>redis[s]</i><b>{@code ://}</b>[[<i>username</i>]<i>[{@code :}password</i>]@]
 * <i>host</i>[<b>{@code :}</b><i>port</i>][<b>{@code /}</b><i>database</i>]
 * </blockquote>
 *
 *
 * <h2>Authentication</h2>
 * <p>Authentication details can be provided in the URI in the form of a username and password.
 * Redis URIs may contain authentication details that effectively lead to usernames with passwords,
 * password-only, or no authentication.</p>
 * <h3>Examples:</h3>
 * <ul>
 *   <li><b>Username and Password:</b> redis://username:password@host:port</li>
 *   <li><b>Password-only:</b> redis://:password@host:port</li>
 *   <li><b>Empty password:</b> redis://username:@host:port</li>
 *   <li><b>No Authentication:</b> redis://host:port</li>
 * </ul>
 */
public final class JedisURIHelper {

  private static final String REDIS = "redis";
  private static final String REDISS = "rediss";

  private JedisURIHelper() {
    throw new InstantiationError("Must not instantiate this class");
  }

  public static HostAndPort getHostAndPort(URI uri) {
    return new HostAndPort(uri.getHost(), uri.getPort());
  }

  /**
   * Extracts the user from the given URI.
   * <p>
   * For details on the URI format and authentication examples, see {@link JedisURIHelper}.
   * </p>
   * @param uri the URI to extract the user from
   * @return the user as a String, or null if user is empty or the URI has no userinfo component
   */
  public static String getUser(URI uri) {
    String userInfo = uri.getRawUserInfo();
    if (userInfo != null) {
      String user = decode(userInfo.split(":", 2)[0]);
      if (user.isEmpty()) {
        user = null; // return null user is not specified
      }
      return user;
    }
    return null;
  }

  /**
   * Extracts the password from the given URI.
   * <p>
   * For details on the URI format and authentication examples, see {@link JedisURIHelper}.
   * </p>
   * @param uri the URI to extract the password from
   * @return the password, or null if the URI has no userinfo component
   * @throws IllegalArgumentException if the URI has a userinfo component without a password
   */
  public static String getPassword(URI uri) {
    String userInfo = uri.getRawUserInfo();
    if (userInfo != null) {
      String[] userAndPassword = userInfo.split(":", 2);
      if (userAndPassword.length < 2) {
        throw new IllegalArgumentException("Password not provided in uri.");
      }
      return decode(userAndPassword[1]);
    }
    return null;
  }

  /**
   * Percent-decodes a single component of the raw userinfo. {@link URI#getUserInfo()} cannot be
   * used before the {@code ':'} split, because it decodes first: a percent-encoded {@code ':'}
   * ({@code %3A}) inside the username becomes a literal {@code ':'} and shifts the split point, so
   * {@code redis://us%3Aer:pw@host} is read as user {@code us} with password {@code er:pw} instead
   * of user {@code us:er} with password {@code pw}. Splitting the raw userinfo keeps the boundary
   * intact and each half is decoded here. {@code '+'} is a literal in userinfo (not a space as in
   * form data), so it is guarded from {@link URLDecoder}.
   */
  private static String decode(String value) {
    try {
      return URLDecoder.decode(value.replace("+", "%2B"), StandardCharsets.UTF_8.name());
    } catch (UnsupportedEncodingException e) {
      throw new IllegalStateException(e); // UTF-8 is always supported
    }
  }

  /**
   * Checks if the given URI has a database index component.
   *
   * @param uri the URI to check
   * @return true if the URI has a database index component, false otherwise
   */
  public static boolean hasDbIndex(URI uri) {
    if (uri.getPath() == null || uri.getPath().isEmpty()) {
      return false;
    }

    String[] pathSplit = uri.getPath().split("/", 2);

    return pathSplit.length > 1 && !pathSplit[1].isEmpty();
  }

  /**
   * Returns the database index from the given URI.
   *
   * @param uri
   * @return database index, or default database (0) if not specified
   */
  public static int getDBIndex(URI uri) {
    String[] pathSplit = uri.getPath().split("/", 2);
    if (pathSplit.length > 1) {
      String dbIndexStr = pathSplit[1];
      if (dbIndexStr.isEmpty()) {
        return Protocol.DEFAULT_DATABASE;
      }
      return Integer.parseInt(dbIndexStr);
    } else {
      return Protocol.DEFAULT_DATABASE;
    }
  }

  /**
   * Returns the Redis protocol from the given URI.
   *
   * @param uri
   * @return Redis protocol, or null if not specified
   */
  public static RedisProtocol getRedisProtocol(URI uri) {
    // Split the raw query before decoding, for the same reason as the raw userinfo in
    // getUser/getPassword: URI.getQuery() decodes first, so a percent-encoded '&' or '='
    // inside another parameter's value (e.g. ?label=a%26protocol%3D2&protocol=3) would
    // become a real delimiter and be read as an extra protocol parameter.
    if (uri.getRawQuery() == null) return null;

    String[] params = uri.getRawQuery().split("&");
    for (String param : params) {
      int idx = param.indexOf("=");
      if (idx < 0) continue;
      if ("protocol".equals(decode(param.substring(0, idx)))) {
        String ver = decode(param.substring(idx + 1));
        for (RedisProtocol proto : RedisProtocol.values()) {
          if (proto.version().equals(ver)) {
            return proto;
          }
        }
        throw new IllegalArgumentException("Unknown protocol " + ver);
      }
    }
    return null; // null (default) when not defined
  }

  /**
   * Validates that the given URI is a valid Redis URI.
   * <p>
   * A valid Redis URI must:
   * <ul>
   *   <li>Have a scheme of "redis" or "rediss" (case-insensitive)</li>
   *   <li>Have a non-empty host</li>
   *   <li>Have a valid port defined</li>
   * </ul>
   * <p>
   *
   * @param uri the URI to validate
   * @return true if the URI is valid for Redis connections, false otherwise
   * @since 8.0.0 (scheme validation added)
   */
  public static boolean isValid(URI uri) {
    if (isEmpty(uri.getHost()) || uri.getPort() == -1) {
      return false;
    }
    // Scheme validation is security-critical: only redis:// and rediss:// allowed
    return isRedisScheme(uri) || isRedisSSLScheme(uri);
  }

  private static boolean isEmpty(String value) {
    return value == null || value.trim().length() == 0;
  }

  public static boolean isRedisScheme(URI uri) {
    return REDIS.equalsIgnoreCase(uri.getScheme());
  }

  public static boolean isRedisSSLScheme(URI uri) {
    return REDISS.equalsIgnoreCase(uri.getScheme());
  }

}
