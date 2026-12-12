package redis.clients.jedis;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import redis.clients.jedis.exceptions.JedisConnectionException;

public class TransactionFailureCleanupTest {

  @Test
  public void closeDisconnectsBrokenConnectionOwnedByCaller() {
    Connection connection = mock(Connection.class);
    JedisConnectionException failure = new JedisConnectionException("Read timed out");
    when(connection.getMany(anyInt())).thenThrow(failure);
    when(connection.isBroken()).thenReturn(true);

    Transaction transaction = new Transaction(connection, true, false);
    transaction.set("foo", "bar");

    assertSame(failure, assertThrows(JedisConnectionException.class, transaction::exec));
    transaction.close();

    verify(connection).close();
  }
}
