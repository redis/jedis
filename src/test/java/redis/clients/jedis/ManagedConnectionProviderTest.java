package redis.clients.jedis;


import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import redis.clients.jedis.providers.ManagedConnectionProvider;
import redis.clients.jedis.util.IOUtils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

@Tag("integration")
public class ManagedConnectionProviderTest {

  private Connection connection;

  @BeforeEach
  public void setUp() {
    EndpointConfig endpoint = Endpoints.getRedisEndpoint("standalone0");
    connection = new Connection(endpoint.getHostAndPort(), endpoint.getClientConfigBuilder().build());
  }

  @AfterEach
  public void tearDown() {
    IOUtils.closeQuietly(connection);
  }

  @Test
  public void test() {
    ManagedConnectionProvider managed = new ManagedConnectionProvider();
    try (UnifiedJedis jedis = new UnifiedJedis(managed, RedisProtocol.RESP2)) {
      try {
        jedis.get("any");
        fail("Should get NPE.");
      } catch (NullPointerException npe) { }
      managed.setConnection(connection);
      assertNull(jedis.get("any"));

      long clientId = clientId(jedis);
      assertEquals(clientId, clientId(jedis));

      try (AbstractPipeline pipeline = jedis.pipelined()) {
        pipeline.set("managed-connection:pipeline", "1");
      }
      assertEquals(clientId, clientId(jedis));

      try (AbstractTransaction transaction = jedis.multi()) {
        transaction.set("managed-connection:transaction", "1");
        transaction.exec();
      }
      assertEquals(clientId, clientId(jedis));
    }
  }

  @Test
  public void protocolProbeDoesNotCloseManagedConnection() {
    ManagedConnectionProvider managed = new ManagedConnectionProvider();
    managed.setConnection(connection);

    try (RedisClient jedis = RedisClient.builder().connectionProvider(managed)
        .clientConfig(DefaultJedisClientConfig.builder().serverDefaultProtocol().build()).build()) {
      assertTrue(connection.isConnected());
      long clientId = clientId(jedis);
      assertEquals(clientId, clientId(jedis));
    }
  }

  private static long clientId(UnifiedJedis jedis) {
    return (Long) jedis.executeCommand(
        new CommandArguments(Protocol.Command.CLIENT).add(Protocol.Keyword.ID));
  }
}
