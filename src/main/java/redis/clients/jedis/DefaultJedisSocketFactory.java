package redis.clients.jedis;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketAddress;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

import redis.clients.jedis.exceptions.JedisConnectionException;
import redis.clients.jedis.util.IOUtils;

public class DefaultJedisSocketFactory implements JedisSocketFactory {

  protected static final HostAndPort DEFAULT_HOST_AND_PORT = new HostAndPort(Protocol.DEFAULT_HOST,
      Protocol.DEFAULT_PORT);

  private volatile HostAndPort hostAndPort = DEFAULT_HOST_AND_PORT;
  private int connectionTimeout = Protocol.DEFAULT_TIMEOUT;
  private int socketTimeout = Protocol.DEFAULT_TIMEOUT;
  private boolean ssl = false;
  private SSLSocketFactory sslSocketFactory = null;
  private SslOptions sslOptions = null;
  private SSLParameters sslParameters = null;
  private HostnameVerifier hostnameVerifier = null;
  private HostAndPortMapper hostAndPortMapper = null;

  // Post-DNS address mapper (e.g. maintenance MOVING rebind). Set at construction by the internal
  // ctor; null on the public ctors. Consulted after resolution, before Socket.connect.
  private final SocketAddressMapper socketAddressMapper;

  public DefaultJedisSocketFactory() {
    this(null, null, null);
  }

  public DefaultJedisSocketFactory(HostAndPort hostAndPort) {
    this(hostAndPort, null, null);
  }

  public DefaultJedisSocketFactory(JedisClientConfig config) {
    this(null, config, null);
  }

  public DefaultJedisSocketFactory(HostAndPort hostAndPort, JedisClientConfig config) {
    this(hostAndPort, config, null);
  }

  /**
   * Internal ctor used by {@link ConnectionFactory.Builder} to inject a post-DNS address mapper
   * at construction time. Package-private parameter type ({@link SocketAddressMapper}) makes this
   * unreachable from outside {@code redis.clients.jedis}.
   */
  DefaultJedisSocketFactory(HostAndPort hostAndPort, JedisClientConfig config,
      SocketAddressMapper socketAddressMapper) {
    if (hostAndPort != null) {
      this.hostAndPort = hostAndPort;
    }
    if (config != null) {
      this.connectionTimeout = config.getConnectionTimeoutMillis();
      this.socketTimeout = config.getSocketTimeoutMillis();
      this.ssl = config.isSsl();
      this.sslSocketFactory = config.getSslSocketFactory();
      this.sslParameters = config.getSslParameters();
      this.sslOptions = config.getSslOptions();
      this.hostnameVerifier = config.getHostnameVerifier();
      this.hostAndPortMapper = config.getHostAndPortMapper();
    }
    this.socketAddressMapper = socketAddressMapper;
  }

  private ConnectedSocket connectToFirstSuccessfulHost(HostAndPort hostAndPort) throws Exception {
    List<InetAddress> hosts = Arrays.asList(InetAddress.getAllByName(hostAndPort.getHost()));
    if (hosts.size() > 1) {
      Collections.shuffle(hosts);
    }

    JedisConnectionException jce = new JedisConnectionException("Failed to connect to " + hostAndPort + ".");
    for (InetAddress host : hosts) {
      try {
        Socket socket = new Socket();

        socket.setReuseAddress(true);
        socket.setKeepAlive(true); // Will monitor the TCP connection is valid
        socket.setTcpNoDelay(true); // Socket buffer Whetherclosed, to ensure timely delivery of data
        socket.setSoLinger(true, 0); // Control calls close () method, the underlying socket is closed immediately

        // Passing 'host' directly will avoid another call to InetAddress.getByName() inside the InetSocketAddress constructor.
        // For machines with ipv4 and ipv6, but the startNode uses ipv4 to connect, the ipv6 connection may fail.
        InetSocketAddress resolved = new InetSocketAddress(host, hostAndPort.getPort());
        SocketAddress target = resolved;
        HostAndPort peer = hostAndPort;
        if (socketAddressMapper != null) {
          SocketAddress mapped = socketAddressMapper.getSocketAddress(resolved);
          if (mapped != null) {
            target = mapped;
            peer = peerOf(mapped, hostAndPort);
          }
        }
        socket.connect(target, connectionTimeout);
        return new ConnectedSocket(socket, peer);
      } catch (Exception e) {
        jce.addSuppressed(e);
      }
    }
    throw jce;
  }

  /**
   * The identity of a remapped peer: its own name and port, not the configured endpoint's.
   * {@link InetSocketAddress#getHostString()} keeps the name the mapper supplied and does not
   * trigger a reverse lookup, so a handoff target announced as an FQDN stays an FQDN.
   */
  private static HostAndPort peerOf(SocketAddress mapped, HostAndPort configured) {
    if (!(mapped instanceof InetSocketAddress)) {
      return configured; // non-TCP seam (e.g. a Unix domain socket): no host to verify against
    }
    InetSocketAddress address = (InetSocketAddress) mapped;
    return new HostAndPort(address.getHostString(), address.getPort());
  }

  /** A connected socket together with the peer identity TLS has to be verified against. */
  private static final class ConnectedSocket {

    private final Socket socket;
    private final HostAndPort peer;

    ConnectedSocket(Socket socket, HostAndPort peer) {
      this.socket = socket;
      this.peer = peer;
    }
  }

  @Override
  public Socket createSocket() throws JedisConnectionException {
    Socket socket = null;
    try {
      HostAndPort _hostAndPort = getSocketHostAndPort();
      ConnectedSocket connected = connectToFirstSuccessfulHost(_hostAndPort);
      socket = connected.socket;
      socket.setSoTimeout(socketTimeout);

      if (ssl || sslOptions != null) {
        socket = createSslSocket(connected.peer, socket);
      }

      return socket;

    } catch (Exception ex) {
      IOUtils.closeQuietly(socket);
      if (ex instanceof JedisConnectionException) {
        throw (JedisConnectionException) ex;
      } else {
        throw new JedisConnectionException("Failed to create socket.", ex);
      }
    }
  }

  /**
   * ssl enable check is done before this. {@code _hostAndPort} is the peer the socket is connected
   * to, which a {@link SocketAddressMapper} may have moved away from the configured endpoint; SNI
   * and hostname verification have to describe that peer.
   */
  private Socket createSslSocket(HostAndPort _hostAndPort, Socket socket) throws IOException, GeneralSecurityException {

    Socket plainSocket = socket;

    SSLSocketFactory _sslSocketFactory;
    SSLParameters _sslParameters;

    if (sslOptions != null) {

      SSLContext _sslContext = sslOptions.createSslContext();
      _sslSocketFactory = _sslContext.getSocketFactory();

      _sslParameters = sslOptions.getSslParameters();

    } else {

      _sslSocketFactory = this.sslSocketFactory;
      _sslParameters = this.sslParameters;
    }

    if (_sslSocketFactory == null) {
      _sslSocketFactory = (SSLSocketFactory) SSLSocketFactory.getDefault();
    }

    SSLSocket sslSocket = (SSLSocket) _sslSocketFactory.createSocket(socket,
        _hostAndPort.getHost(), _hostAndPort.getPort(), true);

    // Enable hostname verification by default (HTTPS algorithm).
    // Users can override by providing custom SSLParameters via JedisClientConfig.
    if (_sslParameters == null) {
      _sslParameters = new SSLParameters();
      _sslParameters.setEndpointIdentificationAlgorithm("HTTPS");
    }

    sslSocket.setSSLParameters(_sslParameters);

    // allowing HostnameVerifier for both SslOptions and legacy ssl config
    if (hostnameVerifier != null && !hostnameVerifier.verify(_hostAndPort.getHost(), sslSocket.getSession())) {
      String message = String.format("The connection to '%s' failed ssl/tls hostname verification.",
          _hostAndPort.getHost());
      throw new JedisConnectionException(message);
    }

    return new SSLSocketWrapper(sslSocket, plainSocket);
  }

  public void updateHostAndPort(HostAndPort hostAndPort) {
    this.hostAndPort = hostAndPort;
  }

  public HostAndPort getHostAndPort() {
    return this.hostAndPort;
  }

  protected HostAndPort getSocketHostAndPort() {
    HostAndPortMapper mapper = hostAndPortMapper;
    HostAndPort hap = this.hostAndPort;
    if (mapper != null) {
      HostAndPort mapped = mapper.getHostAndPort(hap);
      if (mapped != null) {
        return mapped;
      }
    }
    return hap;
  }

  @Override
  public String toString() {
    return "DefaultJedisSocketFactory{" + hostAndPort.toString() + "}";
  }
}