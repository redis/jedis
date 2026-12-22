package redis.clients.jedis.mcf;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import org.awaitility.Awaitility;
import org.awaitility.Durations;
import org.junit.jupiter.api.*;
import redis.clients.jedis.*;
import redis.clients.jedis.MultiDbConfig.DatabaseConfig;
import redis.clients.jedis.exceptions.JedisConnectionException;
import redis.clients.jedis.exceptions.JedisValidationException;
import redis.clients.jedis.mcf.MultiDbConnectionProvider.Database;
import redis.clients.jedis.mcf.ProbingPolicy.BuiltIn;
import redis.clients.jedis.mcf.JedisFailoverException.JedisPermanentlyNotAvailableException;
import redis.clients.jedis.mcf.JedisFailoverException.JedisTemporarilyNotAvailableException;

import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import redis.clients.jedis.util.TestKeyRegistry;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

/**
 * @see MultiDbConnectionProvider
 */
@Tag("integration")
public class MultiDbConnectionProviderTest {

  private static EndpointConfig endpointStandalone0;
  private static EndpointConfig endpointStandalone1;

  private static Jedis controlJedis0;
  private static Jedis controlJedis1;

  private MultiDbConnectionProvider provider;
  private TestKeyRegistry keys;

  @BeforeAll
  public static void prepareEndpoints() {
    endpointStandalone0 = Endpoints.getRedisEndpoint("standalone0");
    endpointStandalone1 = Endpoints.getRedisEndpoint("standalone1");

    controlJedis0 = new Jedis(endpointStandalone0.getHostAndPort(),
        endpointStandalone0.getClientConfigBuilder().serverDefaultProtocol().build());
    controlJedis1 = new Jedis(endpointStandalone1.getHostAndPort(),
        endpointStandalone1.getClientConfigBuilder().serverDefaultProtocol().build());
  }

  @AfterAll
  public static void releaseControlClients() {
    // @BeforeAll may fail before the clients are created (e.g. endpoints unavailable)
    if (controlJedis0 != null) {
      controlJedis0.close();
    }
    if (controlJedis1 != null) {
      controlJedis1.close();
    }
  }

  @BeforeEach
  public void setUp(TestInfo testInfo) {
    keys = TestKeyRegistry.create(testInfo);

    DatabaseConfig[] databaseConfigs = new DatabaseConfig[2];
    databaseConfigs[0] = DatabaseConfig.builder(endpointStandalone0.getHostAndPort(),
      endpointStandalone0.getClientConfigBuilder().build()).weight(0.5f).build();
    databaseConfigs[1] = DatabaseConfig.builder(endpointStandalone1.getHostAndPort(),
      endpointStandalone1.getClientConfigBuilder().build()).weight(0.3f).build();

    provider = new MultiDbConnectionProvider(new MultiDbConfig.Builder(databaseConfigs).build());
  }

  @AfterEach
  public void destroy() {
    provider.close();
    provider = null;

    keys.cleanup(controlJedis0, controlJedis1);
  }

  @Test
  public void testCircuitBreakerForcedTransitions() {

    CircuitBreaker circuitBreaker = provider.getDatabaseCircuitBreaker();
    circuitBreaker.getState();

    if (CircuitBreaker.State.FORCED_OPEN.equals(circuitBreaker.getState()))
      circuitBreaker.transitionToClosedState();

    circuitBreaker.transitionToForcedOpenState();
    assertEquals(CircuitBreaker.State.FORCED_OPEN, circuitBreaker.getState());

    circuitBreaker.transitionToClosedState();
    assertEquals(CircuitBreaker.State.CLOSED, circuitBreaker.getState());
  }

  @Test
  public void testSwitchToHealthyDatabase() throws InterruptedException {
    waitForDatabaseToGetHealthy(provider.getDatabase(endpointStandalone0.getHostAndPort()),
      provider.getDatabase(endpointStandalone1.getHostAndPort()));

    Endpoint e2 = provider.switchToHealthyDatabase(SwitchReason.HEALTH_CHECK,
      provider.getDatabase()).newEndpoint;
    assertEquals(endpointStandalone1.getHostAndPort(), e2);
  }

  @Test
  public void switchListenerRunsBeforeFastFailoverDrain() {
    DatabaseConfig[] databaseConfigs = new DatabaseConfig[2];
    databaseConfigs[0] = DatabaseConfig.builder(endpointStandalone0.getHostAndPort(),
      endpointStandalone0.getClientConfigBuilder().build()).weight(0.5f).build();
    databaseConfigs[1] = DatabaseConfig.builder(endpointStandalone1.getHostAndPort(),
      endpointStandalone1.getClientConfigBuilder().build()).weight(0.3f).build();
    try (MultiDbConnectionProvider localProvider = new MultiDbConnectionProvider(
        new MultiDbConfig.Builder(databaseConfigs).fastFailover(true).build())) {
      Database initial = localProvider.getDatabase(endpointStandalone0.getHostAndPort());
      Database other = localProvider.getDatabase(endpointStandalone1.getHostAndPort());
      waitForDatabaseToGetHealthy(initial, other);
      assertSame(initial, localProvider.getDatabase());

      // A connection the application still holds on the database being left
      Connection held = initial.getConnection();
      ConnectionPool initialPool = initial.getConnectionPool();
      AtomicBoolean heldConnectedAtEvent = new AtomicBoolean(false);
      AtomicBoolean oldPoolClosedAtEvent = new AtomicBoolean(false);
      localProvider.setDatabaseSwitchListener(e -> {
        heldConnectedAtEvent.set(held.isConnected());
        oldPoolClosedAtEvent.set(initialPool.isClosed());
      });

      localProvider.setActiveDatabase(endpointStandalone1.getHostAndPort());

      // The pool is retired with the swap, but the listener marks the switch itself: connections
      // handed out before it are force-closed only after the listener returns
      assertTrue(heldConnectedAtEvent.get());
      assertTrue(oldPoolClosedAtEvent.get());
      assertFalse(held.isConnected());
      assertTrue(initialPool.isClosed());
      held.close();
    }
  }

  @Test
  public void oldPoolIsDrainedWhenSwitchListenerThrows() {
    DatabaseConfig[] databaseConfigs = new DatabaseConfig[2];
    databaseConfigs[0] = DatabaseConfig.builder(endpointStandalone0.getHostAndPort(),
      endpointStandalone0.getClientConfigBuilder().build()).weight(0.5f).build();
    databaseConfigs[1] = DatabaseConfig.builder(endpointStandalone1.getHostAndPort(),
      endpointStandalone1.getClientConfigBuilder().build()).weight(0.3f).build();
    try (MultiDbConnectionProvider localProvider = new MultiDbConnectionProvider(
        new MultiDbConfig.Builder(databaseConfigs).fastFailover(true).build())) {
      Database initial = localProvider.getDatabase(endpointStandalone0.getHostAndPort());
      Database other = localProvider.getDatabase(endpointStandalone1.getHostAndPort());
      waitForDatabaseToGetHealthy(initial, other);
      assertSame(initial, localProvider.getDatabase());

      Connection held = initial.getConnection();
      localProvider.setDatabaseSwitchListener(e -> {
        throw new IllegalStateException("listener failed");
      });

      IllegalStateException ex = assertThrows(IllegalStateException.class,
        () -> localProvider.setActiveDatabase(endpointStandalone1.getHostAndPort()));
      assertEquals("listener failed", ex.getMessage());

      // The listener's failure propagates, but the switch and the drain still happened
      assertSame(other, localProvider.getDatabase());
      assertFalse(held.isConnected());
      assertTrue(initial.getConnectionPool().isClosed());
      held.close();
    }
  }

  @Test
  public void reactivatedDatabaseIsNotDrainedWithItsRetiredPool() {
    DatabaseConfig[] databaseConfigs = new DatabaseConfig[2];
    databaseConfigs[0] = DatabaseConfig.builder(endpointStandalone0.getHostAndPort(),
      endpointStandalone0.getClientConfigBuilder().build()).weight(0.5f).build();
    databaseConfigs[1] = DatabaseConfig.builder(endpointStandalone1.getHostAndPort(),
      endpointStandalone1.getClientConfigBuilder().build()).weight(0.3f).build();
    try (MultiDbConnectionProvider localProvider = new MultiDbConnectionProvider(
        new MultiDbConfig.Builder(databaseConfigs).fastFailover(true).build())) {
      Database initial = localProvider.getDatabase(endpointStandalone0.getHostAndPort());
      Database other = localProvider.getDatabase(endpointStandalone1.getHostAndPort());
      waitForDatabaseToGetHealthy(initial, other);
      assertSame(initial, localProvider.getDatabase());

      Connection held = initial.getConnection();
      ConnectionPool retiredPool = initial.getConnectionPool();
      // The listener of the first switch reverses it, before the drain of that switch has run
      AtomicBoolean reversed = new AtomicBoolean(false);
      localProvider.setDatabaseSwitchListener(e -> {
        if (reversed.compareAndSet(false, true)) {
          localProvider.setActiveDatabase(endpointStandalone0.getHostAndPort());
        }
      });

      localProvider.setActiveDatabase(endpointStandalone1.getHostAndPort());

      // Active again on a fresh pool the late drain could not reach; only the retired pool and the
      // connection handed out from it are gone
      assertSame(initial, localProvider.getDatabase());
      assertTrue(retiredPool.isClosed());
      assertFalse(held.isConnected());
      assertNotSame(retiredPool, initial.getConnectionPool());
      assertFalse(initial.getConnectionPool().isClosed());
      try (Connection fresh = initial.getConnection()) {
        assertTrue(fresh.isConnected());
      }
      held.close();
    }
  }

  @Test
  public void removedDatabaseIsClosedWhenSwitchListenerThrows() {
    Database initial = provider.getDatabase(endpointStandalone0.getHostAndPort());
    Database other = provider.getDatabase(endpointStandalone1.getHostAndPort());
    waitForDatabaseToGetHealthy(initial, other);
    assertSame(initial, provider.getDatabase());

    provider.setDatabaseSwitchListener(e -> {
      throw new IllegalStateException("listener failed");
    });

    assertThrows(IllegalStateException.class,
      () -> provider.remove(endpointStandalone0.getHostAndPort()));

    assertSame(other, provider.getDatabase());
    assertTrue(initial.getConnectionPool().isClosed());
  }

  @Test
  public void assertOperabilityRunsPostSwitchOutsideTheLock() throws Exception {
    Database initial = provider.getDatabase(endpointStandalone0.getHostAndPort());
    Database other = provider.getDatabase(endpointStandalone1.getHostAndPort());
    waitForDatabaseToGetHealthy(initial, other);
    assertSame(initial, provider.getDatabase());

    // From inside the listener, another thread asks for a switch that needs the provider lock.
    // It completes only if the listener is not running under that lock.
    ExecutorService probeThread = Executors.newSingleThreadExecutor();
    AtomicReference<Boolean> switchPossibleDuringListener = new AtomicReference<>();
    provider.setDatabaseSwitchListener(e -> {
      Future<?> probe = probeThread.submit(() -> provider.setActiveDatabase(e.getEndpoint()));
      try {
        probe.get(2, TimeUnit.SECONDS);
        switchPossibleDuringListener.set(true);
      } catch (TimeoutException te) {
        switchPossibleDuringListener.set(false);
      } catch (Exception ex) {
        throw new RuntimeException(ex);
      }
    });

    try {
      initial.setDisabled(true);
      provider.assertOperability();
    } finally {
      probeThread.shutdownNow();
    }

    assertSame(other, provider.getDatabase());
    assertEquals(Boolean.TRUE, switchPossibleDuringListener.get());
  }

  @Test
  public void removingActiveEndpointPublishesSwitchBeforeClosingIt() {
    Database initial = provider.getDatabase(endpointStandalone0.getHostAndPort());
    Database other = provider.getDatabase(endpointStandalone1.getHostAndPort());
    waitForDatabaseToGetHealthy(initial, other);
    assertSame(initial, provider.getDatabase());

    AtomicReference<DatabaseSwitchEvent> event = new AtomicReference<>();
    AtomicBoolean removedPoolClosedAtEvent = new AtomicBoolean(true);
    provider.setDatabaseSwitchListener(e -> {
      event.set(e);
      removedPoolClosedAtEvent.set(initial.getConnectionPool().isClosed());
    });

    provider.remove(endpointStandalone0.getHostAndPort());

    assertNotNull(event.get());
    assertEquals(SwitchReason.FORCED, event.get().getReason());
    assertEquals(endpointStandalone1.getHostAndPort(), event.get().getEndpoint());
    // The removed database is closed only after the listener has been told about the switch
    assertFalse(removedPoolClosedAtEvent.get());
    assertTrue(initial.getConnectionPool().isClosed());
    assertSame(other, provider.getDatabase());
  }

  @Test
  public void testCanIterateOnceMore() {
    Endpoint endpoint0 = endpointStandalone0.getHostAndPort();
    waitForDatabaseToGetHealthy(provider.getDatabase(endpoint0),
      provider.getDatabase(endpointStandalone1.getHostAndPort()));

    provider.setActiveDatabase(endpoint0);
    provider.getDatabase().setDisabled(true);
    provider.switchToHealthyDatabase(SwitchReason.HEALTH_CHECK, provider.getDatabase(endpoint0));

    assertFalse(provider.canIterateFrom(provider.getDatabase()));
  }

  private void waitForDatabaseToGetHealthy(Database... databases) {
    Awaitility.await().pollInterval(Durations.ONE_HUNDRED_MILLISECONDS)
        .atMost(Durations.TWO_SECONDS)
        .until(() -> Arrays.stream(databases).allMatch(Database::isHealthy));
  }

  @Test
  public void testDatabaseSwitchListener() {
    DatabaseConfig[] databaseConfigs = new DatabaseConfig[2];
    databaseConfigs[0] = DatabaseConfig
        .builder(new HostAndPort("purposefully-incorrect", 0000),
          DefaultJedisClientConfig.builder().build())
        .weight(0.5f).healthCheckEnabled(false).build();
    databaseConfigs[1] = DatabaseConfig
        .builder(new HostAndPort("purposefully-incorrect", 0001),
          DefaultJedisClientConfig.builder().build())
        .weight(0.4f).healthCheckEnabled(false).build();

    MultiDbConfig.Builder builder = new MultiDbConfig.Builder(databaseConfigs);

    // Configures a single failed command to trigger an open circuit on the next subsequent failure
    builder.failureDetector(MultiDbConfig.CircuitBreakerConfig.builder().slidingWindowSize(3)
        .minNumOfFailures(1).failureRateThreshold(0).build());

    AtomicBoolean isValidTest = new AtomicBoolean(false);

    MultiDbConnectionProvider localProvider = new MultiDbConnectionProvider(builder.build());
    localProvider.setDatabaseSwitchListener(a -> {
      isValidTest.set(true);
    });

    try (MultiDbClient jedis = MultiDbClient.builder().connectionProvider(localProvider).build()) {

      // This will fail due to unable to connect and open the circuit which will trigger the post
      // processor
      String key = keys.key("foo");
      try {
        jedis.get(key);
      } catch (Exception e) {
      }

    }

    assertTrue(isValidTest.get());
  }

  @Test
  public void testSetActiveDatabaseNull() {
    assertThrows(JedisValidationException.class, () -> provider.setActiveDatabase(null));
  }

  @Test
  public void testSetActiveDatabaseByMissingEndpoint() {
    assertThrows(JedisValidationException.class, () -> provider.setActiveDatabase(new Endpoint() {
      @Override
      public String getHost() {
        return "purposefully-incorrect";
      }

      @Override
      public int getPort() {
        return 0000;
      }
    })); // Should throw an exception
  }

  @Test
  public void testConnectionPoolConfigApplied() {
    ConnectionPoolConfig poolConfig = new ConnectionPoolConfig();
    poolConfig.setMaxTotal(8);
    poolConfig.setMaxIdle(4);
    poolConfig.setMinIdle(1);
    DatabaseConfig[] databaseConfigs = new DatabaseConfig[2];

    databaseConfigs[0] = DatabaseConfig
        .builder(endpointStandalone0.getHostAndPort(),
          endpointStandalone0.getClientConfigBuilder().build())
        .connectionPoolConfig(poolConfig).build();
    databaseConfigs[1] = DatabaseConfig
        .builder(endpointStandalone1.getHostAndPort(),
          endpointStandalone1.getClientConfigBuilder().build())
        .connectionPoolConfig(poolConfig).build();
    try (MultiDbConnectionProvider customProvider = new MultiDbConnectionProvider(
        new MultiDbConfig.Builder(databaseConfigs).build())) {
      MultiDbConnectionProvider.Database activeDatabase = customProvider.getDatabase();
      ConnectionPool connectionPool = activeDatabase.getConnectionPool();
      assertEquals(8, connectionPool.getMaxTotal());
      assertEquals(4, connectionPool.getMaxIdle());
      assertEquals(1, connectionPool.getMinIdle());
    }
  }

  @Test
  @Timeout(5)
  void testHealthChecksStopAfterProviderClose() throws InterruptedException {
    AtomicInteger healthCheckCount = new AtomicInteger(0);

    // Custom strategy that counts health checks
    HealthCheckStrategy countingStrategy = new redis.clients.jedis.mcf.TestHealthCheckStrategy(
        redis.clients.jedis.mcf.HealthCheckStrategy.Config.builder().interval(5).timeout(50)
            .policy(BuiltIn.ANY_SUCCESS).build(),
        e -> {
          healthCheckCount.incrementAndGet();
          return HealthStatus.HEALTHY;
        });

    // Create new provider with health check strategy (don't use the setUp() provider)
    DatabaseConfig config = DatabaseConfig
        .builder(endpointStandalone0.getHostAndPort(),
          endpointStandalone0.getClientConfigBuilder().build())
        .healthCheckStrategy(countingStrategy).build();

    MultiDbConnectionProvider testProvider = new MultiDbConnectionProvider(
        new MultiDbConfig.Builder(Collections.singletonList(config)).build());

    try {
      // Wait for some health checks to occur
      Awaitility.await().atMost(Durations.ONE_SECOND).until(() -> healthCheckCount.get() > 2);

      int checksBeforeClose = healthCheckCount.get();

      // Close provider
      testProvider.close();

      // Wait longer than health check interval
      Thread.sleep(100);

      int checksAfterClose = healthCheckCount.get();

      // Health check count should not increase after close
      assertEquals(checksBeforeClose, checksAfterClose,
        "Health checks should stop after provider is closed");

    } finally {
      // Ensure cleanup even if test fails
      testProvider.close();
    }
  }

  @Test
  public void userCommand_firstTemporary_thenPermanent_inOrder() {
    DatabaseConfig[] databaseConfigs = new DatabaseConfig[2];
    databaseConfigs[0] = DatabaseConfig.builder(endpointStandalone0.getHostAndPort(),
      endpointStandalone0.getClientConfigBuilder().build()).weight(0.5f).build();
    databaseConfigs[1] = DatabaseConfig.builder(endpointStandalone1.getHostAndPort(),
      endpointStandalone1.getClientConfigBuilder().build()).weight(0.3f).build();

    MultiDbConnectionProvider testProvider = new MultiDbConnectionProvider(
        new MultiDbConfig.Builder(databaseConfigs).delayInBetweenFailoverAttempts(100)
            .maxNumFailoverAttempts(2)
            .commandRetry(MultiDbConfig.RetryConfig.builder().maxAttempts(1).build()).build());

    String key = keys.key("foo");
    try (MultiDbClient jedis = MultiDbClient.builder().connectionProvider(testProvider).build()) {
      jedis.get(key);

      // Disable both databases so any attempt to switch results in 'no healthy database' path
      testProvider.getDatabase(endpointStandalone0.getHostAndPort()).setDisabled(true);
      testProvider.getDatabase(endpointStandalone1.getHostAndPort()).setDisabled(true);

      // Simulate user running a command that fails and triggers failover iteration
      assertThrows(JedisTemporarilyNotAvailableException.class, () -> jedis.get(key));

      // Next immediate attempt should exceed max attempts and become permanent (expected to fail
      // until feature exists)
      await().atMost(Durations.ONE_SECOND).pollInterval(Durations.ONE_HUNDRED_MILLISECONDS)
          .until(() -> (assertThrows(JedisFailoverException.class,
            () -> jedis.get(key)) instanceof JedisPermanentlyNotAvailableException));
    }
  }

  @Test
  public void userCommand_connectionExceptions_thenMultipleTemporary_thenPermanent_inOrder() {
    DatabaseConfig[] databaseConfigs = new DatabaseConfig[2];
    databaseConfigs[0] = DatabaseConfig
        .builder(endpointStandalone0.getHostAndPort(),
          endpointStandalone0.getClientConfigBuilder().build())
        .weight(0.5f).healthCheckEnabled(false).build();
    databaseConfigs[1] = DatabaseConfig
        .builder(endpointStandalone1.getHostAndPort(),
          endpointStandalone1.getClientConfigBuilder().build())
        .weight(0.3f).healthCheckEnabled(false).build();

    // ATTENTION: these configuration settings are not random and
    // adjusted to get exact numbers of failures with exact exception types
    // and open to impact from other defaulted values withing the components in use.
    MultiDbConnectionProvider testProvider = new MultiDbConnectionProvider(
        new MultiDbConfig.Builder(databaseConfigs).delayInBetweenFailoverAttempts(100)
            .maxNumFailoverAttempts(2)
            .commandRetry(MultiDbConfig.RetryConfig.builder().maxAttempts(1).build())
            .failureDetector(MultiDbConfig.CircuitBreakerConfig.builder().slidingWindowSize(5)
                .failureRateThreshold(60).build())
            .build()) {
    };

    String key = keys.key("foo");
    try (MultiDbClient jedis = MultiDbClient.builder().connectionProvider(testProvider).build()) {
      jedis.get(key);

      // disable most weighted database: the first command fails on it, finds the other database
      // operable and fails over to it
      testProvider.getDatabase(endpointStandalone0.getHostAndPort()).setDisabled(true);

      Exception e = assertThrows(JedisConnectionException.class, () -> jedis.get(key));
      assertEquals(JedisConnectionException.class, e.getClass());
      assertEquals(endpointStandalone1.getHostAndPort(), testProvider.getActiveEndpoint());
      assertDoesNotThrow(() -> jedis.get(key));

      // then disable the second one, now active, too
      testProvider.getDatabase(endpointStandalone1.getHostAndPort()).setDisabled(true);
      assertThrows(JedisTemporarilyNotAvailableException.class, () -> jedis.get(key));
      assertThrows(JedisTemporarilyNotAvailableException.class, () -> jedis.get(key));

      // Third get request should exceed max attempts and throw
      // JedisPermanentlyNotAvailableException
      await().atMost(Durations.FIVE_HUNDRED_MILLISECONDS).pollInterval(Duration.ofMillis(50))
          .until(() -> (assertThrows(JedisFailoverException.class,
            () -> jedis.get(key)) instanceof JedisPermanentlyNotAvailableException));

      // Fourth get request should continue to throw JedisPermanentlyNotAvailableException
      assertThrows(JedisPermanentlyNotAvailableException.class, () -> jedis.get(key));

      // Active database becomes available again: the permanent state is not sticky, the client
      // recovers on the next command without any manual interaction
      assertEquals(endpointStandalone1.getHostAndPort(), testProvider.getActiveEndpoint());
      testProvider.getDatabase(endpointStandalone1.getHostAndPort()).setDisabled(false);
      assertDoesNotThrow(() -> jedis.get(key));
    }
  }

  /**
   * Same two recovery claims as above, but driven through real (test-controlled) health checks
   * instead of the setDisabled() shortcut, so the production path is exercised:
   * onHealthStatusChange -> grace period arming -> failover attempt.
   */
  private MultiDbConnectionProvider healthCheckDrivenProvider(AtomicReference<HealthStatus> health0,
      AtomicReference<HealthStatus> health1) {
    HealthCheckStrategy.Config checkConfig = HealthCheckStrategy.Config.builder().interval(50)
        .timeout(100).numProbes(1).policy(BuiltIn.ANY_SUCCESS).build();

    DatabaseConfig[] databaseConfigs = new DatabaseConfig[2];
    databaseConfigs[0] = DatabaseConfig
        .builder(endpointStandalone0.getHostAndPort(),
          endpointStandalone0.getClientConfigBuilder().build())
        .weight(0.5f)
        .healthCheckStrategy(new TestHealthCheckStrategy(checkConfig, e -> health0.get())).build();
    databaseConfigs[1] = DatabaseConfig
        .builder(endpointStandalone1.getHostAndPort(),
          endpointStandalone1.getClientConfigBuilder().build())
        .weight(0.3f)
        .healthCheckStrategy(new TestHealthCheckStrategy(checkConfig, e -> health1.get())).build();

    return new MultiDbConnectionProvider(new MultiDbConfig.Builder(databaseConfigs)
        .delayInBetweenFailoverAttempts(100).maxNumFailoverAttempts(2).gracePeriod(200)
        .commandRetry(MultiDbConfig.RetryConfig.builder().maxAttempts(1).build()).build());
  }

  /**
   * Full outage: takes the non-active database down first, then the active one, and waits until
   * user commands escalate to JedisPermanentlyNotAvailableException.
   */
  private void driveToPermanentState(MultiDbClient jedis, MultiDbConnectionProvider testProvider,
      AtomicReference<HealthStatus> health0, AtomicReference<HealthStatus> health1, String key) {
    jedis.get(key);
    assertEquals(endpointStandalone0.getHostAndPort(), testProvider.getActiveEndpoint());

    health1.set(HealthStatus.UNHEALTHY);
    await().atMost(Durations.ONE_SECOND)
        .until(() -> !testProvider.getDatabase(endpointStandalone1.getHostAndPort()).isHealthy());
    health0.set(HealthStatus.UNHEALTHY);
    await().atMost(Durations.ONE_SECOND)
        .until(() -> !testProvider.getDatabase(endpointStandalone0.getHostAndPort()).isHealthy());

    await().atMost(Durations.TWO_SECONDS).pollInterval(Duration.ofMillis(50))
        .until(() -> (assertThrows(JedisFailoverException.class,
          () -> jedis.get(key)) instanceof JedisPermanentlyNotAvailableException));
  }

  /**
   * Regression test: when the active database went unhealthy with no failover candidate,
   * onHealthStatusChange used to throw JedisTemporarilyNotAvailableException out of the
   * health-check scheduler task, cancelling the periodic check. The status stayed frozen at
   * UNHEALTHY and the client never recovered, even after the database became available again.
   */
  @Test
  public void userCommand_afterPermanent_activeDatabaseHealthyAgain_autoRecovers_healthCheckDriven() {
    AtomicReference<HealthStatus> health0 = new AtomicReference<>(HealthStatus.HEALTHY);
    AtomicReference<HealthStatus> health1 = new AtomicReference<>(HealthStatus.HEALTHY);
    MultiDbConnectionProvider testProvider = healthCheckDrivenProvider(health0, health1);

    String key = keys.key("foo");
    try (MultiDbClient jedis = MultiDbClient.builder().connectionProvider(testProvider).build()) {
      driveToPermanentState(jedis, testProvider, health0, health1, key);

      // The active database becomes healthy again: health checks must pick it up and the client
      // must recover without any manual interaction (grace period is 200ms, checks run every 50ms)
      health0.set(HealthStatus.HEALTHY);
      await().atMost(Durations.FIVE_SECONDS).pollInterval(Duration.ofMillis(100)).ignoreExceptions()
          .until(() -> {
            jedis.get(key);
            return true;
          });
    }
  }

  @Test
  public void userCommand_afterPermanent_onlySecondaryHealthyAgain_failsOverAutomatically_healthCheckDriven() {
    AtomicReference<HealthStatus> health0 = new AtomicReference<>(HealthStatus.HEALTHY);
    AtomicReference<HealthStatus> health1 = new AtomicReference<>(HealthStatus.HEALTHY);
    MultiDbConnectionProvider testProvider = healthCheckDrivenProvider(health0, health1);

    String key = keys.key("foo");
    try (MultiDbClient jedis = MultiDbClient.builder().connectionProvider(testProvider).build()) {
      driveToPermanentState(jedis, testProvider, health0, health1, key);

      // Only the lower-weight, non-active database becomes healthy again while the active one is
      // still unhealthy: the failover that found no candidate is retried and switches to it
      health1.set(HealthStatus.HEALTHY);
      await().atMost(Durations.FIVE_SECONDS).until(
        () -> endpointStandalone1.getHostAndPort().equals(testProvider.getActiveEndpoint()));

      assertDoesNotThrow(() -> jedis.get(key));
    }
  }

  @Test
  public void recoveryAfterPermanentException_withFailbackEnabled() {
    DatabaseConfig[] databaseConfigs = new DatabaseConfig[2];
    // Note: db0 has higher weight (0.5) than db1 (0.3)
    // Periodic failback only switches to higher-weight databases
    databaseConfigs[0] = DatabaseConfig
        .builder(endpointStandalone0.getHostAndPort(),
          endpointStandalone0.getClientConfigBuilder().build())
        .weight(0.5f).healthCheckEnabled(false).build();
    databaseConfigs[1] = DatabaseConfig
        .builder(endpointStandalone1.getHostAndPort(),
          endpointStandalone1.getClientConfigBuilder().build())
        .weight(0.3f).healthCheckEnabled(false).build();

    // Configure with failback enabled and short intervals for faster test execution
    MultiDbConnectionProvider testProvider = new MultiDbConnectionProvider(
        new MultiDbConfig.Builder(databaseConfigs).delayInBetweenFailoverAttempts(100)
            .maxNumFailoverAttempts(2)
            .commandRetry(MultiDbConfig.RetryConfig.builder().maxAttempts(1).build())
            .failbackSupported(true) // Enable automatic failback
            .failbackCheckInterval(500) // Check every 500ms for faster recovery
            .gracePeriod(100) // Short grace period for faster test
            .build());

    try (MultiDbClient jedis = MultiDbClient.builder().connectionProvider(testProvider).build()) {
      // Verify initial connection works (should be on db0 with weight 0.5)
      jedis.set("test-key", "initial-value");
      assertEquals("initial-value", jedis.get("test-key"));

      // Manually switch to db1 (lower weight) to set up the scenario
      testProvider.getDatabase(endpointStandalone0.getHostAndPort()).setDisabled(true);
      testProvider.setActiveDatabase(endpointStandalone1.getHostAndPort());

      // Verify we're now on db1
      jedis.set("test-key", "on-db1");
      assertEquals("on-db1", jedis.get("test-key"));

      // Now disable the other database to trigger permanent exception
      testProvider.getDatabase(endpointStandalone1.getHostAndPort()).setDisabled(true);

      // Trigger temporary exceptions first
      assertThrows(JedisTemporarilyNotAvailableException.class, () -> jedis.get("test-key"));

      // Wait for permanent exception
      await().atMost(Durations.ONE_SECOND).pollInterval(Duration.ofMillis(50))
          .until(() -> (assertThrows(JedisFailoverException.class,
            () -> jedis.get("test-key")) instanceof JedisPermanentlyNotAvailableException));

      // Verify we're in permanent failure state
      assertThrows(JedisPermanentlyNotAvailableException.class, () -> jedis.get("test-key"));

      // Re-enable the HIGHER-weight database (db0) to simulate recovery
      MultiDbConnectionProvider.Database db0 = testProvider
          .getDatabase(endpointStandalone0.getHostAndPort());
      db0.setDisabled(false);

      // Wait for automatic failback to recover
      await().atMost(Durations.ONE_SECOND).pollInterval(Duration.ofMillis(50)).ignoreExceptions()
          .untilAsserted(() -> {
            assertEquals(endpointStandalone0.getHostAndPort(), jedis.getActiveDatabaseEndpoint());
            assertTrue(testProvider.getDatabase().isHealthy());
          });
    }
  }

  @Test
  public void recoveryAfterPermanentException_withFailbackDisabled() {
    DatabaseConfig[] databaseConfigs = new DatabaseConfig[2];
    databaseConfigs[0] = DatabaseConfig
        .builder(endpointStandalone0.getHostAndPort(),
          endpointStandalone0.getClientConfigBuilder().build())
        .weight(0.5f).healthCheckEnabled(false).build();
    databaseConfigs[1] = DatabaseConfig
        .builder(endpointStandalone1.getHostAndPort(),
          endpointStandalone1.getClientConfigBuilder().build())
        .weight(0.3f).healthCheckEnabled(false).build();

    // Configure with failback disabled - requires manual intervention
    MultiDbConnectionProvider testProvider = new MultiDbConnectionProvider(
        new MultiDbConfig.Builder(databaseConfigs).delayInBetweenFailoverAttempts(100)
            .maxNumFailoverAttempts(2)
            .commandRetry(MultiDbConfig.RetryConfig.builder().maxAttempts(1).build())
            .failbackSupported(false) // Disable automatic failback
            .build());

    try (MultiDbClient jedis = MultiDbClient.builder().connectionProvider(testProvider).build()) {
      // Verify initial connection works
      jedis.set("test-key", "initial-value");
      assertEquals("initial-value", jedis.get("test-key"));

      // Disable both databases to trigger permanent exception
      testProvider.getDatabase(endpointStandalone0.getHostAndPort()).setDisabled(true);
      testProvider.getDatabase(endpointStandalone1.getHostAndPort()).setDisabled(true);

      // Trigger temporary exceptions first
      assertThrows(JedisTemporarilyNotAvailableException.class, () -> jedis.get("test-key"));

      // Wait for permanent exception
      await().atMost(Durations.ONE_SECOND).pollInterval(Duration.ofMillis(50))
          .until(() -> (assertThrows(JedisFailoverException.class,
            () -> jedis.get("test-key")) instanceof JedisPermanentlyNotAvailableException));

      // Verify we're in permanent failure state
      assertThrows(JedisPermanentlyNotAvailableException.class, () -> jedis.get("test-key"));

      // Re-enable one database
      // Need to clear grace period and reset circuit breaker to make it healthy immediately
      MultiDbConnectionProvider.Database db1 = testProvider
          .getDatabase(endpointStandalone1.getHostAndPort());
      db1.setDisabled(false);
      db1.clearGracePeriod();
      // Reset circuit breaker to allow connections
      db1.getCircuitBreaker().transitionToClosedState();

      // Verify that automatic recovery does NOT happen
      // The system knows there's a healthy database available (db1), but the active database
      // is still the disabled one (db0), so commands will fail with JedisConnectionException
      // (not JedisPermanentlyNotAvailableException, because canIterateFrom returns true now)
      assertThrows(JedisConnectionException.class, () -> jedis.get("test-key"));

      // Manually trigger recovery by setting active database
      // This simulates application code checking isHealthy and calling setActiveDatabase
      Endpoint healthyEndpoint = endpointStandalone1.getHostAndPort();
      assertTrue(testProvider.isHealthy(healthyEndpoint),
        "Database should be healthy after re-enabling");
      testProvider.setActiveDatabase(healthyEndpoint);

      // After manual intervention, commands should succeed
      jedis.set("test-key", "recovered-value");
      assertEquals("recovered-value", jedis.get("test-key"));

      // Verify continued operation
      jedis.set("test-key", "final-value");
      assertEquals("final-value", jedis.get("test-key"));
    }
  }
}
