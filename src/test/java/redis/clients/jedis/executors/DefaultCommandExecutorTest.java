package redis.clients.jedis.executors;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import redis.clients.jedis.CommandObject;
import redis.clients.jedis.Connection;
import redis.clients.jedis.exceptions.JedisConnectionException;
import redis.clients.jedis.providers.ManagedConnectionProvider;

public class DefaultCommandExecutorTest {

  @Test
  public void brokenManagedConnectionIsClosed() {
    Connection connection = mock(Connection.class);
    ManagedConnectionProvider provider = new ManagedConnectionProvider();
    provider.setConnection(connection);
    @SuppressWarnings("unchecked")
    CommandObject<String> command = mock(CommandObject.class);

    when(connection.executeCommand(command))
        .thenThrow(new JedisConnectionException("Read timed out"));
    when(connection.isBroken()).thenReturn(true);

    DefaultCommandExecutor executor = new DefaultCommandExecutor(provider);

    assertThrows(JedisConnectionException.class, () -> executor.executeCommand(command));
    verify(connection).close();
  }
}
