package redis.clients.jedis;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import redis.clients.jedis.exceptions.JedisClusterOperationException;
import redis.clients.jedis.exceptions.JedisDataException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static redis.clients.jedis.Protocol.Command.CLUSTER;
import static redis.clients.jedis.util.CommandArgumentsMatchers.commandWithArgs;
import static redis.clients.jedis.util.SafeEncoder.encode;

class JedisClusterShardsTest {

  private final Connection connection = mock(Connection.class);
  private final JedisClusterInfoCache cache = new JedisClusterInfoCache(
      DefaultJedisClientConfig.builder().readOnlyForRedisClusterReplicas().build(),
      Collections.singleton(new HostAndPort("localhost", 7000)));

  @AfterEach
  void closeCache() {
    cache.close();
  }

  private List<Object> node(String role, int port, String health) {
    return Arrays.asList(encode("role"), encode(role), encode("endpoint"), encode("localhost"),
        encode("port"), (long) port, encode("health"), encode(health));
  }

  private List<Object> shard(List<Long> slots, Object... nodes) {
    return Arrays.asList(encode("slots"), slots, encode("nodes"), Arrays.asList(nodes));
  }

  @Test
  void discoversDisjointRangesAndRefreshesByRole() {
    List<Object> primary = node("master", 7000, "online");
    List<Object> replica = node("replica", 7001, "online");
    List<Object> other = node("master", 7002, "online");
    when(connection.executeCommand(argThat(commandWithArgs(CLUSTER, "SHARDS"))))
        .thenReturn(Arrays.asList(shard(Arrays.asList(0L, 9L, 21L, 16383L), replica, primary,
            node("replica", 7003, "loading")), shard(Arrays.asList(10L, 20L), other),
            shard(Collections.emptyList(), node("master", 7004, "online"))))
        .thenReturn(Collections.singletonList(shard(Arrays.asList(0L, 16383L), other)));

    cache.discoverClusterNodesAndSlots(connection);
    assertEquals(new HostAndPort("localhost", 7000), cache.getSlotNode(0));
    assertEquals(new HostAndPort("localhost", 7002), cache.getSlotNode(10));
    assertEquals(cache.getSlotNode(0), cache.getSlotNode(16383));
    assertEquals(3, cache.getNodes().size());
    assertEquals(Collections.singletonList(cache.getNode(new HostAndPort("localhost", 7001))),
        cache.getSlotReplicaPools(21));

    cache.renewClusterSlots(connection);
    assertEquals(new HostAndPort("localhost", 7002), cache.getSlotNode(0));
    assertEquals(1, cache.getNodes().size());
    verify(connection, times(2)).executeCommand(argThat(commandWithArgs(CLUSTER, "SHARDS")));
  }

  @Test
  void selectsTlsPortAndUsesSeedHostForAnEmptyEndpoint() {
    HostAndPort seed = new HostAndPort("localhost", 7000);
    JedisClusterInfoCache tls = new JedisClusterInfoCache(
        DefaultJedisClientConfig.builder().sslOptions(SslOptions.defaults()).build(),
        Collections.singleton(seed));
    try {
      when(connection.getHostAndPort()).thenReturn(seed);
      List<Object> primary = Arrays.asList(encode("role"), encode("master"), encode("endpoint"),
          encode(""), encode("port"), 7000L, encode("tls-port"), 7443L);
      when(connection.executeCommand(argThat(commandWithArgs(CLUSTER, "SHARDS"))))
          .thenReturn(Collections.singletonList(shard(Arrays.asList(0L, 16383L), primary,
              node("replica", 7001, "online"))));
      tls.discoverClusterNodesAndSlots(connection);
      assertEquals(new HostAndPort("localhost", 7443), tls.getSlotNode(0));
      assertEquals(1, tls.getNodes().size());
    } finally {
      tls.close();
    }
  }

  @Test
  void preservesAdvertisedPortsForTlsProxyMappingWhenTlsPortIsAbsent() {
    HostAndPort primary = new HostAndPort("localhost", 7000);
    HostAndPort proxy = new HostAndPort("proxy", 7000);
    JedisClientConfig config = DefaultJedisClientConfig.builder().ssl(true)
        .hostAndPortMapper(address -> new HostAndPort("proxy", address.getPort()))
        .readOnlyForRedisClusterReplicas().build();
    JedisClusterInfoCache tls = new JedisClusterInfoCache(config, Collections.singleton(proxy));
    try {
      List<Object> dualPort = Arrays.asList(encode("role"), encode("master"), encode("endpoint"),
          encode("localhost"), encode("port"), 7000L, encode("tls-port"), 7443L);
      when(connection.executeCommand(argThat(commandWithArgs(CLUSTER, "SHARDS"))))
          .thenReturn(Collections.singletonList(shard(Arrays.asList(0L, 16383L),
              node("master", 7000, "online"))))
          .thenReturn(Collections.singletonList(shard(Arrays.asList(0L, 16383L), dualPort,
              node("replica", 7001, "online"))));

      tls.discoverClusterNodesAndSlots(connection);
      assertEquals(primary, tls.getSlotNode(0));
      assertEquals(proxy, new DefaultJedisSocketFactory(tls.getSlotNode(0), config)
          .getSocketHostAndPort());

      tls.renewClusterSlots(connection);
      assertEquals(new HostAndPort("localhost", 7443), tls.getSlotNode(0));
      assertEquals(Collections.singletonList(tls.getNode(new HostAndPort("localhost", 7001))),
          tls.getSlotReplicaPools(0));
    } finally {
      tls.close();
    }
  }

  @Test
  void rejectsPlaintextOnlyPrimaryForDirectTlsConnections() {
    JedisClusterInfoCache tls = new JedisClusterInfoCache(
        DefaultJedisClientConfig.builder().ssl(true).build(),
        Collections.singleton(new HostAndPort("localhost", 7443)));
    try {
      when(connection.executeCommand(argThat(commandWithArgs(CLUSTER, "SHARDS"))))
          .thenReturn(Collections.singletonList(shard(Arrays.asList(0L, 16383L),
              node("master", 7000, "online"))));
      assertThrows(JedisClusterOperationException.class,
          () -> tls.discoverClusterNodesAndSlots(connection));
    } finally {
      tls.close();
    }
  }

  @Test
  void discoversPrimaryWhenReplicaOnlyAdvertisesTls() {
    List<Object> replica = Arrays.asList(encode("role"), encode("replica"), encode("endpoint"),
        encode("localhost"), encode("tls-port"), 7443L, encode("health"), encode("online"));
    when(connection.executeCommand(argThat(commandWithArgs(CLUSTER, "SHARDS"))))
        .thenReturn(Collections.singletonList(shard(Arrays.asList(0L, 16383L), replica,
            node("master", 7000, "online"))));

    HostAndPort primary = new HostAndPort("localhost", 7000);
    JedisClusterInfoCache plain = new JedisClusterInfoCache(DefaultJedisClientConfig.builder().build(),
        Collections.singleton(primary));
    try {
      plain.discoverClusterNodesAndSlots(connection);
      assertEquals(primary, plain.getSlotNode(0));
      assertEquals(1, plain.getNodes().size());
    } finally {
      plain.close();
    }
  }

  @Test
  void refreshKeepsUsableReplicasWhenOtherPortsAreInvalid() {
    List<Object> primary = node("master", 7000, "online");
    when(connection.executeCommand(argThat(commandWithArgs(CLUSTER, "SHARDS"))))
        .thenReturn(Collections.singletonList(shard(Arrays.asList(0L, 16383L), primary)))
        .thenReturn(Collections.singletonList(shard(Arrays.asList(0L, 16383L), primary,
            node("replica", 0, "online"), node("replica", 65536, "online"),
            node("replica", 7001, "online"))));

    cache.discoverClusterNodesAndSlots(connection);
    cache.renewClusterSlots(connection);
    assertEquals(2, cache.getNodes().size());
    assertEquals(Collections.singletonList(cache.getNode(new HostAndPort("localhost", 7001))),
        cache.getSlotReplicaPools(0));
  }

  @Test
  void rejectsUnusablePrimaryPortEvenWithAHealthyReplica() {
    when(connection.executeCommand(argThat(commandWithArgs(CLUSTER, "SHARDS"))))
        .thenReturn(Collections.singletonList(shard(Arrays.asList(0L, 16383L),
            node("master", 0, "online"), node("replica", 7001, "online"))));
    assertThrows(JedisClusterOperationException.class,
        () -> cache.discoverClusterNodesAndSlots(connection));
  }

  @Test
  void doesNotPromoteAReplicaWhenPrimaryIsMissing() {
    when(connection.executeCommand(argThat(commandWithArgs(CLUSTER, "SHARDS"))))
        .thenReturn(Collections.singletonList(shard(Arrays.asList(0L, 16383L),
            node("replica", 7001, "online"))));
    assertThrows(JedisClusterOperationException.class,
        () -> cache.discoverClusterNodesAndSlots(connection));
  }

  @Test
  void doesNotMaskPermissionErrors() {
    JedisDataException denied = new JedisDataException("NOPERM CLUSTER SHARDS");
    when(connection.executeCommand(argThat(commandWithArgs(CLUSTER, "SHARDS")))).thenThrow(denied);
    assertSame(denied, assertThrows(JedisDataException.class,
        () -> cache.discoverClusterNodesAndSlots(connection)));
  }
}
