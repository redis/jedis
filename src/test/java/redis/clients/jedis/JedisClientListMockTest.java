package redis.clients.jedis;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import redis.clients.jedis.args.ClientType;
import redis.clients.jedis.args.Rawable;
import redis.clients.jedis.util.SafeEncoder;
import redis.clients.jedis.util.server.RespResponse;
import redis.clients.jedis.util.server.TcpMockServer;

/**
 * {@code CLIENT LIST} filtered by client type at the wire level: the server only accepts the type
 * after the {@code TYPE} token and answers {@code CLIENT LIST <type>} with a syntax error.
 */
public class JedisClientListMockTest {

  private static final String CLIENTS = "id=7 addr=127.0.0.1:50000 name= flags=P\n";

  private TcpMockServer mockServer;
  private Jedis jedis;
  private final List<String> received = Collections.synchronizedList(new ArrayList<>());

  @BeforeEach
  public void setUp() throws IOException {
    mockServer = new TcpMockServer();
    mockServer.setCommandHandler((args, clientId) -> {
      StringBuilder command = new StringBuilder();
      for (Rawable arg : args) {
        if (command.length() > 0) {
          command.append(' ');
        }
        command.append(SafeEncoder.encode(arg.getRaw()));
      }
      received.add(command.toString());
      return RespResponse.bulkString(CLIENTS);
    });
    mockServer.start();
    jedis = new Jedis(new Connection("localhost", mockServer.getPort()));
  }

  @AfterEach
  public void tearDown() throws IOException {
    jedis.close();
    mockServer.stop();
  }

  @Test
  public void clientListByTypeSendsTypeToken() {
    assertEquals(CLIENTS, jedis.clientList(ClientType.PUBSUB));

    assertEquals(Collections.singletonList("CLIENT LIST TYPE pubsub"), received);
  }

  @Test
  public void clientListBinaryByTypeSendsTypeToken() {
    assertArrayEquals(SafeEncoder.encode(CLIENTS), jedis.clientListBinary(ClientType.PUBSUB));

    assertEquals(Collections.singletonList("CLIENT LIST TYPE pubsub"), received);
  }
}
