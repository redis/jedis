package redis.clients.jedis.providers;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.util.concurrent.locks.ReentrantLock;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import redis.clients.jedis.ConnectionPool;
import redis.clients.jedis.DefaultJedisClientConfig;
import redis.clients.jedis.HostAndPort;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPubSub;

class SentinelListenerMessageTest {

  private static final String MASTER_NAME = "mymaster";

  private SentineledConnectionProvider provider;
  private SentineledConnectionProvider.SentinelListener listener;
  private Jedis jedis;

  @BeforeEach
  void setUp() throws Exception {
    provider = mock(SentineledConnectionProvider.class);
    SentineledConnectionProvider.SentinelConnectionFactory factory = mock(
      SentineledConnectionProvider.SentinelConnectionFactory.class);
    set("sentinelConnectionFactory", factory);
    set("masterName", MASTER_NAME);
    // Mockito skips the constructor, so the fields initMaster() needs are set here.
    set("initPoolLock", new ReentrantLock(true));
    set("masterClientConfig", DefaultJedisClientConfig.builder().build());

    listener = provider.new SentinelListener(new HostAndPort("localhost", 26379));
    jedis = mock(Jedis.class);
    when(factory.createConnection(any(), any())).thenReturn(jedis);
  }

  @AfterEach
  void tearDown() throws Exception {
    ConnectionPool pool = (ConnectionPool) get("pool");
    if (pool != null) {
      pool.close();
    }
  }

  @Test
  void shortSwitchMasterMessageDoesNotStopTheListener() throws Exception {
    publish(MASTER_NAME + " 10.0.0.1 6379 10.0.0.2");

    assertDoesNotThrow(listener::run);

    assertNull(get("currentMaster"));
  }

  @Test
  void switchMasterMessageRepointsTheProvider() throws Exception {
    publish(MASTER_NAME + " 10.0.0.1 6379 10.0.0.2 6380");

    listener.run();

    assertEquals(new HostAndPort("10.0.0.2", 6380), get("currentMaster"));
  }

  /** Publishes {@code message} on +switch-master and ends the run loop. */
  private void publish(String message) {
    doAnswer(invocation -> {
      JedisPubSub pubSub = invocation.getArgument(0);
      // End the loop first so a listener that dies on the message cannot hang the test.
      listener.shutdown();
      pubSub.onMessage("+switch-master", message);
      return null;
    }).when(jedis).subscribe(any(JedisPubSub.class), anyString());
  }

  private void set(String name, Object value) throws Exception {
    Field field = SentineledConnectionProvider.class.getDeclaredField(name);
    field.setAccessible(true);
    field.set(provider, value);
  }

  private Object get(String name) throws Exception {
    Field field = SentineledConnectionProvider.class.getDeclaredField(name);
    field.setAccessible(true);
    return field.get(provider);
  }
}
