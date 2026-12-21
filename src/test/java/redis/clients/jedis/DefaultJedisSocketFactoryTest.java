package redis.clients.jedis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import redis.clients.jedis.exceptions.JedisConnectionException;

/**
 * Unit tests for {@link DefaultJedisSocketFactory} that don't require a Redis server.
 */
public class DefaultJedisSocketFactoryTest {

  /** Records every socket created for a connection attempt. */
  private static class RecordingSocketFactory extends DefaultJedisSocketFactory {
    final List<Socket> sockets = new ArrayList<>();

    RecordingSocketFactory(HostAndPort hostAndPort, SocketAddressMapper mapper) {
      super(hostAndPort, DefaultJedisClientConfig.builder().connectionTimeoutMillis(1000).build(),
          mapper);
    }

    @Override
    Socket newSocket() {
      Socket socket = super.newSocket();
      sockets.add(socket);
      return socket;
    }
  }

  @Test
  public void closesSocketWhenAddressMapperThrows() {
    RecordingSocketFactory factory = new RecordingSocketFactory(new HostAndPort("127.0.0.1", 6379),
        resolved -> {
          throw new IllegalStateException("mapper failure");
        });

    assertThrows(JedisConnectionException.class, factory::createSocket);

    assertEquals(1, factory.sockets.size());
    assertTrue(factory.sockets.get(0).isClosed());
  }

  @Test
  public void closesSocketWhenConnectFails() throws IOException {
    int closedPort;
    try (ServerSocket server = new ServerSocket(0)) {
      closedPort = server.getLocalPort();
    }
    RecordingSocketFactory factory = new RecordingSocketFactory(
        new HostAndPort("127.0.0.1", closedPort), null);

    assertThrows(JedisConnectionException.class, factory::createSocket);

    assertEquals(1, factory.sockets.size());
    assertTrue(factory.sockets.get(0).isClosed());
  }
}
