package redis.clients.jedis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.Socket;
import javax.net.ssl.SSLSocket;

import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link SSLSocketWrapper}, which reports how much of a TLS connection can be read
 * without blocking. {@link Connection#readPushesWithCheckingBroken()} gates the commandless push
 * read on that count.
 */
public class SSLSocketWrapperTest {

  /**
   * An 8 KiB read off a TLS socket leaves the tail of a larger record decrypted inside the SSL
   * buffer while the raw socket is drained, so the raw count alone reports nothing readable.
   */
  @Test
  public void availableReportsApplicationBytesBufferedByTheTlsLayer() throws Exception {
    SSLSocketWrapper wrapper = wrapperOver(1808, 0);

    assertEquals(1808, wrapper.getInputStream().available());
  }

  /** Ciphertext the TLS layer has not taken yet stays the only signal that a push is pending. */
  @Test
  public void availableFallsBackToTheRawSocketWhenNothingIsDecrypted() throws Exception {
    SSLSocketWrapper wrapper = wrapperOver(0, 1024);

    assertEquals(1024, wrapper.getInputStream().available());
  }

  @Test
  public void availableIsZeroWhenNeitherLayerHoldsAnything() throws Exception {
    SSLSocketWrapper wrapper = wrapperOver(0, 0);

    assertEquals(0, wrapper.getInputStream().available());
  }

  private static SSLSocketWrapper wrapperOver(int decryptedBytes, int cipherTextBytes)
      throws Exception {
    SSLSocket actual = mock(SSLSocket.class);
    when(actual.getInputStream()).thenReturn(streamOf(decryptedBytes));

    Socket underlying = mock(Socket.class);
    when(underlying.getInputStream()).thenReturn(streamOf(cipherTextBytes));

    return new SSLSocketWrapper(actual, underlying);
  }

  private static InputStream streamOf(int bytes) {
    return new ByteArrayInputStream(new byte[bytes]);
  }
}
