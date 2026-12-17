package redis.clients.jedis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import redis.clients.jedis.util.IOUtils;

/**
 * Unit tests for the TLS peer identity {@link DefaultJedisSocketFactory} hands to the
 * {@link SSLSocketFactory} and the {@link javax.net.ssl.HostnameVerifier}: it must describe the
 * address the socket was actually connected to, which a {@link SocketAddressMapper} (the MOVING
 * rebind) can move away from the configured endpoint.
 */
public class DefaultJedisSocketFactoryTest {

  private ServerSocket configuredEndpoint;
  private ServerSocket handoffTarget;

  private final AtomicReference<String> handshakeHost = new AtomicReference<>();
  private final AtomicInteger handshakePort = new AtomicInteger(-1);
  private final AtomicReference<String> verifiedHost = new AtomicReference<>();

  @BeforeEach
  public void setUp() throws IOException {
    InetAddress loopback = InetAddress.getByName("127.0.0.1");
    configuredEndpoint = new ServerSocket(0, 1, loopback);
    handoffTarget = new ServerSocket(0, 1, loopback);
  }

  @AfterEach
  public void tearDown() throws IOException {
    if (configuredEndpoint != null) configuredEndpoint.close();
    if (handoffTarget != null) handoffTarget.close();
  }

  private JedisClientConfig sslConfig() throws IOException {
    SSLSocket sslSocket = mock(SSLSocket.class);
    SSLSocketFactory sslSocketFactory = mock(SSLSocketFactory.class);
    when(sslSocketFactory.createSocket(any(Socket.class), anyString(), anyInt(), anyBoolean()))
        .thenAnswer(invocation -> {
          handshakeHost.set(invocation.getArgument(1));
          handshakePort.set(invocation.getArgument(2));
          return sslSocket;
        });

    return DefaultJedisClientConfig.builder().ssl(true).sslSocketFactory(sslSocketFactory)
        .hostnameVerifier((host, session) -> {
          verifiedHost.set(host);
          return true;
        }).build();
  }

  @Test
  public void tlsPeerIsTheRemappedTargetWhenTheAddressMapperRedirects() throws Exception {
    // 'localhost' and '127.0.0.1' resolve to the same address, so the socket connects either way;
    // only the name and port carried into the handshake tell the two endpoints apart.
    SocketAddressMapper mapper = resolved -> new InetSocketAddress("localhost",
        handoffTarget.getLocalPort());

    DefaultJedisSocketFactory factory = new DefaultJedisSocketFactory(
        new HostAndPort("127.0.0.1", configuredEndpoint.getLocalPort()), sslConfig(), mapper);

    Socket socket = factory.createSocket();
    try {
      assertEquals("localhost", handshakeHost.get());
      assertEquals(handoffTarget.getLocalPort(), handshakePort.get());
      assertEquals("localhost", verifiedHost.get());
    } finally {
      IOUtils.closeQuietly(socket);
    }
  }

  @Test
  public void tlsPeerIsTheConfiguredEndpointWithoutAnAddressMapper() throws Exception {
    DefaultJedisSocketFactory factory = new DefaultJedisSocketFactory(
        new HostAndPort("127.0.0.1", configuredEndpoint.getLocalPort()), sslConfig());

    Socket socket = factory.createSocket();
    try {
      assertEquals("127.0.0.1", handshakeHost.get());
      assertEquals(configuredEndpoint.getLocalPort(), handshakePort.get());
      assertEquals("127.0.0.1", verifiedHost.get());
    } finally {
      IOUtils.closeQuietly(socket);
    }
  }
}
