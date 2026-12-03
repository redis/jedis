package redis.clients.jedis;

import java.net.URI;
import java.util.function.Supplier;
import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocketFactory;

import redis.clients.jedis.authentication.AuthXManager;
import redis.clients.jedis.json.JsonObjectMapper;
import redis.clients.jedis.search.SearchProtocol;
import redis.clients.jedis.util.JedisAsserts;
import redis.clients.jedis.util.JedisURIHelper;

public final class DefaultJedisClientConfig implements JedisClientConfig {

  private final RedisProtocol redisProtocol;
  private final boolean autoNegotiateProtocol;

  private final int connectionTimeoutMillis;
  private final int socketTimeoutMillis;
  private final int blockingSocketTimeoutMillis;

  private volatile Supplier<RedisCredentials> credentialsProvider;
  private final int database;
  private final String clientName;

  private final boolean ssl;
  private final SSLSocketFactory sslSocketFactory;
  private final SSLParameters sslParameters;
  private final SslOptions sslOptions;
  private final HostnameVerifier hostnameVerifier;

  private final HostAndPortMapper hostAndPortMapper;

  private final ClientSetInfoConfig clientSetInfoConfig;

  private final boolean readOnlyForRedisClusterReplicas;

  private final AuthXManager authXManager;

  private final CommandKeyArgumentPreProcessor commandKeyArgumentPreProcessor;
  private final JsonObjectMapper jsonObjectMapper;
  private final int searchDialect;

  private DefaultJedisClientConfig(DefaultJedisClientConfig.Builder builder) {
    this.redisProtocol = builder.redisProtocol;
    this.autoNegotiateProtocol = builder.autoNegotiateProtocol;
    this.connectionTimeoutMillis = builder.connectionTimeoutMillis;
    this.socketTimeoutMillis = builder.socketTimeoutMillis;
    this.blockingSocketTimeoutMillis = builder.blockingSocketTimeoutMillis;
    this.credentialsProvider = builder.credentialsProvider;
    this.database = builder.database;
    this.clientName = builder.clientName;
    this.ssl = builder.ssl;
    this.sslSocketFactory = builder.sslSocketFactory;
    this.sslParameters = builder.sslParameters;
    this.sslOptions = builder.sslOptions;
    this.hostnameVerifier = builder.hostnameVerifier;
    this.hostAndPortMapper = builder.hostAndPortMapper;
    this.clientSetInfoConfig = builder.clientSetInfoConfig;
    this.readOnlyForRedisClusterReplicas = builder.readOnlyForRedisClusterReplicas;
    this.authXManager = builder.authXManager;
    this.commandKeyArgumentPreProcessor = builder.commandKeyArgumentPreProcessor;
    this.jsonObjectMapper = builder.jsonObjectMapper;
    this.searchDialect = builder.searchDialect;
  }

  @Override
  public RedisProtocol getRedisProtocol() {
    return redisProtocol;
  }

  @Override
  public boolean isAutoNegotiateProtocol() {
    return autoNegotiateProtocol;
  }

  @Override
  public int getConnectionTimeoutMillis() {
    return connectionTimeoutMillis;
  }

  @Override
  public int getSocketTimeoutMillis() {
    return socketTimeoutMillis;
  }

  @Override
  public int getBlockingSocketTimeoutMillis() {
    return blockingSocketTimeoutMillis;
  }

  @Override
  public String getUser() {
    return credentialsProvider.get().getUser();
  }

  @Override
  public String getPassword() {
    char[] password = credentialsProvider.get().getPassword();
    return password == null ? null : new String(password);
  }

  @Override
  public char[] getPasswordAsChars() {
    return credentialsProvider.get().getPassword().clone();
  }

  @Override
  public Supplier<RedisCredentials> getCredentialsProvider() {
    return credentialsProvider;
  }

  @Override
  public AuthXManager getAuthXManager() {
    return authXManager;
  }

  @Override
  public int getDatabase() {
    return database;
  }

  @Override
  public String getClientName() {
    return clientName;
  }

  @Override
  public boolean isSsl() {
    return ssl;
  }

  /**
   * @deprecated since 7.4.2, use {@link #getSslOptions()} instead.
   */
  @Deprecated
  @Override
  public SSLSocketFactory getSslSocketFactory() {
    return sslSocketFactory;
  }

  /**
   * @deprecated since 7.4.2, use {@link #getSslOptions()} instead.
   */
  @Deprecated
  @Override
  public SSLParameters getSslParameters() {
    return sslParameters;
  }

  @Override
  public SslOptions getSslOptions() {
    return sslOptions;
  }

  @Override
  public HostnameVerifier getHostnameVerifier() {
    return hostnameVerifier;
  }

  @Override
  public HostAndPortMapper getHostAndPortMapper() {
    return hostAndPortMapper;
  }

  @Override
  public ClientSetInfoConfig getClientSetInfoConfig() {
    return clientSetInfoConfig;
  }

  @Override
  public boolean isReadOnlyForRedisClusterReplicas() {
    return readOnlyForRedisClusterReplicas;
  }

  @Override
  public CommandKeyArgumentPreProcessor getCommandKeyArgumentPreProcessor() {
    return commandKeyArgumentPreProcessor;
  }

  @Override
  public JsonObjectMapper getJsonObjectMapper() {
    return jsonObjectMapper;
  }

  @Override
  public int getSearchDialect() {
    return searchDialect;
  }

  public static Builder builder() {
    return new Builder();
  }

  /**
   * Creates a new Builder pre-initialized with settings from the provided Redis URI.
   * <p>
   * The URI format is:
   * {@code redis[s]://[username:password@]host:port[/database][?protocol=version]}
   * </p>
   * <p>
   * Settings extracted from URI:
   * <ul>
   * <li>Credentials (username/password) if present in URI</li>
   * <li>Database index if specified in path</li>
   * <li>SSL enabled if scheme is "rediss"</li>
   * <li>Protocol version if specified in query parameters</li>
   * </ul>
   * @param redisUri the Redis URI to extract settings from
   * @return a new Builder pre-initialized from the URI
   */
  public static Builder builder(URI redisUri) {
    JedisAsserts.notNull(redisUri, "Redis URI must not be null");
    JedisAsserts.isTrue(JedisURIHelper.isValid(redisUri), "Invalid Redis URI");

    Builder builder = new Builder();

    // Extract and apply credentials if present
    String uriUser = JedisURIHelper.getUser(redisUri);
    String uriPassword = JedisURIHelper.getPassword(redisUri);

    if (uriUser != null || uriPassword != null) {
      builder.credentials(new DefaultRedisCredentials(uriUser, uriPassword));
    }

    if (JedisURIHelper.hasDbIndex(redisUri)) {
      builder.database(JedisURIHelper.getDBIndex(redisUri));
    }

    // Apply protocol if specified
    RedisProtocol uriProtocol = JedisURIHelper.getRedisProtocol(redisUri);
    if (uriProtocol != null) {
      builder.protocol(uriProtocol);
    }

    if (JedisURIHelper.isRedisSSLScheme(redisUri)) {
      builder.ssl(true);
    } else if (JedisURIHelper.isRedisScheme(redisUri)) {
      builder.ssl(false);
    }

    return builder;
  }

  public static class Builder {

    private RedisProtocol redisProtocol = null;
    private boolean autoNegotiateProtocol = true;

    private int connectionTimeoutMillis = Protocol.DEFAULT_TIMEOUT;
    private int socketTimeoutMillis = Protocol.DEFAULT_TIMEOUT;
    private int blockingSocketTimeoutMillis = 0;

    private String user = null;
    private String password = null;
    private char[] passwordAsChars = null;
    private Supplier<RedisCredentials> credentialsProvider;
    private int database = Protocol.DEFAULT_DATABASE;
    private String clientName = null;

    private boolean ssl = false;
    private SSLSocketFactory sslSocketFactory = null;
    private SSLParameters sslParameters = null;
    private SslOptions sslOptions = null;
    private HostnameVerifier hostnameVerifier = null;

    private HostAndPortMapper hostAndPortMapper = null;

    private ClientSetInfoConfig clientSetInfoConfig = ClientSetInfoConfig.DEFAULT;

    private boolean readOnlyForRedisClusterReplicas = false;

    private AuthXManager authXManager = null;

    private CommandKeyArgumentPreProcessor commandKeyArgumentPreProcessor = null;
    private JsonObjectMapper jsonObjectMapper = null;
    private int searchDialect = SearchProtocol.DEFAULT_DIALECT;

    private Builder() {
    }

    public DefaultJedisClientConfig build() {
      if (credentialsProvider == null) {
        credentialsProvider = new DefaultRedisCredentialsProvider(
            new DefaultRedisCredentials(user, password));
      }

      return new DefaultJedisClientConfig(this);
    }

    /**
     * Selects RESP3 strictly. Shortcut for {@code protocol(RedisProtocol.RESP3)}.
     * <p>
     * The remote server must support RESP3 and the {@code HELLO} command, needed to enforce it.
     * Takes precedence over auto-negotiation.
     * @return this
     * @see #protocol(RedisProtocol)
     * @see #autoNegotiateProtocol(boolean)
     * @see #serverDefaultProtocol()
     * @see JedisClientConfig#getRedisProtocol()
     */
    public Builder resp3() {
      return protocol(RedisProtocol.RESP3);
    }

    /**
     * Selects RESP2 strictly. Shortcut for {@code protocol(RedisProtocol.RESP2)}.
     * <p>
     * The remote server must support the {@code HELLO} command, needed to enforce it. Takes
     * precedence over auto-negotiation.
     * @return this
     * @see #protocol(RedisProtocol)
     * @see #autoNegotiateProtocol(boolean)
     * @see #serverDefaultProtocol()
     * @see JedisClientConfig#getRedisProtocol()
     */
    public Builder resp2() {
      return protocol(RedisProtocol.RESP2);
    }

    /**
     * The connection only authenticates and keeps the protocol the server starts with. The protocol
     * is not enforced; the client assumes RESP2.
     * <p>
     * Shortcut for {@code protocol(null).autoNegotiateProtocol(false)}.
     * @return this
     * @see #protocol(RedisProtocol)
     * @see #autoNegotiateProtocol(boolean)
     * @see JedisClientConfig#getRedisProtocol()
     */
    public Builder serverDefaultProtocol() {
      return protocol(null).autoNegotiateProtocol(false);
    }

    /**
     * Sets the protocol for the connection, or {@code null} (default) for none.
     * <ul>
     * <li>{@code RESP2} or {@code RESP3}: strict selection. The remote server must support the
     * protocol and the {@code HELLO} command, needed to enforce it. Takes precedence over
     * auto-negotiation.</li>
     * <li>{@code null}: no strict selection. {@link #autoNegotiateProtocol(boolean)} decides.</li>
     * </ul>
     * See {@link JedisClientConfig#getRedisProtocol()} for the supported configurations.
     * @param protocol the protocol, or {@code null}
     * @return this
     * @see #autoNegotiateProtocol(boolean)
     * @see #serverDefaultProtocol()
     */
    public Builder protocol(RedisProtocol protocol) {
      this.redisProtocol = protocol;
      return this;
    }

    /**
     * Whether the connection negotiates the protocol with the server. This setting is ignored when
     * a strict protocol is configured with {@link #protocol(RedisProtocol)}.
     * <p>
     * When {@code true} (default), the connection negotiates RESP3, then RESP2. If the protocol
     * cannot be negotiated (for example, the server does not support the {@code HELLO} command), it
     * falls back to the server default and assumes RESP2.
     * <p>
     * When {@code false} and no strict protocol is configured, the connection uses the server
     * default: the protocol is not enforced and the client assumes RESP2.
     * @param autoNegotiateProtocol whether to negotiate the protocol on connect
     * @return this
     * @see JedisClientConfig#getRedisProtocol()
     */
    public Builder autoNegotiateProtocol(boolean autoNegotiateProtocol) {
      this.autoNegotiateProtocol = autoNegotiateProtocol;
      return this;
    }

    public Builder timeoutMillis(int timeoutMillis) {
      this.connectionTimeoutMillis = timeoutMillis;
      this.socketTimeoutMillis = timeoutMillis;
      return this;
    }

    public Builder connectionTimeoutMillis(int connectionTimeoutMillis) {
      this.connectionTimeoutMillis = connectionTimeoutMillis;
      return this;
    }

    public Builder socketTimeoutMillis(int socketTimeoutMillis) {
      this.socketTimeoutMillis = socketTimeoutMillis;
      return this;
    }

    public Builder blockingSocketTimeoutMillis(int blockingSocketTimeoutMillis) {
      this.blockingSocketTimeoutMillis = blockingSocketTimeoutMillis;
      return this;
    }

    public Builder user(String user) {
      this.user = user;
      return this;
    }

    /**
     * @deprecated This method is deprecated in favor of {@link #passwordAsChars(char[])} due to security concerns.
     * Storing passwords as Strings can lead to security risks since Strings are immutable and stay in memory
     * until garbage collected. Use {@link #passwordAsChars(char[])} instead to handle passwords more securely.
     */
    public Builder password(String password) {
      this.password = password;
      return this;
    }

    public Builder passwordAsChars(char[] password) {
      this.passwordAsChars = password;
      return this;
    }

    public Builder credentials(RedisCredentials credentials) {
      this.credentialsProvider = new DefaultRedisCredentialsProvider(credentials);
      return this;
    }

    public Builder credentialsProvider(Supplier<RedisCredentials> credentials) {
      this.credentialsProvider = credentials;
      return this;
    }

    public Builder database(int database) {
      this.database = database;
      return this;
    }

    public Builder clientName(String clientName) {
      this.clientName = clientName;
      return this;
    }

    /**
     * Enable TLS/SSL for connections.
     * <p>
     * TLS is enabled when either {@code ssl(true)} or {@link #sslOptions(SslOptions)} is set.
     * {@link #sslOptions(SslOptions)} takes precedence; otherwise TLS uses
     * {@link #sslSocketFactory(SSLSocketFactory)} and {@link #sslParameters(SSLParameters)}.
     * @param ssl {@code true} to enable TLS/SSL
     * @return {@code this}
     * @deprecated since 7.4.2, use {@link #sslOptions(SslOptions)} instead. For TLS with JVM
     *             defaults use {@code sslOptions(SslOptions.defaults())}.
     */
    @Deprecated
    public Builder ssl(boolean ssl) {
      this.ssl = ssl;
      return this;
    }

    /**
     * @deprecated since 7.4.2, use {@link #sslOptions(SslOptions)} instead.
     */
    @Deprecated
    public Builder sslSocketFactory(SSLSocketFactory sslSocketFactory) {
      this.sslSocketFactory = sslSocketFactory;
      return this;
    }

    /**
     * @deprecated since 7.4.2, use {@link #sslOptions(SslOptions)} instead.
     */
    @Deprecated
    public Builder sslParameters(SSLParameters sslParameters) {
      this.sslParameters = sslParameters;
      return this;
    }

    /**
     * Recommended way to configure TLS/SSL connections.
     * <p>
     * When set, TLS is enabled and {@link #sslSocketFactory(SSLSocketFactory)} /
     * {@link #sslParameters(SSLParameters)} are ignored.
     * @param sslOptions TLS configuration
     * @return {@code this}
     * @see SslOptions
     */
    public Builder sslOptions(SslOptions sslOptions) {
      this.sslOptions = sslOptions;
      return this;
    }

    public Builder hostnameVerifier(HostnameVerifier hostnameVerifier) {
      this.hostnameVerifier = hostnameVerifier;
      return this;
    }

    public Builder hostAndPortMapper(HostAndPortMapper hostAndPortMapper) {
      this.hostAndPortMapper = hostAndPortMapper;
      return this;
    }

    public Builder clientSetInfoConfig(ClientSetInfoConfig setInfoConfig) {
      this.clientSetInfoConfig = setInfoConfig;
      return this;
    }

    /**
     * Enables reads from Redis Cluster replicas.
     * @see JedisClientConfig#isReadOnlyForRedisClusterReplicas()
     */
    public Builder readOnlyForRedisClusterReplicas() {
      this.readOnlyForRedisClusterReplicas = true;
      return this;
    }

    public Builder authXManager(AuthXManager authXManager) {
      this.authXManager = authXManager;
      return this;
    }

    /**
     * Sets a key argument pre-processor applied to every command before it is sent. Useful for
     * implementing key prefixing or other key rewriting strategies.
     * <p>
     * <b>Not honored by the legacy {@link Jedis} class</b> — only the {@link UnifiedJedis} family
     * reads this value when constructing its command pipeline.
     * @param commandKeyArgumentPreProcessor the pre-processor (or {@code null} to disable)
     * @return this
     */
    public Builder commandKeyArgumentPreProcessor(
        CommandKeyArgumentPreProcessor commandKeyArgumentPreProcessor) {
      this.commandKeyArgumentPreProcessor = commandKeyArgumentPreProcessor;
      return this;
    }

    /**
     * Sets a custom JSON object mapper used by RedisJSON commands. When unset, the default
     * Gson-based mapper is used.
     * <p>
     * <b>Not honored by the legacy {@link Jedis} class</b> — only the {@link UnifiedJedis} family
     * reads this value when constructing its command pipeline.
     * @param jsonObjectMapper the mapper (or {@code null} to fall back to the default)
     * @return this
     */
    public Builder jsonObjectMapper(JsonObjectMapper jsonObjectMapper) {
      this.jsonObjectMapper = jsonObjectMapper;
      return this;
    }

    /**
     * Sets the default search dialect for RediSearch commands. Defaults to
     * {@link SearchProtocol#DEFAULT_DIALECT}.
     * <p>
     * <b>Not honored by the legacy {@link Jedis} class</b> — only the {@link UnifiedJedis} family
     * reads this value when constructing its command pipeline.
     * @param searchDialect the dialect version (must not be 0)
     * @return this
     * @throws IllegalArgumentException if {@code searchDialect == 0}
     */
    public Builder searchDialect(int searchDialect) {
      if (searchDialect == 0) {
        throw new IllegalArgumentException("DIALECT=0 cannot be set.");
      }
      this.searchDialect = searchDialect;
      return this;
    }

    public Builder from(JedisClientConfig instance) {
      this.redisProtocol = instance.getRedisProtocol();
      this.autoNegotiateProtocol = instance.isAutoNegotiateProtocol();
      this.connectionTimeoutMillis = instance.getConnectionTimeoutMillis();
      this.socketTimeoutMillis = instance.getSocketTimeoutMillis();
      this.blockingSocketTimeoutMillis = instance.getBlockingSocketTimeoutMillis();
      this.credentialsProvider = instance.getCredentialsProvider();
      this.database = instance.getDatabase();
      this.clientName = instance.getClientName();
      this.ssl = instance.isSsl();
      this.sslSocketFactory = instance.getSslSocketFactory();
      this.sslParameters = instance.getSslParameters();
      this.sslOptions = instance.getSslOptions();
      this.hostnameVerifier = instance.getHostnameVerifier();
      this.hostAndPortMapper = instance.getHostAndPortMapper();
      this.clientSetInfoConfig = instance.getClientSetInfoConfig();
      this.readOnlyForRedisClusterReplicas = instance.isReadOnlyForRedisClusterReplicas();
      this.authXManager = instance.getAuthXManager();
      this.commandKeyArgumentPreProcessor = instance.getCommandKeyArgumentPreProcessor();
      this.jsonObjectMapper = instance.getJsonObjectMapper();
      this.searchDialect = instance.getSearchDialect();
      return this;
    }
  }

  /**
   * @deprecated Use {@link redis.clients.jedis.DefaultJedisClientConfig.Builder}.
   */
  @Deprecated
  public static DefaultJedisClientConfig create(int connectionTimeoutMillis, int soTimeoutMillis,
      int blockingSocketTimeoutMillis, String user, String password, int database,
      String clientName, boolean ssl, SSLSocketFactory sslSocketFactory,
      SSLParameters sslParameters, HostnameVerifier hostnameVerifier,
      HostAndPortMapper hostAndPortMapper) {
    Builder builder = builder();
    builder.connectionTimeoutMillis(connectionTimeoutMillis).socketTimeoutMillis(soTimeoutMillis)
        .blockingSocketTimeoutMillis(blockingSocketTimeoutMillis);
    if (user != null || password != null) {
      // deliberately not handling 'user != null && password == null' here
      builder.credentials(new DefaultRedisCredentials(user, password));
    }
    builder.database(database).clientName(clientName);
    builder.ssl(ssl).sslSocketFactory(sslSocketFactory).sslParameters(sslParameters)
        .hostnameVerifier(hostnameVerifier);
    builder.hostAndPortMapper(hostAndPortMapper);
    return builder.build();
  }

  /**
   * @deprecated Use
   *             {@link redis.clients.jedis.DefaultJedisClientConfig.Builder#from(redis.clients.jedis.JedisClientConfig)}.
   */
  @Deprecated
  public static DefaultJedisClientConfig copyConfig(JedisClientConfig copy) {
    Builder builder = builder();
    builder.protocol(copy.getRedisProtocol());
    builder.autoNegotiateProtocol(copy.isAutoNegotiateProtocol());
    builder.connectionTimeoutMillis(copy.getConnectionTimeoutMillis());
    builder.socketTimeoutMillis(copy.getSocketTimeoutMillis());
    builder.blockingSocketTimeoutMillis(copy.getBlockingSocketTimeoutMillis());

    Supplier<RedisCredentials> credentialsProvider = copy.getCredentialsProvider();
    if (credentialsProvider != null) {
      builder.credentialsProvider(credentialsProvider);
    } else {
      builder.user(copy.getUser());
      builder.password(copy.getPassword());
      builder.passwordAsChars(copy.getPasswordAsChars());
    }

    builder.database(copy.getDatabase());
    builder.clientName(copy.getClientName());

    builder.ssl(copy.isSsl());
    builder.sslSocketFactory(copy.getSslSocketFactory());
    builder.sslParameters(copy.getSslParameters());
    builder.hostnameVerifier(copy.getHostnameVerifier());
    builder.sslOptions(copy.getSslOptions());
    builder.hostAndPortMapper(copy.getHostAndPortMapper());

    builder.clientSetInfoConfig(copy.getClientSetInfoConfig());
    if (copy.isReadOnlyForRedisClusterReplicas()) {
      builder.readOnlyForRedisClusterReplicas();
    }

    builder.authXManager(copy.getAuthXManager());

    return builder.build();
  }
}
