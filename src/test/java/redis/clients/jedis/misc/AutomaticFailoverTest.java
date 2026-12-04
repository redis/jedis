package redis.clients.jedis.misc;

import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import io.redis.test.annotations.ConditionalOnEnv;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import redis.clients.jedis.*;
import redis.clients.jedis.MultiDbConfig.DatabaseConfig;
import redis.clients.jedis.exceptions.JedisAccessControlException;
import redis.clients.jedis.exceptions.JedisConnectionException;
import redis.clients.jedis.mcf.DatabaseSwitchEvent;
import redis.clients.jedis.mcf.MultiDbConnectionProvider;
import redis.clients.jedis.util.EnvCondition;
import redis.clients.jedis.util.IOUtils;
import redis.clients.jedis.util.TestEnvUtil;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.instanceOf;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("failover")
@Tag("integration")
@ConditionalOnEnv(value = TestEnvUtil.ENV_REDIS_ENTERPRISE, enabled = false)
public class AutomaticFailoverTest {

  @RegisterExtension
  public static EnvCondition envCondition = new EnvCondition();

  private static final Logger log = LoggerFactory.getLogger(AutomaticFailoverTest.class);

  private static HostAndPort hostPortWithFailure;
  private static EndpointConfig endpointForAuthFailure;
  private static EndpointConfig workingEndpoint;

  private final JedisClientConfig clientConfig = DefaultJedisClientConfig.builder().build();

  private Jedis jedis2;

  @BeforeAll
  public static void prepareEndpoints() {
    endpointForAuthFailure = Endpoints.getRedisEndpoint("standalone0");
    workingEndpoint = Endpoints.getRedisEndpoint("standalone7-with-lfu-policy");
    hostPortWithFailure = new HostAndPort(endpointForAuthFailure.getHost(), 6378);
  }

  private List<MultiDbConfig.DatabaseConfig> getDatabaseConfigs(
      JedisClientConfig clientConfig, HostAndPort... hostPorts) {
    return Arrays.stream(hostPorts)
        .map(hp -> DatabaseConfig.builder(hp, clientConfig).healthCheckEnabled(false).build())
        .collect(Collectors.toList());
  }

  @BeforeEach
  public void setUp() {
    jedis2 = new Jedis(workingEndpoint.getHostAndPort(),
        workingEndpoint.getClientConfigBuilder().serverDefaultProtocol().build());
    jedis2.flushAll();
  }

  @AfterEach
  public void cleanUp() {
    IOUtils.closeQuietly(jedis2);
  }

  @Test
  public void pipelineWithSwitch() {
    MultiDbConnectionProvider provider = new MultiDbConnectionProvider(
        new MultiDbConfig.Builder(
            getDatabaseConfigs(clientConfig, hostPortWithFailure, workingEndpoint.getHostAndPort()))
                .build());

    try (MultiDbClient client = MultiDbClient.builder().connectionProvider(provider).build()) {
      AbstractPipeline pipe = client.pipelined();
      pipe.set("pstr", "foobar");
      pipe.hset("phash", "foo", "bar");
      assertEquals(hostPortWithFailure, client.getActiveDatabaseEndpoint());
      provider.setActiveDatabase(workingEndpoint.getHostAndPort());
      assertEquals(workingEndpoint.getHostAndPort(), client.getActiveDatabaseEndpoint());
      pipe.sync();
    }

    assertEquals("foobar", jedis2.get("pstr"));
    assertEquals("bar", jedis2.hget("phash", "foo"));
  }

  @Test
  public void transactionWithSwitch() {
    MultiDbConnectionProvider provider = new MultiDbConnectionProvider(
        new MultiDbConfig.Builder(
            getDatabaseConfigs(clientConfig, hostPortWithFailure, workingEndpoint.getHostAndPort()))
                .build());

    try (MultiDbClient client = MultiDbClient.builder().connectionProvider(provider).build()) {
      AbstractTransaction tx = client.multi();
      tx.set("tstr", "foobar");
      tx.hset("thash", "foo", "bar");
      assertEquals(hostPortWithFailure, client.getActiveDatabaseEndpoint());
      provider.setActiveDatabase(workingEndpoint.getHostAndPort());
      assertEquals(workingEndpoint.getHostAndPort(), client.getActiveDatabaseEndpoint());
      assertEquals(Arrays.asList("OK", 1L), tx.exec());
    }

    assertEquals("foobar", jedis2.get("tstr"));
    assertEquals("bar", jedis2.hget("thash", "foo"));
  }

  @Test
  public void commandFailoverUnresolvableHost() {
    int slidingWindowMinFails = 2;
    int slidingWindowSize = 2;

    HostAndPort unresolvableHostAndPort = new HostAndPort("unresolvable", 6379);
    MultiDbConfig.Builder builder = new MultiDbConfig.Builder(
        getDatabaseConfigs(clientConfig, unresolvableHostAndPort, workingEndpoint.getHostAndPort()))
            .commandRetry(MultiDbConfig.RetryConfig.builder().waitDuration(1).maxAttempts(1).build())
            .failureDetector(MultiDbConfig.CircuitBreakerConfig.builder()
                .slidingWindowSize(slidingWindowSize)
                .minNumOfFailures(slidingWindowMinFails)
                .build());

    RedisFailoverReporter failoverReporter = new RedisFailoverReporter();
    MultiDbConnectionProvider connectionProvider = new MultiDbConnectionProvider(
        builder.build());
    connectionProvider.setDatabaseSwitchListener(failoverReporter);

    MultiDbClient jedis = MultiDbClient.builder().connectionProvider(connectionProvider).build();

    String key = "hash-" + System.nanoTime();
    log.info("Starting calls to Redis");
    assertFalse(failoverReporter.failedOver);

    for (int attempt = 0; attempt < slidingWindowMinFails; attempt++) {
      assertFalse(failoverReporter.failedOver);
      Throwable thrown = assertThrows(JedisConnectionException.class,
        () -> jedis.hset(key, "f1", "v1"));
      assertThat(thrown.getCause(), instanceOf(UnknownHostException.class));
    }

    // already failed over now
    assertTrue(failoverReporter.failedOver);
    jedis.hset(key, "f1", "v1");

    assertEquals(Collections.singletonMap("f1", "v1"), jedis.hgetAll(key));
    jedis.flushAll();

    jedis.close();
  }

  @Test
  public void commandFailover() {
    int slidingWindowMinFails = 6;
    int slidingWindowSize = 6;
    int retryMaxAttempts = 3;

    MultiDbConfig.Builder builder = new MultiDbConfig.Builder(
        getDatabaseConfigs(clientConfig, hostPortWithFailure, workingEndpoint.getHostAndPort()))
            .commandRetry(MultiDbConfig.RetryConfig.builder().maxAttempts(retryMaxAttempts).build())
            .failureDetector(MultiDbConfig.CircuitBreakerConfig.builder()
                .failureRateThreshold(50)
                .minNumOfFailures(slidingWindowMinFails)
                .slidingWindowSize(slidingWindowSize)
                .build());

    RedisFailoverReporter failoverReporter = new RedisFailoverReporter();
    MultiDbConnectionProvider connectionProvider = new MultiDbConnectionProvider(
        builder.build());
    connectionProvider.setDatabaseSwitchListener(failoverReporter);

    MultiDbClient jedis = MultiDbClient.builder().connectionProvider(connectionProvider).build();

    String key = "hash-" + System.nanoTime();
    log.info("Starting calls to Redis");
    assertFalse(failoverReporter.failedOver);
    // First call fails - will be retried 3 times
    // this will increase the CircuitBreaker failure count to 3
    assertThrows(JedisConnectionException.class, () -> jedis.hset(key, "c1", "v1"));

    // Second call fails - will be retried 3 times
    // this will increase the CircuitBreaker failure count to 6
    // should failover now
    assertThrows(JedisConnectionException.class, () -> jedis.hset(key, "c2", "v1"));

    // CB is in OPEN state now, next call should cause failover
    assertEquals(1L, jedis.hset(key, "c3", "v1"));
    assertTrue(failoverReporter.failedOver);

    assertEquals(Collections.singletonMap("c3", "v1"), jedis.hgetAll(key));
    jedis.flushAll();

    jedis.close();
  }

  @Test
  public void pipelineFailover() {
    int slidingWindowSize = 10;

    MultiDbConfig.Builder builder = new MultiDbConfig.Builder(
        getDatabaseConfigs(clientConfig, hostPortWithFailure, workingEndpoint.getHostAndPort()))
            .failureDetector(MultiDbConfig.CircuitBreakerConfig.builder()
                .slidingWindowSize(slidingWindowSize)
                .build())
            .fallbackExceptionList(Collections.singletonList(JedisConnectionException.class));

    RedisFailoverReporter failoverReporter = new RedisFailoverReporter();
    MultiDbConnectionProvider cacheProvider = new MultiDbConnectionProvider(
        builder.build());
    cacheProvider.setDatabaseSwitchListener(failoverReporter);

    MultiDbClient jedis = MultiDbClient.builder().connectionProvider(cacheProvider).build();

    String key = "hash-" + System.nanoTime();
    log.info("Starting calls to Redis");
    assertFalse(failoverReporter.failedOver);
    AbstractPipeline pipe = jedis.pipelined();
    assertFalse(failoverReporter.failedOver);
    pipe.hset(key, "f1", "v1");
    assertFalse(failoverReporter.failedOver);
    pipe.sync();
    assertTrue(failoverReporter.failedOver);

    assertEquals(Collections.singletonMap("f1", "v1"), jedis.hgetAll(key));
    jedis.flushAll();

    jedis.close();
  }

  @Test
  public void failoverFromAuthError() {
    int slidingWindowSize = 10;

    // Use deliberately wrong credentials for the first database so that
    // authentication fails with JedisAccessControlException at connection
    // time, while the second database uses correct credentials and works.
    // The auth error is wrapped in JedisConnectionException by the connection
    // pool, so the fallback list must include both exception types.
    JedisClientConfig wrongAuthConfig = DefaultJedisClientConfig.builder().build();
    JedisClientConfig correctAuthConfig = workingEndpoint.getClientConfigBuilder().build();

    DatabaseConfig failingDb = DatabaseConfig.builder(
        endpointForAuthFailure.getHostAndPort(), wrongAuthConfig)
        .healthCheckEnabled(false).build();
    DatabaseConfig workingDb = DatabaseConfig.builder(
        workingEndpoint.getHostAndPort(), correctAuthConfig)
        .healthCheckEnabled(false).build();

    MultiDbConfig.Builder builder = new MultiDbConfig.Builder(
        new DatabaseConfig[]{ failingDb, workingDb })
            .failureDetector(MultiDbConfig.CircuitBreakerConfig.builder()
                .slidingWindowSize(slidingWindowSize)
                .build())
            .fallbackExceptionList(Arrays.asList(
                JedisAccessControlException.class, JedisConnectionException.class));

    RedisFailoverReporter failoverReporter = new RedisFailoverReporter();
    MultiDbConnectionProvider cacheProvider = new MultiDbConnectionProvider(
        builder.build());
    cacheProvider.setDatabaseSwitchListener(failoverReporter);

    MultiDbClient jedis = MultiDbClient.builder().connectionProvider(cacheProvider).build();

    String key = "hash-" + System.nanoTime();
    log.info("Starting calls to Redis");
    assertFalse(failoverReporter.failedOver);
    jedis.hset(key, "f1", "v1");
    assertTrue(failoverReporter.failedOver);

    assertEquals(Collections.singletonMap("f1", "v1"), jedis.hgetAll(key));
    jedis.flushAll();

    jedis.close();
  }

  static class RedisFailoverReporter implements Consumer<DatabaseSwitchEvent> {

    boolean failedOver = false;

    @Override
    public void accept(DatabaseSwitchEvent e) {
      log.info("Jedis fail over to cluster: " + e.getDatabaseName());
      failedOver = true;
    }
  }
}
