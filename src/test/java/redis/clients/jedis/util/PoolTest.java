package redis.clients.jedis.util;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

import org.apache.commons.pool2.PooledObject;
import org.apache.commons.pool2.PooledObjectFactory;
import org.apache.commons.pool2.impl.DefaultPooledObject;
import org.apache.commons.pool2.impl.GenericObjectPoolConfig;
import org.junit.jupiter.api.Test;
import redis.clients.jedis.exceptions.JedisConnectionException;

/**
 * Tests for {@link Pool} behavior that does not require a running Redis server.
 */
public class PoolTest {

  /**
   * A factory that can create a limited number of resources and then starts failing, simulating a
   * Redis server that went down.
   */
  private static class FailingAfterFactory implements PooledObjectFactory<String> {

    private int made = 0;
    private final int succeedUpTo;

    FailingAfterFactory(int succeedUpTo) {
      this.succeedUpTo = succeedUpTo;
    }

    @Override
    public PooledObject<String> makeObject() {
      if (++made > succeedUpTo) {
        throw new JedisConnectionException("Failed to connect to server");
      }
      return new DefaultPooledObject<>("resource-" + made);
    }

    @Override
    public void destroyObject(PooledObject<String> p) {
      // no-op
    }

    @Override
    public boolean validateObject(PooledObject<String> p) {
      return true;
    }

    @Override
    public void activateObject(PooledObject<String> p) {
      // no-op
    }

    @Override
    public void passivateObject(PooledObject<String> p) {
      // no-op
    }
  }

  /**
   * Closing a broken connection must not throw when the pool fails to create a replacement
   * resource. Since commons-pool2 2.13.x, {@code invalidateObject()} unconditionally tries to
   * replenish the pool, so with the server down the replacement connect fails inside
   * {@code returnBrokenResource()}, which used to escape out of {@code Jedis#close()}.
   */
  @Test
  public void returnBrokenResourceDoesNotThrowWhenReplenishmentFails() {
    GenericObjectPoolConfig<String> config = new GenericObjectPoolConfig<>();
    config.setMaxTotal(1);
    Pool<String> pool = new Pool<>(new FailingAfterFactory(1), config);

    String resource = pool.getResource(); // succeeds; the next makeObject() will fail

    assertDoesNotThrow(() -> pool.returnBrokenResource(resource));

    pool.destroy();
  }
}
