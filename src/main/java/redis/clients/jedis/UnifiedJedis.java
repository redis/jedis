package redis.clients.jedis;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.json.JSONArray;

import redis.clients.jedis.annots.Experimental;
import redis.clients.jedis.args.*;
import redis.clients.jedis.bloom.*;
import redis.clients.jedis.commands.JedisCommands;
import redis.clients.jedis.commands.JedisBinaryCommands;
import redis.clients.jedis.commands.ProtocolCommand;
import redis.clients.jedis.commands.SampleBinaryKeyedCommands;
import redis.clients.jedis.commands.SampleKeyedCommands;
import redis.clients.jedis.commands.RedisModuleCommands;
import redis.clients.jedis.search.hybrid.FTHybridParams;
import redis.clients.jedis.search.hybrid.HybridResult;
import redis.clients.jedis.util.CompareCondition;
import redis.clients.jedis.csc.Cache;
import redis.clients.jedis.csc.CacheConnection;
import redis.clients.jedis.exceptions.JedisException;
import redis.clients.jedis.executors.*;
import redis.clients.jedis.json.JsonSetParams;
import redis.clients.jedis.json.Path;
import redis.clients.jedis.json.Path2;
import redis.clients.jedis.params.VAddParams;
import redis.clients.jedis.params.VSimParams;
import redis.clients.jedis.resps.RawVector;
import redis.clients.jedis.json.JsonObjectMapper;
import redis.clients.jedis.mcf.MultiDbPipeline;
import redis.clients.jedis.mcf.MultiDbConnectionProvider;
import redis.clients.jedis.mcf.MultiDbTransaction;
import redis.clients.jedis.params.*;
import redis.clients.jedis.providers.*;
import redis.clients.jedis.resps.*;
import redis.clients.jedis.search.*;
import redis.clients.jedis.search.aggr.AggregateIterator;
import redis.clients.jedis.search.aggr.AggregationBuilder;
import redis.clients.jedis.search.aggr.AggregationResult;
import redis.clients.jedis.search.aggr.FtAggregateIteration;
import redis.clients.jedis.search.schemafields.SchemaField;
import redis.clients.jedis.timeseries.*;
import redis.clients.jedis.util.IOUtils;
import redis.clients.jedis.util.KeyValue;

public class UnifiedJedis implements JedisCommands, JedisBinaryCommands,
    SampleKeyedCommands, SampleBinaryKeyedCommands, RedisModuleCommands,
    AutoCloseable {

  protected final ConnectionProvider provider;
  protected final CommandExecutor executor;
  protected final CommandObjects commandObjects;
  private final Cache cache;

  protected UnifiedJedis(ConnectionProvider provider, RedisProtocol protocol) {
    this(new DefaultCommandExecutor(provider), provider, protocol, (Cache) null);
  }

  @Experimental
  protected UnifiedJedis(ConnectionProvider provider, RedisProtocol protocol, Cache cache) {
    this(new DefaultCommandExecutor(provider), provider, protocol, cache);
  }

  /**
   * The constructor to directly use a {@link Connection}.
   * <p>
   * WARNING: Using this constructor means a {@link NullPointerException} will be occurred if
   * {@link UnifiedJedis#provider} is accessed.
   * @deprecated
   */
  @Deprecated
  protected UnifiedJedis(Connection connection) {
    this.provider = null;
    this.executor = new SimpleCommandExecutor(connection);
    this.commandObjects = newCommandObjects(RedisProtocol.orServerDefault(connection.getRedisProtocol()));

    if (connection instanceof CacheConnection) {
      this.cache = ((CacheConnection) connection).getCache();
    } else {
      this.cache = null;
    }
  }

  /**
   * @deprecated Use {@link RedisClient#builder()} to configure the client with retry settings.
   */
  @Deprecated
  public UnifiedJedis(ConnectionProvider provider, int maxAttempts, Duration maxTotalRetriesDuration) {
    this(new RetryableCommandExecutor(provider, maxAttempts, maxTotalRetriesDuration), provider,
        (RedisProtocol) null, null);
  }

  /**
   * Builder-facing constructor. The client owns {@link CommandObjects} construction: it reads the
   * protocol (and the {@code CommandObjects} knobs) from {@code clientConfig}, probes the provider
   * when the protocol is left unspecified, then delegates to
   * {@link #newCommandObjects(RedisProtocol)} so subclasses can supply a specialized type (e.g.
   * {@code ClusterCommandObjects}).
   */
  @Experimental
  protected UnifiedJedis(CommandExecutor executor, ConnectionProvider provider,
      JedisClientConfig clientConfig, Cache cache) {
    this(executor, provider, clientConfig != null ? clientConfig.getRedisProtocol() : null,
        clientConfig, cache);
  }

  /**
   * Legacy constructor for code paths that have only a {@link RedisProtocol} in hand (no
   * {@link JedisClientConfig}). Command-objects-level knobs (key pre-processor, JSON mapper, search
   * dialect) fall back to library defaults.
   */
  protected UnifiedJedis(CommandExecutor executor, ConnectionProvider provider,
      RedisProtocol protocol, Cache cache) {
    this(executor, provider, protocol, null, cache);
  }

  private UnifiedJedis(CommandExecutor executor, ConnectionProvider provider,
      RedisProtocol protocol, JedisClientConfig clientConfig, Cache cache) {

    this.provider = provider;
    this.executor = executor;

    // When the protocol is left unspecified, auto-negotiation may have resolved it to either
    // RESP2 or RESP3 on the wire. Probe a connection to learn the actual value so the command
    // objects parse replies with the correct decoder. If the probe fails or the connection has
    // not yet negotiated, fall back to RESP2 — matching the wire default and preserving lazy
    // construction semantics.
    RedisProtocol resolvedProtocol = protocol;
    if (resolvedProtocol == null && provider != null) {
      try {
        if (provider instanceof ManagedConnectionProvider) {
          Connection conn = provider.getConnection();
          if (conn != null) {
            resolvedProtocol = conn.getRedisProtocol();
          }
        } else {
          try (Connection conn = provider.getConnection()) {
            if (conn != null) {
              resolvedProtocol = conn.getRedisProtocol();
            }
          }
        }
      } catch (JedisException ignored) {
      }
    }
    if (resolvedProtocol == null) {
      resolvedProtocol = RedisProtocol.RESP2;
    }

    if (cache != null && resolvedProtocol != RedisProtocol.RESP3) {
      throw new IllegalArgumentException("Client-side caching is only supported with RESP3.");
    }

    this.commandObjects = newCommandObjects(resolvedProtocol);
    applyCommandObjectsConfiguration(commandObjects, clientConfig);
    this.cache = cache;
  }

  /**
   * Factory hook for the {@link CommandObjects} instance held by this client. Subclasses (e.g.
   * {@link JedisCluster}) override to return their specialized subtype. Called from the
   * {@link UnifiedJedis} constructor — must not depend on subclass instance state.
   */
  protected CommandObjects newCommandObjects(RedisProtocol protocol) {
    return new CommandObjects(protocol);
  }

  /**
   * Applies the {@code CommandObjects}-level knobs ({@code commandKeyArgumentPreProcessor},
   * {@code jsonObjectMapper}, {@code searchDialect}) carried by {@code clientConfig} onto the
   * freshly constructed instance. Called once from the {@link UnifiedJedis} constructor after
   * {@link #newCommandObjects(RedisProtocol)}, and by {@link ClusterPipeline} when it builds its
   * own command objects from a {@link JedisClientConfig}.
   */
  static void applyCommandObjectsConfiguration(CommandObjects target, JedisClientConfig clientConfig) {
    if (clientConfig == null) {
      return;
    }
    CommandKeyArgumentPreProcessor preProcessor = clientConfig.getCommandKeyArgumentPreProcessor();
    if (preProcessor != null) {
      target.setKeyArgumentPreProcessor(preProcessor);
    }
    JsonObjectMapper mapper = clientConfig.getJsonObjectMapper();
    if (mapper != null) {
      target.setJsonObjectMapper(mapper);
    }
    int dialect = clientConfig.getSearchDialect();
    if (dialect != SearchProtocol.DEFAULT_DIALECT) {
      target.setDefaultSearchDialect(dialect);
    }
  }

  @Override
  public void close() {
    IOUtils.closeQuietly(this.executor);
  }

  public final <T> T executeCommand(CommandObject<T> commandObject) {
    return executor.executeCommand(commandObject);
  }

  public Cache getCache() {
    return cache;
  }

  public String ping() {
    return executeCommand(commandObjects.ping());
  }

  public String echo(String string) {
    return executeCommand(commandObjects.echo(string));
  }

  public String flushDB() {
    return executeCommand(commandObjects.flushDB());
  }

  public String flushAll() {
    return executeCommand(commandObjects.flushAll());
  }

  /**
   * Returns configuration parameters matching the given pattern.
   * <p>
   * CONFIG GET is a keyless command with the {@code DEFAULT} request policy. In a Redis OSS Cluster
   * deployment, keyless commands with the default request policy are executed on an arbitrary
   * (random) shard, so the result reflects the configuration of that single node only and may
   * differ across shards.
   *
   * @param pattern glob-style pattern to match configuration parameter names
   * @return a map of matching parameter names to their values from a single, arbitrary shard
   * @see <a href="https://redis.io/docs/latest/develop/reference/command-tips/#request_policy">Request
   *     policy</a>
   */
  @Experimental
  public Map<String, String> configGet(String pattern) {
    return executeCommand(commandObjects.configGet(pattern));
  }

  /**
   * Returns configuration parameters matching the given pattern.
   * <p>
   * CONFIG GET is a keyless command with the {@code DEFAULT} request policy. In a Redis OSS Cluster
   * deployment, keyless commands with the default request policy are executed on an arbitrary
   * (random) shard, so the result reflects the configuration of that single node only and may
   * differ across shards.
   *
   * @param patterns glob-style patterns to match configuration parameter names
   * @return a map of matching parameter names to their values from a single, arbitrary shard
   * @see <a href="https://redis.io/docs/latest/develop/reference/command-tips/#request_policy">Request
   *     policy</a>
   */
  @Experimental
  public Map<String, String> configGet(String... patterns) {
    return executeCommand(commandObjects.configGet(patterns));
  }

  public String configSet(String parameter, String value) {
    return executeCommand(commandObjects.configSet(parameter, value));
  }

  public String configSet(Map<String, String> parameterValues) {
    return executeCommand(commandObjects.configSet(parameterValues));
  }

  public String info() {
    return executeCommand(commandObjects.info());
  }

  public String info(String section) {
    return executeCommand(commandObjects.info(section));
  }

  public String hotkeysStart(HotkeysParams params) {
    return executeCommand(commandObjects.hotkeysStart(params));
  }

  public String hotkeysStop() {
    return executeCommand(commandObjects.hotkeysStop());
  }

  public String hotkeysReset() {
    return executeCommand(commandObjects.hotkeysReset());
  }

  public HotkeysInfo hotkeysGet() {
    return executeCommand(commandObjects.hotkeysGet());
  }

  // Key commands
  @Override
  public boolean exists(String key) {
    return executeCommand(commandObjects.exists(key));
  }

  @Override
  public long exists(String... keys) {
    return executeCommand(commandObjects.exists(keys));
  }

  @Override
  public long persist(String key) {
    return executeCommand(commandObjects.persist(key));
  }

  @Override
  public String type(String key) {
    return executeCommand(commandObjects.type(key));
  }

  @Override
  public boolean exists(byte[] key) {
    return executeCommand(commandObjects.exists(key));
  }

  @Override
  public long exists(byte[]... keys) {
    return executeCommand(commandObjects.exists(keys));
  }

  @Override
  public long persist(byte[] key) {
    return executeCommand(commandObjects.persist(key));
  }

  @Override
  public String type(byte[] key) {
    return executeCommand(commandObjects.type(key));
  }

  @Override
  public byte[] dump(String key) {
    return executeCommand(commandObjects.dump(key));
  }

  @Override
  public String restore(String key, long ttl, byte[] serializedValue) {
    return executeCommand(commandObjects.restore(key, ttl, serializedValue));
  }

  @Override
  public String restore(String key, long ttl, byte[] serializedValue, RestoreParams params) {
    return executeCommand(commandObjects.restore(key, ttl, serializedValue, params));
  }

  @Override
  public byte[] dump(byte[] key) {
    return executeCommand(commandObjects.dump(key));
  }

  @Override
  public String restore(byte[] key, long ttl, byte[] serializedValue) {
    return executeCommand(commandObjects.restore(key, ttl, serializedValue));
  }

  @Override
  public String restore(byte[] key, long ttl, byte[] serializedValue, RestoreParams params) {
    return executeCommand(commandObjects.restore(key, ttl, serializedValue, params));
  }

  @Override
  public long expire(String key, long seconds) {
    return executeCommand(commandObjects.expire(key, seconds));
  }

  @Override
  public long expire(String key, long seconds, ExpiryOption expiryOption) {
    return executeCommand(commandObjects.expire(key, seconds, expiryOption));
  }

  @Override
  public long pexpire(String key, long milliseconds) {
    return executeCommand(commandObjects.pexpire(key, milliseconds));
  }

  @Override
  public long pexpire(String key, long milliseconds, ExpiryOption expiryOption) {
    return executeCommand(commandObjects.pexpire(key, milliseconds, expiryOption));
  }

  @Override
  public long expireTime(String key) {
    return executeCommand(commandObjects.expireTime(key));
  }

  @Override
  public long pexpireTime(String key) {
    return executeCommand(commandObjects.pexpireTime(key));
  }

  @Override
  public long expireAt(String key, long unixTime) {
    return executeCommand(commandObjects.expireAt(key, unixTime));
  }

  @Override
  public long expireAt(String key, long unixTime, ExpiryOption expiryOption) {
    return executeCommand(commandObjects.expireAt(key, unixTime, expiryOption));
  }

  @Override
  public long pexpireAt(String key, long millisecondsTimestamp) {
    return executeCommand(commandObjects.pexpireAt(key, millisecondsTimestamp));
  }

  @Override
  public long pexpireAt(String key, long millisecondsTimestamp, ExpiryOption expiryOption) {
    return executeCommand(commandObjects.pexpireAt(key, millisecondsTimestamp, expiryOption));
  }

  @Override
  public long expire(byte[] key, long seconds) {
    return executeCommand(commandObjects.expire(key, seconds));
  }

  @Override
  public long expire(byte[] key, long seconds, ExpiryOption expiryOption) {
    return executeCommand(commandObjects.expire(key, seconds, expiryOption));
  }

  @Override
  public long pexpire(byte[] key, long milliseconds) {
    return executeCommand(commandObjects.pexpire(key, milliseconds));
  }

  @Override
  public long pexpire(byte[] key, long milliseconds, ExpiryOption expiryOption) {
    return executeCommand(commandObjects.pexpire(key, milliseconds, expiryOption));
  }

  @Override
  public long expireTime(byte[] key) {
    return executeCommand(commandObjects.expireTime(key));
  }

  @Override
  public long pexpireTime(byte[] key) {
    return executeCommand(commandObjects.pexpireTime(key));
  }

  @Override
  public long expireAt(byte[] key, long unixTime) {
    return executeCommand(commandObjects.expireAt(key, unixTime));
  }

  @Override
  public long expireAt(byte[] key, long unixTime, ExpiryOption expiryOption) {
    return executeCommand(commandObjects.expireAt(key, unixTime, expiryOption));
  }

  @Override
  public long pexpireAt(byte[] key, long millisecondsTimestamp) {
    return executeCommand(commandObjects.pexpireAt(key, millisecondsTimestamp));
  }

  @Override
  public long pexpireAt(byte[] key, long millisecondsTimestamp, ExpiryOption expiryOption) {
    return executeCommand(commandObjects.pexpireAt(key, millisecondsTimestamp, expiryOption));
  }

  @Override
  public long ttl(String key) {
    return executeCommand(commandObjects.ttl(key));
  }

  @Override
  public long pttl(String key) {
    return executeCommand(commandObjects.pttl(key));
  }

  @Override
  public long touch(String key) {
    return executeCommand(commandObjects.touch(key));
  }

  @Override
  public long touch(String... keys) {
    return executeCommand(commandObjects.touch(keys));
  }

  @Override
  public long ttl(byte[] key) {
    return executeCommand(commandObjects.ttl(key));
  }

  @Override
  public long pttl(byte[] key) {
    return executeCommand(commandObjects.pttl(key));
  }

  @Override
  public long touch(byte[] key) {
    return executeCommand(commandObjects.touch(key));
  }

  @Override
  public long touch(byte[]... keys) {
    return executeCommand(commandObjects.touch(keys));
  }

  @Override
  public List<String> sort(String key) {
    return executeCommand(commandObjects.sort(key));
  }

  @Override
  public List<String> sort(String key, SortingParams sortingParams) {
    return executeCommand(commandObjects.sort(key, sortingParams));
  }

  @Override
  public long sort(String key, String dstkey) {
    return executeCommand(commandObjects.sort(key, dstkey));
  }

  @Override
  public long sort(String key, SortingParams sortingParams, String dstkey) {
    return executeCommand(commandObjects.sort(key, sortingParams, dstkey));
  }

  @Override
  public List<String> sortReadonly(String key, SortingParams sortingParams) {
    return executeCommand(commandObjects.sortReadonly(key, sortingParams));
  }

  @Override
  public List<byte[]> sort(byte[] key) {
    return executeCommand(commandObjects.sort(key));
  }

  @Override
  public List<byte[]> sort(byte[] key, SortingParams sortingParams) {
    return executeCommand(commandObjects.sort(key, sortingParams));
  }

  @Override
  public long sort(byte[] key, byte[] dstkey) {
    return executeCommand(commandObjects.sort(key, dstkey));
  }

  @Override
  public List<byte[]> sortReadonly(byte[] key, SortingParams sortingParams) {
    return executeCommand(commandObjects.sortReadonly(key, sortingParams));
  }

  @Override
  public long sort(byte[] key, SortingParams sortingParams, byte[] dstkey) {
    return executeCommand(commandObjects.sort(key, sortingParams, dstkey));
  }

  @Override
  public long del(String key) {
    return executeCommand(commandObjects.del(key));
  }

  @Override
  public long delex(String key, CompareCondition condition) {
    return executeCommand(commandObjects.delex(key, condition));
  }

  @Override
  public long del(String... keys) {
    return executeCommand(commandObjects.del(keys));
  }

  @Override
  public long unlink(String key) {
    return executeCommand(commandObjects.unlink(key));
  }

  @Override
  public long delex(byte[] key, CompareCondition condition) {
    return executeCommand(commandObjects.delex(key, condition));
  }

  @Override
  public long unlink(String... keys) {
    return executeCommand(commandObjects.unlink(keys));
  }

  @Override
  public long del(byte[] key) {
    return executeCommand(commandObjects.del(key));
  }

  @Override
  public long del(byte[]... keys) {
    return executeCommand(commandObjects.del(keys));
  }

  @Override
  public long unlink(byte[] key) {
    return executeCommand(commandObjects.unlink(key));
  }

  @Override
  public long unlink(byte[]... keys) {
    return executeCommand(commandObjects.unlink(keys));
  }

  @Override
  public Long memoryUsage(String key) {
    return executeCommand(commandObjects.memoryUsage(key));
  }

  @Override
  public Long memoryUsage(String key, int samples) {
    return executeCommand(commandObjects.memoryUsage(key, samples));
  }

  @Override
  public Long memoryUsage(byte[] key) {
    return executeCommand(commandObjects.memoryUsage(key));
  }

  @Override
  public Long memoryUsage(byte[] key, int samples) {
    return executeCommand(commandObjects.memoryUsage(key, samples));
  }

  @Override
  public boolean copy(String srcKey, String dstKey, boolean replace) {
    return executeCommand(commandObjects.copy(srcKey, dstKey, replace));
  }

  @Override
  public String rename(String oldkey, String newkey) {
    return executeCommand(commandObjects.rename(oldkey, newkey));
  }

  @Override
  public long renamenx(String oldkey, String newkey) {
    return executeCommand(commandObjects.renamenx(oldkey, newkey));
  }

  @Override
  public boolean copy(byte[] srcKey, byte[] dstKey, boolean replace) {
    return executeCommand(commandObjects.copy(srcKey, dstKey, replace));
  }

  @Override
  public String rename(byte[] oldkey, byte[] newkey) {
    return executeCommand(commandObjects.rename(oldkey, newkey));
  }

  @Override
  public long renamenx(byte[] oldkey, byte[] newkey) {
    return executeCommand(commandObjects.renamenx(oldkey, newkey));
  }

  public long dbSize() {
    return executeCommand(commandObjects.dbSize());
  }

  @Override
  public Set<String> keys(String pattern) {
    return executeCommand(commandObjects.keys(pattern));
  }

  @Override
  public ScanResult<String> scan(String cursor) {
    return executeCommand(commandObjects.scan(cursor));
  }

  @Override
  public ScanResult<String> scan(String cursor, ScanParams params) {
    return executeCommand(commandObjects.scan(cursor, params));
  }

  @Override
  public ScanResult<String> scan(String cursor, ScanParams params, String type) {
    return executeCommand(commandObjects.scan(cursor, params, type));
  }

  /**
   * @param batchCount COUNT for each batch execution
   * @param match pattern
   * @return scan iteration
   */
  public ScanIteration scanIteration(int batchCount, String match) {
    return new ScanIteration(provider, batchCount, match);
  }

  /**
   * @param batchCount COUNT for each batch execution
   * @param match pattern
   * @param type key type
   * @return scan iteration
   */
  public ScanIteration scanIteration(int batchCount, String match, String type) {
    return new ScanIteration(provider, batchCount, match, type);
  }

  @Override
  public Set<byte[]> keys(byte[] pattern) {
    return executeCommand(commandObjects.keys(pattern));
  }

  @Override
  public ScanResult<byte[]> scan(byte[] cursor) {
    return executeCommand(commandObjects.scan(cursor));
  }

  @Override
  public ScanResult<byte[]> scan(byte[] cursor, ScanParams params) {
    return executeCommand(commandObjects.scan(cursor, params));
  }

  @Override
  public ScanResult<byte[]> scan(byte[] cursor, ScanParams params, byte[] type) {
    return executeCommand(commandObjects.scan(cursor, params, type));
  }

  @Override
  public long blessSet(String key, BlessFlag flag) {
    return executeCommand(commandObjects.blessSet(key, flag));
  }

  @Override
  public long blessSet(byte[] key, BlessFlag flag) {
    return executeCommand(commandObjects.blessSet(key, flag));
  }

  @Override
  public long blessClear(String key, BlessFlag flag) {
    return executeCommand(commandObjects.blessClear(key, flag));
  }

  @Override
  public long blessClear(byte[] key, BlessFlag flag) {
    return executeCommand(commandObjects.blessClear(key, flag));
  }

  @Override
  public List<BlessFlag> blessGet(String key) {
    return executeCommand(commandObjects.blessGet(key));
  }

  @Override
  public List<byte[]> blessGet(byte[] key) {
    return executeCommand(commandObjects.blessGet(key));
  }

  @Override
  public ScanResult<String> blessScan(String cursor, BlessFlag flag) {
    return executeCommand(commandObjects.blessScan(cursor, flag));
  }

  @Override
  public ScanResult<String> blessScan(String cursor, BlessFlag flag, int count) {
    return executeCommand(commandObjects.blessScan(cursor, flag, count));
  }

  @Override
  public ScanResult<byte[]> blessScan(byte[] cursor, BlessFlag flag) {
    return executeCommand(commandObjects.blessScan(cursor, flag));
  }

  @Override
  public ScanResult<byte[]> blessScan(byte[] cursor, BlessFlag flag, int count) {
    return executeCommand(commandObjects.blessScan(cursor, flag, count));
  }

  /**
   * Iterate the keys carrying {@code flag} on every primary node known to this client, each with
   * its own {@code BLESS SCAN} cursor. This is the cluster-safe counterpart of
   * {@link #blessScan(String, BlessFlag, int)}.
   * @param batchCount COUNT for each batch execution
   * @param flag the flag to filter on
   * @return bless scan iteration
   * @throws IllegalArgumentException if {@code flag} is {@code null}
   * @since 8.1
   */
  public BlessScanIteration blessScanIteration(int batchCount, BlessFlag flag) {
    // checked before the iteration pulls a connection from every primary node
    if (flag == null) {
      throw new IllegalArgumentException("BlessFlag must not be null.");
    }
    return new BlessScanIteration(provider, batchCount, flag);
  }

  @Override
  public String randomKey() {
    return executeCommand(commandObjects.randomKey());
  }

  @Override
  public byte[] randomBinaryKey() {
    return executeCommand(commandObjects.randomBinaryKey());
  }
  // Key commands

  // String commands
  @Override
  public String set(String key, String value) {
    return executeCommand(commandObjects.set(key, value));
  }

  @Override
  public String set(String key, String value, SetParams params) {
    return executeCommand(commandObjects.set(key, value, params));
  }

  @Override
  public String get(String key) {
    return executeCommand(commandObjects.get(key));
  }

  @Override
  public String digestKey(String key) {
    return executeCommand(commandObjects.digestKey(key));
  }

  @Override
  public String setGet(String key, String value) {
    return executeCommand(commandObjects.setGet(key, value));
  }

  @Override
  public String setGet(String key, String value, SetParams params) {
    return executeCommand(commandObjects.setGet(key, value, params));
  }

  @Override
  public String getDel(String key) {
    return executeCommand(commandObjects.getDel(key));
  }

  @Override
  public String getEx(String key, GetExParams params) {
    return executeCommand(commandObjects.getEx(key, params));
  }

  @Override
  public String set(byte[] key, byte[] value) {
    return executeCommand(commandObjects.set(key, value));
  }

  @Override
  public String set(byte[] key, byte[] value, SetParams params) {
    return executeCommand(commandObjects.set(key, value, params));
  }

  @Override
  public byte[] get(byte[] key) {
    return executeCommand(commandObjects.get(key));
  }

  @Override
  public byte[] digestKey(byte[] key) {
    return executeCommand(commandObjects.digestKey(key));
  }

  @Override
  public byte[] setGet(byte[] key, byte[] value) {
    return executeCommand(commandObjects.setGet(key, value));
  }

  @Override
  public byte[] setGet(byte[] key, byte[] value, SetParams params) {
    return executeCommand(commandObjects.setGet(key, value, params));
  }

  @Override
  public byte[] getDel(byte[] key) {
    return executeCommand(commandObjects.getDel(key));
  }

  @Override
  public byte[] getEx(byte[] key, GetExParams params) {
    return executeCommand(commandObjects.getEx(key, params));
  }

  @Override
  public boolean setbit(String key, long offset, boolean value) {
    return executeCommand(commandObjects.setbit(key, offset, value));
  }

  @Override
  public boolean getbit(String key, long offset) {
    return executeCommand(commandObjects.getbit(key, offset));
  }

  @Override
  public long setrange(String key, long offset, String value) {
    return executeCommand(commandObjects.setrange(key, offset, value));
  }

  @Override
  public String getrange(String key, long startOffset, long endOffset) {
    return executeCommand(commandObjects.getrange(key, startOffset, endOffset));
  }

  @Override
  public boolean setbit(byte[] key, long offset, boolean value) {
    return executeCommand(commandObjects.setbit(key, offset, value));
  }

  @Override
  public boolean getbit(byte[] key, long offset) {
    return executeCommand(commandObjects.getbit(key, offset));
  }

  @Override
  public long setrange(byte[] key, long offset, byte[] value) {
    return executeCommand(commandObjects.setrange(key, offset, value));
  }

  @Override
  public byte[] getrange(byte[] key, long startOffset, long endOffset) {
    return executeCommand(commandObjects.getrange(key, startOffset, endOffset));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#setGet(java.lang.String, java.lang.String)}.
   */
  @Deprecated
  @Override
  public String getSet(String key, String value) {
    return executeCommand(commandObjects.getSet(key, value));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#set(String, String, redis.clients.jedis.params.SetParams)} with {@link redis.clients.jedis.params.SetParams#nx()}.
   * Deprecated in Jedis 7.3.0. Mirrors Redis deprecation since 2.6.12.
   */
  @Deprecated
  @Override
  public long setnx(String key, String value) {
    return executeCommand(commandObjects.setnx(key, value));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#set(String, String, redis.clients.jedis.params.SetParams)} with {@link redis.clients.jedis.params.SetParams#ex(long)}.
   * Deprecated in Jedis 7.3.0. Mirrors Redis deprecation since 2.6.12.
   */
  @Deprecated
  @Override
  public String setex(String key, long seconds, String value) {
    return executeCommand(commandObjects.setex(key, seconds, value));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#set(String, String, redis.clients.jedis.params.SetParams)} with {@link redis.clients.jedis.params.SetParams#px(long)}.
   * Deprecated in Jedis 7.3.0. Mirrors Redis deprecation since 2.6.12.
   */
  @Deprecated
  @Override
  public String psetex(String key, long milliseconds, String value) {
    return executeCommand(commandObjects.psetex(key, milliseconds, value));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#setGet(byte[], byte[])}.
   */
  @Deprecated
  @Override
  public byte[] getSet(byte[] key, byte[] value) {
    return executeCommand(commandObjects.getSet(key, value));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#set(byte[], byte[], redis.clients.jedis.params.SetParams)} with {@link redis.clients.jedis.params.SetParams#nx()}.
   * Deprecated in Jedis 7.3.0. Mirrors Redis deprecation since 2.6.12.
   */
  @Deprecated
  @Override
  public long setnx(byte[] key, byte[] value) {
    return executeCommand(commandObjects.setnx(key, value));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#set(byte[], byte[], redis.clients.jedis.params.SetParams)} with {@link redis.clients.jedis.params.SetParams#ex(long)}.
   * Deprecated in Jedis 7.3.0. Mirrors Redis deprecation since 2.6.12.
   */
  @Deprecated
  @Override
  public String setex(byte[] key, long seconds, byte[] value) {
    return executeCommand(commandObjects.setex(key, seconds, value));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#set(byte[], byte[], redis.clients.jedis.params.SetParams)} with {@link redis.clients.jedis.params.SetParams#px(long)}.
   * Deprecated in Jedis 7.3.0. Mirrors Redis deprecation since 2.6.12.
   */
  @Deprecated
  @Override
  public String psetex(byte[] key, long milliseconds, byte[] value) {
    return executeCommand(commandObjects.psetex(key, milliseconds, value));
  }

  @Override
  public long incr(String key) {
    return executeCommand(commandObjects.incr(key));
  }

  @Override
  public long incrBy(String key, long increment) {
    return executeCommand(commandObjects.incrBy(key, increment));
  }

  @Override
  public double incrByFloat(String key, double increment) {
    return executeCommand(commandObjects.incrByFloat(key, increment));
  }

  @Override
  public List<Long> increx(String key) {
    return executeCommand(commandObjects.increx(key));
  }

  @Override
  public List<Long> increx(String key, long increment, IncrexParams params) {
    return executeCommand(commandObjects.increx(key, increment, params));
  }

  @Override
  public List<Double> increx(String key, double increment, IncrexFloatParams params) {
    return executeCommand(commandObjects.increx(key, increment, params));
  }

  @Override
  public long decr(String key) {
    return executeCommand(commandObjects.decr(key));
  }

  @Override
  public long decrBy(String key, long decrement) {
    return executeCommand(commandObjects.decrBy(key, decrement));
  }

  @Override
  public long incr(byte[] key) {
    return executeCommand(commandObjects.incr(key));
  }

  @Override
  public long incrBy(byte[] key, long increment) {
    return executeCommand(commandObjects.incrBy(key, increment));
  }

  @Override
  public double incrByFloat(byte[] key, double increment) {
    return executeCommand(commandObjects.incrByFloat(key, increment));
  }

  @Override
  public List<Long> increx(byte[] key) {
    return executeCommand(commandObjects.increx(key));
  }

  @Override
  public List<Long> increx(byte[] key, long increment, IncrexParams params) {
    return executeCommand(commandObjects.increx(key, increment, params));
  }

  @Override
  public List<Double> increx(byte[] key, double increment, IncrexFloatParams params) {
    return executeCommand(commandObjects.increx(key, increment, params));
  }

  @Override
  public long decr(byte[] key) {
    return executeCommand(commandObjects.decr(key));
  }

  @Override
  public long decrBy(byte[] key, long decrement) {
    return executeCommand(commandObjects.decrBy(key, decrement));
  }

  @Override
  public List<String> mget(String... keys) {
    return executeCommand(commandObjects.mget(keys));
  }

  @Override
  public String mset(String... keysvalues) {
    return executeCommand(commandObjects.mset(keysvalues));
  }

  @Override
  public long msetnx(String... keysvalues) {
    return executeCommand(commandObjects.msetnx(keysvalues));
  }

  @Override
  public boolean msetex(MSetExParams params, String... keysvalues) {
    return executeCommand(commandObjects.msetex(params, keysvalues));
  }

  @Override
  public List<byte[]> mget(byte[]... keys) {
    return executeCommand(commandObjects.mget(keys));
  }

  @Override
  public String mset(byte[]... keysvalues) {
    return executeCommand(commandObjects.mset(keysvalues));
  }

  @Override
  public boolean msetex(MSetExParams params, byte[]... keysvalues) {
    return executeCommand(commandObjects.msetex(params, keysvalues));
  }

  @Override
  public long msetnx(byte[]... keysvalues) {
    return executeCommand(commandObjects.msetnx(keysvalues));
  }

  @Override
  public long append(String key, String value) {
    return executeCommand(commandObjects.append(key, value));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#getrange(String, long, long)} instead.
   * Deprecated in Jedis 7.3.0. Mirrors Redis deprecation since 2.0.0.
   */
  @Deprecated
  @Override
  public String substr(String key, int start, int end) {
    return executeCommand(commandObjects.substr(key, start, end));
  }

  @Override
  public long strlen(String key) {
    return executeCommand(commandObjects.strlen(key));
  }

  @Override
  public long append(byte[] key, byte[] value) {
    return executeCommand(commandObjects.append(key, value));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#getrange(byte[], long, long)} instead.
   * Deprecated in Jedis 7.3.0. Mirrors Redis deprecation since 2.0.0.
   */
  @Deprecated
  @Override
  public byte[] substr(byte[] key, int start, int end) {
    return executeCommand(commandObjects.substr(key, start, end));
  }

  @Override
  public long strlen(byte[] key) {
    return executeCommand(commandObjects.strlen(key));
  }

  @Override
  public long bitcount(String key) {
    return executeCommand(commandObjects.bitcount(key));
  }

  @Override
  public long bitcount(String key, long start, long end) {
    return executeCommand(commandObjects.bitcount(key, start, end));
  }

  @Override
  public long bitcount(String key, long start, long end, BitCountOption option) {
    return executeCommand(commandObjects.bitcount(key, start, end, option));
  }

  @Override
  public long bitpos(String key, boolean value) {
    return executeCommand(commandObjects.bitpos(key, value));
  }

  @Override
  public long bitpos(String key, boolean value, BitPosParams params) {
    return executeCommand(commandObjects.bitpos(key, value, params));
  }

  @Override
  public List<Long> bitrangeintarray(String key, long start, long end) {
    return executeCommand(commandObjects.bitrangeintarray(key, start, end));
  }

  @Override
  public List<Long> bitrangeintarray(String key, long start, long end, BitRangeIntArrayParams params) {
    return executeCommand(commandObjects.bitrangeintarray(key, start, end, params));
  }

  @Override
  public long bitcount(byte[] key) {
    return executeCommand(commandObjects.bitcount(key));
  }

  @Override
  public long bitcount(byte[] key, long start, long end) {
    return executeCommand(commandObjects.bitcount(key, start, end));
  }

  @Override
  public long bitcount(byte[] key, long start, long end, BitCountOption option) {
    return executeCommand(commandObjects.bitcount(key, start, end, option));
  }

  @Override
  public long bitpos(byte[] key, boolean value) {
    return executeCommand(commandObjects.bitpos(key, value));
  }

  @Override
  public long bitpos(byte[] key, boolean value, BitPosParams params) {
    return executeCommand(commandObjects.bitpos(key, value, params));
  }

  @Override
  public List<Long> bitrangeintarray(byte[] key, long start, long end) {
    return executeCommand(commandObjects.bitrangeintarray(key, start, end));
  }

  @Override
  public List<Long> bitrangeintarray(byte[] key, long start, long end, BitRangeIntArrayParams params) {
    return executeCommand(commandObjects.bitrangeintarray(key, start, end, params));
  }

  @Override
  public List<Long> bitfield(String key, String... arguments) {
    return executeCommand(commandObjects.bitfield(key, arguments));
  }

  @Override
  public List<Long> bitfieldReadonly(String key, String... arguments) {
    return executeCommand(commandObjects.bitfieldReadonly(key, arguments));
  }

  @Override
  public List<Long> bitfield(byte[] key, byte[]... arguments) {
    return executeCommand(commandObjects.bitfield(key, arguments));
  }

  @Override
  public List<Long> bitfieldReadonly(byte[] key, byte[]... arguments) {
    return executeCommand(commandObjects.bitfieldReadonly(key, arguments));
  }

  @Override
  public long bitop(BitOP op, String destKey, String... srcKeys) {
    return executeCommand(commandObjects.bitop(op, destKey, srcKeys));
  }

  @Override
  public long bitop(BitOP op, byte[] destKey, byte[]... srcKeys) {
    return executeCommand(commandObjects.bitop(op, destKey, srcKeys));
  }

  @Override
  public LCSMatchResult lcs(String keyA, String keyB, LCSParams params) {
    return executeCommand(commandObjects.lcs(keyA, keyB, params));
  }

  @Override
  public LCSMatchResult lcs(byte[] keyA, byte[] keyB, LCSParams params) {
    return executeCommand(commandObjects.lcs(keyA, keyB, params));
  }
  // String commands

  // List commands
  @Override
  public long rpush(String key, String... string) {
    return executeCommand(commandObjects.rpush(key, string));
  }

  @Override
  public long lpush(String key, String... string) {
    return executeCommand(commandObjects.lpush(key, string));
  }

  @Override
  public long llen(String key) {
    return executeCommand(commandObjects.llen(key));
  }

  @Override
  public List<String> lrange(String key, long start, long stop) {
    return executeCommand(commandObjects.lrange(key, start, stop));
  }

  @Override
  public String ltrim(String key, long start, long stop) {
    return executeCommand(commandObjects.ltrim(key, start, stop));
  }

  @Override
  public String lindex(String key, long index) {
    return executeCommand(commandObjects.lindex(key, index));
  }

  @Override
  public long rpush(byte[] key, byte[]... args) {
    return executeCommand(commandObjects.rpush(key, args));
  }

  @Override
  public long lpush(byte[] key, byte[]... args) {
    return executeCommand(commandObjects.lpush(key, args));
  }

  @Override
  public long llen(byte[] key) {
    return executeCommand(commandObjects.llen(key));
  }

  @Override
  public List<byte[]> lrange(byte[] key, long start, long stop) {
    return executeCommand(commandObjects.lrange(key, start, stop));
  }

  @Override
  public String ltrim(byte[] key, long start, long stop) {
    return executeCommand(commandObjects.ltrim(key, start, stop));
  }

  @Override
  public byte[] lindex(byte[] key, long index) {
    return executeCommand(commandObjects.lindex(key, index));
  }

  @Override
  public String lset(String key, long index, String value) {
    return executeCommand(commandObjects.lset(key, index, value));
  }

  @Override
  public long lrem(String key, long count, String value) {
    return executeCommand(commandObjects.lrem(key, count, value));
  }

  @Override
  public String lpop(String key) {
    return executeCommand(commandObjects.lpop(key));
  }

  @Override
  public List<String> lpop(String key, int count) {
    return executeCommand(commandObjects.lpop(key, count));
  }

  @Override
  public String lset(byte[] key, long index, byte[] value) {
    return executeCommand(commandObjects.lset(key, index, value));
  }

  @Override
  public long lrem(byte[] key, long count, byte[] value) {
    return executeCommand(commandObjects.lrem(key, count, value));
  }

  @Override
  public byte[] lpop(byte[] key) {
    return executeCommand(commandObjects.lpop(key));
  }

  @Override
  public List<byte[]> lpop(byte[] key, int count) {
    return executeCommand(commandObjects.lpop(key, count));
  }

  @Override
  public Long lpos(String key, String element) {
    return executeCommand(commandObjects.lpos(key, element));
  }

  @Override
  public Long lpos(String key, String element, LPosParams params) {
    return executeCommand(commandObjects.lpos(key, element, params));
  }

  @Override
  public List<Long> lpos(String key, String element, LPosParams params, long count) {
    return executeCommand(commandObjects.lpos(key, element, params, count));
  }

  @Override
  public Long lpos(byte[] key, byte[] element) {
    return executeCommand(commandObjects.lpos(key, element));
  }

  @Override
  public Long lpos(byte[] key, byte[] element, LPosParams params) {
    return executeCommand(commandObjects.lpos(key, element, params));
  }

  @Override
  public List<Long> lpos(byte[] key, byte[] element, LPosParams params, long count) {
    return executeCommand(commandObjects.lpos(key, element, params, count));
  }

  @Override
  public String rpop(String key) {
    return executeCommand(commandObjects.rpop(key));
  }

  @Override
  public List<String> rpop(String key, int count) {
    return executeCommand(commandObjects.rpop(key, count));
  }

  @Override
  public byte[] rpop(byte[] key) {
    return executeCommand(commandObjects.rpop(key));
  }

  @Override
  public List<byte[]> rpop(byte[] key, int count) {
    return executeCommand(commandObjects.rpop(key, count));
  }

  @Override
  public long linsert(String key, ListPosition where, String pivot, String value) {
    return executeCommand(commandObjects.linsert(key, where, pivot, value));
  }

  @Override
  public long lpushx(String key, String... strings) {
    return executeCommand(commandObjects.lpushx(key, strings));
  }

  @Override
  public long rpushx(String key, String... strings) {
    return executeCommand(commandObjects.rpushx(key, strings));
  }

  @Override
  public long linsert(byte[] key, ListPosition where, byte[] pivot, byte[] value) {
    return executeCommand(commandObjects.linsert(key, where, pivot, value));
  }

  @Override
  public long lpushx(byte[] key, byte[]... args) {
    return executeCommand(commandObjects.lpushx(key, args));
  }

  @Override
  public long rpushx(byte[] key, byte[]... args) {
    return executeCommand(commandObjects.rpushx(key, args));
  }

  @Override
  public List<String> blpop(int timeout, String key) {
    return executeCommand(commandObjects.blpop(timeout, key));
  }

  @Override
  public KeyValue<String, String> blpop(double timeout, String key) {
    return executeCommand(commandObjects.blpop(timeout, key));
  }

  @Override
  public List<String> brpop(int timeout, String key) {
    return executeCommand(commandObjects.brpop(timeout, key));
  }

  @Override
  public KeyValue<String, String> brpop(double timeout, String key) {
    return executeCommand(commandObjects.brpop(timeout, key));
  }

  @Override
  public List<String> blpop(int timeout, String... keys) {
    return executeCommand(commandObjects.blpop(timeout, keys));
  }

  @Override
  public KeyValue<String, String> blpop(double timeout, String... keys) {
    return executeCommand(commandObjects.blpop(timeout, keys));
  }

  @Override
  public List<String> brpop(int timeout, String... keys) {
    return executeCommand(commandObjects.brpop(timeout, keys));
  }

  @Override
  public KeyValue<String, String> brpop(double timeout, String... keys) {
    return executeCommand(commandObjects.brpop(timeout, keys));
  }

  @Override
  public List<byte[]> blpop(int timeout, byte[]... keys) {
    return executeCommand(commandObjects.blpop(timeout, keys));
  }

  @Override
  public KeyValue<byte[], byte[]> blpop(double timeout, byte[]... keys) {
    return executeCommand(commandObjects.blpop(timeout, keys));
  }

  @Override
  public List<byte[]> brpop(int timeout, byte[]... keys) {
    return executeCommand(commandObjects.brpop(timeout, keys));
  }

  @Override
  public KeyValue<byte[], byte[]> brpop(double timeout, byte[]... keys) {
    return executeCommand(commandObjects.brpop(timeout, keys));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#lmove(String, String, ListDirection, ListDirection)} with
   * {@link ListDirection#RIGHT} and {@link ListDirection#LEFT}.
   * Deprecated in Jedis 7.3.0. Mirrors Redis deprecation since 6.2.0.
   */
  @Deprecated
  @Override
  public String rpoplpush(String srckey, String dstkey) {
    return executeCommand(commandObjects.rpoplpush(srckey, dstkey));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#blmove(String, String, ListDirection, ListDirection, double)} with
   * {@link ListDirection#RIGHT} and {@link ListDirection#LEFT}.
   * Deprecated in Jedis 7.3.0. Mirrors Redis deprecation since 6.2.0.
   */
  @Deprecated
  @Override
  public String brpoplpush(String source, String destination, int timeout) {
    return executeCommand(commandObjects.brpoplpush(source, destination, timeout));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#lmove(byte[], byte[], ListDirection, ListDirection)} with
   * {@link ListDirection#RIGHT} and {@link ListDirection#LEFT}.
   * Deprecated in Jedis 7.3.0. Mirrors Redis deprecation since 6.2.0.
   */
  @Deprecated
  @Override
  public byte[] rpoplpush(byte[] srckey, byte[] dstkey) {
    return executeCommand(commandObjects.rpoplpush(srckey, dstkey));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#blmove(byte[], byte[], ListDirection, ListDirection, double)} with
   * {@link ListDirection#RIGHT} and {@link ListDirection#LEFT}.
   * Deprecated in Jedis 7.3.0. Mirrors Redis deprecation since 6.2.0.
   */
  @Deprecated
  @Override
  public byte[] brpoplpush(byte[] source, byte[] destination, int timeout) {
    return executeCommand(commandObjects.brpoplpush(source, destination, timeout));
  }

  @Override
  public String lmove(String srcKey, String dstKey, ListDirection from, ListDirection to) {
    return executeCommand(commandObjects.lmove(srcKey, dstKey, from, to));
  }

  @Override
  public String blmove(String srcKey, String dstKey, ListDirection from, ListDirection to, double timeout) {
    return executeCommand(commandObjects.blmove(srcKey, dstKey, from, to, timeout));
  }

  @Override
  public byte[] lmove(byte[] srcKey, byte[] dstKey, ListDirection from, ListDirection to) {
    return executeCommand(commandObjects.lmove(srcKey, dstKey, from, to));
  }

  @Override
  public byte[] blmove(byte[] srcKey, byte[] dstKey, ListDirection from, ListDirection to, double timeout) {
    return executeCommand(commandObjects.blmove(srcKey, dstKey, from, to, timeout));
  }

  @Override
  public List<String> lmovem(String srcKey, String dstKey, ListDirection from, ListDirection to) {
    return executeCommand(commandObjects.lmovem(srcKey, dstKey, from, to));
  }

  @Override
  public List<String> lmovem(String srcKey, String dstKey, ListDirection from, ListDirection to, LMoveMParams params) {
    return executeCommand(commandObjects.lmovem(srcKey, dstKey, from, to, params));
  }

  @Override
  public List<String> blmovem(String srcKey, String dstKey, ListDirection from, ListDirection to, double timeout) {
    return executeCommand(commandObjects.blmovem(srcKey, dstKey, from, to, timeout));
  }

  @Override
  public List<String> blmovem(String srcKey, String dstKey, ListDirection from, ListDirection to, double timeout, LMoveMParams params) {
    return executeCommand(commandObjects.blmovem(srcKey, dstKey, from, to, timeout, params));
  }

  @Override
  public List<byte[]> lmovem(byte[] srcKey, byte[] dstKey, ListDirection from, ListDirection to) {
    return executeCommand(commandObjects.lmovem(srcKey, dstKey, from, to));
  }

  @Override
  public List<byte[]> lmovem(byte[] srcKey, byte[] dstKey, ListDirection from, ListDirection to, LMoveMParams params) {
    return executeCommand(commandObjects.lmovem(srcKey, dstKey, from, to, params));
  }

  @Override
  public List<byte[]> blmovem(byte[] srcKey, byte[] dstKey, ListDirection from, ListDirection to, double timeout) {
    return executeCommand(commandObjects.blmovem(srcKey, dstKey, from, to, timeout));
  }

  @Override
  public List<byte[]> blmovem(byte[] srcKey, byte[] dstKey, ListDirection from, ListDirection to, double timeout, LMoveMParams params) {
    return executeCommand(commandObjects.blmovem(srcKey, dstKey, from, to, timeout, params));
  }

  @Override
  public KeyValue<String, List<String>> lmpop(ListDirection direction, String... keys) {
    return executeCommand(commandObjects.lmpop(direction, keys));
  }

  @Override
  public KeyValue<String, List<String>> lmpop(ListDirection direction, int count, String... keys) {
    return executeCommand(commandObjects.lmpop(direction, count, keys));
  }

  @Override
  public KeyValue<String, List<String>> blmpop(double timeout, ListDirection direction, String... keys) {
    return executeCommand(commandObjects.blmpop(timeout, direction, keys));
  }

  @Override
  public KeyValue<String, List<String>> blmpop(double timeout, ListDirection direction, int count, String... keys) {
    return executeCommand(commandObjects.blmpop(timeout, direction, count, keys));
  }

  @Override
  public KeyValue<byte[], List<byte[]>> lmpop(ListDirection direction, byte[]... keys) {
    return executeCommand(commandObjects.lmpop(direction, keys));
  }

  @Override
  public KeyValue<byte[], List<byte[]>> lmpop(ListDirection direction, int count, byte[]... keys) {
    return executeCommand(commandObjects.lmpop(direction, count, keys));
  }

  @Override
  public KeyValue<byte[], List<byte[]>> blmpop(double timeout, ListDirection direction, byte[]... keys) {
    return executeCommand(commandObjects.blmpop(timeout, direction, keys));
  }

  @Override
  public KeyValue<byte[], List<byte[]>> blmpop(double timeout, ListDirection direction, int count, byte[]... keys) {
    return executeCommand(commandObjects.blmpop(timeout, direction, count, keys));
  }
  // List commands

  // Hash commands
  @Override
  public long hset(String key, String field, String value) {
    return executeCommand(commandObjects.hset(key, field, value));
  }

  @Override
  public long hset(String key, Map<String, String> hash) {
    return executeCommand(commandObjects.hset(key, hash));
  }

  @Override
  public long hsetex(String key, HSetExParams params, String field, String value) {
   return executeCommand(commandObjects.hsetex(key, params, field, value));
  }

  @Override
  public long hsetex(String key, HSetExParams params, Map<String, String> hash) {
    return executeCommand(commandObjects.hsetex(key, params, hash));
  }

  @Override
  public String hget(String key, String field) {
    return executeCommand(commandObjects.hget(key, field));
  }

  @Override
  public List<String> hgetex(String key, HGetExParams params, String... fields) {
    return executeCommand(commandObjects.hgetex(key, params, fields));
  }

  @Override
  public List<String> hgetdel(String key, String... fields) {
    return executeCommand(commandObjects.hgetdel(key, fields));
  }

  @Override
  public long hsetnx(String key, String field, String value) {
    return executeCommand(commandObjects.hsetnx(key, field, value));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#hset(String, Map)} instead.
   * Deprecated in Jedis 7.3.0. Mirrors Redis deprecation since 4.0.0.
   */
  @Deprecated
  @Override
  public String hmset(String key, Map<String, String> hash) {
    return executeCommand(commandObjects.hmset(key, hash));
  }

  @Override
  public List<String> hmget(String key, String... fields) {
    return executeCommand(commandObjects.hmget(key, fields));
  }

  @Override
  public long hset(byte[] key, byte[] field, byte[] value) {
    return executeCommand(commandObjects.hset(key, field, value));
  }

  @Override
  public long hset(byte[] key, Map<byte[], byte[]> hash) {
    return executeCommand(commandObjects.hset(key, hash));
  }

  @Override
  public long hsetex(byte[] key, HSetExParams params, byte[] field, byte[] value) {
   return executeCommand(commandObjects.hsetex(key, params, field, value));
  }

  @Override
  public long hsetex(byte[] key, HSetExParams params, Map<byte[], byte[]> hash) {
    return executeCommand(commandObjects.hsetex(key, params, hash));
  }

  @Override
  public byte[] hget(byte[] key, byte[] field) {
    return executeCommand(commandObjects.hget(key, field));
  }

  @Override
  public List<byte[]> hgetex(byte[] key, HGetExParams params, byte[]... fields) {
    return executeCommand(commandObjects.hgetex(key, params, fields));
  }

  @Override
  public List<byte[]> hgetdel(byte[] key, byte[]... fields) {
    return executeCommand(commandObjects.hgetdel(key, fields));
  }

  @Override
  public long hsetnx(byte[] key, byte[] field, byte[] value) {
    return executeCommand(commandObjects.hsetnx(key, field, value));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#hset(byte[], Map)} instead.
   * Deprecated in Jedis 7.3.0. Mirrors Redis deprecation since 4.0.0.
   */
  @Deprecated
  @Override
  public String hmset(byte[] key, Map<byte[], byte[]> hash) {
    return executeCommand(commandObjects.hmset(key, hash));
  }

  @Override
  public List<byte[]> hmget(byte[] key, byte[]... fields) {
    return executeCommand(commandObjects.hmget(key, fields));
  }

  // Hash Import (HIMPORT) commands

  // HIMPORT SET flows through the normal executor. The command carries a connection handler that
  // injects a lazy PREPARE before the SET on whichever connection the executor picks, so cluster
  // routing (by the SET's key), retry, and failover all apply.
  @Override
  public String himportSet(String key, HashImport fieldset, String... values) {
    HashImportSupport.checkArgs(fieldset, values.length);
    return executeCommand(commandObjects.himportSet(key, fieldset, values));
  }

  @Override
  public String himportSet(byte[] key, HashImport fieldset, byte[]... values) {
    HashImportSupport.checkArgs(fieldset, values.length);
    return executeCommand(commandObjects.himportSet(key, fieldset, values));
  }

  @Override
  public long hincrBy(String key, String field, long value) {
    return executeCommand(commandObjects.hincrBy(key, field, value));
  }

  @Override
  public double hincrByFloat(String key, String field, double value) {
    return executeCommand(commandObjects.hincrByFloat(key, field, value));
  }

  @Override
  public boolean hexists(String key, String field) {
    return executeCommand(commandObjects.hexists(key, field));
  }

  @Override
  public long hdel(String key, String... field) {
    return executeCommand(commandObjects.hdel(key, field));
  }

  @Override
  public long hlen(String key) {
    return executeCommand(commandObjects.hlen(key));
  }

  @Override
  public long hincrBy(byte[] key, byte[] field, long value) {
    return executeCommand(commandObjects.hincrBy(key, field, value));
  }

  @Override
  public double hincrByFloat(byte[] key, byte[] field, double value) {
    return executeCommand(commandObjects.hincrByFloat(key, field, value));
  }

  @Override
  public boolean hexists(byte[] key, byte[] field) {
    return executeCommand(commandObjects.hexists(key, field));
  }

  @Override
  public long hdel(byte[] key, byte[]... field) {
    return executeCommand(commandObjects.hdel(key, field));
  }

  @Override
  public long hlen(byte[] key) {
    return executeCommand(commandObjects.hlen(key));
  }

  @Override
  public Set<String> hkeys(String key) {
    return executeCommand(commandObjects.hkeys(key));
  }

  @Override
  public List<String> hvals(String key) {
    return executeCommand(commandObjects.hvals(key));
  }

  @Override
  public Map<String, String> hgetAll(String key) {
    return executeCommand(commandObjects.hgetAll(key));
  }

  @Override
  public Set<byte[]> hkeys(byte[] key) {
    return executeCommand(commandObjects.hkeys(key));
  }

  @Override
  public List<byte[]> hvals(byte[] key) {
    return executeCommand(commandObjects.hvals(key));
  }

  @Override
  public Map<byte[], byte[]> hgetAll(byte[] key) {
    return executeCommand(commandObjects.hgetAll(key));
  }

  @Override
  public String hrandfield(String key) {
    return executeCommand(commandObjects.hrandfield(key));
  }

  @Override
  public List<String> hrandfield(String key, long count) {
    return executeCommand(commandObjects.hrandfield(key, count));
  }

  @Override
  public List<Map.Entry<String, String>> hrandfieldWithValues(String key, long count) {
    return executeCommand(commandObjects.hrandfieldWithValues(key, count));
  }

  @Override
  public ScanResult<Map.Entry<String, String>> hscan(String key, String cursor, ScanParams params) {
    return executeCommand(commandObjects.hscan(key, cursor, params));
  }

  @Override
  public ScanResult<String> hscanNoValues(String key, String cursor, ScanParams params) {
    return executeCommand(commandObjects.hscanNoValues(key, cursor, params));
  }

  @Override
  public long hstrlen(String key, String field) {
    return executeCommand(commandObjects.hstrlen(key, field));
  }

  @Override
  public byte[] hrandfield(byte[] key) {
    return executeCommand(commandObjects.hrandfield(key));
  }

  @Override
  public List<byte[]> hrandfield(byte[] key, long count) {
    return executeCommand(commandObjects.hrandfield(key, count));
  }

  @Override
  public List<Map.Entry<byte[], byte[]>> hrandfieldWithValues(byte[] key, long count) {
    return executeCommand(commandObjects.hrandfieldWithValues(key, count));
  }

  @Override
  public ScanResult<Map.Entry<byte[], byte[]>> hscan(byte[] key, byte[] cursor, ScanParams params) {
    return executeCommand(commandObjects.hscan(key, cursor, params));
  }

  @Override
  public ScanResult<byte[]> hscanNoValues(byte[] key, byte[] cursor, ScanParams params) {
    return executeCommand(commandObjects.hscanNoValues(key, cursor, params));
  }

  @Override
  public long hstrlen(byte[] key, byte[] field) {
    return executeCommand(commandObjects.hstrlen(key, field));
  }

  @Override
  public List<Long> hexpire(String key, long seconds, String... fields) {
    return executeCommand(commandObjects.hexpire(key, seconds, fields));
  }

  @Override
  public List<Long> hexpire(String key, long seconds, ExpiryOption condition, String... fields) {
    return executeCommand(commandObjects.hexpire(key, seconds, condition, fields));
  }

  @Override
  public List<Long> hpexpire(String key, long milliseconds, String... fields) {
    return executeCommand(commandObjects.hpexpire(key, milliseconds, fields));
  }

  @Override
  public List<Long> hpexpire(String key, long milliseconds, ExpiryOption condition, String... fields) {
    return executeCommand(commandObjects.hpexpire(key, milliseconds, condition, fields));
  }

  @Override
  public List<Long> hexpireAt(String key, long unixTimeSeconds, String... fields) {
    return executeCommand(commandObjects.hexpireAt(key, unixTimeSeconds, fields));
  }

  @Override
  public List<Long> hexpireAt(String key, long unixTimeSeconds, ExpiryOption condition, String... fields) {
    return executeCommand(commandObjects.hexpireAt(key, unixTimeSeconds, condition, fields));
  }

  @Override
  public List<Long> hpexpireAt(String key, long unixTimeMillis, String... fields) {
    return executeCommand(commandObjects.hpexpireAt(key, unixTimeMillis, fields));
  }

  @Override
  public List<Long> hpexpireAt(String key, long unixTimeMillis, ExpiryOption condition, String... fields) {
    return executeCommand(commandObjects.hpexpireAt(key, unixTimeMillis, condition, fields));
  }

  @Override
  public List<Long> hexpire(byte[] key, long seconds, byte[]... fields) {
    return executeCommand(commandObjects.hexpire(key, seconds, fields));
  }

  @Override
  public List<Long> hexpire(byte[] key, long seconds, ExpiryOption condition, byte[]... fields) {
    return executeCommand(commandObjects.hexpire(key, seconds, condition, fields));
  }

  @Override
  public List<Long> hpexpire(byte[] key, long milliseconds, byte[]... fields) {
    return executeCommand(commandObjects.hpexpire(key, milliseconds, fields));
  }

  @Override
  public List<Long> hpexpire(byte[] key, long milliseconds, ExpiryOption condition, byte[]... fields) {
    return executeCommand(commandObjects.hpexpire(key, milliseconds, condition, fields));
  }

  @Override
  public List<Long> hexpireAt(byte[] key, long unixTimeSeconds, byte[]... fields) {
    return executeCommand(commandObjects.hexpireAt(key, unixTimeSeconds, fields));
  }

  @Override
  public List<Long> hexpireAt(byte[] key, long unixTimeSeconds, ExpiryOption condition, byte[]... fields) {
    return executeCommand(commandObjects.hexpireAt(key, unixTimeSeconds, condition, fields));
  }

  @Override
  public List<Long> hpexpireAt(byte[] key, long unixTimeMillis, byte[]... fields) {
    return executeCommand(commandObjects.hpexpireAt(key, unixTimeMillis, fields));
  }

  @Override
  public List<Long> hpexpireAt(byte[] key, long unixTimeMillis, ExpiryOption condition, byte[]... fields) {
    return executeCommand(commandObjects.hpexpireAt(key, unixTimeMillis, condition, fields));
  }

  @Override
  public List<Long> hexpireTime(String key, String... fields) {
    return executeCommand(commandObjects.hexpireTime(key, fields));
  }

  @Override
  public List<Long> hpexpireTime(String key, String... fields) {
    return executeCommand(commandObjects.hpexpireTime(key, fields));
  }

  @Override
  public List<Long> httl(String key, String... fields) {
    return executeCommand(commandObjects.httl(key, fields));
  }

  @Override
  public List<Long> hpttl(String key, String... fields) {
    return executeCommand(commandObjects.hpttl(key, fields));
  }

  @Override
  public List<Long> hexpireTime(byte[] key, byte[]... fields) {
    return executeCommand(commandObjects.hexpireTime(key, fields));
  }

  @Override
  public List<Long> hpexpireTime(byte[] key, byte[]... fields) {
    return executeCommand(commandObjects.hpexpireTime(key, fields));
  }

  @Override
  public List<Long> httl(byte[] key, byte[]... fields) {
    return executeCommand(commandObjects.httl(key, fields));
  }

  @Override
  public List<Long> hpttl(byte[] key, byte[]... fields) {
    return executeCommand(commandObjects.hpttl(key, fields));
  }

  @Override
  public List<Long> hpersist(String key, String... fields) {
    return executeCommand(commandObjects.hpersist(key, fields));
  }

  @Override
  public List<Long> hpersist(byte[] key, byte[]... fields) {
    return executeCommand(commandObjects.hpersist(key, fields));
  }
  // Hash commands

  // Set commands
  @Override
  public long sadd(String key, String... members) {
    return executeCommand(commandObjects.sadd(key, members));
  }

  @Override
  public Set<String> smembers(String key) {
    return executeCommand(commandObjects.smembers(key));
  }

  @Override
  public long srem(String key, String... members) {
    return executeCommand(commandObjects.srem(key, members));
  }

  @Override
  public String spop(String key) {
    return executeCommand(commandObjects.spop(key));
  }

  @Override
  public Set<String> spop(String key, long count) {
    return executeCommand(commandObjects.spop(key, count));
  }

  @Override
  public long scard(String key) {
    return executeCommand(commandObjects.scard(key));
  }

  @Override
  public boolean sismember(String key, String member) {
    return executeCommand(commandObjects.sismember(key, member));
  }

  @Override
  public List<Boolean> smismember(String key, String... members) {
    return executeCommand(commandObjects.smismember(key, members));
  }

  @Override
  public long sadd(byte[] key, byte[]... members) {
    return executeCommand(commandObjects.sadd(key, members));
  }

  @Override
  public Set<byte[]> smembers(byte[] key) {
    return executeCommand(commandObjects.smembers(key));
  }

  @Override
  public long srem(byte[] key, byte[]... members) {
    return executeCommand(commandObjects.srem(key, members));
  }

  @Override
  public byte[] spop(byte[] key) {
    return executeCommand(commandObjects.spop(key));
  }

  @Override
  public Set<byte[]> spop(byte[] key, long count) {
    return executeCommand(commandObjects.spop(key, count));
  }

  @Override
  public long scard(byte[] key) {
    return executeCommand(commandObjects.scard(key));
  }

  @Override
  public boolean sismember(byte[] key, byte[] member) {
    return executeCommand(commandObjects.sismember(key, member));
  }

  @Override
  public List<Boolean> smismember(byte[] key, byte[]... members) {
    return executeCommand(commandObjects.smismember(key, members));
  }

  @Override
  public String srandmember(String key) {
    return executeCommand(commandObjects.srandmember(key));
  }

  @Override
  public List<String> srandmember(String key, int count) {
    return executeCommand(commandObjects.srandmember(key, count));
  }

  @Override
  public ScanResult<String> sscan(String key, String cursor, ScanParams params) {
    return executeCommand(commandObjects.sscan(key, cursor, params));
  }

  @Override
  public byte[] srandmember(byte[] key) {
    return executeCommand(commandObjects.srandmember(key));
  }

  @Override
  public List<byte[]> srandmember(byte[] key, int count) {
    return executeCommand(commandObjects.srandmember(key, count));
  }

  @Override
  public ScanResult<byte[]> sscan(byte[] key, byte[] cursor, ScanParams params) {
    return executeCommand(commandObjects.sscan(key, cursor, params));
  }

  @Override
  public Set<String> sdiff(String... keys) {
    return executeCommand(commandObjects.sdiff(keys));
  }

  @Override
  public long sdiffstore(String dstkey, String... keys) {
    return executeCommand(commandObjects.sdiffstore(dstkey, keys));
  }

  @Override
  public long sdiffcard(String... keys) {
    return executeCommand(commandObjects.sdiffcard(keys));
  }

  @Override
  public long sdiffcard(List<String> keys) {
    return executeCommand(commandObjects.sdiffcard(keys));
  }

  @Override
  public long sdiffcard(String key1, String key2, SDiffCardParams params) {
    return executeCommand(commandObjects.sdiffcard(key1, key2, params));
  }

  @Override
  public long sdiffcard(List<String> keys, SDiffCardParams params) {
    return executeCommand(commandObjects.sdiffcard(keys, params));
  }

  @Override
  public Set<String> sinter(String... keys) {
    return executeCommand(commandObjects.sinter(keys));
  }

  @Override
  public long sinterstore(String dstkey, String... keys) {
    return executeCommand(commandObjects.sinterstore(dstkey, keys));
  }

  @Override
  public long sintercard(String... keys) {
    return executeCommand(commandObjects.sintercard(keys));
  }

  @Override
  public long sintercard(int limit, String... keys) {
    return executeCommand(commandObjects.sintercard(limit, keys));
  }

  @Override
  public Set<String> sunion(String... keys) {
    return executeCommand(commandObjects.sunion(keys));
  }

  @Override
  public long sunionstore(String dstkey, String... keys) {
    return executeCommand(commandObjects.sunionstore(dstkey, keys));
  }

  @Override
  public long sunioncard(String... keys) {
    return executeCommand(commandObjects.sunioncard(keys));
  }

  @Override
  public long sunioncard(List<String> keys) {
    return executeCommand(commandObjects.sunioncard(keys));
  }

  @Override
  public long sunioncard(String key1, String key2, SUnionCardParams params) {
    return executeCommand(commandObjects.sunioncard(key1, key2, params));
  }

  @Override
  public long sunioncard(List<String> keys, SUnionCardParams params) {
    return executeCommand(commandObjects.sunioncard(keys, params));
  }

  @Override
  public long smove(String srckey, String dstkey, String member) {
    return executeCommand(commandObjects.smove(srckey, dstkey, member));
  }

  @Override
  public List<Long> sexpire(String key, long seconds, String... members) {
    return executeCommand(commandObjects.sexpire(key, seconds, members));
  }

  @Override
  public List<Long> sexpire(String key, long seconds, ExpiryOption condition, String... members) {
    return executeCommand(commandObjects.sexpire(key, seconds, condition, members));
  }

  @Override
  public List<Long> spexpire(String key, long milliseconds, String... members) {
    return executeCommand(commandObjects.spexpire(key, milliseconds, members));
  }

  @Override
  public List<Long> spexpire(String key, long milliseconds, ExpiryOption condition, String... members) {
    return executeCommand(commandObjects.spexpire(key, milliseconds, condition, members));
  }

  @Override
  public List<Long> sexpireAt(String key, long unixTimeSeconds, String... members) {
    return executeCommand(commandObjects.sexpireAt(key, unixTimeSeconds, members));
  }

  @Override
  public List<Long> sexpireAt(String key, long unixTimeSeconds, ExpiryOption condition, String... members) {
    return executeCommand(commandObjects.sexpireAt(key, unixTimeSeconds, condition, members));
  }

  @Override
  public List<Long> spexpireAt(String key, long unixTimeMillis, String... members) {
    return executeCommand(commandObjects.spexpireAt(key, unixTimeMillis, members));
  }

  @Override
  public List<Long> spexpireAt(String key, long unixTimeMillis, ExpiryOption condition, String... members) {
    return executeCommand(commandObjects.spexpireAt(key, unixTimeMillis, condition, members));
  }

  @Override
  public List<Long> sttl(String key, String... members) {
    return executeCommand(commandObjects.sttl(key, members));
  }

  @Override
  public List<Long> spttl(String key, String... members) {
    return executeCommand(commandObjects.spttl(key, members));
  }

  @Override
  public List<Long> sexpireTime(String key, String... members) {
    return executeCommand(commandObjects.sexpireTime(key, members));
  }

  @Override
  public List<Long> spexpireTime(String key, String... members) {
    return executeCommand(commandObjects.spexpireTime(key, members));
  }

  @Override
  public List<Long> spersist(String key, String... members) {
    return executeCommand(commandObjects.spersist(key, members));
  }

  @Override
  public long sexpire(String key, long seconds, String member) {
    return executeCommand(commandObjects.sexpire(key, seconds, member));
  }

  @Override
  public long sexpire(String key, long seconds, ExpiryOption condition, String member) {
    return executeCommand(commandObjects.sexpire(key, seconds, condition, member));
  }

  @Override
  public long spexpire(String key, long milliseconds, String member) {
    return executeCommand(commandObjects.spexpire(key, milliseconds, member));
  }

  @Override
  public long spexpire(String key, long milliseconds, ExpiryOption condition, String member) {
    return executeCommand(commandObjects.spexpire(key, milliseconds, condition, member));
  }

  @Override
  public long sexpireAt(String key, long unixTimeSeconds, String member) {
    return executeCommand(commandObjects.sexpireAt(key, unixTimeSeconds, member));
  }

  @Override
  public long sexpireAt(String key, long unixTimeSeconds, ExpiryOption condition, String member) {
    return executeCommand(commandObjects.sexpireAt(key, unixTimeSeconds, condition, member));
  }

  @Override
  public long spexpireAt(String key, long unixTimeMillis, String member) {
    return executeCommand(commandObjects.spexpireAt(key, unixTimeMillis, member));
  }

  @Override
  public long spexpireAt(String key, long unixTimeMillis, ExpiryOption condition, String member) {
    return executeCommand(commandObjects.spexpireAt(key, unixTimeMillis, condition, member));
  }

  @Override
  public long sttl(String key, String member) {
    return executeCommand(commandObjects.sttl(key, member));
  }

  @Override
  public long spttl(String key, String member) {
    return executeCommand(commandObjects.spttl(key, member));
  }

  @Override
  public long sexpireTime(String key, String member) {
    return executeCommand(commandObjects.sexpireTime(key, member));
  }

  @Override
  public long spexpireTime(String key, String member) {
    return executeCommand(commandObjects.spexpireTime(key, member));
  }

  @Override
  public long spersist(String key, String member) {
    return executeCommand(commandObjects.spersist(key, member));
  }

  @Override
  public long saddex(String key, SAddExParams params, String... members) {
    return executeCommand(commandObjects.saddex(key, params, members));
  }

  @Override
  public long saddex(String key, SAddExParams params, String member) {
    return executeCommand(commandObjects.saddex(key, params, member));
  }

  @Override
  public Set<byte[]> sdiff(byte[]... keys) {
    return executeCommand(commandObjects.sdiff(keys));
  }

  @Override
  public long sdiffstore(byte[] dstkey, byte[]... keys) {
    return executeCommand(commandObjects.sdiffstore(dstkey, keys));
  }

  @Override
  public long sdiffcard(byte[]... keys) {
    return executeCommand(commandObjects.sdiffcard(keys));
  }

  @Override
  public long sdiffcard(byte[] key1, byte[] key2, SDiffCardParams params) {
    return executeCommand(commandObjects.sdiffcard(key1, key2, params));
  }

  @Override
  public long sdiffcard(byte[][] keys, SDiffCardParams params) {
    return executeCommand(commandObjects.sdiffcard(keys, params));
  }

  @Override
  public Set<byte[]> sinter(byte[]... keys) {
    return executeCommand(commandObjects.sinter(keys));
  }

  @Override
  public long sinterstore(byte[] dstkey, byte[]... keys) {
    return executeCommand(commandObjects.sinterstore(dstkey, keys));
  }

  @Override
  public long sintercard(byte[]... keys) {
    return executeCommand(commandObjects.sintercard(keys));
  }

  @Override
  public long sintercard(int limit, byte[]... keys) {
    return executeCommand(commandObjects.sintercard(limit, keys));
  }

  @Override
  public Set<byte[]> sunion(byte[]... keys) {
    return executeCommand(commandObjects.sunion(keys));
  }

  @Override
  public long sunionstore(byte[] dstkey, byte[]... keys) {
    return executeCommand(commandObjects.sunionstore(dstkey, keys));
  }

  @Override
  public long sunioncard(byte[]... keys) {
    return executeCommand(commandObjects.sunioncard(keys));
  }

  @Override
  public long sunioncard(byte[] key1, byte[] key2, SUnionCardParams params) {
    return executeCommand(commandObjects.sunioncard(key1, key2, params));
  }

  @Override
  public long sunioncard(byte[][] keys, SUnionCardParams params) {
    return executeCommand(commandObjects.sunioncard(keys, params));
  }

  @Override
  public long smove(byte[] srckey, byte[] dstkey, byte[] member) {
    return executeCommand(commandObjects.smove(srckey, dstkey, member));
  }

  @Override
  public List<Long> sexpire(byte[] key, long seconds, byte[]... members) {
    return executeCommand(commandObjects.sexpire(key, seconds, members));
  }

  @Override
  public List<Long> sexpire(byte[] key, long seconds, ExpiryOption condition, byte[]... members) {
    return executeCommand(commandObjects.sexpire(key, seconds, condition, members));
  }

  @Override
  public List<Long> spexpire(byte[] key, long milliseconds, byte[]... members) {
    return executeCommand(commandObjects.spexpire(key, milliseconds, members));
  }

  @Override
  public List<Long> spexpire(byte[] key, long milliseconds, ExpiryOption condition, byte[]... members) {
    return executeCommand(commandObjects.spexpire(key, milliseconds, condition, members));
  }

  @Override
  public List<Long> sexpireAt(byte[] key, long unixTimeSeconds, byte[]... members) {
    return executeCommand(commandObjects.sexpireAt(key, unixTimeSeconds, members));
  }

  @Override
  public List<Long> sexpireAt(byte[] key, long unixTimeSeconds, ExpiryOption condition, byte[]... members) {
    return executeCommand(commandObjects.sexpireAt(key, unixTimeSeconds, condition, members));
  }

  @Override
  public List<Long> spexpireAt(byte[] key, long unixTimeMillis, byte[]... members) {
    return executeCommand(commandObjects.spexpireAt(key, unixTimeMillis, members));
  }

  @Override
  public List<Long> spexpireAt(byte[] key, long unixTimeMillis, ExpiryOption condition, byte[]... members) {
    return executeCommand(commandObjects.spexpireAt(key, unixTimeMillis, condition, members));
  }

  @Override
  public List<Long> sttl(byte[] key, byte[]... members) {
    return executeCommand(commandObjects.sttl(key, members));
  }

  @Override
  public List<Long> spttl(byte[] key, byte[]... members) {
    return executeCommand(commandObjects.spttl(key, members));
  }

  @Override
  public List<Long> sexpireTime(byte[] key, byte[]... members) {
    return executeCommand(commandObjects.sexpireTime(key, members));
  }

  @Override
  public List<Long> spexpireTime(byte[] key, byte[]... members) {
    return executeCommand(commandObjects.spexpireTime(key, members));
  }

  @Override
  public List<Long> spersist(byte[] key, byte[]... members) {
    return executeCommand(commandObjects.spersist(key, members));
  }

  @Override
  public long sexpire(byte[] key, long seconds, byte[] member) {
    return executeCommand(commandObjects.sexpire(key, seconds, member));
  }

  @Override
  public long sexpire(byte[] key, long seconds, ExpiryOption condition, byte[] member) {
    return executeCommand(commandObjects.sexpire(key, seconds, condition, member));
  }

  @Override
  public long spexpire(byte[] key, long milliseconds, byte[] member) {
    return executeCommand(commandObjects.spexpire(key, milliseconds, member));
  }

  @Override
  public long spexpire(byte[] key, long milliseconds, ExpiryOption condition, byte[] member) {
    return executeCommand(commandObjects.spexpire(key, milliseconds, condition, member));
  }

  @Override
  public long sexpireAt(byte[] key, long unixTimeSeconds, byte[] member) {
    return executeCommand(commandObjects.sexpireAt(key, unixTimeSeconds, member));
  }

  @Override
  public long sexpireAt(byte[] key, long unixTimeSeconds, ExpiryOption condition, byte[] member) {
    return executeCommand(commandObjects.sexpireAt(key, unixTimeSeconds, condition, member));
  }

  @Override
  public long spexpireAt(byte[] key, long unixTimeMillis, byte[] member) {
    return executeCommand(commandObjects.spexpireAt(key, unixTimeMillis, member));
  }

  @Override
  public long spexpireAt(byte[] key, long unixTimeMillis, ExpiryOption condition, byte[] member) {
    return executeCommand(commandObjects.spexpireAt(key, unixTimeMillis, condition, member));
  }

  @Override
  public long sttl(byte[] key, byte[] member) {
    return executeCommand(commandObjects.sttl(key, member));
  }

  @Override
  public long spttl(byte[] key, byte[] member) {
    return executeCommand(commandObjects.spttl(key, member));
  }

  @Override
  public long sexpireTime(byte[] key, byte[] member) {
    return executeCommand(commandObjects.sexpireTime(key, member));
  }

  @Override
  public long spexpireTime(byte[] key, byte[] member) {
    return executeCommand(commandObjects.spexpireTime(key, member));
  }

  @Override
  public long spersist(byte[] key, byte[] member) {
    return executeCommand(commandObjects.spersist(key, member));
  }

  @Override
  public long saddex(byte[] key, SAddExParams params, byte[]... members) {
    return executeCommand(commandObjects.saddex(key, params, members));
  }

  @Override
  public long saddex(byte[] key, SAddExParams params, byte[] member) {
    return executeCommand(commandObjects.saddex(key, params, member));
  }
  // Set commands

  // Sorted Set commands
  @Override
  public long zadd(String key, double score, String member) {
    return executeCommand(commandObjects.zadd(key, score, member));
  }

  @Override
  public long zadd(String key, double score, String member, ZAddParams params) {
    return executeCommand(commandObjects.zadd(key, score, member, params));
  }

  @Override
  public long zadd(String key, Map<String, Double> scoreMembers) {
    return executeCommand(commandObjects.zadd(key, scoreMembers));
  }

  @Override
  public long zadd(String key, Map<String, Double> scoreMembers, ZAddParams params) {
    return executeCommand(commandObjects.zadd(key, scoreMembers, params));
  }

  @Override
  public Double zaddIncr(String key, double score, String member, ZAddParams params) {
    return executeCommand(commandObjects.zaddIncr(key, score, member, params));
  }

  @Override
  public long zadd(byte[] key, double score, byte[] member) {
    return executeCommand(commandObjects.zadd(key, score, member));
  }

  @Override
  public long zadd(byte[] key, double score, byte[] member, ZAddParams params) {
    return executeCommand(commandObjects.zadd(key, score, member, params));
  }

  @Override
  public long zadd(byte[] key, Map<byte[], Double> scoreMembers) {
    return executeCommand(commandObjects.zadd(key, scoreMembers));
  }

  @Override
  public long zadd(byte[] key, Map<byte[], Double> scoreMembers, ZAddParams params) {
    return executeCommand(commandObjects.zadd(key, scoreMembers, params));
  }

  @Override
  public Double zaddIncr(byte[] key, double score, byte[] member, ZAddParams params) {
    return executeCommand(commandObjects.zaddIncr(key, score, member, params));
  }

  @Override
  public long zrem(String key, String... members) {
    return executeCommand(commandObjects.zrem(key, members));
  }

  @Override
  public double zincrby(String key, double increment, String member) {
    return executeCommand(commandObjects.zincrby(key, increment, member));
  }

  @Override
  public Double zincrby(String key, double increment, String member, ZIncrByParams params) {
    return executeCommand(commandObjects.zincrby(key, increment, member, params));
  }

  @Override
  public Long zrank(String key, String member) {
    return executeCommand(commandObjects.zrank(key, member));
  }

  @Override
  public Long zrevrank(String key, String member) {
    return executeCommand(commandObjects.zrevrank(key, member));
  }

  @Override
  public KeyValue<Long, Double> zrankWithScore(String key, String member) {
    return executeCommand(commandObjects.zrankWithScore(key, member));
  }

  @Override
  public KeyValue<Long, Double> zrevrankWithScore(String key, String member) {
    return executeCommand(commandObjects.zrevrankWithScore(key, member));
  }

  @Override
  public long zrem(byte[] key, byte[]... members) {
    return executeCommand(commandObjects.zrem(key, members));
  }

  @Override
  public double zincrby(byte[] key, double increment, byte[] member) {
    return executeCommand(commandObjects.zincrby(key, increment, member));
  }

  @Override
  public Double zincrby(byte[] key, double increment, byte[] member, ZIncrByParams params) {
    return executeCommand(commandObjects.zincrby(key, increment, member, params));
  }

  @Override
  public Long zrank(byte[] key, byte[] member) {
    return executeCommand(commandObjects.zrank(key, member));
  }

  @Override
  public Long zrevrank(byte[] key, byte[] member) {
    return executeCommand(commandObjects.zrevrank(key, member));
  }

  @Override
  public KeyValue<Long, Double> zrankWithScore(byte[] key, byte[] member) {
    return executeCommand(commandObjects.zrankWithScore(key, member));
  }

  @Override
  public KeyValue<Long, Double> zrevrankWithScore(byte[] key, byte[] member) {
    return executeCommand(commandObjects.zrevrankWithScore(key, member));
  }

  @Override
  public String zrandmember(String key) {
    return executeCommand(commandObjects.zrandmember(key));
  }

  @Override
  public List<String> zrandmember(String key, long count) {
    return executeCommand(commandObjects.zrandmember(key, count));
  }

  @Override
  public List<Tuple> zrandmemberWithScores(String key, long count) {
    return executeCommand(commandObjects.zrandmemberWithScores(key, count));
  }

  @Override
  public long zcard(String key) {
    return executeCommand(commandObjects.zcard(key));
  }

  @Override
  public Double zscore(String key, String member) {
    return executeCommand(commandObjects.zscore(key, member));
  }

  @Override
  public List<Double> zmscore(String key, String... members) {
    return executeCommand(commandObjects.zmscore(key, members));
  }

  @Override
  public byte[] zrandmember(byte[] key) {
    return executeCommand(commandObjects.zrandmember(key));
  }

  @Override
  public List<byte[]> zrandmember(byte[] key, long count) {
    return executeCommand(commandObjects.zrandmember(key, count));
  }

  @Override
  public List<Tuple> zrandmemberWithScores(byte[] key, long count) {
    return executeCommand(commandObjects.zrandmemberWithScores(key, count));
  }

  @Override
  public long zcard(byte[] key) {
    return executeCommand(commandObjects.zcard(key));
  }

  @Override
  public Double zscore(byte[] key, byte[] member) {
    return executeCommand(commandObjects.zscore(key, member));
  }

  @Override
  public List<Double> zmscore(byte[] key, byte[]... members) {
    return executeCommand(commandObjects.zmscore(key, members));
  }

  @Override
  public Tuple zpopmax(String key) {
    return executeCommand(commandObjects.zpopmax(key));
  }

  @Override
  public List<Tuple> zpopmax(String key, int count) {
    return executeCommand(commandObjects.zpopmax(key, count));
  }

  @Override
  public Tuple zpopmin(String key) {
    return executeCommand(commandObjects.zpopmin(key));
  }

  @Override
  public List<Tuple> zpopmin(String key, int count) {
    return executeCommand(commandObjects.zpopmin(key, count));
  }

  @Override
  public long zcount(String key, double min, double max) {
    return executeCommand(commandObjects.zcount(key, min, max));
  }

  @Override
  public long zcount(String key, String min, String max) {
    return executeCommand(commandObjects.zcount(key, min, max));
  }

  @Override
  public Tuple zpopmax(byte[] key) {
    return executeCommand(commandObjects.zpopmax(key));
  }

  @Override
  public List<Tuple> zpopmax(byte[] key, int count) {
    return executeCommand(commandObjects.zpopmax(key, count));
  }

  @Override
  public Tuple zpopmin(byte[] key) {
    return executeCommand(commandObjects.zpopmin(key));
  }

  @Override
  public List<Tuple> zpopmin(byte[] key, int count) {
    return executeCommand(commandObjects.zpopmin(key, count));
  }

  @Override
  public long zcount(byte[] key, double min, double max) {
    return executeCommand(commandObjects.zcount(key, min, max));
  }

  @Override
  public long zcount(byte[] key, byte[] min, byte[] max) {
    return executeCommand(commandObjects.zcount(key, min, max));
  }

  @Override
  public List<String> zrange(String key, long start, long stop) {
    return executeCommand(commandObjects.zrange(key, start, stop));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#zrange(String, ZRangeParams)} with {@link ZRangeParams#rev()}.
   * Deprecated in Jedis 7.3.0. Mirrors Redis deprecation since 6.2.0.
   */
  @Deprecated
  @Override
  public List<String> zrevrange(String key, long start, long stop) {
    return executeCommand(commandObjects.zrevrange(key, start, stop));
  }

  @Override
  public List<Tuple> zrangeWithScores(String key, long start, long stop) {
    return executeCommand(commandObjects.zrangeWithScores(key, start, stop));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#zrangeWithScores(String, ZRangeParams)} with {@link ZRangeParams#rev()}.
   * Deprecated in Jedis 7.3.0. Mirrors Redis deprecation since 6.2.0.
   */
  @Deprecated
  @Override
  public List<Tuple> zrevrangeWithScores(String key, long start, long stop) {
    return executeCommand(commandObjects.zrevrangeWithScores(key, start, stop));
  }

  @Override
  public List<String> zrange(String key, ZRangeParams zRangeParams) {
    return executeCommand(commandObjects.zrange(key, zRangeParams));
  }

  @Override
  public List<Tuple> zrangeWithScores(String key, ZRangeParams zRangeParams) {
    return executeCommand(commandObjects.zrangeWithScores(key, zRangeParams));
  }

  @Override
  public long zrangestore(String dest, String src, ZRangeParams zRangeParams) {
    return executeCommand(commandObjects.zrangestore(dest, src, zRangeParams));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#zrange(String, ZRangeParams)} with {@link ZRangeParams#zrangeByScoreParams(double, double)}.
   * Deprecated in Jedis 7.3.0. Mirrors Redis deprecation since 6.2.0.
   */
  @Deprecated
  @Override
  public List<String> zrangeByScore(String key, double min, double max) {
    return executeCommand(commandObjects.zrangeByScore(key, min, max));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#zrange(String, ZRangeParams)} with {@link ZRangeParams#zrangeByScoreParams(double, double)}.
   * Deprecated in Jedis 7.3.0. Mirrors Redis deprecation since 6.2.0.
   */
  @Deprecated
  @Override
  public List<String> zrangeByScore(String key, String min, String max) {
    return executeCommand(commandObjects.zrangeByScore(key, min, max));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#zrange(String, ZRangeParams)} with {@link ZRangeParams#zrangeByScoreParams(double, double)} and {@link ZRangeParams#rev()}.
   * Deprecated in Jedis 7.3.0. Mirrors Redis deprecation since 6.2.0.
   */
  @Deprecated
  @Override
  public List<String> zrevrangeByScore(String key, double max, double min) {
    return executeCommand(commandObjects.zrevrangeByScore(key, max, min));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#zrange(String, ZRangeParams)} with {@link ZRangeParams#zrangeByScoreParams(double, double)}.
   * Deprecated in Jedis 7.3.0. Mirrors Redis deprecation since 6.2.0.
   */
  @Deprecated
  @Override
  public List<String> zrangeByScore(String key, double min, double max, int offset, int count) {
    return executeCommand(commandObjects.zrangeByScore(key, min, max, offset, count));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#zrange(String, ZRangeParams)} with {@link ZRangeParams#zrangeByScoreParams(double, double)} and {@link ZRangeParams#rev()}.
   * Deprecated in Jedis 7.3.0. Mirrors Redis deprecation since 6.2.0.
   */
  @Deprecated
  @Override
  public List<String> zrevrangeByScore(String key, String max, String min) {
    return executeCommand(commandObjects.zrevrangeByScore(key, max, min));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#zrange(String, ZRangeParams)} with {@link ZRangeParams#zrangeByScoreParams(double, double)}.
   * Deprecated in Jedis 7.3.0. Mirrors Redis deprecation since 6.2.0.
   */
  @Deprecated
  @Override
  public List<String> zrangeByScore(String key, String min, String max, int offset, int count) {
    return executeCommand(commandObjects.zrangeByScore(key, min, max, offset, count));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#zrange(String, ZRangeParams)} with {@link ZRangeParams#zrangeByScoreParams(double, double)} and {@link ZRangeParams#rev()}.
   * Deprecated in Jedis 7.3.0. Mirrors Redis deprecation since 6.2.0.
   */
  @Deprecated
  @Override
  public List<String> zrevrangeByScore(String key, double max, double min, int offset, int count) {
    return executeCommand(commandObjects.zrevrangeByScore(key, max, min, offset, count));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#zrangeWithScores(String, ZRangeParams)} with {@link ZRangeParams#zrangeByScoreParams(double, double)}.
   * Deprecated in Jedis 7.3.0. Mirrors Redis deprecation since 6.2.0.
   */
  @Deprecated
  @Override
  public List<Tuple> zrangeByScoreWithScores(String key, double min, double max) {
    return executeCommand(commandObjects.zrangeByScoreWithScores(key, min, max));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#zrangeWithScores(String, ZRangeParams)} with {@link ZRangeParams#zrangeByScoreParams(double, double)} and {@link ZRangeParams#rev()}.
   * Deprecated in Jedis 7.3.0. Mirrors Redis deprecation since 6.2.0.
   */
  @Deprecated
  @Override
  public List<Tuple> zrevrangeByScoreWithScores(String key, double max, double min) {
    return executeCommand(commandObjects.zrevrangeByScoreWithScores(key, max, min));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#zrangeWithScores(String, ZRangeParams)} with {@link ZRangeParams#zrangeByScoreParams(double, double)}.
   * Deprecated in Jedis 7.3.0. Mirrors Redis deprecation since 6.2.0.
   */
  @Deprecated
  @Override
  public List<Tuple> zrangeByScoreWithScores(String key, double min, double max, int offset, int count) {
    return executeCommand(commandObjects.zrangeByScoreWithScores(key, min, max, offset, count));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#zrange(String, ZRangeParams)} with {@link ZRangeParams#zrangeByScoreParams(double, double)} and {@link ZRangeParams#rev()}.
   * Deprecated in Jedis 7.3.0. Mirrors Redis deprecation since 6.2.0.
   */
  @Deprecated
  @Override
  public List<String> zrevrangeByScore(String key, String max, String min, int offset, int count) {
    return executeCommand(commandObjects.zrevrangeByScore(key, max, min, offset, count));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#zrangeWithScores(String, ZRangeParams)} with {@link ZRangeParams#zrangeByScoreParams(double, double)}.
   * Deprecated in Jedis 7.3.0. Mirrors Redis deprecation since 6.2.0.
   */
  @Deprecated
  @Override
  public List<Tuple> zrangeByScoreWithScores(String key, String min, String max) {
    return executeCommand(commandObjects.zrangeByScoreWithScores(key, min, max));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#zrangeWithScores(String, ZRangeParams)} with {@link ZRangeParams#zrangeByScoreParams(double, double)} and {@link ZRangeParams#rev()}.
   * Deprecated in Jedis 7.3.0. Mirrors Redis deprecation since 6.2.0.
   */
  @Deprecated
  @Override
  public List<Tuple> zrevrangeByScoreWithScores(String key, String max, String min) {
    return executeCommand(commandObjects.zrevrangeByScoreWithScores(key, max, min));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#zrangeWithScores(String, ZRangeParams)} with {@link ZRangeParams#zrangeByScoreParams(double, double)}.
   * Deprecated in Jedis 7.3.0. Mirrors Redis deprecation since 6.2.0.
   */
  @Deprecated
  @Override
  public List<Tuple> zrangeByScoreWithScores(String key, String min, String max, int offset, int count) {
    return executeCommand(commandObjects.zrangeByScoreWithScores(key, min, max, offset, count));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#zrangeWithScores(String, ZRangeParams)} with {@link ZRangeParams#zrangeByScoreParams(double, double)} and {@link ZRangeParams#rev()}.
   * Deprecated in Jedis 7.3.0. Mirrors Redis deprecation since 6.2.0.
   */
  @Deprecated
  @Override
  public List<Tuple> zrevrangeByScoreWithScores(String key, double max, double min, int offset, int count) {
    return executeCommand(commandObjects.zrevrangeByScoreWithScores(key, max, min, offset, count));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#zrangeWithScores(String, ZRangeParams)} with {@link ZRangeParams#zrangeByScoreParams(double, double)} and {@link ZRangeParams#rev()}.
   * Deprecated in Jedis 7.3.0. Mirrors Redis deprecation since 6.2.0.
   */
  @Deprecated
  @Override
  public List<Tuple> zrevrangeByScoreWithScores(String key, String max, String min, int offset, int count) {
    return executeCommand(commandObjects.zrevrangeByScoreWithScores(key, max, min, offset, count));
  }

  @Override
  public List<byte[]> zrange(byte[] key, long start, long stop) {
    return executeCommand(commandObjects.zrange(key, start, stop));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#zrange(byte[], ZRangeParams)} with {@link ZRangeParams#rev()}.
   * Deprecated in Jedis 7.3.0. Mirrors Redis deprecation since 6.2.0.
   */
  @Deprecated
  @Override
  public List<byte[]> zrevrange(byte[] key, long start, long stop) {
    return executeCommand(commandObjects.zrevrange(key, start, stop));
  }

  @Override
  public List<Tuple> zrangeWithScores(byte[] key, long start, long stop) {
    return executeCommand(commandObjects.zrangeWithScores(key, start, stop));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#zrangeWithScores(byte[], ZRangeParams)} with {@link ZRangeParams#rev()}.
   * Deprecated in Jedis 7.3.0. Mirrors Redis deprecation since 6.2.0.
   */
  @Deprecated
  @Override
  public List<Tuple> zrevrangeWithScores(byte[] key, long start, long stop) {
    return executeCommand(commandObjects.zrevrangeWithScores(key, start, stop));
  }

  @Override
  public List<byte[]> zrange(byte[] key, ZRangeParams zRangeParams) {
    return executeCommand(commandObjects.zrange(key, zRangeParams));
  }

  @Override
  public List<Tuple> zrangeWithScores(byte[] key, ZRangeParams zRangeParams) {
    return executeCommand(commandObjects.zrangeWithScores(key, zRangeParams));
  }

  @Override
  public long zrangestore(byte[] dest, byte[] src, ZRangeParams zRangeParams) {
    return executeCommand(commandObjects.zrangestore(dest, src, zRangeParams));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#zrange(byte[], ZRangeParams)} with {@link ZRangeParams#zrangeByScoreParams(double, double)}.
   * Deprecated in Jedis 7.3.0. Mirrors Redis deprecation since 6.2.0.
   */
  @Deprecated
  @Override
  public List<byte[]> zrangeByScore(byte[] key, double min, double max) {
    return executeCommand(commandObjects.zrangeByScore(key, min, max));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#zrange(byte[], ZRangeParams)} with {@link ZRangeParams#zrangeByScoreParams(double, double)}.
   * Deprecated in Jedis 7.3.0. Mirrors Redis deprecation since 6.2.0.
   */
  @Deprecated
  @Override
  public List<byte[]> zrangeByScore(byte[] key, byte[] min, byte[] max) {
    return executeCommand(commandObjects.zrangeByScore(key, min, max));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#zrange(byte[], ZRangeParams)} with {@link ZRangeParams#zrangeByScoreParams(double, double)} and {@link ZRangeParams#rev()}.
   * Deprecated in Jedis 7.3.0. Mirrors Redis deprecation since 6.2.0.
   */
  @Deprecated
  @Override
  public List<byte[]> zrevrangeByScore(byte[] key, double max, double min) {
    return executeCommand(commandObjects.zrevrangeByScore(key, max, min));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#zrange(byte[], ZRangeParams)} with {@link ZRangeParams#zrangeByScoreParams(double, double)}.
   * Deprecated in Jedis 7.3.0. Mirrors Redis deprecation since 6.2.0.
   */
  @Deprecated
  @Override
  public List<byte[]> zrangeByScore(byte[] key, double min, double max, int offset, int count) {
    return executeCommand(commandObjects.zrangeByScore(key, min, max, offset, count));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#zrange(byte[], ZRangeParams)} with {@link ZRangeParams#zrangeByScoreParams(double, double)} and {@link ZRangeParams#rev()}.
   * Deprecated in Jedis 7.3.0. Mirrors Redis deprecation since 6.2.0.
   */
  @Deprecated
  @Override
  public List<byte[]> zrevrangeByScore(byte[] key, byte[] max, byte[] min) {
    return executeCommand(commandObjects.zrevrangeByScore(key, max, min));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#zrange(byte[], ZRangeParams)} with {@link ZRangeParams#zrangeByScoreParams(double, double)}.
   * Deprecated in Jedis 7.3.0. Mirrors Redis deprecation since 6.2.0.
   */
  @Deprecated
  @Override
  public List<byte[]> zrangeByScore(byte[] key, byte[] min, byte[] max, int offset, int count) {
    return executeCommand(commandObjects.zrangeByScore(key, min, max, offset, count));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#zrange(byte[], ZRangeParams)} with {@link ZRangeParams#zrangeByScoreParams(double, double)} and {@link ZRangeParams#rev()}.
   * Deprecated in Jedis 7.3.0. Mirrors Redis deprecation since 6.2.0.
   */
  @Deprecated
  @Override
  public List<byte[]> zrevrangeByScore(byte[] key, double max, double min, int offset, int count) {
    return executeCommand(commandObjects.zrevrangeByScore(key, max, min, offset, count));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#zrangeWithScores(byte[], ZRangeParams)} with {@link ZRangeParams#zrangeByScoreParams(double, double)}.
   * Deprecated in Jedis 7.3.0. Mirrors Redis deprecation since 6.2.0.
   */
  @Deprecated
  @Override
  public List<Tuple> zrangeByScoreWithScores(byte[] key, double min, double max) {
    return executeCommand(commandObjects.zrangeByScoreWithScores(key, min, max));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#zrangeWithScores(byte[], ZRangeParams)} with {@link ZRangeParams#zrangeByScoreParams(double, double)} and {@link ZRangeParams#rev()}.
   * Deprecated in Jedis 7.3.0. Mirrors Redis deprecation since 6.2.0.
   */
  @Deprecated
  @Override
  public List<Tuple> zrevrangeByScoreWithScores(byte[] key, double max, double min) {
    return executeCommand(commandObjects.zrevrangeByScoreWithScores(key, max, min));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#zrangeWithScores(byte[], ZRangeParams)} with {@link ZRangeParams#zrangeByScoreParams(double, double)}.
   * Deprecated in Jedis 7.3.0. Mirrors Redis deprecation since 6.2.0.
   */
  @Deprecated
  @Override
  public List<Tuple> zrangeByScoreWithScores(byte[] key, double min, double max, int offset, int count) {
    return executeCommand(commandObjects.zrangeByScoreWithScores(key, min, max, offset, count));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#zrange(byte[], ZRangeParams)} with {@link ZRangeParams#zrangeByScoreParams(double, double)} and {@link ZRangeParams#rev()}.
   * Deprecated in Jedis 7.3.0. Mirrors Redis deprecation since 6.2.0.
   */
  @Deprecated
  @Override
  public List<byte[]> zrevrangeByScore(byte[] key, byte[] max, byte[] min, int offset, int count) {
    return executeCommand(commandObjects.zrevrangeByScore(key, max, min, offset, count));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#zrangeWithScores(byte[], ZRangeParams)} with {@link ZRangeParams#zrangeByScoreParams(double, double)}.
   * Deprecated in Jedis 7.3.0. Mirrors Redis deprecation since 6.2.0.
   */
  @Deprecated
  @Override
  public List<Tuple> zrangeByScoreWithScores(byte[] key, byte[] min, byte[] max) {
    return executeCommand(commandObjects.zrangeByScoreWithScores(key, min, max));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#zrangeWithScores(byte[], ZRangeParams)} with {@link ZRangeParams#zrangeByScoreParams(double, double)} and {@link ZRangeParams#rev()}.
   * Deprecated in Jedis 7.3.0. Mirrors Redis deprecation since 6.2.0.
   */
  @Deprecated
  @Override
  public List<Tuple> zrevrangeByScoreWithScores(byte[] key, byte[] max, byte[] min) {
    return executeCommand(commandObjects.zrevrangeByScoreWithScores(key, max, min));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#zrangeWithScores(byte[], ZRangeParams)} with {@link ZRangeParams#zrangeByScoreParams(double, double)}.
   * Deprecated in Jedis 7.3.0. Mirrors Redis deprecation since 6.2.0.
   */
  @Deprecated
  @Override
  public List<Tuple> zrangeByScoreWithScores(byte[] key, byte[] min, byte[] max, int offset, int count) {
    return executeCommand(commandObjects.zrangeByScoreWithScores(key, min, max, offset, count));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#zrangeWithScores(byte[], ZRangeParams)} with {@link ZRangeParams#zrangeByScoreParams(double, double)} and {@link ZRangeParams#rev()}.
   * Deprecated in Jedis 7.3.0. Mirrors Redis deprecation since 6.2.0.
   */
  @Deprecated
  @Override
  public List<Tuple> zrevrangeByScoreWithScores(byte[] key, double max, double min, int offset, int count) {
    return executeCommand(commandObjects.zrevrangeByScoreWithScores(key, max, min, offset, count));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#zrangeWithScores(byte[], ZRangeParams)} with {@link ZRangeParams#zrangeByScoreParams(double, double)} and {@link ZRangeParams#rev()}.
   * Deprecated in Jedis 7.3.0. Mirrors Redis deprecation since 6.2.0.
   */
  @Deprecated
  @Override
  public List<Tuple> zrevrangeByScoreWithScores(byte[] key, byte[] max, byte[] min, int offset, int count) {
    return executeCommand(commandObjects.zrevrangeByScoreWithScores(key, max, min, offset, count));
  }

  @Override
  public long zremrangeByRank(String key, long start, long stop) {
    return executeCommand(commandObjects.zremrangeByRank(key, start, stop));
  }

  @Override
  public long zremrangeByScore(String key, double min, double max) {
    return executeCommand(commandObjects.zremrangeByScore(key, min, max));
  }

  @Override
  public long zremrangeByScore(String key, String min, String max) {
    return executeCommand(commandObjects.zremrangeByScore(key, min, max));
  }

  @Override
  public long zremrangeByRank(byte[] key, long start, long stop) {
    return executeCommand(commandObjects.zremrangeByRank(key, start, stop));
  }

  @Override
  public long zremrangeByScore(byte[] key, double min, double max) {
    return executeCommand(commandObjects.zremrangeByScore(key, min, max));
  }

  @Override
  public long zremrangeByScore(byte[] key, byte[] min, byte[] max) {
    return executeCommand(commandObjects.zremrangeByScore(key, min, max));
  }

  @Override
  public long zlexcount(String key, String min, String max) {
    return executeCommand(commandObjects.zlexcount(key, min, max));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#zrange(String, ZRangeParams)} with {@link ZRangeParams#zrangeByLexParams(String, String)}.
   * Deprecated in Jedis 7.3.0. Mirrors Redis deprecation since 6.2.0.
   */
  @Deprecated
  @Override
  public List<String> zrangeByLex(String key, String min, String max) {
    return executeCommand(commandObjects.zrangeByLex(key, min, max));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#zrange(String, ZRangeParams)} with {@link ZRangeParams#zrangeByLexParams(String, String)}.
   * Deprecated in Jedis 7.3.0. Mirrors Redis deprecation since 6.2.0.
   */
  @Deprecated
  @Override
  public List<String> zrangeByLex(String key, String min, String max, int offset, int count) {
    return executeCommand(commandObjects.zrangeByLex(key, min, max, offset, count));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#zrange(String, ZRangeParams)} with {@link ZRangeParams#zrangeByLexParams(String, String)} and {@link ZRangeParams#rev()}.
   * Deprecated in Jedis 7.3.0. Mirrors Redis deprecation since 6.2.0.
   */
  @Deprecated
  @Override
  public List<String> zrevrangeByLex(String key, String max, String min) {
    return executeCommand(commandObjects.zrevrangeByLex(key, max, min));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#zrange(String, ZRangeParams)} with {@link ZRangeParams#zrangeByLexParams(String, String)} and {@link ZRangeParams#rev()}.
   * Deprecated in Jedis 7.3.0. Mirrors Redis deprecation since 6.2.0.
   */
  @Deprecated
  @Override
  public List<String> zrevrangeByLex(String key, String max, String min, int offset, int count) {
    return executeCommand(commandObjects.zrevrangeByLex(key, max, min, offset, count));
  }

  @Override
  public long zremrangeByLex(String key, String min, String max) {
    return executeCommand(commandObjects.zremrangeByLex(key, min, max));
  }

  @Override
  public long zlexcount(byte[] key, byte[] min, byte[] max) {
    return executeCommand(commandObjects.zlexcount(key, min, max));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#zrange(byte[], ZRangeParams)} with {@link ZRangeParams#zrangeByLexParams(String, String)}.
   * Deprecated in Jedis 7.3.0. Mirrors Redis deprecation since 6.2.0.
   */
  @Deprecated
  @Override
  public List<byte[]> zrangeByLex(byte[] key, byte[] min, byte[] max) {
    return executeCommand(commandObjects.zrangeByLex(key, min, max));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#zrange(byte[], ZRangeParams)} with {@link ZRangeParams#zrangeByLexParams(String, String)}.
   * Deprecated in Jedis 7.3.0. Mirrors Redis deprecation since 6.2.0.
   */
  @Deprecated
  @Override
  public List<byte[]> zrangeByLex(byte[] key, byte[] min, byte[] max, int offset, int count) {
    return executeCommand(commandObjects.zrangeByLex(key, min, max, offset, count));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#zrange(byte[], ZRangeParams)} with {@link ZRangeParams#zrangeByLexParams(String, String)} and {@link ZRangeParams#rev()}.
   * Deprecated in Jedis 7.3.0. Mirrors Redis deprecation since 6.2.0.
   */
  @Deprecated
  @Override
  public List<byte[]> zrevrangeByLex(byte[] key, byte[] max, byte[] min) {
    return executeCommand(commandObjects.zrevrangeByLex(key, max, min));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#zrange(byte[], ZRangeParams)} with {@link ZRangeParams#zrangeByLexParams(String, String)} and {@link ZRangeParams#rev()}.
   * Deprecated in Jedis 7.3.0. Mirrors Redis deprecation since 6.2.0.
   */
  @Deprecated
  @Override
  public List<byte[]> zrevrangeByLex(byte[] key, byte[] max, byte[] min, int offset, int count) {
    return executeCommand(commandObjects.zrevrangeByLex(key, max, min, offset, count));
  }

  @Override
  public long zremrangeByLex(byte[] key, byte[] min, byte[] max) {
    return executeCommand(commandObjects.zremrangeByLex(key, min, max));
  }

  @Override
  public ScanResult<Tuple> zscan(String key, String cursor, ScanParams params) {
    return executeCommand(commandObjects.zscan(key, cursor, params));
  }

  @Override
  public ScanResult<Tuple> zscan(byte[] key, byte[] cursor, ScanParams params) {
    return executeCommand(commandObjects.zscan(key, cursor, params));
  }

  @Override
  public KeyValue<String, Tuple> bzpopmax(double timeout, String... keys) {
    return executeCommand(commandObjects.bzpopmax(timeout, keys));
  }

  @Override
  public KeyValue<String, Tuple> bzpopmin(double timeout, String... keys) {
    return executeCommand(commandObjects.bzpopmin(timeout, keys));
  }

  @Override
  public KeyValue<byte[], Tuple> bzpopmax(double timeout, byte[]... keys) {
    return executeCommand(commandObjects.bzpopmax(timeout, keys));
  }

  @Override
  public KeyValue<byte[], Tuple> bzpopmin(double timeout, byte[]... keys) {
    return executeCommand(commandObjects.bzpopmin(timeout, keys));
  }

  @Override
  public List<String> zdiff(String... keys) {
    return executeCommand(commandObjects.zdiff(keys));
  }

  @Override
  public List<Tuple> zdiffWithScores(String... keys) {
    return executeCommand(commandObjects.zdiffWithScores(keys));
  }

  @Override
  @Deprecated
  public long zdiffStore(String dstkey, String... keys) {
    return executeCommand(commandObjects.zdiffStore(dstkey, keys));
  }

  @Override
  public long zdiffstore(String dstkey, String... keys) {
    return executeCommand(commandObjects.zdiffstore(dstkey, keys));
  }

  @Override
  public List<byte[]> zdiff(byte[]... keys) {
    return executeCommand(commandObjects.zdiff(keys));
  }

  @Override
  public List<Tuple> zdiffWithScores(byte[]... keys) {
    return executeCommand(commandObjects.zdiffWithScores(keys));
  }

  @Override
  @Deprecated
  public long zdiffStore(byte[] dstkey, byte[]... keys) {
    return executeCommand(commandObjects.zdiffStore(dstkey, keys));
  }

  @Override
  public long zdiffstore(byte[] dstkey, byte[]... keys) {
    return executeCommand(commandObjects.zdiffstore(dstkey, keys));
  }

  @Override
  public long zinterstore(String dstkey, String... sets) {
    return executeCommand(commandObjects.zinterstore(dstkey, sets));
  }

  @Override
  public long zinterstore(String dstkey, ZParams params, String... sets) {
    return executeCommand(commandObjects.zinterstore(dstkey, params, sets));
  }

  @Override
  public List<String> zinter(ZParams params, String... keys) {
    return executeCommand(commandObjects.zinter(params, keys));
  }

  @Override
  public List<Tuple> zinterWithScores(ZParams params, String... keys) {
    return executeCommand(commandObjects.zinterWithScores(params, keys));
  }

  @Override
  public long zinterstore(byte[] dstkey, byte[]... sets) {
    return executeCommand(commandObjects.zinterstore(dstkey, sets));
  }

  @Override
  public long zinterstore(byte[] dstkey, ZParams params, byte[]... sets) {
    return executeCommand(commandObjects.zinterstore(dstkey, params, sets));
  }

  @Override
  public long zintercard(byte[]... keys) {
    return executeCommand(commandObjects.zintercard(keys));
  }

  @Override
  public long zintercard(long limit, byte[]... keys) {
    return executeCommand(commandObjects.zintercard(limit, keys));
  }

  @Override
  public long zintercard(String... keys) {
    return executeCommand(commandObjects.zintercard(keys));
  }

  @Override
  public long zintercard(long limit, String... keys) {
    return executeCommand(commandObjects.zintercard(limit, keys));
  }

  @Override
  public List<byte[]> zinter(ZParams params, byte[]... keys) {
    return executeCommand(commandObjects.zinter(params, keys));
  }

  @Override
  public List<Tuple> zinterWithScores(ZParams params, byte[]... keys) {
    return executeCommand(commandObjects.zinterWithScores(params, keys));
  }

  @Override
  public List<String> zunion(ZParams params, String... keys) {
    return executeCommand(commandObjects.zunion(params, keys));
  }

  @Override
  public List<Tuple> zunionWithScores(ZParams params, String... keys) {
    return executeCommand(commandObjects.zunionWithScores(params, keys));
  }

  @Override
  public long zunionstore(String dstkey, String... sets) {
    return executeCommand(commandObjects.zunionstore(dstkey, sets));
  }

  @Override
  public long zunionstore(String dstkey, ZParams params, String... sets) {
    return executeCommand(commandObjects.zunionstore(dstkey, params, sets));
  }

  @Override
  public List<byte[]> zunion(ZParams params, byte[]... keys) {
    return executeCommand(commandObjects.zunion(params, keys));
  }

  @Override
  public List<Tuple> zunionWithScores(ZParams params, byte[]... keys) {
    return executeCommand(commandObjects.zunionWithScores(params, keys));
  }

  @Override
  public long zunionstore(byte[] dstkey, byte[]... sets) {
    return executeCommand(commandObjects.zunionstore(dstkey, sets));
  }

  @Override
  public long zunionstore(byte[] dstkey, ZParams params, byte[]... sets) {
    return executeCommand(commandObjects.zunionstore(dstkey, params, sets));
  }

  @Override
  public KeyValue<String, List<Tuple>> zmpop(SortedSetOption option, String... keys) {
    return executeCommand(commandObjects.zmpop(option, keys));
  }

  @Override
  public KeyValue<String, List<Tuple>> zmpop(SortedSetOption option, int count, String... keys) {
    return executeCommand(commandObjects.zmpop(option, count, keys));
  }

  @Override
  public KeyValue<String, List<Tuple>> bzmpop(double timeout, SortedSetOption option, String... keys) {
    return executeCommand(commandObjects.bzmpop(timeout, option, keys));
  }

  @Override
  public KeyValue<String, List<Tuple>> bzmpop(double timeout, SortedSetOption option, int count, String... keys) {
    return executeCommand(commandObjects.bzmpop(timeout, option, count, keys));
  }

  @Override
  public List<Tuple> zmove(String srcKey, String dstKey, SortedSetOption end) {
    return executeCommand(commandObjects.zmove(srcKey, dstKey, end));
  }

  @Override
  public List<Tuple> zmove(String srcKey, String dstKey, SortedSetOption end, long count) {
    return executeCommand(commandObjects.zmove(srcKey, dstKey, end, count));
  }

  @Override
  public List<Tuple> zmoveByScore(String srcKey, String dstKey, double min, double max) {
    return executeCommand(commandObjects.zmoveByScore(srcKey, dstKey, min, max));
  }

  @Override
  public List<Tuple> zmoveByScore(String srcKey, String dstKey, double min, double max, long count) {
    return executeCommand(commandObjects.zmoveByScore(srcKey, dstKey, min, max, count));
  }

  @Override
  public List<Tuple> zmoveByScore(String srcKey, String dstKey, String min, String max) {
    return executeCommand(commandObjects.zmoveByScore(srcKey, dstKey, min, max));
  }

  @Override
  public List<Tuple> zmoveByScore(String srcKey, String dstKey, String min, String max, long count) {
    return executeCommand(commandObjects.zmoveByScore(srcKey, dstKey, min, max, count));
  }

  @Override
  public List<Tuple> bzmove(String srcKey, String dstKey, SortedSetOption end, double timeout) {
    return executeCommand(commandObjects.bzmove(srcKey, dstKey, end, timeout));
  }

  @Override
  public List<Tuple> bzmove(String srcKey, String dstKey, SortedSetOption end, double timeout, long count) {
    return executeCommand(commandObjects.bzmove(srcKey, dstKey, end, timeout, count));
  }

  @Override
  public Tuple zmovemember(String srcKey, String dstKey, String member) {
    return executeCommand(commandObjects.zmovemember(srcKey, dstKey, member));
  }

  @Override
  public List<Tuple> zmovemember(String srcKey, String dstKey, String... members) {
    return executeCommand(commandObjects.zmovemember(srcKey, dstKey, members));
  }

  @Override
  public Tuple zmovemember(String srcKey, String dstKey, ZMoveMemberParams params, String member) {
    return executeCommand(commandObjects.zmovemember(srcKey, dstKey, params, member));
  }

  @Override
  public List<Tuple> zmovemember(String srcKey, String dstKey, ZMoveMemberParams params, String... members) {
    return executeCommand(commandObjects.zmovemember(srcKey, dstKey, params, members));
  }

  @Override
  public KeyValue<byte[], List<Tuple>> zmpop(SortedSetOption option, byte[]... keys) {
    return executeCommand(commandObjects.zmpop(option, keys));
  }

  @Override
  public KeyValue<byte[], List<Tuple>> zmpop(SortedSetOption option, int count, byte[]... keys) {
    return executeCommand(commandObjects.zmpop(option, count, keys));
  }

  @Override
  public KeyValue<byte[], List<Tuple>> bzmpop(double timeout, SortedSetOption option, byte[]... keys) {
    return executeCommand(commandObjects.bzmpop(timeout, option, keys));
  }

  @Override
  public KeyValue<byte[], List<Tuple>> bzmpop(double timeout, SortedSetOption option, int count, byte[]... keys) {
    return executeCommand(commandObjects.bzmpop(timeout, option, count, keys));
  }

  @Override
  public List<Tuple> zmove(byte[] srcKey, byte[] dstKey, SortedSetOption end) {
    return executeCommand(commandObjects.zmove(srcKey, dstKey, end));
  }

  @Override
  public List<Tuple> zmove(byte[] srcKey, byte[] dstKey, SortedSetOption end, long count) {
    return executeCommand(commandObjects.zmove(srcKey, dstKey, end, count));
  }

  @Override
  public List<Tuple> zmoveByScore(byte[] srcKey, byte[] dstKey, double min, double max) {
    return executeCommand(commandObjects.zmoveByScore(srcKey, dstKey, min, max));
  }

  @Override
  public List<Tuple> zmoveByScore(byte[] srcKey, byte[] dstKey, double min, double max, long count) {
    return executeCommand(commandObjects.zmoveByScore(srcKey, dstKey, min, max, count));
  }

  @Override
  public List<Tuple> zmoveByScore(byte[] srcKey, byte[] dstKey, byte[] min, byte[] max) {
    return executeCommand(commandObjects.zmoveByScore(srcKey, dstKey, min, max));
  }

  @Override
  public List<Tuple> zmoveByScore(byte[] srcKey, byte[] dstKey, byte[] min, byte[] max, long count) {
    return executeCommand(commandObjects.zmoveByScore(srcKey, dstKey, min, max, count));
  }

  @Override
  public List<Tuple> bzmove(byte[] srcKey, byte[] dstKey, SortedSetOption end, double timeout) {
    return executeCommand(commandObjects.bzmove(srcKey, dstKey, end, timeout));
  }

  @Override
  public List<Tuple> bzmove(byte[] srcKey, byte[] dstKey, SortedSetOption end, double timeout, long count) {
    return executeCommand(commandObjects.bzmove(srcKey, dstKey, end, timeout, count));
  }

  @Override
  public Tuple zmovemember(byte[] srcKey, byte[] dstKey, byte[] member) {
    return executeCommand(commandObjects.zmovemember(srcKey, dstKey, member));
  }

  @Override
  public List<Tuple> zmovemember(byte[] srcKey, byte[] dstKey, byte[]... members) {
    return executeCommand(commandObjects.zmovemember(srcKey, dstKey, members));
  }

  @Override
  public Tuple zmovemember(byte[] srcKey, byte[] dstKey, ZMoveMemberParams params, byte[] member) {
    return executeCommand(commandObjects.zmovemember(srcKey, dstKey, params, member));
  }

  @Override
  public List<Tuple> zmovemember(byte[] srcKey, byte[] dstKey, ZMoveMemberParams params, byte[]... members) {
    return executeCommand(commandObjects.zmovemember(srcKey, dstKey, params, members));
  }
  // Sorted Set commands

  // Geo commands
  @Override
  public long geoadd(String key, double longitude, double latitude, String member) {
    return executeCommand(commandObjects.geoadd(key, longitude, latitude, member));
  }

  @Override
  public long geoadd(String key, Map<String, GeoCoordinate> memberCoordinateMap) {
    return executeCommand(commandObjects.geoadd(key, memberCoordinateMap));
  }

  @Override
  public long geoadd(String key, GeoAddParams params, Map<String, GeoCoordinate> memberCoordinateMap) {
    return executeCommand(commandObjects.geoadd(key, params, memberCoordinateMap));
  }

  @Override
  public Double geodist(String key, String member1, String member2) {
    return executeCommand(commandObjects.geodist(key, member1, member2));
  }

  @Override
  public Double geodist(String key, String member1, String member2, GeoUnit unit) {
    return executeCommand(commandObjects.geodist(key, member1, member2, unit));
  }

  @Override
  public List<String> geohash(String key, String... members) {
    return executeCommand(commandObjects.geohash(key, members));
  }

  @Override
  public List<GeoCoordinate> geopos(String key, String... members) {
    return executeCommand(commandObjects.geopos(key, members));
  }

  @Override
  public long geoadd(byte[] key, double longitude, double latitude, byte[] member) {
    return executeCommand(commandObjects.geoadd(key, longitude, latitude, member));
  }

  @Override
  public long geoadd(byte[] key, Map<byte[], GeoCoordinate> memberCoordinateMap) {
    return executeCommand(commandObjects.geoadd(key, memberCoordinateMap));
  }

  @Override
  public long geoadd(byte[] key, GeoAddParams params, Map<byte[], GeoCoordinate> memberCoordinateMap) {
    return executeCommand(commandObjects.geoadd(key, params, memberCoordinateMap));
  }

  @Override
  public Double geodist(byte[] key, byte[] member1, byte[] member2) {
    return executeCommand(commandObjects.geodist(key, member1, member2));
  }

  @Override
  public Double geodist(byte[] key, byte[] member1, byte[] member2, GeoUnit unit) {
    return executeCommand(commandObjects.geodist(key, member1, member2, unit));
  }

  @Override
  public List<byte[]> geohash(byte[] key, byte[]... members) {
    return executeCommand(commandObjects.geohash(key, members));
  }

  @Override
  public List<GeoCoordinate> geopos(byte[] key, byte[]... members) {
    return executeCommand(commandObjects.geopos(key, members));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#geosearch(String, GeoSearchParam)} instead.
   * Deprecated in Jedis 7.3.0. Mirrors Redis deprecation since 6.2.0.
   */
  @Deprecated
  @Override
  public List<GeoRadiusResponse> georadius(String key, double longitude, double latitude, double radius, GeoUnit unit) {
    return executeCommand(commandObjects.georadius(key, longitude, latitude, radius, unit));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#geosearch(String, GeoSearchParam)} instead.
   * Deprecated since Redis 6.2.0.
   */
  @Deprecated
  @Override
  public List<GeoRadiusResponse> georadiusReadonly(String key, double longitude, double latitude, double radius, GeoUnit unit) {
    return executeCommand(commandObjects.georadiusReadonly(key, longitude, latitude, radius, unit));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#geosearch(String, GeoSearchParam)} instead.
   * Deprecated in Jedis 7.3.0. Mirrors Redis deprecation since 6.2.0.
   */
  @Deprecated
  @Override
  public List<GeoRadiusResponse> georadius(String key, double longitude, double latitude, double radius, GeoUnit unit, GeoRadiusParam param) {
    return executeCommand(commandObjects.georadius(key, longitude, latitude, radius, unit, param));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#geosearch(String, GeoSearchParam)} instead.
   * Deprecated since Redis 6.2.0.
   */
  @Deprecated
  @Override
  public List<GeoRadiusResponse> georadiusReadonly(String key, double longitude, double latitude, double radius, GeoUnit unit, GeoRadiusParam param) {
    return executeCommand(commandObjects.georadiusReadonly(key, longitude, latitude, radius, unit, param));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#geosearch(String, GeoSearchParam)} instead.
   * Deprecated since Redis 6.2.0.
   */
  @Deprecated
  @Override
  public List<GeoRadiusResponse> georadiusByMember(String key, String member, double radius, GeoUnit unit) {
    return executeCommand(commandObjects.georadiusByMember(key, member, radius, unit));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#geosearch(String, GeoSearchParam)} instead.
   * Deprecated since Redis 6.2.0.
   */
  @Deprecated
  @Override
  public List<GeoRadiusResponse> georadiusByMemberReadonly(String key, String member, double radius, GeoUnit unit) {
    return executeCommand(commandObjects.georadiusByMemberReadonly(key, member, radius, unit));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#geosearch(String, GeoSearchParam)} instead.
   * Deprecated since Redis 6.2.0.
   */
  @Deprecated
  @Override
  public List<GeoRadiusResponse> georadiusByMember(String key, String member, double radius, GeoUnit unit, GeoRadiusParam param) {
    return executeCommand(commandObjects.georadiusByMember(key, member, radius, unit, param));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#geosearch(String, GeoSearchParam)} instead.
   * Deprecated since Redis 6.2.0.
   */
  @Deprecated
  @Override
  public List<GeoRadiusResponse> georadiusByMemberReadonly(String key, String member, double radius, GeoUnit unit, GeoRadiusParam param) {
    return executeCommand(commandObjects.georadiusByMemberReadonly(key, member, radius, unit, param));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#geosearchStore(String, String, GeoSearchParam)} instead.
   * Deprecated since Redis 6.2.0.
   */
  @Deprecated
  @Override
  public long georadiusStore(String key, double longitude, double latitude, double radius, GeoUnit unit, GeoRadiusParam param, GeoRadiusStoreParam storeParam) {
    return executeCommand(commandObjects.georadiusStore(key, longitude, latitude, radius, unit, param, storeParam));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#geosearchStore(String, String, GeoSearchParam)} instead.
   * Deprecated since Redis 6.2.0.
   */
  @Deprecated
  @Override
  public long georadiusByMemberStore(String key, String member, double radius, GeoUnit unit, GeoRadiusParam param, GeoRadiusStoreParam storeParam) {
    return executeCommand(commandObjects.georadiusByMemberStore(key, member, radius, unit, param, storeParam));
  }

  @Override
  public List<GeoRadiusResponse> geosearch(String key, String member, double radius, GeoUnit unit) {
    return executeCommand(commandObjects.geosearch(key, member, radius, unit));
  }

  @Override
  public List<GeoRadiusResponse> geosearch(String key, GeoCoordinate coord, double radius, GeoUnit unit) {
    return executeCommand(commandObjects.geosearch(key, coord, radius, unit));
  }

  @Override
  public List<GeoRadiusResponse> geosearch(String key, String member, double width, double height, GeoUnit unit) {
    return executeCommand(commandObjects.geosearch(key, member, width, height, unit));
  }

  @Override
  public List<GeoRadiusResponse> geosearch(String key, GeoCoordinate coord, double width, double height, GeoUnit unit) {
    return executeCommand(commandObjects.geosearch(key, coord, width, height, unit));
  }

  @Override
  public List<GeoRadiusResponse> geosearch(String key, GeoSearchParam params) {
    return executeCommand(commandObjects.geosearch(key, params));
  }

  @Override
  public long geosearchStore(String dest, String src, String member, double radius, GeoUnit unit) {
    return executeCommand(commandObjects.geosearchStore(dest, src, member, radius, unit));
  }

  @Override
  public long geosearchStore(String dest, String src, GeoCoordinate coord, double radius, GeoUnit unit) {
    return executeCommand(commandObjects.geosearchStore(dest, src, coord, radius, unit));
  }

  @Override
  public long geosearchStore(String dest, String src, String member, double width, double height, GeoUnit unit) {
    return executeCommand(commandObjects.geosearchStore(dest, src, member, width, height, unit));
  }

  @Override
  public long geosearchStore(String dest, String src, GeoCoordinate coord, double width, double height, GeoUnit unit) {
    return executeCommand(commandObjects.geosearchStore(dest, src, coord, width, height, unit));
  }

  @Override
  public long geosearchStore(String dest, String src, GeoSearchParam params) {
    return executeCommand(commandObjects.geosearchStore(dest, src, params));
  }

  @Override
  public long geosearchStoreStoreDist(String dest, String src, GeoSearchParam params) {
    return executeCommand(commandObjects.geosearchStoreStoreDist(dest, src, params));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#geosearch(byte[], GeoSearchParam)} instead.
   * Deprecated in Jedis 7.3.0. Mirrors Redis deprecation since 6.2.0.
   */
  @Deprecated
  @Override
  public List<GeoRadiusResponse> georadius(byte[] key, double longitude, double latitude, double radius, GeoUnit unit) {
    return executeCommand(commandObjects.georadius(key, longitude, latitude, radius, unit));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#geosearch(byte[], GeoSearchParam)} instead.
   * Deprecated since Redis 6.2.0.
   */
  @Deprecated
  @Override
  public List<GeoRadiusResponse> georadiusReadonly(byte[] key, double longitude, double latitude, double radius, GeoUnit unit) {
    return executeCommand(commandObjects.georadiusReadonly(key, longitude, latitude, radius, unit));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#geosearch(byte[], GeoSearchParam)} instead.
   * Deprecated in Jedis 7.3.0. Mirrors Redis deprecation since 6.2.0.
   */
  @Deprecated
  @Override
  public List<GeoRadiusResponse> georadius(byte[] key, double longitude, double latitude, double radius, GeoUnit unit, GeoRadiusParam param) {
    return executeCommand(commandObjects.georadius(key, longitude, latitude, radius, unit, param));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#geosearch(byte[], GeoSearchParam)} instead.
   * Deprecated since Redis 6.2.0.
   */
  @Deprecated
  @Override
  public List<GeoRadiusResponse> georadiusReadonly(byte[] key, double longitude, double latitude, double radius, GeoUnit unit, GeoRadiusParam param) {
    return executeCommand(commandObjects.georadiusReadonly(key, longitude, latitude, radius, unit, param));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#geosearch(byte[], GeoSearchParam)} instead.
   * Deprecated since Redis 6.2.0.
   */
  @Deprecated
  @Override
  public List<GeoRadiusResponse> georadiusByMember(byte[] key, byte[] member, double radius, GeoUnit unit) {
    return executeCommand(commandObjects.georadiusByMember(key, member, radius, unit));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#geosearch(byte[], GeoSearchParam)} instead.
   * Deprecated since Redis 6.2.0.
   */
  @Deprecated
  @Override
  public List<GeoRadiusResponse> georadiusByMemberReadonly(byte[] key, byte[] member, double radius, GeoUnit unit) {
    return executeCommand(commandObjects.georadiusByMemberReadonly(key, member, radius, unit));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#geosearch(byte[], GeoSearchParam)} instead.
   * Deprecated since Redis 6.2.0.
   */
  @Deprecated
  @Override
  public List<GeoRadiusResponse> georadiusByMember(byte[] key, byte[] member, double radius, GeoUnit unit, GeoRadiusParam param) {
    return executeCommand(commandObjects.georadiusByMember(key, member, radius, unit, param));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#geosearch(byte[], GeoSearchParam)} instead.
   * Deprecated since Redis 6.2.0.
   */
  @Deprecated
  @Override
  public List<GeoRadiusResponse> georadiusByMemberReadonly(byte[] key, byte[] member, double radius, GeoUnit unit, GeoRadiusParam param) {
    return executeCommand(commandObjects.georadiusByMemberReadonly(key, member, radius, unit, param));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#geosearchStore(byte[], byte[], GeoSearchParam)} instead.
   * Deprecated since Redis 6.2.0.
   */
  @Deprecated
  @Override
  public long georadiusStore(byte[] key, double longitude, double latitude, double radius, GeoUnit unit, GeoRadiusParam param, GeoRadiusStoreParam storeParam) {
    return executeCommand(commandObjects.georadiusStore(key, longitude, latitude, radius, unit, param, storeParam));
  }

  /**
   * @deprecated Use {@link UnifiedJedis#geosearchStore(byte[], byte[], GeoSearchParam)} instead.
   * Deprecated since Redis 6.2.0.
   */
  @Deprecated
  @Override
  public long georadiusByMemberStore(byte[] key, byte[] member, double radius, GeoUnit unit, GeoRadiusParam param, GeoRadiusStoreParam storeParam) {
    return executeCommand(commandObjects.georadiusByMemberStore(key, member, radius, unit, param, storeParam));
  }

  @Override
  public List<GeoRadiusResponse> geosearch(byte[] key, byte[] member, double radius, GeoUnit unit) {
    return executeCommand(commandObjects.geosearch(key, member, radius, unit));
  }

  @Override
  public List<GeoRadiusResponse> geosearch(byte[] key, GeoCoordinate coord, double radius, GeoUnit unit) {
    return executeCommand(commandObjects.geosearch(key, coord, radius, unit));
  }

  @Override
  public List<GeoRadiusResponse> geosearch(byte[] key, byte[] member, double width, double height, GeoUnit unit) {
    return executeCommand(commandObjects.geosearch(key, member, width, height, unit));
  }

  @Override
  public List<GeoRadiusResponse> geosearch(byte[] key, GeoCoordinate coord, double width, double height, GeoUnit unit) {
    return executeCommand(commandObjects.geosearch(key, coord, width, height, unit));
  }

  @Override
  public List<GeoRadiusResponse> geosearch(byte[] key, GeoSearchParam params) {
    return executeCommand(commandObjects.geosearch(key, params));
  }

  @Override
  public long geosearchStore(byte[] dest, byte[] src, byte[] member, double radius, GeoUnit unit) {
    return executeCommand(commandObjects.geosearchStore(dest, src, member, radius, unit));
  }

  @Override
  public long geosearchStore(byte[] dest, byte[] src, GeoCoordinate coord, double radius, GeoUnit unit) {
    return executeCommand(commandObjects.geosearchStore(dest, src, coord, radius, unit));
  }

  @Override
  public long geosearchStore(byte[] dest, byte[] src, byte[] member, double width, double height, GeoUnit unit) {
    return executeCommand(commandObjects.geosearchStore(dest, src, member, width, height, unit));
  }

  @Override
  public long geosearchStore(byte[] dest, byte[] src, GeoCoordinate coord, double width, double height, GeoUnit unit) {
    return executeCommand(commandObjects.geosearchStore(dest, src, coord, width, height, unit));
  }

  @Override
  public long geosearchStore(byte[] dest, byte[] src, GeoSearchParam params) {
    return executeCommand(commandObjects.geosearchStore(dest, src, params));
  }

  @Override
  public long geosearchStoreStoreDist(byte[] dest, byte[] src, GeoSearchParam params) {
    return executeCommand(commandObjects.geosearchStoreStoreDist(dest, src, params));
  }
  // Geo commands

  // Hyper Log Log commands
  @Override
  public long pfadd(String key, String... elements) {
    return executeCommand(commandObjects.pfadd(key, elements));
  }

  @Override
  public String pfmerge(String destkey, String... sourcekeys) {
    return executeCommand(commandObjects.pfmerge(destkey, sourcekeys));
  }

  @Override
  public long pfcount(String key) {
    return executeCommand(commandObjects.pfcount(key));
  }

  @Override
  public long pfcount(String... keys) {
    return executeCommand(commandObjects.pfcount(keys));
  }

  @Override
  public long pfadd(byte[] key, byte[]... elements) {
    return executeCommand(commandObjects.pfadd(key, elements));
  }

  @Override
  public String pfmerge(byte[] destkey, byte[]... sourcekeys) {
    return executeCommand(commandObjects.pfmerge(destkey, sourcekeys));
  }

  @Override
  public long pfcount(byte[] key) {
    return executeCommand(commandObjects.pfcount(key));
  }

  @Override
  public long pfcount(byte[]... keys) {
    return executeCommand(commandObjects.pfcount(keys));
  }
  // Hyper Log Log commands

  // Array commands
  @Override
  public long arcount(String key) {
    return executeCommand(commandObjects.arcount(key));
  }

  @Override
  public long arcount(byte[] key) {
    return executeCommand(commandObjects.arcount(key));
  }

  @Override
  public long ardel(String key, long index) {
    return executeCommand(commandObjects.ardel(key, index));
  }

  @Override
  public long ardel(byte[] key, long index) {
    return executeCommand(commandObjects.ardel(key, index));
  }

  @Override
  public long ardel(String key, long... indices) {
    return executeCommand(commandObjects.ardel(key, indices));
  }

  @Override
  public long ardel(byte[] key, long... indices) {
    return executeCommand(commandObjects.ardel(key, indices));
  }

  @Override
  public long ardelrange(String key, LongRange... ranges) {
    return executeCommand(commandObjects.ardelrange(key, ranges));
  }

  @Override
  public long ardelrange(byte[] key, LongRange... ranges) {
    return executeCommand(commandObjects.ardelrange(key, ranges));
  }

  @Override
  public long ardelrange(String key, long start, long end) {
    return executeCommand(commandObjects.ardelrange(key, start, end));
  }

  @Override
  public long ardelrange(byte[] key, long start, long end) {
    return executeCommand(commandObjects.ardelrange(key, start, end));
  }

  @Override
  public String arget(String key, long index) {
    return executeCommand(commandObjects.arget(key, index));
  }

  @Override
  public byte[] arget(byte[] key, long index) {
    return executeCommand(commandObjects.arget(key, index));
  }

  @Override
  public List<String> argetrange(String key, long start, long end) {
    return executeCommand(commandObjects.argetrange(key, start, end));
  }

  @Override
  public List<byte[]> argetrange(byte[] key, long start, long end) {
    return executeCommand(commandObjects.argetrange(key, start, end));
  }

  @Override
  public List<Long> argrep(String key, ArgrepParams params) {
    return executeCommand(commandObjects.argrep(key, params));
  }

  @Override
  public List<Long> argrep(byte[] key, ArgrepParams params) {
    return executeCommand(commandObjects.argrep(key, params));
  }

  @Override
  public List<KeyValue<Long, String>> argrepWithValues(String key, ArgrepParams params) {
    return executeCommand(commandObjects.argrepWithValues(key, params));
  }

  @Override
  public List<KeyValue<Long, byte[]>> argrepWithValues(byte[] key, ArgrepParams params) {
    return executeCommand(commandObjects.argrepWithValues(key, params));
  }

  @Override
  public ArrayInfo arinfo(String key) {
    return executeCommand(commandObjects.arinfo(key));
  }

  @Override
  public ArrayInfo arinfo(byte[] key) {
    return executeCommand(commandObjects.arinfo(key));
  }

  @Override
  public ArrayFullInfo arinfoFull(String key) {
    return executeCommand(commandObjects.arinfoFull(key));
  }

  @Override
  public ArrayFullInfo arinfoFull(byte[] key) {
    return executeCommand(commandObjects.arinfoFull(key));
  }

  @Override
  public long arinsert(String key, String... values) {
    return executeCommand(commandObjects.arinsert(key, values));
  }

  @Override
  public long arinsert(byte[] key, byte[]... values) {
    return executeCommand(commandObjects.arinsert(key, values));
  }

  @Override
  public long arinsert(String key, String value) {
    return executeCommand(commandObjects.arinsert(key, value));
  }

  @Override
  public long arinsert(byte[] key, byte[] value) {
    return executeCommand(commandObjects.arinsert(key, value));
  }

  @Override
  public List<String> arlastitems(String key, long count) {
    return executeCommand(commandObjects.arlastitems(key, count));
  }

  @Override
  public List<byte[]> arlastitems(byte[] key, long count) {
    return executeCommand(commandObjects.arlastitems(key, count));
  }

  @Override
  public List<String> arlastitems(String key, long count, boolean rev) {
    return executeCommand(commandObjects.arlastitems(key, count, rev));
  }

  @Override
  public List<byte[]> arlastitems(byte[] key, long count, boolean rev) {
    return executeCommand(commandObjects.arlastitems(key, count, rev));
  }

  @Override
  public long arlen(String key) {
    return executeCommand(commandObjects.arlen(key));
  }

  @Override
  public long arlen(byte[] key) {
    return executeCommand(commandObjects.arlen(key));
  }

  @Override
  public List<String> armget(String key, long... indices) {
    return executeCommand(commandObjects.armget(key, indices));
  }

  @Override
  public List<byte[]> armget(byte[] key, long... indices) {
    return executeCommand(commandObjects.armget(key, indices));
  }

  @Override
  public long armset(String key, Map<Long, String> indexValueMap) {
    return executeCommand(commandObjects.armset(key, indexValueMap));
  }

  @Override
  public long armset(byte[] key, Map<Long, byte[]> indexValueMap) {
    return executeCommand(commandObjects.armset(key, indexValueMap));
  }

  @Override
  public Long arnext(String key) {
    return executeCommand(commandObjects.arnext(key));
  }

  @Override
  public Long arnext(byte[] key) {
    return executeCommand(commandObjects.arnext(key));
  }

  @Override
  public long aropBitwise(String key, long start, long end, ArrayBitwise op) {
    return executeCommand(commandObjects.aropBitwise(key, start, end, op));
  }

  @Override
  public long aropBitwise(byte[] key, long start, long end, ArrayBitwise op) {
    return executeCommand(commandObjects.aropBitwise(key, start, end, op));
  }

  @Override
  public String aropAggregate(String key, long start, long end, ArrayAggregate op) {
    return executeCommand(commandObjects.aropAggregate(key, start, end, op));
  }

  @Override
  public byte[] aropAggregate(byte[] key, long start, long end, ArrayAggregate op) {
    return executeCommand(commandObjects.aropAggregate(key, start, end, op));
  }

  @Override
  public long aropCount(String key, long start, long end) {
    return executeCommand(commandObjects.aropCount(key, start, end));
  }

  @Override
  public long aropCount(byte[] key, long start, long end) {
    return executeCommand(commandObjects.aropCount(key, start, end));
  }

  @Override
  public long aropCount(String key, long start, long end, String match) {
    return executeCommand(commandObjects.aropCount(key, start, end, match));
  }

  @Override
  public long aropCount(byte[] key, long start, long end, byte[] match) {
    return executeCommand(commandObjects.aropCount(key, start, end, match));
  }

  @Override
  public long arring(String key, long size, String... values) {
    return executeCommand(commandObjects.arring(key, size, values));
  }

  @Override
  public long arring(byte[] key, long size, byte[]... values) {
    return executeCommand(commandObjects.arring(key, size, values));
  }

  @Override
  public long arring(String key, long size, String value) {
    return executeCommand(commandObjects.arring(key, size, value));
  }

  @Override
  public long arring(byte[] key, long size, byte[] value) {
    return executeCommand(commandObjects.arring(key, size, value));
  }

  @Override
  public List<KeyValue<Long, String>> arscan(String key, long start, long end) {
    return executeCommand(commandObjects.arscan(key, start, end));
  }

  @Override
  public List<KeyValue<Long, byte[]>> arscan(byte[] key, long start, long end) {
    return executeCommand(commandObjects.arscan(key, start, end));
  }

  @Override
  public List<KeyValue<Long, String>> arscan(String key, long start, long end, long limit) {
    return executeCommand(commandObjects.arscan(key, start, end, limit));
  }

  @Override
  public List<KeyValue<Long, byte[]>> arscan(byte[] key, long start, long end, long limit) {
    return executeCommand(commandObjects.arscan(key, start, end, limit));
  }

  @Override
  public long arseek(String key, long index) {
    return executeCommand(commandObjects.arseek(key, index));
  }

  @Override
  public long arseek(byte[] key, long index) {
    return executeCommand(commandObjects.arseek(key, index));
  }

  @Override
  public long arset(String key, long index, String... values) {
    return executeCommand(commandObjects.arset(key, index, values));
  }

  @Override
  public long arset(byte[] key, long index, byte[]... values) {
    return executeCommand(commandObjects.arset(key, index, values));
  }

  @Override
  public long arset(String key, long index, String value) {
    return executeCommand(commandObjects.arset(key, index, value));
  }

  @Override
  public long arset(byte[] key, long index, byte[] value) {
    return executeCommand(commandObjects.arset(key, index, value));
  }
  // Array commands

  // Stream commands
  @Override
  public StreamEntryID xadd(String key, StreamEntryID id, Map<String, String> hash) {
    return executeCommand(commandObjects.xadd(key, id, hash));
  }

  @Override
  public StreamEntryID xadd(String key, XAddParams params, Map<String, String> hash) {
    return executeCommand(commandObjects.xadd(key, params, hash));
  }

  @Override
  public long xlen(String key) {
    return executeCommand(commandObjects.xlen(key));
  }

  @Override
  public List<StreamEntry> xrange(String key, StreamEntryID start, StreamEntryID end) {
    return executeCommand(commandObjects.xrange(key, start, end));
  }

  @Override
  public List<StreamEntry> xrange(String key, StreamEntryID start, StreamEntryID end, int count) {
    return executeCommand(commandObjects.xrange(key, start, end, count));
  }

  @Override
  public List<StreamEntry> xrevrange(String key, StreamEntryID end, StreamEntryID start) {
    return executeCommand(commandObjects.xrevrange(key, end, start));
  }

  @Override
  public List<StreamEntry> xrevrange(String key, StreamEntryID end, StreamEntryID start, int count) {
    return executeCommand(commandObjects.xrevrange(key, end, start, count));
  }

  @Override
  public List<StreamEntry> xrange(String key, String start, String end) {
    return executeCommand(commandObjects.xrange(key, start, end));
  }

  @Override
  public List<StreamEntry> xrange(String key, String start, String end, int count) {
    return executeCommand(commandObjects.xrange(key, start, end, count));
  }

  @Override
  public List<StreamEntry> xrevrange(String key, String end, String start) {
    return executeCommand(commandObjects.xrevrange(key, end, start));
  }

  @Override
  public List<StreamEntry> xrevrange(String key, String end, String start, int count) {
    return executeCommand(commandObjects.xrevrange(key, end, start, count));
  }

  @Override
  public long xack(String key, String group, StreamEntryID... ids) {
    return executeCommand(commandObjects.xack(key, group, ids));
  }

  @Override
  public List<StreamEntryDeletionResult> xackdel(String key, String group, StreamEntryID... ids) {
    return executeCommand(commandObjects.xackdel(key, group, ids));
  }

  @Override
  public List<StreamEntryDeletionResult> xackdel(String key, String group, StreamDeletionPolicy trimMode, StreamEntryID... ids) {
    return executeCommand(commandObjects.xackdel(key, group, trimMode, ids));
  }

  @Override
  public long xnack(String key, String group, XNackMode mode, StreamEntryID... ids) {
    return executeCommand(commandObjects.xnack(key, group, mode, ids));
  }

  @Override
  public String xgroupCreate(String key, String groupName, StreamEntryID id, boolean makeStream) {
    return executeCommand(commandObjects.xgroupCreate(key, groupName, id, makeStream));
  }

  @Override
  public String xgroupSetID(String key, String groupName, StreamEntryID id) {
    return executeCommand(commandObjects.xgroupSetID(key, groupName, id));
  }

  @Override
  public long xgroupDestroy(String key, String groupName) {
    return executeCommand(commandObjects.xgroupDestroy(key, groupName));
  }

  @Override
  public boolean xgroupCreateConsumer(String key, String groupName, String consumerName) {
    return executeCommand(commandObjects.xgroupCreateConsumer(key, groupName, consumerName));
  }

  @Override
  public long xgroupDelConsumer(String key, String groupName, String consumerName) {
    return executeCommand(commandObjects.xgroupDelConsumer(key, groupName, consumerName));
  }

  @Override
  public StreamPendingSummary xpending(String key, String groupName) {
    return executeCommand(commandObjects.xpending(key, groupName));
  }

  @Override
  public List<StreamPendingEntry> xpending(String key, String groupName, XPendingParams params) {
    return executeCommand(commandObjects.xpending(key, groupName, params));
  }

  @Override
  public long xdel(String key, StreamEntryID... ids) {
    return executeCommand(commandObjects.xdel(key, ids));
  }

  @Override
  public List<StreamEntryDeletionResult> xdelex(String key, StreamEntryID... ids) {
    return executeCommand(commandObjects.xdelex(key, ids));
  }

  @Override
  public List<StreamEntryDeletionResult> xdelex(String key, StreamDeletionPolicy trimMode, StreamEntryID... ids) {
    return executeCommand(commandObjects.xdelex(key, trimMode, ids));
  }

  @Override
  public long xtrim(String key, long maxLen, boolean approximate) {
    return executeCommand(commandObjects.xtrim(key, maxLen, approximate));
  }

  @Override
  public long xtrim(String key, XTrimParams params) {
    return executeCommand(commandObjects.xtrim(key, params));
  }

  @Override
  public List<StreamEntry> xclaim(String key, String group, String consumerName, long minIdleTime, XClaimParams params, StreamEntryID... ids) {
    return executeCommand(commandObjects.xclaim(key, group, consumerName, minIdleTime, params, ids));
  }

  @Override
  public List<StreamEntryID> xclaimJustId(String key, String group, String consumerName, long minIdleTime, XClaimParams params, StreamEntryID... ids) {
    return executeCommand(commandObjects.xclaimJustId(key, group, consumerName, minIdleTime, params, ids));
  }

  @Override
  public Map.Entry<StreamEntryID, List<StreamEntry>> xautoclaim(String key, String group, String consumerName, long minIdleTime, StreamEntryID start, XAutoClaimParams params) {
    return executeCommand(commandObjects.xautoclaim(key, group, consumerName, minIdleTime, start, params));
  }

  @Override
  public Map.Entry<StreamEntryID, List<StreamEntryID>> xautoclaimJustId(String key, String group, String consumerName, long minIdleTime, StreamEntryID start, XAutoClaimParams params) {
    return executeCommand(commandObjects.xautoclaimJustId(key, group, consumerName, minIdleTime, start, params));
  }

  @Override
  public StreamInfo xinfoStream(String key) {
    return executeCommand(commandObjects.xinfoStream(key));
  }

  @Override
  public StreamFullInfo xinfoStreamFull(String key) {
    return executeCommand(commandObjects.xinfoStreamFull(key));
  }

  @Override
  public StreamFullInfo xinfoStreamFull(String key, int count) {
    return executeCommand(commandObjects.xinfoStreamFull(key, count));
  }

  @Override
  public List<StreamGroupInfo> xinfoGroups(String key) {
    return executeCommand(commandObjects.xinfoGroups(key));
  }

  @Override
  public List<StreamConsumersInfo> xinfoConsumers(String key, String group) {
    return executeCommand(commandObjects.xinfoConsumers(key, group));
  }

  @Override
  public List<StreamConsumerInfo> xinfoConsumers2(String key, String group) {
    return executeCommand(commandObjects.xinfoConsumers2(key, group));
  }

  @Override
  public List<Map.Entry<String, List<StreamEntry>>> xread(XReadParams xReadParams, Map<String, StreamEntryID> streams) {
    return executeCommand(commandObjects.xread(xReadParams, streams));
  }

  @Override
  public Map<String, List<StreamEntry>> xreadAsMap(XReadParams xReadParams, Map<String, StreamEntryID> streams) {
    return executeCommand(commandObjects.xreadAsMap(xReadParams, streams));
  }

  @Override
  public List<Map.Entry<String, List<StreamEntry>>> xreadGroup(String groupName, String consumer, XReadGroupParams xReadGroupParams, Map<String, StreamEntryID> streams) {
    return executeCommand(commandObjects.xreadGroup(groupName, consumer, xReadGroupParams, streams));
  }

  @Override
  public Map<String, List<StreamEntry>> xreadGroupAsMap(String groupName, String consumer, XReadGroupParams xReadGroupParams, Map<String, StreamEntryID> streams) {
    return executeCommand(commandObjects.xreadGroupAsMap(groupName, consumer, xReadGroupParams, streams));
  }

  @Override
  public byte[] xadd(byte[] key, XAddParams params, Map<byte[], byte[]> hash) {
    return executeCommand(commandObjects.xadd(key, params, hash));
  }

  @Override
  public long xlen(byte[] key) {
    return executeCommand(commandObjects.xlen(key));
  }

  @Override
  public List<Object> xrange(byte[] key, byte[] start, byte[] end) {
    return executeCommand(commandObjects.xrange(key, start, end));
  }

  @Override
  public List<Object> xrange(byte[] key, byte[] start, byte[] end, int count) {
    return executeCommand(commandObjects.xrange(key, start, end, count));
  }

  @Override
  public List<Object> xrevrange(byte[] key, byte[] end, byte[] start) {
    return executeCommand(commandObjects.xrevrange(key, end, start));
  }

  @Override
  public List<Object> xrevrange(byte[] key, byte[] end, byte[] start, int count) {
    return executeCommand(commandObjects.xrevrange(key, end, start, count));
  }

  @Override
  public long xack(byte[] key, byte[] group, byte[]... ids) {
    return executeCommand(commandObjects.xack(key, group, ids));
  }

  @Override
  public List<StreamEntryDeletionResult> xackdel(byte[] key, byte[] group, byte[]... ids) {
    return executeCommand(commandObjects.xackdel(key, group, ids));
  }

  @Override
  public List<StreamEntryDeletionResult> xackdel(byte[] key, byte[] group, StreamDeletionPolicy trimMode, byte[]... ids) {
    return executeCommand(commandObjects.xackdel(key, group, trimMode, ids));
  }

  @Override
  public long xnack(byte[] key, byte[] group, XNackMode mode, byte[]... ids) {
    return executeCommand(commandObjects.xnack(key, group, mode, ids));
  }

  @Override
  public String xgroupCreate(byte[] key, byte[] groupName, byte[] id, boolean makeStream) {
    return executeCommand(commandObjects.xgroupCreate(key, groupName, id, makeStream));
  }

  @Override
  public String xgroupSetID(byte[] key, byte[] groupName, byte[] id) {
    return executeCommand(commandObjects.xgroupSetID(key, groupName, id));
  }

  @Override
  public long xgroupDestroy(byte[] key, byte[] groupName) {
    return executeCommand(commandObjects.xgroupDestroy(key, groupName));
  }

  @Override
  public boolean xgroupCreateConsumer(byte[] key, byte[] groupName, byte[] consumerName) {
    return executeCommand(commandObjects.xgroupCreateConsumer(key, groupName, consumerName));
  }

  @Override
  public long xgroupDelConsumer(byte[] key, byte[] groupName, byte[] consumerName) {
    return executeCommand(commandObjects.xgroupDelConsumer(key, groupName, consumerName));
  }

  @Override
  public long xdel(byte[] key, byte[]... ids) {
    return executeCommand(commandObjects.xdel(key, ids));
  }

  @Override
  public List<StreamEntryDeletionResult> xdelex(byte[] key, byte[]... ids) {
    return executeCommand(commandObjects.xdelex(key, ids));
  }

  @Override
  public List<StreamEntryDeletionResult> xdelex(byte[] key, StreamDeletionPolicy trimMode, byte[]... ids) {
    return executeCommand(commandObjects.xdelex(key, trimMode, ids));
  }

  @Override
  public long xtrim(byte[] key, long maxLen, boolean approximateLength) {
    return executeCommand(commandObjects.xtrim(key, maxLen, approximateLength));
  }

  @Override
  public long xtrim(byte[] key, XTrimParams params) {
    return executeCommand(commandObjects.xtrim(key, params));
  }

  @Override
  public Object xpending(byte[] key, byte[] groupName) {
    return executeCommand(commandObjects.xpending(key, groupName));
  }

  @Override
  public List<Object> xpending(byte[] key, byte[] groupName, XPendingParams params) {
    return executeCommand(commandObjects.xpending(key, groupName, params));
  }

  @Override
  public List<byte[]> xclaim(byte[] key, byte[] group, byte[] consumerName, long minIdleTime, XClaimParams params, byte[]... ids) {
    return executeCommand(commandObjects.xclaim(key, group, consumerName, minIdleTime, params, ids));
  }

  @Override
  public List<byte[]> xclaimJustId(byte[] key, byte[] group, byte[] consumerName, long minIdleTime, XClaimParams params, byte[]... ids) {
    return executeCommand(commandObjects.xclaimJustId(key, group, consumerName, minIdleTime, params, ids));
  }

  @Override
  public List<Object> xautoclaim(byte[] key, byte[] groupName, byte[] consumerName, long minIdleTime, byte[] start, XAutoClaimParams params) {
    return executeCommand(commandObjects.xautoclaim(key, groupName, consumerName, minIdleTime, start, params));
  }

  @Override
  public List<Object> xautoclaimJustId(byte[] key, byte[] groupName, byte[] consumerName, long minIdleTime, byte[] start, XAutoClaimParams params) {
    return executeCommand(commandObjects.xautoclaimJustId(key, groupName, consumerName, minIdleTime, start, params));
  }

  @Override
  public Object xinfoStream(byte[] key) {
    return executeCommand(commandObjects.xinfoStream(key));
  }

  @Override
  public Object xinfoStreamFull(byte[] key) {
    return executeCommand(commandObjects.xinfoStreamFull(key));
  }

  @Override
  public Object xinfoStreamFull(byte[] key, int count) {
    return executeCommand(commandObjects.xinfoStreamFull(key, count));
  }

  @Override
  public List<Object> xinfoGroups(byte[] key) {
    return executeCommand(commandObjects.xinfoGroups(key));
  }

  @Override
  public List<Object> xinfoConsumers(byte[] key, byte[] group) {
    return executeCommand(commandObjects.xinfoConsumers(key, group));
  }

  /**
   * @deprecated As of Jedis 6.1.0, use
   *     {@link #xreadBinary(XReadParams, Map)} or
   *     {@link #xreadBinaryAsMap(XReadParams, Map)} for type safety and better stream entry
   *     parsing.
   */
  @Deprecated
  @Override
  public List<Object> xread(XReadParams xReadParams, Map.Entry<byte[], byte[]>... streams) {
    return executeCommand(commandObjects.xread(xReadParams, streams));
  }

  /**
   * @deprecated As of Jedis 6.1.0, use
   *     {@link #xreadGroupBinary(byte[], byte[], XReadGroupParams, Map)} or
   *     {@link #xreadGroupBinaryAsMap(byte[], byte[], XReadGroupParams, Map)} instead.
   */
  @Deprecated
  @Override
  public List<Object> xreadGroup(byte[] groupName, byte[] consumer,
      XReadGroupParams xReadGroupParams, Map.Entry<byte[], byte[]>... streams) {
    return executeCommand(
        commandObjects.xreadGroup(groupName, consumer, xReadGroupParams, streams));
  }

  @Override
  public List<Map.Entry<byte[], List<StreamEntryBinary>>> xreadBinary(XReadParams xReadParams,
      Map<byte[], StreamEntryID> streams) {
    return executeCommand(commandObjects.xreadBinary(xReadParams, streams));
  }

  @Override
  public Map<byte[], List<StreamEntryBinary>> xreadBinaryAsMap(XReadParams xReadParams,
      Map<byte[], StreamEntryID> streams) {
    return executeCommand(commandObjects.xreadBinaryAsMap(xReadParams, streams));
  }

  @Override
  public List<Map.Entry<byte[], List<StreamEntryBinary>>> xreadGroupBinary(byte[] groupName,
      byte[] consumer, XReadGroupParams xReadGroupParams, Map<byte[], StreamEntryID> streams) {
    return executeCommand(
        commandObjects.xreadGroupBinary(groupName, consumer, xReadGroupParams, streams));
  }

  @Override
  public Map<byte[], List<StreamEntryBinary>> xreadGroupBinaryAsMap(byte[] groupName,
      byte[] consumer, XReadGroupParams xReadGroupParams, Map<byte[], StreamEntryID> streams) {
    return executeCommand(
        commandObjects.xreadGroupBinaryAsMap(groupName, consumer, xReadGroupParams, streams));
  }

  @Override
  public String xcfgset(String key, XCfgSetParams params) {
    return executeCommand(commandObjects.xcfgset(key, params));
  }

  @Override
  public byte[] xcfgset(byte[] key, XCfgSetParams params) {
    return executeCommand(commandObjects.xcfgset(key, params));
  }
  // Stream commands

  // Scripting commands
  @Override
  public Object eval(String script) {
    return executeCommand(commandObjects.eval(script));
  }

  @Override
  public Object eval(String script, int keyCount, String... params) {
    return executeCommand(commandObjects.eval(script, keyCount, params));
  }

  @Override
  public Object eval(String script, List<String> keys, List<String> args) {
    return executeCommand(commandObjects.eval(script, keys, args));
  }

  @Override
  public Object evalReadonly(String script, List<String> keys, List<String> args) {
    return executeCommand(commandObjects.evalReadonly(script, keys, args));
  }

  @Override
  public Object evalsha(String sha1) {
    return executeCommand(commandObjects.evalsha(sha1));
  }

  @Override
  public Object evalsha(String sha1, int keyCount, String... params) {
    return executeCommand(commandObjects.evalsha(sha1, keyCount, params));
  }

  @Override
  public Object evalsha(String sha1, List<String> keys, List<String> args) {
    return executeCommand(commandObjects.evalsha(sha1, keys, args));
  }

  @Override
  public Object evalshaReadonly(String sha1, List<String> keys, List<String> args) {
    return executeCommand(commandObjects.evalshaReadonly(sha1, keys, args));
  }

  @Override
  public Object eval(byte[] script) {
    return executeCommand(commandObjects.eval(script));
  }

  @Override
  public Object eval(byte[] script, int keyCount, byte[]... params) {
    return executeCommand(commandObjects.eval(script, keyCount, params));
  }

  @Override
  public Object eval(byte[] script, List<byte[]> keys, List<byte[]> args) {
    return executeCommand(commandObjects.eval(script, keys, args));
  }

  @Override
  public Object evalReadonly(byte[] script, List<byte[]> keys, List<byte[]> args) {
    return executeCommand(commandObjects.evalReadonly(script, keys, args));
  }

  @Override
  public Object evalsha(byte[] sha1) {
    return executeCommand(commandObjects.evalsha(sha1));
  }

  @Override
  public Object evalsha(byte[] sha1, int keyCount, byte[]... params) {
    return executeCommand(commandObjects.evalsha(sha1, keyCount, params));
  }

  @Override
  public Object evalsha(byte[] sha1, List<byte[]> keys, List<byte[]> args) {
    return executeCommand(commandObjects.evalsha(sha1, keys, args));
  }

  @Override
  public Object evalshaReadonly(byte[] sha1, List<byte[]> keys, List<byte[]> args) {
    return executeCommand(commandObjects.evalshaReadonly(sha1, keys, args));
  }

  @Override
  public Object fcall(String name, List<String> keys, List<String> args) {
    return executeCommand(commandObjects.fcall(name, keys, args));
  }

  @Override
  public Object fcallReadonly(String name, List<String> keys, List<String> args) {
    return executeCommand(commandObjects.fcallReadonly(name, keys, args));
  }

  @Override
  public String functionDelete(String libraryName) {
    return executeCommand(commandObjects.functionDelete(libraryName));
  }

  @Override
  public String functionFlush() {
    return executeCommand(commandObjects.functionFlush());
  }

  @Override
  public String functionFlush(FlushMode mode) {
    return executeCommand(commandObjects.functionFlush(mode));
  }

  @Override
  public String functionKill() {
    return executeCommand(commandObjects.functionKill());
  }

  @Override
  public List<LibraryInfo> functionList() {
    return executeCommand(commandObjects.functionList());
  }

  @Override
  public List<LibraryInfo> functionList(String libraryNamePattern) {
    return executeCommand(commandObjects.functionList(libraryNamePattern));
  }

  @Override
  public List<LibraryInfo> functionListWithCode() {
    return executeCommand(commandObjects.functionListWithCode());
  }

  @Override
  public List<LibraryInfo> functionListWithCode(String libraryNamePattern) {
    return executeCommand(commandObjects.functionListWithCode(libraryNamePattern));
  }

  @Override
  public String functionLoad(String functionCode) {
    return executeCommand(commandObjects.functionLoad(functionCode));
  }

  @Override
  public String functionLoadReplace(String functionCode) {
    return executeCommand(commandObjects.functionLoadReplace(functionCode));
  }

  @Override
  public FunctionStats functionStats() {
    return executeCommand(commandObjects.functionStats());
  }

  @Override
  public Object fcall(byte[] name, List<byte[]> keys, List<byte[]> args) {
    return executeCommand(commandObjects.fcall(name, keys, args));
  }

  @Override
  public Object fcallReadonly(byte[] name, List<byte[]> keys, List<byte[]> args) {
    return executeCommand(commandObjects.fcallReadonly(name, keys, args));
  }

  @Override
  public String functionDelete(byte[] libraryName) {
    return executeCommand(commandObjects.functionDelete(libraryName));
  }

  @Override
  public byte[] functionDump() {
    return executeCommand(commandObjects.functionDump());
  }

  @Override
  public List<Object> functionListBinary() {
    return executeCommand(commandObjects.functionListBinary());
  }

  @Override
  public List<Object> functionList(final byte[] libraryNamePattern) {
    return executeCommand(commandObjects.functionList(libraryNamePattern));
  }

  @Override
  public List<Object> functionListWithCodeBinary() {
    return executeCommand(commandObjects.functionListWithCodeBinary());
  }

  @Override
  public List<Object> functionListWithCode(final byte[] libraryNamePattern) {
    return executeCommand(commandObjects.functionListWithCode(libraryNamePattern));
  }

  @Override
  public String functionLoad(byte[] functionCode) {
    return executeCommand(commandObjects.functionLoad(functionCode));
  }

  @Override
  public String functionLoadReplace(byte[] functionCode) {
    return executeCommand(commandObjects.functionLoadReplace(functionCode));
  }

  @Override
  public String functionRestore(byte[] serializedValue) {
    return executeCommand(commandObjects.functionRestore(serializedValue));
  }

  @Override
  public String functionRestore(byte[] serializedValue, FunctionRestorePolicy policy) {
    return executeCommand(commandObjects.functionRestore(serializedValue, policy));
  }

  @Override
  public Object functionStatsBinary() {
    return executeCommand(commandObjects.functionStatsBinary());
  }
  // Scripting commands

  // Other key commands
  @Override
  public Long objectRefcount(String key) {
    return executeCommand(commandObjects.objectRefcount(key));
  }

  @Override
  public String objectEncoding(String key) {
    return executeCommand(commandObjects.objectEncoding(key));
  }

  @Override
  public Long objectIdletime(String key) {
    return executeCommand(commandObjects.objectIdletime(key));
  }

  @Override
  public Long objectFreq(String key) {
    return executeCommand(commandObjects.objectFreq(key));
  }

  @Override
  public Long objectRefcount(byte[] key) {
    return executeCommand(commandObjects.objectRefcount(key));
  }

  @Override
  public byte[] objectEncoding(byte[] key) {
    return executeCommand(commandObjects.objectEncoding(key));
  }

  @Override
  public Long objectIdletime(byte[] key) {
    return executeCommand(commandObjects.objectIdletime(key));
  }

  @Override
  public Long objectFreq(byte[] key) {
    return executeCommand(commandObjects.objectFreq(key));
  }

  @Override
  public String migrate(String host, int port, String key, int timeout) {
    return executeCommand(commandObjects.migrate(host, port, key, timeout));
  }

  @Override
  public String migrate(String host, int port, int timeout, MigrateParams params, String... keys) {
    return executeCommand(commandObjects.migrate(host, port, timeout, params, keys));
  }

  @Override
  public String migrate(String host, int port, byte[] key, int timeout) {
    return executeCommand(commandObjects.migrate(host, port, key, timeout));
  }

  @Override
  public String migrate(String host, int port, int timeout, MigrateParams params, byte[]... keys) {
    return executeCommand(commandObjects.migrate(host, port, timeout, params, keys));
  }
  // Other key commands

  // Sample key commands
  @Override
  public long waitReplicas(String sampleKey, int replicas, long timeout) {
    return executeCommand(commandObjects.waitReplicas(sampleKey, replicas, timeout));
  }

  @Override
  public long waitReplicas(byte[] sampleKey, int replicas, long timeout) {
    return executeCommand(commandObjects.waitReplicas(sampleKey, replicas, timeout));
  }

  @Override
  public KeyValue<Long, Long> waitAOF(String sampleKey, long numLocal, long numReplicas, long timeout) {
    return executeCommand(commandObjects.waitAOF(sampleKey, numLocal, numReplicas, timeout));
  }

  @Override
  public KeyValue<Long, Long> waitAOF(byte[] sampleKey, long numLocal, long numReplicas, long timeout) {
    return executeCommand(commandObjects.waitAOF(sampleKey, numLocal, numReplicas, timeout));
  }

  @Override
  public Object eval(String script, String sampleKey) {
    return executeCommand(commandObjects.eval(script, sampleKey));
  }

  @Override
  public Object evalsha(String sha1, String sampleKey) {
    return executeCommand(commandObjects.evalsha(sha1, sampleKey));
  }

  @Override
  public Object eval(byte[] script, byte[] sampleKey) {
    return executeCommand(commandObjects.eval(script, sampleKey));
  }

  @Override
  public Object evalsha(byte[] sha1, byte[] sampleKey) {
    return executeCommand(commandObjects.evalsha(sha1, sampleKey));
  }

  public List<Boolean> scriptExists(List<String> sha1s) {
    return executeCommand(commandObjects.scriptExists(sha1s));
  }

  @Override
  public Boolean scriptExists(String sha1, String sampleKey) {
    return scriptExists(sampleKey, new String[] { sha1 }).get(0);
  }

  @Override
  public List<Boolean> scriptExists(String sampleKey, String... sha1s) {
    return executeCommand(commandObjects.scriptExists(sampleKey, sha1s));
  }

  @Override
  public Boolean scriptExists(byte[] sha1, byte[] sampleKey) {
    return scriptExists(sampleKey, new byte[][] { sha1 }).get(0);
  }

  @Override
  public List<Boolean> scriptExists(byte[] sampleKey, byte[]... sha1s) {
    return executeCommand(commandObjects.scriptExists(sampleKey, sha1s));
  }

  public String scriptLoad(String script) {
    return executeCommand(commandObjects.scriptLoad(script));
  }

  @Override
  public String scriptLoad(String script, String sampleKey) {
    return executeCommand(commandObjects.scriptLoad(script, sampleKey));
  }

  public String scriptFlush() {
    return executeCommand(commandObjects.scriptFlush());
  }

  @Override
  public String scriptFlush(String sampleKey) {
    return executeCommand(commandObjects.scriptFlush(sampleKey));
  }

  @Override
  public String scriptFlush(String sampleKey, FlushMode flushMode) {
    return executeCommand(commandObjects.scriptFlush(sampleKey, flushMode));
  }

  public String scriptKill() {
    return executeCommand(commandObjects.scriptKill());
  }

  @Override
  public String scriptKill(String sampleKey) {
    return executeCommand(commandObjects.scriptKill(sampleKey));
  }

  @Override
  public byte[] scriptLoad(byte[] script, byte[] sampleKey) {
    return executeCommand(commandObjects.scriptLoad(script, sampleKey));
  }

  @Override
  public String scriptFlush(byte[] sampleKey) {
    return executeCommand(commandObjects.scriptFlush(sampleKey));
  }

  @Override
  public String scriptFlush(byte[] sampleKey, FlushMode flushMode) {
    return executeCommand(commandObjects.scriptFlush(sampleKey, flushMode));
  }

  @Override
  public String scriptKill(byte[] sampleKey) {
    return executeCommand(commandObjects.scriptKill(sampleKey));
  }

  public String slowlogReset() {
    return executeCommand(commandObjects.slowlogReset());
  }
  // Sample key commands

  // Random node commands
  public long publish(String channel, String message) {
    return executeCommand(commandObjects.publish(channel, message));
  }

  public long publish(byte[] channel, byte[] message) {
    return executeCommand(commandObjects.publish(channel, message));
  }

  public void subscribe(final JedisPubSub jedisPubSub, final String... channels) {
    try (Connection connection = this.provider.getConnection()) {
      jedisPubSub.proceed(connection, channels);
    }
  }

  public void psubscribe(final JedisPubSub jedisPubSub, final String... patterns) {
    try (Connection connection = this.provider.getConnection()) {
      jedisPubSub.proceedWithPatterns(connection, patterns);
    }
  }

  public void subscribe(BinaryJedisPubSub jedisPubSub, final byte[]... channels) {
    try (Connection connection = this.provider.getConnection()) {
      jedisPubSub.proceed(connection, channels);
    }
  }

  public void psubscribe(BinaryJedisPubSub jedisPubSub, final byte[]... patterns) {
    try (Connection connection = this.provider.getConnection()) {
      jedisPubSub.proceedWithPatterns(connection, patterns);
    }
  }
  // Random node commands

  // RediSearch commands
  public long hsetObject(String key, String field, Object value) {
    return executeCommand(commandObjects.hsetObject(key, field, value));
  }

  public long hsetObject(String key, Map<String, Object> hash) {
    return executeCommand(commandObjects.hsetObject(key, hash));
  }

  @Override
  public String ftCreate(String indexName, IndexOptions indexOptions, Schema schema) {
    return executeCommand(commandObjects.ftCreate(indexName, indexOptions, schema));
  }

  @Override
  public String ftCreate(String indexName, FTCreateParams createParams, Iterable<SchemaField> schemaFields) {
    return executeCommand(commandObjects.ftCreate(indexName, createParams, schemaFields));
  }

  @Override
  public String ftAlter(String indexName, Schema schema) {
    return executeCommand(commandObjects.ftAlter(indexName, schema));
  }

  @Override
  public String ftAlter(String indexName, Iterable<SchemaField> schemaFields) {
    return executeCommand(commandObjects.ftAlter(indexName, schemaFields));
  }

  @Override
  public String ftAliasAdd(String aliasName, String indexName) {
    return executeCommand(commandObjects.ftAliasAdd(aliasName, indexName));
  }

  @Override
  public String ftAliasUpdate(String aliasName, String indexName) {
    return executeCommand(commandObjects.ftAliasUpdate(aliasName, indexName));
  }

  @Override
  public String ftAliasDel(String aliasName) {
    return executeCommand(commandObjects.ftAliasDel(aliasName));
  }

  @Override
  public Set<String> ftAliasList(String indexName) {
    return executeCommand(commandObjects.ftAliasList(indexName));
  }

  @Override
  public String ftDropIndex(String indexName) {
    return executeCommand(commandObjects.ftDropIndex(indexName));
  }

  @Override
  public String ftDropIndexDD(String indexName) {
    return executeCommand(commandObjects.ftDropIndexDD(indexName));
  }

  @Override
  public SearchResult ftSearch(String indexName, String query) {
    return executeCommand(commandObjects.ftSearch(indexName, query));
  }

  @Override
  public SearchResult ftSearch(String indexName, String query, FTSearchParams params) {
    return executeCommand(commandObjects.ftSearch(indexName, query, params));
  }

  /**
   * {@link FTSearchParams#limit(int, int)} will be ignored.
   *
   * @param batchSize batch size
   * @param indexName index name
   * @param query query
   * @param params limit will be ignored
   * @return search iteration
   */
  @Deprecated
  public FtSearchIteration ftSearchIteration(int batchSize, String indexName, String query, FTSearchParams params) {
    return new FtSearchIteration(provider, commandObjects.getProtocol(), batchSize, indexName, query, params);
  }

  @Override
  public SearchResult ftSearch(String indexName, Query query) {
    return executeCommand(commandObjects.ftSearch(indexName, query));
  }

  /**
   * {@link Query#limit(java.lang.Integer, java.lang.Integer)} will be ignored.
   * @param batchSize batch size
   * @param indexName index name
   * @param query limit will be ignored
   * @return search iteration
   */
  @Deprecated
  public FtSearchIteration ftSearchIteration(int batchSize, String indexName, Query query) {
    return new FtSearchIteration(provider, commandObjects.getProtocol(), batchSize, indexName, query);
  }

  @Override
  @Deprecated
  public SearchResult ftSearch(byte[] indexName, Query query) {
    return executeCommand(commandObjects.ftSearch(indexName, query));
  }

  @Override
  public String ftExplain(String indexName, Query query) {
    return executeCommand(commandObjects.ftExplain(indexName, query));
  }

  @Override
  public List<String> ftExplainCLI(String indexName, Query query) {
    return executeCommand(commandObjects.ftExplainCLI(indexName, query));
  }

  @Override
  public AggregationResult ftAggregate(String indexName, AggregationBuilder aggr) {
    return executeCommand(commandObjects.ftAggregate(indexName, aggr));
  }

  @Override
  public AggregationResult ftCursorRead(String indexName, long cursorId, int count) {
    return executeCommand(commandObjects.ftCursorRead(indexName, cursorId, count));
  }

  @Override
  public String ftCursorDel(String indexName, long cursorId) {
    return executeCommand(commandObjects.ftCursorDel(indexName, cursorId));
  }

  /**
   * {@link AggregationBuilder#cursor(int, long) CURSOR} must be set.
   * @param indexName index name
   * @param aggr cursor must be set
   * @return aggregate iteration
   */
  @Deprecated
  public FtAggregateIteration ftAggregateIteration(String indexName, AggregationBuilder aggr) {
    return new FtAggregateIteration(provider, indexName, aggr);
  }

  /**
   * Creates an iterator for aggregation results with cursor support.
   * This method provides a clean, connection-aware iterator that ensures cursor operations
   * are executed on the same Redis node.
   *
   * <p>Usage example:
   * <pre>{@code
   * AggregationBuilder aggr = new AggregationBuilder()
   *     .groupBy("@category", Reducers.sum("@price").as("total"))
   *     .cursor(50, 30000);
   *
   * try (AggregateIterator iterator = jedis.ftAggregateIterator("products", aggr)) {
   *     while (iterator.hasNext()) {
   *         AggregationResult batch = iterator.next();
   *         // Process batch - access rows via batch.getRows()
   *     }
   * }
   * }</pre>
   *
   * @param indexName the search index name
   * @param aggr aggregation builder with cursor configuration
   * @return aggregate iterator for cursor-based pagination
   * @throws IllegalArgumentException if aggregation doesn't have cursor configured
   * @since 8.0
   */
  public AggregateIterator ftAggregateIterator(String indexName, AggregationBuilder aggr) {
    return new AggregateIterator(provider, indexName, aggr);
  }

  @Override
  public Map.Entry<AggregationResult, ProfilingInfo> ftProfileAggregate(String indexName,
      FTProfileParams profileParams, AggregationBuilder aggr) {
    return executeCommand(commandObjects.ftProfileAggregate(indexName, profileParams, aggr));
  }

  @Override
  public Map.Entry<SearchResult, ProfilingInfo> ftProfileSearch(String indexName,
      FTProfileParams profileParams, Query query) {
    return executeCommand(commandObjects.ftProfileSearch(indexName, profileParams, query));
  }

  @Override
  public Map.Entry<SearchResult, ProfilingInfo> ftProfileSearch(String indexName,
      FTProfileParams profileParams, String query, FTSearchParams searchParams) {
    return executeCommand(commandObjects.ftProfileSearch(indexName, profileParams, query, searchParams));
  }

  @Override
  public String ftSynUpdate(String indexName, String synonymGroupId, String... terms) {
    return executeCommand(commandObjects.ftSynUpdate(indexName, synonymGroupId, terms));
  }

  @Override
  public Map<String, List<String>> ftSynDump(String indexName) {
    return executeCommand(commandObjects.ftSynDump(indexName));
  }

  @Override
  public long ftDictAdd(String dictionary, String... terms) {
    return executeCommand(commandObjects.ftDictAdd(dictionary, terms));
  }

  @Override
  public long ftDictDel(String dictionary, String... terms) {
    return executeCommand(commandObjects.ftDictDel(dictionary, terms));
  }

  @Override
  public Set<String> ftDictDump(String dictionary) {
    return executeCommand(commandObjects.ftDictDump(dictionary));
  }

  @Override
  public long ftDictAddBySampleKey(String indexName, String dictionary, String... terms) {
    return executeCommand(commandObjects.ftDictAddBySampleKey(indexName, dictionary, terms));
  }

  @Override
  public long ftDictDelBySampleKey(String indexName, String dictionary, String... terms) {
    return executeCommand(commandObjects.ftDictDelBySampleKey(indexName, dictionary, terms));
  }

  @Override
  public Set<String> ftDictDumpBySampleKey(String indexName, String dictionary) {
    return executeCommand(commandObjects.ftDictDumpBySampleKey(indexName, dictionary));
  }

  @Override
  public Map<String, Map<String, Double>> ftSpellCheck(String index, String query) {
    return executeCommand(commandObjects.ftSpellCheck(index, query));
  }

  @Override
  public Map<String, Map<String, Double>> ftSpellCheck(String index, String query,
      FTSpellCheckParams spellCheckParams) {
    return executeCommand(commandObjects.ftSpellCheck(index, query, spellCheckParams));
  }

  @Override
  public Map<String, Object> ftInfo(String indexName) {
    return executeCommand(commandObjects.ftInfo(indexName));
  }

  @Override
  public Set<String> ftTagVals(String indexName, String fieldName) {
    return executeCommand(commandObjects.ftTagVals(indexName, fieldName));
  }

  @Override
  @Experimental
  public HybridResult ftHybrid(String indexName, FTHybridParams hybridParams) {
    return executeCommand(commandObjects.ftHybrid(indexName, hybridParams));
  }

  @Override
  @Deprecated
  public Map<String, Object> ftConfigGet(String option) {
    return executeCommand(commandObjects.ftConfigGet(option));
  }

  @Override
  @Deprecated
  public Map<String, Object> ftConfigGet(String indexName, String option) {
    return executeCommand(commandObjects.ftConfigGet(indexName, option));
  }

  @Override
  @Deprecated
  public String ftConfigSet(String option, String value) {
    return executeCommand(commandObjects.ftConfigSet(option, value));
  }

  @Override
  @Deprecated
  public String ftConfigSet(String indexName, String option, String value) {
    return executeCommand(commandObjects.ftConfigSet(indexName, option, value));
  }

  @Override
  public long ftSugAdd(String key, String string, double score) {
    return executeCommand(commandObjects.ftSugAdd(key, string, score));
  }

  @Override
  public long ftSugAddIncr(String key, String string, double score) {
    return executeCommand(commandObjects.ftSugAddIncr(key, string, score));
  }

  @Override
  public List<String> ftSugGet(String key, String prefix) {
    return executeCommand(commandObjects.ftSugGet(key, prefix));
  }

  @Override
  public List<String> ftSugGet(String key, String prefix, boolean fuzzy, int max) {
    return executeCommand(commandObjects.ftSugGet(key, prefix, fuzzy, max));
  }

  @Override
  public List<Tuple> ftSugGetWithScores(String key, String prefix) {
    return executeCommand(commandObjects.ftSugGetWithScores(key, prefix));
  }

  @Override
  public List<Tuple> ftSugGetWithScores(String key, String prefix, boolean fuzzy, int max) {
    return executeCommand(commandObjects.ftSugGetWithScores(key, prefix, fuzzy, max));
  }

  @Override
  public boolean ftSugDel(String key, String string) {
    return executeCommand(commandObjects.ftSugDel(key, string));
  }

  @Override
  public long ftSugLen(String key) {
    return executeCommand(commandObjects.ftSugLen(key));
  }

  @Override
  public Set<String> ftList() {
    return executeCommand(commandObjects.ftList());
  }
  // RediSearch commands

  // RedisJSON commands
  @Override
  public String jsonSet(String key, Path2 path, Object object) {
    return executeCommand(commandObjects.jsonSet(key, path, object));
  }

  @Override
  public String jsonSetWithEscape(String key, Path2 path, Object object) {
    return executeCommand(commandObjects.jsonSetWithEscape(key, path, object));
  }

  @Override
  @Deprecated
  public String jsonSet(String key, Path path, Object pojo) {
    return executeCommand(commandObjects.jsonSet(key, path, pojo));
  }

  @Override
  @Deprecated
  public String jsonSetWithPlainString(String key, Path path, String string) {
    return executeCommand(commandObjects.jsonSetWithPlainString(key, path, string));
  }

  @Override
  public String jsonSet(String key, Path2 path, Object pojo, JsonSetParams params) {
    return executeCommand(commandObjects.jsonSet(key, path, pojo, params));
  }

  @Override
  public String jsonSetWithEscape(String key, Path2 path, Object pojo, JsonSetParams params) {
    return executeCommand(commandObjects.jsonSetWithEscape(key, path, pojo, params));
  }

  @Override
  @Deprecated
  public String jsonSet(String key, Path path, Object pojo, JsonSetParams params) {
    return executeCommand(commandObjects.jsonSet(key, path, pojo, params));
  }

  @Override
  public String jsonMerge(String key, Path2 path, Object object) {
    return executeCommand(commandObjects.jsonMerge(key, path, object));
  }

  @Override
  @Deprecated
  public String jsonMerge(String key, Path path, Object pojo) {
    return executeCommand(commandObjects.jsonMerge(key, path, pojo));
  }

  @Override
  public Object jsonGet(String key) {
    return executeCommand(commandObjects.jsonGet(key));
  }

  @Override
  @Deprecated
  public <T> T jsonGet(String key, Class<T> clazz) {
    return executeCommand(commandObjects.jsonGet(key, clazz));
  }

  @Override
  public Object jsonGet(String key, Path2... paths) {
    return executeCommand(commandObjects.jsonGet(key, paths));
  }

  @Override
  @Deprecated
  public Object jsonGet(String key, Path... paths) {
    return executeCommand(commandObjects.jsonGet(key, paths));
  }

  @Override
  @Deprecated
  public String jsonGetAsPlainString(String key, Path path) {
    return executeCommand(commandObjects.jsonGetAsPlainString(key, path));
  }

  @Override
  @Deprecated
  public <T> T jsonGet(String key, Class<T> clazz, Path... paths) {
    return executeCommand(commandObjects.jsonGet(key, clazz, paths));
  }

  @Override
  public List<JSONArray> jsonMGet(Path2 path, String... keys) {
    return executeCommand(commandObjects.jsonMGet(path, keys));
  }

  @Override
  @Deprecated
  public <T> List<T> jsonMGet(Path path, Class<T> clazz, String... keys) {
    return executeCommand(commandObjects.jsonMGet(path, clazz, keys));
  }

  @Override
  public long jsonDel(String key) {
    return executeCommand(commandObjects.jsonDel(key));
  }

  @Override
  public long jsonDel(String key, Path2 path) {
    return executeCommand(commandObjects.jsonDel(key, path));
  }

  @Override
  @Deprecated
  public long jsonDel(String key, Path path) {
    return executeCommand(commandObjects.jsonDel(key, path));
  }

  @Override
  public long jsonClear(String key) {
    return executeCommand(commandObjects.jsonClear(key));
  }

  @Override
  public long jsonClear(String key, Path2 path) {
    return executeCommand(commandObjects.jsonClear(key, path));
  }

  @Override
  @Deprecated
  public long jsonClear(String key, Path path) {
    return executeCommand(commandObjects.jsonClear(key, path));
  }

  @Override
  public List<Boolean> jsonToggle(String key, Path2 path) {
    return executeCommand(commandObjects.jsonToggle(key, path));
  }

  @Override
  @Deprecated
  public String jsonToggle(String key, Path path) {
    return executeCommand(commandObjects.jsonToggle(key, path));
  }

  @Override
  @Deprecated
  public Class<?> jsonType(String key) {
    return executeCommand(commandObjects.jsonType(key));
  }

  @Override
  public List<Class<?>> jsonType(String key, Path2 path) {
    return executeCommand(commandObjects.jsonType(key, path));
  }

  @Override
  @Deprecated
  public Class<?> jsonType(String key, Path path) {
    return executeCommand(commandObjects.jsonType(key, path));
  }

  @Override
  @Deprecated
  public long jsonStrAppend(String key, Object string) {
    return executeCommand(commandObjects.jsonStrAppend(key, string));
  }

  @Override
  public List<Long> jsonStrAppend(String key, Path2 path, Object string) {
    return executeCommand(commandObjects.jsonStrAppend(key, path, string));
  }

  @Override
  @Deprecated
  public long jsonStrAppend(String key, Path path, Object string) {
    return executeCommand(commandObjects.jsonStrAppend(key, path, string));
  }

  @Override
  @Deprecated
  public Long jsonStrLen(String key) {
    return executeCommand(commandObjects.jsonStrLen(key));
  }

  @Override
  public List<Long> jsonStrLen(String key, Path2 path) {
    return executeCommand(commandObjects.jsonStrLen(key, path));
  }

  @Override
  @Deprecated
  public Long jsonStrLen(String key, Path path) {
    return executeCommand(commandObjects.jsonStrLen(key, path));
  }

  @Override
  public Object jsonNumIncrBy(String key, Path2 path, Number value) {
    return executeCommand(commandObjects.jsonNumIncrBy(key, path, value));
  }

  @Override
  @Deprecated
  public double jsonNumIncrBy(String key, Path path, double value) {
    return executeCommand(commandObjects.jsonNumIncrBy(key, path, value));
  }

  @Override
  public List<Number> jsonNumIncrByAsNumbers(String key, Path2 path, Number value) {
    return executeCommand(commandObjects.jsonNumIncrByAsNumbers(key, path, value));
  }

  @Override
  public List<Long> jsonArrAppend(String key, Path2 path, Object... objects) {
    return executeCommand(commandObjects.jsonArrAppend(key, path, objects));
  }

  @Override
  public List<Long> jsonArrAppendWithEscape(String key, Path2 path, Object... objects) {
    return executeCommand(commandObjects.jsonArrAppendWithEscape(key, path, objects));
  }

  @Override
  @Deprecated
  public Long jsonArrAppend(String key, Path path, Object... pojos) {
    return executeCommand(commandObjects.jsonArrAppend(key, path, pojos));
  }

  @Override
  public List<Long> jsonArrIndex(String key, Path2 path, Object scalar) {
    return executeCommand(commandObjects.jsonArrIndex(key, path, scalar));
  }

  @Override
  public List<Long> jsonArrIndexWithEscape(String key, Path2 path, Object scalar) {
    return executeCommand(commandObjects.jsonArrIndexWithEscape(key, path, scalar));
  }

  @Override
  @Deprecated
  public long jsonArrIndex(String key, Path path, Object scalar) {
    return executeCommand(commandObjects.jsonArrIndex(key, path, scalar));
  }

  @Override
  public List<Long> jsonArrInsert(String key, Path2 path, int index, Object... objects) {
    return executeCommand(commandObjects.jsonArrInsert(key, path, index, objects));
  }

  @Override
  public List<Long> jsonArrInsertWithEscape(String key, Path2 path, int index, Object... objects) {
    return executeCommand(commandObjects.jsonArrInsertWithEscape(key, path, index, objects));
  }

  @Override
  @Deprecated
  public long jsonArrInsert(String key, Path path, int index, Object... pojos) {
    return executeCommand(commandObjects.jsonArrInsert(key, path, index, pojos));
  }

  @Override
  @Deprecated
  public Object jsonArrPop(String key) {
    return executeCommand(commandObjects.jsonArrPop(key));
  }

  @Override
  @Deprecated
  public <T> T jsonArrPop(String key, Class<T> clazz) {
    return executeCommand(commandObjects.jsonArrPop(key, clazz));
  }

  @Override
  public List<Object> jsonArrPop(String key, Path2 path) {
    return executeCommand(commandObjects.jsonArrPop(key, path));
  }

  @Override
  @Deprecated
  public Object jsonArrPop(String key, Path path) {
    return executeCommand(commandObjects.jsonArrPop(key, path));
  }

  @Override
  @Deprecated
  public <T> T jsonArrPop(String key, Class<T> clazz, Path path) {
    return executeCommand(commandObjects.jsonArrPop(key, clazz, path));
  }

  @Override
  public List<Object> jsonArrPop(String key, Path2 path, int index) {
    return executeCommand(commandObjects.jsonArrPop(key, path, index));
  }

  @Override
  @Deprecated
  public Object jsonArrPop(String key, Path path, int index) {
    return executeCommand(commandObjects.jsonArrPop(key, path, index));
  }

  @Override
  @Deprecated
  public <T> T jsonArrPop(String key, Class<T> clazz, Path path, int index) {
    return executeCommand(commandObjects.jsonArrPop(key, clazz, path, index));
  }

  @Override
  public List<String> jsonArrPopRaw(String key, Path2 path, int index) {
    return executeCommand(commandObjects.jsonArrPopRaw(key, path, index));
  }

  @Override
  @Deprecated
  public Long jsonArrLen(String key) {
    return executeCommand(commandObjects.jsonArrLen(key));
  }

  @Override
  public List<Long> jsonArrLen(String key, Path2 path) {
    return executeCommand(commandObjects.jsonArrLen(key, path));
  }

  @Override
  @Deprecated
  public Long jsonArrLen(String key, Path path) {
    return executeCommand(commandObjects.jsonArrLen(key, path));
  }

  @Override
  public List<Long> jsonArrTrim(String key, Path2 path, int start, int stop) {
    return executeCommand(commandObjects.jsonArrTrim(key, path, start, stop));
  }

  @Override
  @Deprecated
  public Long jsonArrTrim(String key, Path path, int start, int stop) {
    return executeCommand(commandObjects.jsonArrTrim(key, path, start, stop));
  }

  @Override
  @Deprecated
  public Long jsonObjLen(String key) {
    return executeCommand(commandObjects.jsonObjLen(key));
  }

  @Override
  @Deprecated
  public Long jsonObjLen(String key, Path path) {
    return executeCommand(commandObjects.jsonObjLen(key, path));
  }

  @Override
  public List<Long> jsonObjLen(String key, Path2 path) {
    return executeCommand(commandObjects.jsonObjLen(key, path));
  }

  @Override
  @Deprecated
  public List<String> jsonObjKeys(String key) {
    return executeCommand(commandObjects.jsonObjKeys(key));
  }

  @Override
  @Deprecated
  public List<String> jsonObjKeys(String key, Path path) {
    return executeCommand(commandObjects.jsonObjKeys(key, path));
  }

  @Override
  public List<List<String>> jsonObjKeys(String key, Path2 path) {
    return executeCommand(commandObjects.jsonObjKeys(key, path));
  }

  @Override
  @Deprecated
  public long jsonDebugMemory(String key) {
    return executeCommand(commandObjects.jsonDebugMemory(key));
  }

  @Override
  @Deprecated
  public long jsonDebugMemory(String key, Path path) {
    return executeCommand(commandObjects.jsonDebugMemory(key, path));
  }

  @Override
  public List<Long> jsonDebugMemory(String key, Path2 path) {
    return executeCommand(commandObjects.jsonDebugMemory(key, path));
  }
  // RedisJSON commands

  // RedisTimeSeries commands
  @Override
  public String tsCreate(String key) {
    return executeCommand(commandObjects.tsCreate(key));
  }

  @Override
  public String tsCreate(String key, TSCreateParams createParams) {
    return executeCommand(commandObjects.tsCreate(key, createParams));
  }

  @Override
  public long tsDel(String key, long fromTimestamp, long toTimestamp) {
    return executeCommand(commandObjects.tsDel(key, fromTimestamp, toTimestamp));
  }

  @Override
  public String tsAlter(String key, TSAlterParams alterParams) {
    return executeCommand(commandObjects.tsAlter(key, alterParams));
  }

  @Override
  public long tsAdd(String key, double value) {
    return executeCommand(commandObjects.tsAdd(key, value));
  }

  @Override
  public long tsAdd(String key, long timestamp, double value) {
    return executeCommand(commandObjects.tsAdd(key, timestamp, value));
  }

  @Override
  public long tsAdd(String key, long timestamp, double value, TSCreateParams createParams) {
    return executeCommand(commandObjects.tsAdd(key, timestamp, value, createParams));
  }

  @Override
  public long tsAdd(String key, long timestamp, double value, TSAddParams addParams) {
    return executeCommand(commandObjects.tsAdd(key, timestamp, value, addParams));
  }

  @Override
  public List<Long> tsMAdd(Map.Entry<String, TSElement>... entries) {
    return executeCommand(commandObjects.tsMAdd(entries));
  }

  @Override
  public long tsIncrBy(String key, double value) {
    return executeCommand(commandObjects.tsIncrBy(key, value));
  }

  @Override
  public long tsIncrBy(String key, double value, long timestamp) {
    return executeCommand(commandObjects.tsIncrBy(key, value, timestamp));
  }

  @Override
  public long tsIncrBy(String key, double addend, TSIncrByParams incrByParams) {
    return executeCommand(commandObjects.tsIncrBy(key, addend, incrByParams));
  }

  @Override
  public long tsDecrBy(String key, double value) {
    return executeCommand(commandObjects.tsDecrBy(key, value));
  }

  @Override
  public long tsDecrBy(String key, double value, long timestamp) {
    return executeCommand(commandObjects.tsDecrBy(key, value, timestamp));
  }

  @Override
  public long tsDecrBy(String key, double subtrahend, TSDecrByParams decrByParams) {
    return executeCommand(commandObjects.tsDecrBy(key, subtrahend, decrByParams));
  }

  @Override
  public List<TSElement> tsRange(String key, long fromTimestamp, long toTimestamp) {
    return executeCommand(commandObjects.tsRange(key, fromTimestamp, toTimestamp));
  }

  @Override
  public List<TSElement> tsRange(String key, TSRangeParams rangeParams) {
    return executeCommand(commandObjects.tsRange(key, rangeParams));
  }

  @Override
  public List<TSElement> tsRevRange(String key, long fromTimestamp, long toTimestamp) {
    return executeCommand(commandObjects.tsRevRange(key, fromTimestamp, toTimestamp));
  }

  @Override
  public List<TSElement> tsRevRange(String key, TSRangeParams rangeParams) {
    return executeCommand(commandObjects.tsRevRange(key, rangeParams));
  }

  @Override
  public List<TSElement> tsRead(String key, long timestamp) {
    return executeCommand(commandObjects.tsRead(key, timestamp));
  }

  @Override
  public List<TSElement> tsRead(String key, TSReadParams readParams) {
    return executeCommand(commandObjects.tsRead(key, readParams));
  }

  @Override
  public List<TSElement> tsNRange(String[] keys, long fromTimestamp, long toTimestamp) {
    return executeCommand(commandObjects.tsNRange(keys, fromTimestamp, toTimestamp));
  }

  @Override
  public List<TSElement> tsNRange(String[] keys, TSNRangeParams nrangeParams) {
    return executeCommand(commandObjects.tsNRange(keys, nrangeParams));
  }

  @Override
  public List<TSElement> tsNRevRange(String[] keys, long fromTimestamp, long toTimestamp) {
    return executeCommand(commandObjects.tsNRevRange(keys, fromTimestamp, toTimestamp));
  }

  @Override
  public List<TSElement> tsNRevRange(String[] keys, TSNRangeParams nrangeParams) {
    return executeCommand(commandObjects.tsNRevRange(keys, nrangeParams));
  }

  @Override
  public Map<String, TSMRangeElements> tsMRange(long fromTimestamp, long toTimestamp, String... filters) {
    return executeCommand(commandObjects.tsMRange(fromTimestamp, toTimestamp, filters));
  }

  @Override
  public Map<String, TSMRangeElements> tsMRange(TSMRangeParams multiRangeParams) {
    return executeCommand(commandObjects.tsMRange(multiRangeParams));
  }

  @Override
  public Map<String, TSMRangeElements> tsMRevRange(long fromTimestamp, long toTimestamp, String... filters) {
    return executeCommand(commandObjects.tsMRevRange(fromTimestamp, toTimestamp, filters));
  }

  @Override
  public Map<String, TSMRangeElements> tsMRevRange(TSMRangeParams multiRangeParams) {
    return executeCommand(commandObjects.tsMRevRange(multiRangeParams));
  }

  @Override
  public TSElement tsGet(String key) {
    return executeCommand(commandObjects.tsGet(key));
  }

  @Override
  public TSElement tsGet(String key, TSGetParams getParams) {
    return executeCommand(commandObjects.tsGet(key, getParams));
  }

  @Override
  public Map<String, TSMGetElement> tsMGet(TSMGetParams multiGetParams, String... filters) {
    return executeCommand(commandObjects.tsMGet(multiGetParams, filters));
  }

  @Override
  public String tsCreateRule(String sourceKey, String destKey, AggregationType aggregationType, long timeBucket) {
    return executeCommand(commandObjects.tsCreateRule(sourceKey, destKey, aggregationType, timeBucket));
  }

  @Override
  public String tsCreateRule(String sourceKey, String destKey, AggregationType aggregationType, long bucketDuration, long alignTimestamp) {
    return executeCommand(
        commandObjects.tsCreateRule(sourceKey, destKey, aggregationType, bucketDuration, alignTimestamp));
  }

  @Override
  public String tsDeleteRule(String sourceKey, String destKey) {
    return executeCommand(commandObjects.tsDeleteRule(sourceKey, destKey));
  }

  @Override
  public List<String> tsQueryIndex(String... filters) {
    return executeCommand(commandObjects.tsQueryIndex(filters));
  }

  @Override
  public List<String> tsQueryLabels(String... filters) {
    return executeCommand(commandObjects.tsQueryLabels(filters));
  }

  @Override
  public List<String> tsQueryLabelValues(String label, String... filters) {
    return executeCommand(commandObjects.tsQueryLabelValues(label, filters));
  }

  @Override
  public TSInfo tsInfo(String key) {
    return executeCommand(commandObjects.tsInfo(key));
  }

  @Override
  public TSInfo tsInfoDebug(String key) {
    return executeCommand(commandObjects.tsInfoDebug(key));
  }
  // RedisTimeSeries commands

  // RedisBloom commands
  @Override
  public String bfReserve(String key, double errorRate, long capacity) {
    return executeCommand(commandObjects.bfReserve(key, errorRate, capacity));
  }

  @Override
  public String bfReserve(String key, double errorRate, long capacity, BFReserveParams reserveParams) {
    return executeCommand(commandObjects.bfReserve(key, errorRate, capacity, reserveParams));
  }

  @Override
  public boolean bfAdd(String key, String item) {
    return executeCommand(commandObjects.bfAdd(key, item));
  }

  @Override
  public List<Boolean> bfMAdd(String key, String... items) {
    return executeCommand(commandObjects.bfMAdd(key, items));
  }

  @Override
  public List<Boolean> bfInsert(String key, String... items) {
    return executeCommand(commandObjects.bfInsert(key, items));
  }

  @Override
  public List<Boolean> bfInsert(String key, BFInsertParams insertParams, String... items) {
    return executeCommand(commandObjects.bfInsert(key, insertParams, items));
  }

  @Override
  public boolean bfExists(String key, String item) {
    return executeCommand(commandObjects.bfExists(key, item));
  }

  @Override
  public List<Boolean> bfMExists(String key, String... items) {
    return executeCommand(commandObjects.bfMExists(key, items));
  }

  @Override
  public Map.Entry<Long, byte[]> bfScanDump(String key, long iterator) {
    return executeCommand(commandObjects.bfScanDump(key, iterator));
  }

  @Override
  public String bfLoadChunk(String key, long iterator, byte[] data) {
    return executeCommand(commandObjects.bfLoadChunk(key, iterator, data));
  }

  @Override
  public long bfCard(String key) {
    return executeCommand(commandObjects.bfCard(key));
  }

  @Override
  public Map<String, Object> bfInfo(String key) {
    return executeCommand(commandObjects.bfInfo(key));
  }

  @Override
  public String cfReserve(String key, long capacity) {
    return executeCommand(commandObjects.cfReserve(key, capacity));
  }

  @Override
  public String cfReserve(String key, long capacity, CFReserveParams reserveParams) {
    return executeCommand(commandObjects.cfReserve(key, capacity, reserveParams));
  }

  @Override
  public boolean cfAdd(String key, String item) {
    return executeCommand(commandObjects.cfAdd(key, item));
  }

  @Override
  public boolean cfAddNx(String key, String item) {
    return executeCommand(commandObjects.cfAddNx(key, item));
  }

  @Override
  public List<Boolean> cfInsert(String key, String... items) {
    return executeCommand(commandObjects.cfInsert(key, items));
  }

  @Override
  public List<Boolean> cfInsert(String key, CFInsertParams insertParams, String... items) {
    return executeCommand(commandObjects.cfInsert(key, insertParams, items));
  }

  @Override
  public List<Boolean> cfInsertNx(String key, String... items) {
    return executeCommand(commandObjects.cfInsertNx(key, items));
  }

  @Override
  public List<Boolean> cfInsertNx(String key, CFInsertParams insertParams, String... items) {
    return executeCommand(commandObjects.cfInsertNx(key, insertParams, items));
  }

  @Override
  public boolean cfExists(String key, String item) {
    return executeCommand(commandObjects.cfExists(key, item));
  }

  @Override
  public List<Boolean> cfMExists(String key, String... items) {
    return executeCommand(commandObjects.cfMExists(key, items));
  }

  @Override
  public boolean cfDel(String key, String item) {
    return executeCommand(commandObjects.cfDel(key, item));
  }

  @Override
  public long cfCount(String key, String item) {
    return executeCommand(commandObjects.cfCount(key, item));
  }

  @Override
  public Map.Entry<Long, byte[]> cfScanDump(String key, long iterator) {
    return executeCommand(commandObjects.cfScanDump(key, iterator));
  }

  @Override
  public String cfLoadChunk(String key, long iterator, byte[] data) {
    return executeCommand(commandObjects.cfLoadChunk(key, iterator, data));
  }

  @Override
  public Map<String, Object> cfInfo(String key) {
    return executeCommand(commandObjects.cfInfo(key));
  }

  @Override
  public String cmsInitByDim(String key, long width, long depth) {
    return executeCommand(commandObjects.cmsInitByDim(key, width, depth));
  }

  @Override
  public String cmsInitByDim(String key, long width, long depth, CmsCellSize cellSize) {
    return executeCommand(commandObjects.cmsInitByDim(key, width, depth, cellSize));
  }

  @Override
  public String cmsInitByProb(String key, double error, double probability) {
    return executeCommand(commandObjects.cmsInitByProb(key, error, probability));
  }

  @Override
  public String cmsInitByProb(String key, double error, double probability,
      CmsCellSize cellSize) {
    return executeCommand(commandObjects.cmsInitByProb(key, error, probability, cellSize));
  }

  @Override
  public List<Long> cmsIncrBy(String key, Map<String, Long> itemIncrements) {
    return executeCommand(commandObjects.cmsIncrBy(key, itemIncrements));
  }

  @Override
  public List<Long> cmsQuery(String key, String... items) {
    return executeCommand(commandObjects.cmsQuery(key, items));
  }

  @Override
  public String cmsMerge(String destKey, String... keys) {
    return executeCommand(commandObjects.cmsMerge(destKey, keys));
  }

  @Override
  public String cmsMerge(String destKey, Map<String, Long> keysAndWeights) {
    return executeCommand(commandObjects.cmsMerge(destKey, keysAndWeights));
  }

  @Override
  public Map<String, Object> cmsInfo(String key) {
    return executeCommand(commandObjects.cmsInfo(key));
  }

  @Override
  public String topkReserve(String key, long topk) {
    return executeCommand(commandObjects.topkReserve(key, topk));
  }

  @Override
  public String topkReserve(String key, long topk, long width, long depth, double decay) {
    return executeCommand(commandObjects.topkReserve(key, topk, width, depth, decay));
  }

  @Override
  public List<String> topkAdd(String key, String... items) {
    return executeCommand(commandObjects.topkAdd(key, items));
  }

  @Override
  public List<String> topkIncrBy(String key, Map<String, Long> itemIncrements) {
    return executeCommand(commandObjects.topkIncrBy(key, itemIncrements));
  }

  @Override
  public List<Boolean> topkQuery(String key, String... items) {
    return executeCommand(commandObjects.topkQuery(key, items));
  }

  @Override
  public List<String> topkList(String key) {
    return executeCommand(commandObjects.topkList(key));
  }

  @Override
  public Map<String, Long> topkListWithCount(String key) {
    return executeCommand(commandObjects.topkListWithCount(key));
  }

  @Override
  public Map<String, Object> topkInfo(String key) {
    return executeCommand(commandObjects.topkInfo(key));
  }

  @Override
  public String tdigestCreate(String key) {
    return executeCommand(commandObjects.tdigestCreate(key));
  }

  @Override
  public String tdigestCreate(String key, int compression) {
    return executeCommand(commandObjects.tdigestCreate(key, compression));
  }

  @Override
  public String tdigestReset(String key) {
    return executeCommand(commandObjects.tdigestReset(key));
  }

  @Override
  public String tdigestMerge(String destinationKey, String... sourceKeys) {
    return executeCommand(commandObjects.tdigestMerge(destinationKey, sourceKeys));
  }

  @Override
  public String tdigestMerge(TDigestMergeParams mergeParams, String destinationKey, String... sourceKeys) {
    return executeCommand(commandObjects.tdigestMerge(mergeParams, destinationKey, sourceKeys));
  }

  @Override
  public Map<String, Object> tdigestInfo(String key) {
    return executeCommand(commandObjects.tdigestInfo(key));
  }

  @Override
  public String tdigestAdd(String key, double... values) {
    return executeCommand(commandObjects.tdigestAdd(key, values));
  }

  @Override
  public List<Double> tdigestCDF(String key, double... values) {
    return executeCommand(commandObjects.tdigestCDF(key, values));
  }

  @Override
  public List<Double> tdigestQuantile(String key, double... quantiles) {
    return executeCommand(commandObjects.tdigestQuantile(key, quantiles));
  }

  @Override
  public double tdigestMin(String key) {
    return executeCommand(commandObjects.tdigestMin(key));
  }

  @Override
  public double tdigestMax(String key) {
    return executeCommand(commandObjects.tdigestMax(key));
  }

  @Override
  public double tdigestTrimmedMean(String key, double lowCutQuantile, double highCutQuantile) {
    return executeCommand(commandObjects.tdigestTrimmedMean(key, lowCutQuantile, highCutQuantile));
  }

  @Override
  public List<Long> tdigestRank(String key, double... values) {
    return executeCommand(commandObjects.tdigestRank(key, values));
  }

  @Override
  public List<Long> tdigestRevRank(String key, double... values) {
    return executeCommand(commandObjects.tdigestRevRank(key, values));
  }

  @Override
  public List<Double> tdigestByRank(String key, long... ranks) {
    return executeCommand(commandObjects.tdigestByRank(key, ranks));
  }

  @Override
  public List<Double> tdigestByRevRank(String key, long... ranks) {
    return executeCommand(commandObjects.tdigestByRevRank(key, ranks));
  }
  // RedisBloom commands

  /**
   * @return pipeline object
   */
  public AbstractPipeline pipelined() {
    if (provider == null) {
      throw new IllegalStateException("It is not allowed to create Pipeline from this " + getClass());
    } else if (provider instanceof MultiDbConnectionProvider) {
      return new MultiDbPipeline((MultiDbConnectionProvider) provider, commandObjects);
    } else {
      return new Pipeline(provider.getConnection(), !(provider instanceof ManagedConnectionProvider),
          commandObjects);
    }
  }

  /**
   * @return transaction object
   */
  public AbstractTransaction multi() {
    return transaction(true);
  }

  /**
   * @param doMulti {@code false} should be set to enable manual WATCH, UNWATCH and MULTI
   * @return transaction object
   */
  public AbstractTransaction transaction(boolean doMulti) {
    if (provider == null) {
      throw new IllegalStateException("It is not allowed to create Transaction from this " + getClass());
    } else if (provider instanceof MultiDbConnectionProvider) {
      return new MultiDbTransaction((MultiDbConnectionProvider) provider, doMulti, commandObjects);
    } else {
      return new Transaction(provider.getConnection(), doMulti,
          !(provider instanceof ManagedConnectionProvider), commandObjects);
    }
  }

  /**
   * @deprecated Deprecated in Jedis 7.4.0.
   * Use {@link #executeCommand(CommandArguments)} with a {@link CommandArguments} object directly.
   * <pre>{@code
   * jedis.executeCommand(new CommandArguments(PING));
   * }</pre>
   */
  @Deprecated
  public Object sendCommand(ProtocolCommand cmd) {
    return executeCommand(commandObjects.commandArguments(cmd));
  }

  /**
   * @deprecated Deprecated in Jedis 7.4.0.
   * Use {@link #executeCommand(CommandArguments)} with a {@link CommandArguments} object directly.
   * <pre>{@code
   * jedis.executeCommand(new CommandArguments(GET).key("mykey".getBytes()));
   * }</pre>
   */
  @Deprecated
  public Object sendCommand(ProtocolCommand cmd, byte[]... args) {
    return executeCommand(commandObjects.commandArguments(cmd).addObjects((Object[]) args));
  }

  /**
   * @deprecated Deprecated in Jedis 7.4.0.
   * Use {@link #executeCommand(CommandArguments)} with a {@link CommandArguments} object directly.
   * <pre>{@code
   * jedis.executeCommand(new CommandArguments(BLPOP).key("mykey".getBytes()).add("0".getBytes()).blocking());
   * }</pre>
   */
  @Deprecated
  public Object sendBlockingCommand(ProtocolCommand cmd, byte[]... args) {
    return executeCommand(commandObjects.commandArguments(cmd).addObjects((Object[]) args).blocking());
  }

  /**
   * @deprecated Deprecated in Jedis 7.4.0.
   * Use {@link #executeCommand(CommandArguments)} with a {@link CommandArguments} object directly.
   * <pre>{@code
   * jedis.executeCommand(new CommandArguments(SET).key("x").add("1"));
   * }</pre>
   */
  @Deprecated
  public Object sendCommand(ProtocolCommand cmd, String... args) {
    return executeCommand(commandObjects.commandArguments(cmd).addObjects((Object[]) args));
  }

  /**
   * @deprecated Deprecated in Jedis 7.4.0.
   * Use {@link #executeCommand(CommandArguments)} with a {@link CommandArguments} object directly.
   * <pre>{@code
   * jedis.executeCommand(new CommandArguments(BLPOP).key("mykey").add("0").blocking());
   * }</pre>
   */
  @Deprecated
  public Object sendBlockingCommand(ProtocolCommand cmd, String... args) {
    return executeCommand(commandObjects.commandArguments(cmd).addObjects((Object[]) args).blocking());
  }

  /**
   * @deprecated Deprecated in Jedis 7.4.0.
   * Use {@link #executeCommand(CommandArguments)} with a {@link CommandArguments} object directly.
   * <pre>{@code
   * jedis.executeCommand(new CommandArguments(GET).key("mykey".getBytes()).processKey(sampleKey));
   * }</pre>
   */
  @Deprecated
  public Object sendCommand(byte[] sampleKey, ProtocolCommand cmd, byte[]... args) {
    return executeCommand(commandObjects.commandArguments(cmd).addObjects((Object[]) args).addHashSlotKey(sampleKey));
  }

  /**
   * @deprecated Deprecated in Jedis 7.4.0.
   * Use {@link #executeCommand(CommandArguments)} with a {@link CommandArguments} object directly.
   * <pre>{@code
   * jedis.executeCommand(new CommandArguments(BLPOP).key("mykey".getBytes()).add("0".getBytes()).blocking().processKey(sampleKey));
   * }</pre>
   */
  @Deprecated
  public Object sendBlockingCommand(byte[] sampleKey, ProtocolCommand cmd, byte[]... args) {
    return executeCommand(
        commandObjects.commandArguments(cmd).addObjects((Object[]) args).blocking().addHashSlotKey(sampleKey));
  }

  /**
   * @deprecated Deprecated in Jedis 7.4.0.
   * Use {@link #executeCommand(CommandArguments)} with a {@link CommandArguments} object directly.
   * <pre>{@code
   * jedis.executeCommand(new CommandArguments(GET).key("mykey").processKey(sampleKey));
   * }</pre>
   */
  @Deprecated
  public Object sendCommand(String sampleKey, ProtocolCommand cmd, String... args) {
    return executeCommand(commandObjects.commandArguments(cmd).addObjects((Object[]) args).addHashSlotKey(sampleKey));
  }

  /**
   * @deprecated Deprecated in Jedis 7.4.0.
   * Use {@link #executeCommand(CommandArguments)} with a {@link CommandArguments} object directly.
   * <pre>{@code
   * jedis.executeCommand(new CommandArguments(BLPOP).key("mykey").add("0").blocking().processKey(sampleKey));
   * }</pre>
   */
  @Deprecated
  public Object sendBlockingCommand(String sampleKey, ProtocolCommand cmd, String... args) {
    return executeCommand(
        commandObjects.commandArguments(cmd).addObjects((Object[]) args).blocking().addHashSlotKey(sampleKey));
  }

  public Object executeCommand(CommandArguments args) {
    return executeCommand(new CommandObject<>(args, BuilderFactory.RAW_OBJECT));
  }

  @Experimental
  public void setKeyArgumentPreProcessor(CommandKeyArgumentPreProcessor keyPreProcessor) {
    this.commandObjects.setKeyArgumentPreProcessor(keyPreProcessor);
  }

  public void setJsonObjectMapper(JsonObjectMapper jsonObjectMapper) {
    this.commandObjects.setJsonObjectMapper(jsonObjectMapper);
  }

  public void setDefaultSearchDialect(int dialect) {
    this.commandObjects.setDefaultSearchDialect(dialect);
  }

  // Vector Set commands
  @Override
  public boolean vadd(String key, float[] vector, String element) {
    return executeCommand(commandObjects.vadd(key, vector, element));
  }

  @Override
  public boolean vadd(String key, float[] vector, String element, VAddParams params) {
    return executeCommand(commandObjects.vadd(key, vector, element, params));
  }

  @Override
  public boolean vaddFP32(String key, byte[] vectorBlob, String element) {
    return executeCommand(commandObjects.vaddFP32(key, vectorBlob, element));
  }

  @Override
  public boolean vaddFP32(String key, byte[] vectorBlob, String element, VAddParams params) {
    return executeCommand(commandObjects.vaddFP32(key, vectorBlob, element, params));
  }

  @Override
  public boolean vadd(String key, float[] vector, String element, int reduceDim) {
    return executeCommand(commandObjects.vadd(key, vector, element, reduceDim));
  }

  @Override
  public boolean vadd(String key, float[] vector, String element, int reduceDim, VAddParams params) {
    return executeCommand(commandObjects.vadd(key, vector, element, reduceDim, params));
  }

  @Override
  public boolean vaddFP32(String key, byte[] vectorBlob, String element, int reduceDim) {
    return executeCommand(commandObjects.vaddFP32(key, vectorBlob, element, reduceDim));
  }

  @Override
  public boolean vaddFP32(String key, byte[] vectorBlob, String element, int reduceDim, VAddParams params) {
    return executeCommand(commandObjects.vaddFP32(key, vectorBlob, element, reduceDim, params));
  }

  @Override
  public List<String> vsim(String key, float[] vector) {
    return executeCommand(commandObjects.vsim(key, vector));
  }

  @Override
  public List<String> vsim(String key, float[] vector, VSimParams params) {
    return executeCommand(commandObjects.vsim(key, vector, params));
  }

  @Override
  public Map<String, Double> vsimWithScores(String key, float[] vector) {
    return executeCommand(commandObjects.vsimWithScores(key, vector));
  }

  @Override
  public Map<String, Double> vsimWithScores(String key, float[] vector, VSimParams params) {
    return executeCommand(commandObjects.vsimWithScores(key, vector, params));
  }

  @Override
  public Map<String, VSimScoreAttribs> vsimWithScoresAndAttribs(String key, float[] vector) {
    return executeCommand(commandObjects.vsimWithScoresAndAttribs(key, vector));
  }

  @Override
  public Map<String, VSimScoreAttribs> vsimWithScoresAndAttribs(String key, float[] vector, VSimParams params) {
    return executeCommand(commandObjects.vsimWithScoresAndAttribs(key, vector, params));
  }

  @Override
  public List<String> vsimByElement(String key, String element) {
    return executeCommand(commandObjects.vsimByElement(key, element));
  }

  @Override
  public List<String> vsimByElement(String key, String element, VSimParams params) {
    return executeCommand(commandObjects.vsimByElement(key, element, params));
  }

  @Override
  public Map<String, Double> vsimByElementWithScores(String key, String element) {
    return executeCommand(commandObjects.vsimByElementWithScores(key, element));
  }

  @Override
  public Map<String, Double> vsimByElementWithScores(String key, String element, VSimParams params) {
    return executeCommand(commandObjects.vsimByElementWithScores(key, element, params));
  }

  @Override
  public Map<String, VSimScoreAttribs> vsimByElementWithScoresAndAttribs(String key, String element) {
    return executeCommand(commandObjects.vsimByElementWithScoresAndAttribs(key, element));
  }

  @Override
  public Map<String, VSimScoreAttribs> vsimByElementWithScoresAndAttribs(String key, String element, VSimParams params) {
    return executeCommand(commandObjects.vsimByElementWithScoresAndAttribs(key, element, params));
  }

  @Override
  public long vdim(String key) {
    return executeCommand(commandObjects.vdim(key));
  }

  @Override
  public long vcard(String key) {
    return executeCommand(commandObjects.vcard(key));
  }

  @Override
  public boolean vismember(String key, String element) {
    return executeCommand(commandObjects.vismember(key, element));
  }

  @Override
  public List<Double> vemb(String key, String element) {
    return executeCommand(commandObjects.vemb(key, element));
  }

  @Override
  public RawVector vembRaw(String key, String element) {
    return executeCommand(commandObjects.vembRaw(key, element));
  }

  @Override
  public boolean vrem(String key, String element) {
    return executeCommand(commandObjects.vrem(key, element));
  }

  @Override
  public List<List<String>> vlinks(String key, String element) {
    return executeCommand(commandObjects.vlinks(key, element));
  }

  @Override
  public List<Map<String, Double>> vlinksWithScores(String key, String element) {
    return executeCommand(commandObjects.vlinksWithScores(key, element));
  }

  @Override
  public String vrandmember(String key) {
    return executeCommand(commandObjects.vrandmember(key));
  }

  @Override
  public List<String> vrandmember(String key, int count) {
    return executeCommand(commandObjects.vrandmember(key, count));
  }

  @Override
  public String vgetattr(String key, String element) {
    return executeCommand(commandObjects.vgetattr(key, element));
  }

  @Override
  public boolean vsetattr(String key, String element, String attributes) {
    return executeCommand(commandObjects.vsetattr(key, element, attributes));
  }

  @Override
  public VectorInfo vinfo(String key) {
    return executeCommand(commandObjects.vinfo(key));
  }

  // Binary vector set commands
  @Override
  public boolean vadd(byte[] key, float[] vector, byte[] element) {
    return executeCommand(commandObjects.vadd(key, vector, element));
  }

  @Override
  public boolean vadd(byte[] key, float[] vector, byte[] element, VAddParams params) {
    return executeCommand(commandObjects.vadd(key, vector, element, params));
  }

  @Override
  public boolean vaddFP32(byte[] key, byte[] vectorBlob, byte[] element) {
    return executeCommand(commandObjects.vaddFP32(key, vectorBlob, element));
  }

  @Override
  public boolean vaddFP32(byte[] key, byte[] vectorBlob, byte[] element, VAddParams params) {
    return executeCommand(commandObjects.vaddFP32(key, vectorBlob, element, params));
  }

  @Override
  public boolean vadd(byte[] key, float[] vector, byte[] element, int reduceDim) {
    return executeCommand(commandObjects.vadd(key, vector, element, reduceDim));
  }

  @Override
  public boolean vadd(byte[] key, float[] vector, byte[] element, int reduceDim, VAddParams params) {
    return executeCommand(commandObjects.vadd(key, vector, element, reduceDim, params));
  }

  @Override
  public boolean vaddFP32(byte[] key, byte[] vectorBlob, byte[] element, int reduceDim) {
    return executeCommand(commandObjects.vaddFP32(key, vectorBlob, element, reduceDim));
  }

  @Override
  public boolean vaddFP32(byte[] key, byte[] vectorBlob, byte[] element, int reduceDim, VAddParams params) {
    return executeCommand(commandObjects.vaddFP32(key, vectorBlob, element, reduceDim, params));
  }

  @Override
  public List<byte[]> vsim(byte[] key, float[] vector) {
    return executeCommand(commandObjects.vsim(key, vector));
  }

  @Override
  public List<byte[]> vsim(byte[] key, float[] vector, VSimParams params) {
    return executeCommand(commandObjects.vsim(key, vector, params));
  }

  @Override
  public Map<byte[], Double> vsimWithScores(byte[] key, float[] vector) {
    return executeCommand(commandObjects.vsimWithScores(key, vector));
  }

  @Override
  public Map<byte[], Double> vsimWithScores(byte[] key, float[] vector, VSimParams params) {
    return executeCommand(commandObjects.vsimWithScores(key, vector, params));
  }

  @Override
  public Map<byte[], VSimScoreAttribs> vsimWithScoresAndAttribs(byte[] key, float[] vector) {
    return executeCommand(commandObjects.vsimWithScoresAndAttribs(key, vector));
  }

  @Override
  public Map<byte[], VSimScoreAttribs> vsimWithScoresAndAttribs(byte[] key, float[] vector, VSimParams params) {
    return executeCommand(commandObjects.vsimWithScoresAndAttribs(key, vector, params));
  }

  @Override
  public List<byte[]> vsimByElement(byte[] key, byte[] element) {
    return executeCommand(commandObjects.vsimByElement(key, element));
  }

  @Override
  public List<byte[]> vsimByElement(byte[] key, byte[] element, VSimParams params) {
    return executeCommand(commandObjects.vsimByElement(key, element, params));
  }

  @Override
  public Map<byte[], Double> vsimByElementWithScores(byte[] key, byte[] element) {
    return executeCommand(commandObjects.vsimByElementWithScores(key, element));
  }

  @Override
  public Map<byte[], Double> vsimByElementWithScores(byte[] key, byte[] element, VSimParams params) {
    return executeCommand(commandObjects.vsimByElementWithScores(key, element, params));
  }

  @Override
  public Map<byte[], VSimScoreAttribs> vsimByElementWithScoresAndAttribs(byte[] key, byte[] element) {
    return executeCommand(commandObjects.vsimByElementWithScoresAndAttribs(key, element));
  }

  @Override
  public Map<byte[], VSimScoreAttribs> vsimByElementWithScoresAndAttribs(byte[] key, byte[] element, VSimParams params) {
    return executeCommand(commandObjects.vsimByElementWithScoresAndAttribs(key, element, params));
  }

  @Override
  public long vdim(byte[] key) {
    return executeCommand(commandObjects.vdim(key));
  }

  @Override
  public long vcard(byte[] key) {
    return executeCommand(commandObjects.vcard(key));
  }

  @Override
  public boolean vismember(byte[] key, byte[] element) {
    return executeCommand(commandObjects.vismember(key, element));
  }

  @Override
  public List<Double> vemb(byte[] key, byte[] element) {
    return executeCommand(commandObjects.vemb(key, element));
  }

  @Override
  public RawVector vembRaw(byte[] key, byte[] element) {
    return executeCommand(commandObjects.vembRaw(key, element));
  }

  @Override
  public boolean vrem(byte[] key, byte[] element) {
    return executeCommand(commandObjects.vrem(key, element));
  }

  @Override
  public List<List<byte[]>> vlinks(byte[] key, byte[] element) {
    return executeCommand(commandObjects.vlinks(key, element));
  }

  @Override
  public List<Map<byte[], Double>> vlinksWithScores(byte[] key, byte[] element) {
    return executeCommand(commandObjects.vlinksWithScores(key, element));
  }

  @Override
  public byte[] vrandmember(byte[] key) {
    return executeCommand(commandObjects.vrandmember(key));
  }

  @Override
  public List<byte[]> vrandmember(byte[] key, int count) {
    return executeCommand(commandObjects.vrandmember(key, count));
  }

  @Override
  public byte[] vgetattr(byte[] key, byte[] element) {
    return executeCommand(commandObjects.vgetattr(key, element));
  }

  @Override
  public boolean vsetattr(byte[] key, byte[] element, byte[] attributes) {
    return executeCommand(commandObjects.vsetattr(key, element, attributes));
  }
}
