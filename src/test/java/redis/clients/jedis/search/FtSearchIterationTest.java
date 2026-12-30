package redis.clients.jedis.search;

import static java.util.Arrays.asList;
import static java.util.Collections.singletonList;
import static java.util.Collections.singletonMap;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import redis.clients.jedis.CommandArguments;
import redis.clients.jedis.Connection;
import redis.clients.jedis.RedisProtocol;
import redis.clients.jedis.providers.ConnectionProvider;
import redis.clients.jedis.util.KeyValue;
import redis.clients.jedis.util.SafeEncoder;

public class FtSearchIterationTest {

  // Not valid UTF-8, so decoding it to a String is lossy.
  private static final byte[] VECTOR = RediSearchUtil.toByteArray(new float[] { 0.1f, -1f });

  @Test
  public void returnFieldDecodeIsAppliedWithResp2() {
    Object reply = asList(1L, bytes("doc:1"),
      asList(bytes("title"), bytes("hello"), bytes("vec"), VECTOR));

    assertVectorIsNotDecoded(RedisProtocol.RESP2, reply);
  }

  @Test
  public void returnFieldDecodeIsAppliedWithResp3() {
    Object fields = asList(KeyValue.of(bytes("title"), bytes("hello")),
      KeyValue.of(bytes("vec"), VECTOR));
    Object document = asList(KeyValue.of(bytes("id"), bytes("doc:1")),
      KeyValue.of(bytes("extra_attributes"), fields));
    Object reply = asList(KeyValue.of(bytes("total_results"), 1L),
      KeyValue.of(bytes("results"), singletonList(document)));

    assertVectorIsNotDecoded(RedisProtocol.RESP3, reply);
  }

  private static void assertVectorIsNotDecoded(RedisProtocol protocol, Object reply) {
    Connection connection = mock(Connection.class);
    when(connection.executeCommand(any(CommandArguments.class))).thenReturn(reply);
    ConnectionProvider provider = mock(ConnectionProvider.class);
    doReturn(singletonMap("node", connection)).when(provider).getPrimaryNodesConnectionMap();

    FTSearchParams params = FTSearchParams.searchParams().returnFields("title").returnField("vec",
      false);
    Document document = new FtSearchIteration(provider, protocol, 10, "idx", "*", params)
        .nextBatchList().iterator().next();

    assertEquals("hello", document.get("title"));
    assertArrayEquals(VECTOR, (byte[]) document.get("vec"));
  }

  private static byte[] bytes(String value) {
    return SafeEncoder.encode(value);
  }
}
