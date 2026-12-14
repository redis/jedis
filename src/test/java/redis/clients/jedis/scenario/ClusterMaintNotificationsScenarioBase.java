package redis.clients.jedis.scenario;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static redis.clients.jedis.JedisClusterInfoCache.getNodeKey;
import static redis.clients.jedis.util.ClusterKeyRegistry.keyInRange;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.IntPredicate;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import com.redis.test.fi.Database;
import com.redis.test.fi.Requirement;
import com.redis.test.fi.Scenario;
import com.redis.test.fi.ScenarioKey;
import com.redis.test.fi.SlotMigrateEffect;
import com.redis.test.fi.Trigger;
import com.redis.test.fi.TriggerCatalog;
import io.redis.test.utils.RedisVersion;

import org.apache.commons.pool2.impl.GenericObjectPoolConfig;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.provider.Arguments;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import redis.clients.jedis.Connection;
import redis.clients.jedis.ConnectionPool;
import redis.clients.jedis.DefaultJedisClientConfig;
import redis.clients.jedis.HostAndPort;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.MaintNotificationsTestSupport;
import redis.clients.jedis.MaintNotificationsTestSupport.ReceivedClusterEvent;
import redis.clients.jedis.MaintNotificationsTestSupport.ReceivedEvent;
import redis.clients.jedis.MaintNotificationsTestSupport.ReceivedEvents;
import redis.clients.jedis.MaintNotificationsTestSupport.SlotMove;
import redis.clients.jedis.MaintenanceNotificationsConfig;
import redis.clients.jedis.Protocol;
import redis.clients.jedis.PushMessageTypes;
import redis.clients.jedis.RedisClusterClient;
import redis.clients.jedis.RedisProtocol;
import redis.clients.jedis.SslOptions;
import redis.clients.jedis.builders.ClusterClientBuilder;
import redis.clients.jedis.exceptions.JedisConnectionException;

/**
 * Toolkit for scenario tests that observe SMIGRATING / SMIGRATED on a {@link RedisClusterClient}
 * against an OSS-cluster database: an observer client tuned so relaxed and restored timeouts are
 * observable and every redirect surfaces as an exception, one pinned connection per node that reads
 * the pushes, a verification client reading the server-side truth, and the settle logic for an
 * effect whose deltas arrive as a cascade.
 */
abstract class ClusterMaintNotificationsScenarioBase extends FaultInjectorScenarioBase {

  private static final Logger logger = LoggerFactory
      .getLogger(ClusterMaintNotificationsScenarioBase.class);

  /**
   * The slot-migrate catalog as the FI advertises it, resolved once; see {@link #CLUSTER_CATALOG}.
   */
  private static final TriggerCatalog DISCOVERED = TriggerCatalog.resolve(faultInjector,
    SlotMigrateEffect.class);

  /**
   * The first {@code redis_version} whose Redis Enterprise release accepts the cluster flag the ASM
   * rows need ({@code asm_client_maint_notifications}): RE 8.0.16 (databases report 8.4.0) rejects
   * it, RE 8.0.22 (8.6.2) accepts it (CI runs of 2026-10-22 and 2026-10-23). Overridable with
   * {@code -Dsch.asmMinRedisVersion=<major.minor[.patch]>} should a build move the boundary.
   */
  static final RedisVersion ASM_MIN_REDIS_VERSION = RedisVersion
      .of(System.getProperty("sch.asmMinRedisVersion", "8.6"));

  /**
   * The full slot-migrate catalog: effect -> triggers -> requirements, minus the ASM triggers when
   * the server cannot run them. The FI builds its catalog from the cluster size alone and
   * advertises the ASM {@code reshard} trigger on every server; the one thing that tells is the
   * server version, so it is read once here (one short-lived database) and the ASM triggers are
   * dropped below {@link #ASM_MIN_REDIS_VERSION}. {@link #assumeOffered} then skips those rows the
   * same way it skips anything else the FI does not offer.
   */
  static final TriggerCatalog CLUSTER_CATALOG = withoutUnsupportedAsm(DISCOVERED);

  /** No new event for this long after the FI reported the effect done = the stream is drained. */
  static final long SETTLE_MILLIS = 3_000;
  /** ASM plans before the first slot moves; rladmin triggers announce within seconds. */
  static final long FIRST_PUSH_TIMEOUT_MS = 150_000;
  /** Node-set convergence after the stream drained (ASM scale effects trail the last push). */
  static final long CONVERGE_TIMEOUT_MS = 120_000;
  private static final long PUMP_INTERVAL_MS = 100;
  /** Commands a traffic runner must complete without error before an effect is fired. */
  private static final long BASELINE_COMMANDS = 200;
  /** A workload keeps running this long after the client converged, then drains. */
  static final long POST_EFFECT_TRAFFIC_MS = 20_000;
  /** While waiting for the opener: short enough to read it before its closer is buffered too. */
  private static final long FIRST_PUSH_POLL_MS = 10;

  /** The observer client under test; closed on teardown before the database is released. */
  RedisClusterClient client;
  /** Maintenance notifications off; only reads {@code CLUSTER SLOTS} as the server-side truth. */
  RedisClusterClient verification;
  /** Further clients a test opened through {@link #openClient}; closed on teardown. */
  final List<RedisClusterClient> extraClients = new ArrayList<>();

  /** One borrowed connection per node, keyed by node; pushes are read through these. */
  final Map<HostAndPort, Connection> pinned = new LinkedHashMap<>();
  /**
   * The pool each pinned connection came from, kept because a departed node's pool leaves the map.
   */
  final Map<HostAndPort, ConnectionPool> pinnedPools = new LinkedHashMap<>();
  final Map<HostAndPort, ReceivedEvents> recorded = new LinkedHashMap<>();
  /** Pinned connections the server closed (expected for a departing node after SMIGRATED). */
  final Set<HostAndPort> dropped = new LinkedHashSet<>();

  // --- clients ---

  /** Notifications on, both relaxed timeouts far above the base ones. */
  static MaintenanceNotificationsConfig observerMaintenance() {
    return MaintNotificationsObserverBase.relaxedMaintenance().autoResolveEndpointType().build();
  }

  /**
   * Opens the observer: RESP3 with the low base timeouts of the standalone observer, pool of three
   * per node (one pinned + two probes), no periodic refresh, and {@code maxAttempts(1)} so every
   * redirect and failed connection reaches the test as an exception it can count instead of a
   * silent retry.
   */
  RedisClusterClient openObserver(Database database) {
    return openObserver(database, config -> {
    }, builder -> {
    });
  }

  /**
   * As {@link #openObserver(Database)}, with a test's own additions applied last: to the client
   * config (e.g. a larger socket timeout) and to the builder (e.g. a periodic refresh or a cache).
   */
  RedisClusterClient openObserver(Database database,
      Consumer<DefaultJedisClientConfig.Builder> clientConfig,
      Consumer<ClusterClientBuilder<RedisClusterClient>> builder) {
    GenericObjectPoolConfig<Connection> poolConfig = new GenericObjectPoolConfig<>();
    poolConfig.setMaxTotal(3);
    client = build(database, observerMaintenance(), config -> {
      MaintNotificationsObserverBase.observerClientConfig(config);
      clientConfig.accept(config);
    }, b -> {
      b.poolConfig(poolConfig).maxAttempts(1);
      builder.accept(b);
    });
    return client;
  }

  /**
   * Opens a further client on the database and registers it for teardown. RESP3 (the notifications
   * need it) plus the database credentials and TLS trust; everything else is stock unless the
   * consumers add it. Used for stock traffic clients and the handshake matrix.
   */
  RedisClusterClient openClient(Database database, MaintenanceNotificationsConfig maintenance,
      Consumer<DefaultJedisClientConfig.Builder> clientConfig,
      Consumer<ClusterClientBuilder<RedisClusterClient>> builder) {
    RedisClusterClient opened = build(database, maintenance, config -> {
      config.protocol(RedisProtocol.RESP3);
      clientConfig.accept(config);
    }, builder);
    extraClients.add(opened);
    return opened;
  }

  private RedisClusterClient build(Database database, MaintenanceNotificationsConfig maintenance,
      Consumer<DefaultJedisClientConfig.Builder> clientConfig,
      Consumer<ClusterClientBuilder<RedisClusterClient>> builder) {
    DefaultJedisClientConfig.Builder config = clientConfig(database);
    clientConfig.accept(config);
    ClusterClientBuilder<RedisClusterClient> b = RedisClusterClient.builder().nodes(seed(database))
        .clientConfig(config.build()).maintenanceNotifications(maintenance);
    builder.accept(b);
    return b.build();
  }

  /** Opens the verification client: stock settings, maintenance notifications disabled. */
  RedisClusterClient openVerificationClient(Database database) {
    verification = RedisClusterClient.builder().nodes(seed(database))
        .clientConfig(clientConfig(database).build())
        .maintenanceNotifications(MaintenanceNotificationsConfig.DISABLED).build();
    return verification;
  }

  /**
   * Credentials and pinned TLS trust for {@code database}; protocol and timeouts left to the
   * caller.
   */
  DefaultJedisClientConfig.Builder clientConfig(Database database) {
    DefaultJedisClientConfig.Builder config = database.clientConfig();
    SslOptions ssl = pinnedSslOptions(database);
    if (ssl != null) {
      config.sslOptions(ssl);
    }
    return config;
  }

  private static Set<HostAndPort> seed(Database database) {
    return Collections.singleton(new HostAndPort(database.host(), database.port()));
  }

  // --- matrix rows ---

  /** Smart Client Handoffs mode of the client under test, the second axis of the workload tests. */
  enum SchMode {
    /** Maintenance notifications off: the client relies on MOVED handling and reconnects alone. */
    OFF(MaintenanceNotificationsConfig.DISABLED),
    /** What a stock client has: AUTO, which activates against Redis Enterprise over RESP3. */
    ON(MaintenanceNotificationsConfig.builder().build());

    private final MaintenanceNotificationsConfig config;

    SchMode(MaintenanceNotificationsConfig config) {
      this.config = config;
    }

    MaintenanceNotificationsConfig config() {
      return config;
    }
  }

  /**
   * One row per matrix effect for the workload tests, each on a trigger every server offers (no
   * ASM), so the four effects run below {@link #ASM_MIN_REDIS_VERSION} too. With
   * {@code -Dsch.allTriggers=true} the other triggers follow; their ASM rows are skipped by
   * {@link #assumeOffered} where the server cannot run them.
   */
  static List<ScenarioKey> workloadRows() {
    List<ScenarioKey> rows = new ArrayList<>();
    rows.add(ScenarioKey.of(SlotMigrateEffect.REMOVE_ADD, "migrate", "external/hostname"));
    rows.add(ScenarioKey.of(SlotMigrateEffect.REMOVE, "failover", "external/ip"));
    rows.add(ScenarioKey.of(SlotMigrateEffect.ADD, "migrate", "external/ip"));
    rows.add(ScenarioKey.of(SlotMigrateEffect.SLOT_SHUFFLE, "failover", "external/ip"));
    if (Boolean.getBoolean("sch.allTriggers")) {
      rows.add(ScenarioKey.of(SlotMigrateEffect.REMOVE_ADD, "failover", "external/ip"));
      rows.add(ScenarioKey.of(SlotMigrateEffect.SLOT_SHUFFLE, "migrate", "external/ip"));
      rows.add(ScenarioKey.of(SlotMigrateEffect.ADD, "reshard", "external/ip+asm"));
      rows.add(ScenarioKey.of(SlotMigrateEffect.REMOVE, "reshard", "external/hostname+asm"));
    }
    return rows;
  }

  /** Every row of {@code rows} under each {@link SchMode}: the arguments of a workload test. */
  static Stream<Arguments> bySchMode(List<ScenarioKey> rows) {
    return rows.stream()
        .flatMap(row -> Arrays.stream(SchMode.values()).map(mode -> Arguments.of(row, mode)));
  }

  /**
   * First line of a test on a matrix row: resolves the key into the FI's scenario. A row whose
   * availability depends on the server (see {@link #skippableWhenNotOffered}) is skipped when the
   * FI does not offer it, with a reason naming the row, the server version and what the FI offers
   * instead (logged as well, so the console shows it without opening the report); any other row the
   * FI does not offer fails loudly, as a catalog gap it is.
   */
  static Scenario assumeOffered(ScenarioKey key) {
    if (!CLUSTER_CATALOG.offers(key) && skippableWhenNotOffered(key)) {
      String reason = key + " skipped: not offered by the FI for this server (redis_version "
          + serverVersion() + ", cluster of " + CLUSTER_CATALOG.effect(key.effect()).clusterNodes()
          + " nodes); offered for " + key.effect() + ": "
          + CLUSTER_CATALOG.effect(key.effect()).triggers();
      logger.warn(reason);
      assumeTrue(false, reason);
    }
    return CLUSTER_CATALOG.scenario(key);
  }

  /**
   * Rows whose availability depends on the server: the ASM variants, which need a cluster flag that
   * mid-cycle 8.0.x builds reject (CI run of 2026-10-22 on RE 8.0.16); the catalog drops them below
   * {@link #ASM_MIN_REDIS_VERSION}. The suffix is the catalog's own config naming
   * ({@code ip/endpoint[+tls][+asm]}).
   */
  private static boolean skippableWhenNotOffered(ScenarioKey key) {
    return key.config().endsWith("+asm");
  }

  /**
   * The catalog minus the ASM-only triggers when the server is below
   * {@link #ASM_MIN_REDIS_VERSION}. When the version cannot be read the catalog is left as
   * advertised, so the row fails loudly on the FI's answer instead of being skipped on a guess.
   */
  private static TriggerCatalog withoutUnsupportedAsm(TriggerCatalog discovered) {
    RedisVersion version = parsedServerVersion();
    if (version == null) {
      logger.warn("server version unknown ({}); keeping the ASM triggers the FI advertises",
        serverVersion());
      return discovered;
    }
    if (version.isGreaterThanOrEqualTo(ASM_MIN_REDIS_VERSION)) {
      return discovered;
    }
    logger.warn("redis_version {} is below {}: dropping the ASM triggers the FI advertises",
      version, ASM_MIN_REDIS_VERSION);
    return discovered.without(ClusterMaintNotificationsScenarioBase::isAsmOnly);
  }

  /** A trigger every requirement of which is provisioned through the ASM setup path. */
  private static boolean isAsmOnly(Trigger trigger) {
    return !trigger.requirements().isEmpty()
        && trigger.requirements().stream().allMatch(Requirement::asm);
  }

  // --- server identity ---

  private static String serverVersion;

  /**
   * The {@code redis_version} the databases of this cluster report, read once per JVM from a
   * short-lived plain database (the FI exposes no server version, and no database exists before a
   * row runs). Consulted when the catalog is built and in the reason of a skipped row. Never
   * throws: an unreadable version reads {@code unknown (...)}.
   */
  static synchronized String serverVersion() {
    if (serverVersion == null) {
      serverVersion = readServerVersion();
    }
    return serverVersion;
  }

  /** {@link #serverVersion()} as a comparable version, or null when it could not be read. */
  private static RedisVersion parsedServerVersion() {
    String version = serverVersion();
    if (version.startsWith("unknown")) {
      return null;
    }
    try {
      return RedisVersion.of(version);
    } catch (RuntimeException e) {
      logger.warn("redis_version '{}' is not a version", version, e);
      return null;
    }
  }

  private static String readServerVersion() {
    Requirement plain = DISCOVERED.allTriggers().stream()
        .flatMap(trigger -> trigger.requirements().stream())
        .filter(requirement -> !requirement.asm() && !requirement.tls()).findFirst().orElse(null);
    if (plain == null) {
      return "unknown (the FI catalog has no plain database config)";
    }
    Database probe;
    try {
      probe = faultInjector.createDatabase(plain.dbConfig());
    } catch (RuntimeException e) {
      return "unknown (" + e + ")"; // a version lookup must never turn a skip into an error
    }
    try {
      awaitEndpointConnectable(probe.endpoint());
      try (Jedis jedis = new Jedis(new HostAndPort(probe.host(), probe.port()),
          probe.clientConfig().build())) {
        for (String line : jedis.info("server").split("\r?\n")) {
          if (line.startsWith("redis_version:")) {
            return line.substring("redis_version:".length()).trim();
          }
        }
      }
      return "unknown (no redis_version in INFO server)";
    } catch (RuntimeException e) {
      return "unknown (" + e + ")";
    } finally {
      try {
        faultInjector.release(probe);
      } catch (RuntimeException e) {
        logger.warn("releasing the version probe database failed", e);
      }
    }
  }

  // --- shared databases ---

  /**
   * One catalog row from a fresh discovery. The FI names and ports every discovered dbconfig
   * uniquely, so a database is never created from a dbconfig that already produced one.
   */
  static Scenario freshScenario(SlotMigrateEffect effect, String trigger, String config) {
    return faultInjector.discover(effect).trigger(trigger).scenario(config);
  }

  /**
   * Provisions a database a whole class shares (released by the class, not by the per-test
   * teardown, which only knows {@link #database}).
   */
  static Database provisionShared(Scenario scenario) {
    Database shared = faultInjector.provision(scenario);
    try {
      awaitEndpointConnectable(shared.endpoint());
    } catch (RuntimeException e) {
      // the caller never gets the handle, so its @AfterAll cannot release the database
      try {
        faultInjector.release(shared);
      } catch (RuntimeException releaseFailure) {
        e.addSuppressed(releaseFailure);
      }
      throw e;
    }
    return shared;
  }

  /**
   * Gate for a method on a shared database: the previous method's effect must be over on the
   * server. A fresh client's own state cannot tell (it has read no push), so the FI is asked.
   */
  static void assertNoEffectRunning(String actionId) {
    if (actionId == null) {
      return;
    }
    String status = faultInjector.actionStatus(actionId);
    assertFalse("running".equals(status) || "pending".equals(status),
      "the previous effect (" + actionId + ") is still " + status);
  }

  // --- topology snapshots ---

  /** The node keys ({@code host:port}) the client currently has pools for. */
  static Set<String> nodeKeys(RedisClusterClient client) {
    return new LinkedHashSet<>(client.getClusterNodes().keySet());
  }

  /** The client's current owner of every slot. */
  static HostAndPort[] ownersBySlot(RedisClusterClient client) {
    HostAndPort[] owners = new HostAndPort[Protocol.CLUSTER_HASHSLOTS];
    for (int slot = 0; slot < owners.length; slot++) {
      owners[slot] = MaintNotificationsTestSupport.slotOwner(client, slot);
    }
    return owners;
  }

  /** The first slot the owner table routes to {@code node}, or -1. */
  static int slotOwnedBy(HostAndPort[] owners, String nodeKey, IntPredicate exclude) {
    for (int slot = 0; slot < owners.length; slot++) {
      if (owners[slot] != null && nodeKey.equals(getNodeKey(owners[slot])) && !exclude.test(slot)) {
        return slot;
      }
    }
    return -1;
  }

  /**
   * The slot ranges of every shard, one per shard, as inclusive {@code [from, to]} pairs in slot
   * order. Computed from the database's {@code shards_count} with RE's even split (boundary
   * {@code i} at {@code round(i * 16384 / n)}) and checked against the client's owner table: every
   * slot where the owner changes must be one of those boundaries, otherwise the layout is not the
   * assumed split and the test fails rather than probing the wrong shards. The server cannot be
   * asked directly: on RE both {@code CLUSTER SLOTS} and {@code CLUSTER SHARDS} report contiguous
   * ranges per node, so adjacent shards owned by one node appear as a single entry (probed
   * 2026-10-21: six single-shard entries on a fresh 6-shard database, then one rladmin migrate of
   * {@code 10923-13652} onto the node owning {@code 8192-10922} turned them into one entry
   * {@code 8192-13652} in both commands, while SMIGRATED named the moved shard alone).
   */
  static List<int[]> shardRanges(Scenario scenario, RedisClusterClient client) {
    int shards = ((Number) scenario.requirement().dbConfig().get("shards_count")).intValue();
    List<int[]> ranges = new ArrayList<>();
    Set<Integer> starts = new HashSet<>();
    for (int i = 0; i < shards; i++) {
      int from = (int) Math.round(i * (double) Protocol.CLUSTER_HASHSLOTS / shards);
      int to = (int) Math.round((i + 1) * (double) Protocol.CLUSTER_HASHSLOTS / shards) - 1;
      ranges.add(new int[] { from, to });
      starts.add(from);
    }
    HostAndPort[] owners = ownersBySlot(client);
    for (int slot = 1; slot < owners.length; slot++) {
      if (!getNodeKey(owners[slot]).equals(getNodeKey(owners[slot - 1]))) {
        assertTrue(starts.contains(slot), "owner changes at slot " + slot
            + ", which is not a shard boundary of the even " + shards + "-shard split");
      }
    }
    logger.info("shard ranges ({} shards): {}", shards,
      ranges.stream().map(range -> range[0] + "-" + range[1]).collect(Collectors.toList()));
    return ranges;
  }

  /**
   * One key per shard range, so a round over them touches every shard. The range's registered key
   * carries {@code name}, so callers with different names get distinct keys in the same slots.
   */
  static List<String> keysAcrossRanges(String name, List<int[]> shardRanges) {
    List<String> keys = new ArrayList<>();
    for (int[] range : shardRanges) {
      keys.add(keyInRange(range[0], range[1], name));
    }
    return keys;
  }

  // --- deltas ---

  /**
   * Every SMIGRATED entry read on any recorded connection, once each and in seq order. The same
   * push reaches every connection, so the recordings repeat each entry once per connection that
   * read it.
   */
  static List<SlotMove> distinctMoves(List<ReceivedEvent> events) {
    return events.stream().filter(event -> PushMessageTypes.SMIGRATED.equals(event.type))
        .sorted(Comparator.comparingLong(event -> event.seq))
        .flatMap(event -> ((ReceivedClusterEvent) event).moves.stream()).distinct()
        .collect(Collectors.toList());
  }

  /**
   * S3.1: every slot of every delta must route to the delta's destination, and every other slot
   * must keep its owner. Returns the violations, empty when the slot map followed the deltas.
   */
  static List<String> ownerMismatches(HostAndPort[] ownerBefore, HostAndPort[] ownerAfter,
      List<SlotMove> moves) {
    List<String> mismatches = new ArrayList<>();
    boolean[] moved = new boolean[ownerBefore.length];
    for (SlotMove move : moves) {
      move.forEachSlot(slot -> {
        moved[slot] = true;
        if (!getNodeKey(move.dest()).equals(getNodeKey(ownerAfter[slot]))) {
          mismatches.add("slot " + slot + " -> " + ownerAfter[slot] + ", expected " + move.dest());
        }
      });
    }
    for (int slot = 0; slot < ownerBefore.length; slot++) {
      if (!moved[slot] && !getNodeKey(ownerBefore[slot]).equals(getNodeKey(ownerAfter[slot]))) {
        mismatches.add("unmoved slot " + slot + " changed owner " + ownerBefore[slot] + " -> "
            + ownerAfter[slot]);
      }
    }
    return mismatches;
  }

  // --- pinned connections ---

  /**
   * Borrows (and keeps) one connection per node of the observer, each recorded, so maintenance
   * pushes arrive on connections the test controls. The handshake enables the notifications before
   * the effect fires.
   */
  void pinOneConnectionPerNode() {
    HostAndPort[] owners = ownersBySlot(client);
    for (String node : nodeKeys(client)) {
      int slot = slotOwnedBy(owners, node, s -> false);
      if (slot < 0) {
        fail("node " + node + " owns no slot; cannot pin a connection to it");
      }
      Connection connection = client.getConnectionFromSlot(slot);
      HostAndPort key = owners[slot];
      pinned.put(key, connection);
      pinnedPools.put(key, client.getClusterNodes().get(node));
      recorded.put(key, MaintNotificationsTestSupport.record(connection));
    }
    logger.info("pinned one connection per node: {}", pinned.keySet());
  }

  /** Pinned connections still open. */
  Map<HostAndPort, Connection> livePinned() {
    Map<HostAndPort, Connection> live = new LinkedHashMap<>(pinned);
    live.keySet().removeAll(dropped);
    return live;
  }

  /** Observes every live pinned connection once; see {@link #observe}. */
  void observeAll() {
    for (Map.Entry<HostAndPort, Connection> entry : livePinned().entrySet()) {
      observe(entry.getKey(), entry.getValue());
    }
  }

  /**
   * Observes the live pinned connections one at a time and stops right after the first one that
   * recorded a SMIGRATING, so the others are left unread since their previous observation. Returns
   * whether one did.
   */
  private boolean observeUntilSMigrating(long seqFloor) {
    for (Map.Entry<HostAndPort, Connection> entry : livePinned().entrySet()) {
      observe(entry.getKey(), entry.getValue());
      if (recordedSMigratingAfter(recorded.get(entry.getKey()), seqFloor)) {
        return true;
      }
    }
    return false;
  }

  private static boolean recordedSMigratingAfter(ReceivedEvents events, long seqFloor) {
    return events.all().stream()
        .anyMatch(e -> PushMessageTypes.SMIGRATING.equals(e.type) && e.seq > seqFloor);
  }

  /** The highest seq recorded on any pinned connection, or -1 before the first push. */
  long maxSeqRecorded() {
    return allEvents().stream().mapToLong(e -> e.seq).max().orElse(-1);
  }

  /**
   * The recorded events with a seq above {@code seqFloor}: one firing's worth on a reused client.
   */
  List<ReceivedEvent> eventsAfter(long seqFloor) {
    return allEvents().stream().filter(e -> e.seq > seqFloor).collect(Collectors.toList());
  }

  /**
   * Observes one pinned connection via a PING round-trip: buffered pushes are consumed inline
   * during the reply read, dispatching maintenance events on this thread. A connection the server
   * closed is recorded in {@link #dropped}; that is expected only for a departing node after the
   * SMIGRATED that removed it: a SMIGRATED must have been read somewhere, and the node's own pool
   * must already be destroyed (the delta is applied inline, so a legitimate drop always finds it
   * closed). A drop on a node that is still in the cluster fails the test.
   */
  private void observe(HostAndPort node, Connection connection) {
    try {
      connection.executeCommand(Protocol.Command.PING);
    } catch (JedisConnectionException e) {
      dropped.add(node);
      if (!anyRecorded(ReceivedEvents::sMigratedReceived)) {
        fail("pinned connection to " + node + " dropped before any SMIGRATED; events: "
            + allEvents() + ", cause: " + e);
      }
      assertTrue(pinnedPools.get(node).isClosed(),
        "pinned connection to " + node
            + " dropped while its pool is still open (the node did not leave); events: "
            + allEvents() + ", cause: " + e);
      logger.info("pinned connection to {} dropped after its node left (pool destroyed)", node);
    }
  }

  /** Pinned connections that have not read a SMIGRATING themselves. */
  Set<HostAndPort> pinnedWithoutSMigrating() {
    Set<HostAndPort> unread = new LinkedHashSet<>();
    recorded.forEach((node, events) -> {
      if (!events.sMigratingReceived()) {
        unread.add(node);
      }
    });
    return unread;
  }

  boolean anyRecorded(Predicate<ReceivedEvents> condition) {
    return recorded.values().stream().anyMatch(condition);
  }

  /** Every recorded event of every pinned connection, in per-connection dispatch order. */
  List<ReceivedEvent> allEvents() {
    List<ReceivedEvent> all = new ArrayList<>();
    recorded.values().forEach(events -> all.addAll(events.all()));
    return all;
  }

  /** Nanos of the most recent event on any pinned connection, or -1. */
  long lastEventAtNanos() {
    long last = -1;
    for (ReceivedEvents events : recorded.values()) {
      last = Math.max(last, events.lastEventAtNanos());
    }
    return last;
  }

  /**
   * Pumps the pinned connections one at a time until one of them recorded a SMIGRATING and stops
   * there, so the other connections have not read their own copy of the push yet: the state the
   * client-wide gate check (S2.1) needs. Fails when the effect completes without one.
   */
  void awaitFirstSMigrating() {
    awaitSMigratingAfter(-1);
  }

  /**
   * As {@link #awaitFirstSMigrating()} for a later firing on the same client: a push newer than
   * {@code seqFloor}.
   */
  void awaitSMigratingAfter(long seqFloor) {
    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(FIRST_PUSH_TIMEOUT_MS);
    while (System.nanoTime() < deadline) {
      if (observeUntilSMigrating(seqFloor)) {
        return;
      }
      if (effectDone()) {
        assertEffectSucceeded();
        // the effect finished without a push being read yet: give the stream one more pass
        if (observeUntilSMigrating(seqFloor)) {
          return;
        }
        fail("effect completed but no SMIGRATING was received on any pinned connection: "
            + allEvents());
      }
      sleepQuietly(FIRST_PUSH_POLL_MS);
    }
    fail("no SMIGRATING within " + FIRST_PUSH_TIMEOUT_MS + " ms; effect failures: " + effectFailures
        + ", events: " + allEvents());
  }

  /**
   * The window the first SMIGRATING opened must still be open, on the record (no closer read yet)
   * and on the gate (what actually relaxes the connections). A closed window at this point is a
   * failure, never a reason to skip: every row this is used on produces a window of seconds or
   * more, so missing it means the FI, the server or the client's push handling misbehaved.
   */
  void assertWindowOpen(String what) {
    assertTrue(anyRecorded(ReceivedEvents::sMigratingReceived),
      what + ": no SMIGRATING recorded; events: " + allEvents());
    assertFalse(anyRecorded(ReceivedEvents::sMigratedReceived), what
        + ": a SMIGRATED was already read, the window closed before it could be observed; events: "
        + allEvents());
    assertTrue(MaintNotificationsTestSupport.hasActiveMigration(client),
      what + ": the client-wide gate is not open; events: " + allEvents());
  }

  /**
   * Waits for the effect to be over from the client's point of view, in three steps that must stay
   * in this order: the FI action completed (authoritative end of the cascade), then the pinned
   * connections were pumped until no event arrived for {@link #SETTLE_MILLIS}, then the client's
   * node count reached {@code expectedNodes}. The node count alone is not a stop condition: during
   * an ASM scale-out the new node gets its first shard early and more deltas follow, so a
   * count-only poll can return before the last SMIGRATED and race the unrelax assertions. Expected
   * SMIGRATED counts are never asserted.
   */
  void awaitEffectSettled(int expectedNodes) {
    while (!effectDone()) {
      observeAll();
      sleepQuietly(PUMP_INTERVAL_MS);
    }
    assertEffectSucceeded();

    long settleStart = System.nanoTime();
    while (true) {
      observeAll();
      long last = lastEventAtNanos();
      long quietSince = Math.max(last, settleStart);
      if (elapsedMillis(quietSince) >= SETTLE_MILLIS) {
        break;
      }
      sleepQuietly(PUMP_INTERVAL_MS);
    }

    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(CONVERGE_TIMEOUT_MS);
    while (client.getClusterNodes().size() != expectedNodes) {
      if (System.nanoTime() >= deadline) {
        fail("node set did not converge to " + expectedNodes + " nodes within "
            + CONVERGE_TIMEOUT_MS + " ms; nodes: " + nodeKeys(client) + ", events: " + allEvents());
      }
      observeAll();
      sleepQuietly(PUMP_INTERVAL_MS);
    }
  }

  /**
   * Waits until {@code observed} agrees with the server on which node owns every slot, and returns
   * the server's owner table. Unlike {@link #awaitEffectSettled} it needs no pinned connections
   * reading pushes, so it also serves a client with notifications off, whose view only moves when a
   * command of its own is redirected: the caller must keep traffic or a subscription going. The FI
   * action must already be over.
   */
  HostAndPort[] awaitTopologyConverged(RedisClusterClient observed) {
    if (verification == null) {
      openVerificationClient(database);
    }
    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(CONVERGE_TIMEOUT_MS);
    while (true) {
      verification.refreshClusterTopology();
      HostAndPort[] server = ownersBySlot(verification);
      int stale = staleSlots(ownersBySlot(observed), server);
      if (stale == 0 && nodeKeys(observed).equals(nodeKeys(verification))) {
        return server;
      }
      if (System.nanoTime() >= deadline) {
        fail("the client's topology did not converge to the server's within " + CONVERGE_TIMEOUT_MS
            + " ms: " + stale + " slots routed elsewhere; client nodes " + nodeKeys(observed)
            + ", server nodes " + nodeKeys(verification));
      }
      sleepQuietly(PUMP_INTERVAL_MS);
    }
  }

  /**
   * Starts the runners, checks the {@code primary} runner's baseline is error-free, runs the effect
   * to completion while traffic keeps flowing, waits for {@code observed} to route like the server,
   * keeps traffic flowing through the post-effect tail, then stops and drains every runner so every
   * submitted command reached a terminal state. The {@code observers} only run alongside and gate
   * nothing here. Returns the {@link System#nanoTime()} at which the topology had converged.
   */
  long runAcrossEffect(Scenario scenario, RedisClusterClient observed, TrafficRunner primary,
      TrafficRunner... observers) {
    List<TrafficRunner> runners = new ArrayList<>();
    runners.add(primary);
    runners.addAll(Arrays.asList(observers));
    for (TrafficRunner runner : runners) {
      runner.start();
    }
    long convergedAtNanos;
    try {
      primary.awaitSubmitted(BASELINE_COMMANDS);
      assertTrue(primary.errorCount() == 0, "errors before the effect: " + primary.summary());

      long submittedBefore = primary.submittedCount();
      faultInjector.triggerEffect(database, scenario);
      long submittedAtCompletion = primary.submittedCount();
      awaitTopologyConverged(observed);
      convergedAtNanos = System.nanoTime();

      sleepQuietly(POST_EFFECT_TRAFFIC_MS);
      assertTrue(primary.submittedCount() > submittedAtCompletion,
        "no traffic after the effect completed");
      logger.info("{}: commands submitted before / at completion / final = {} / {} / {}", scenario,
        submittedBefore, submittedAtCompletion, primary.submittedCount());
    } finally {
      for (TrafficRunner runner : runners) {
        runner.stop();
      }
    }
    for (TrafficRunner runner : runners) {
      runner.awaitAllProcessed();
    }
    return convergedAtNanos;
  }

  private static int staleSlots(HostAndPort[] observed, HostAndPort[] server) {
    int stale = 0;
    for (int slot = 0; slot < server.length; slot++) {
      if (!Objects.equals(observed[slot], server[slot])) {
        stale++;
      }
    }
    return stale;
  }

  /**
   * Returns every pinned connection to its pool. Returning is never an error, also for a pool the
   * delta destroyed: the connection is discarded, no replacement is created.
   */
  void releasePinned() {
    for (Connection connection : pinned.values()) {
      try {
        connection.close();
      } catch (RuntimeException e) {
        logger.warn("releasing a pinned connection threw", e);
      }
    }
    pinned.clear();
    pinnedPools.clear();
    recorded.clear();
    dropped.clear();
  }

  @AfterEach
  final void tearDownClusterClients() {
    try {
      releasePinned();
    } finally {
      try {
        if (client != null) {
          client.close();
          client = null;
        }
      } finally {
        try {
          if (verification != null) {
            verification.close();
            verification = null;
          }
        } finally {
          for (RedisClusterClient extra : extraClients) {
            try {
              extra.close();
            } catch (RuntimeException e) {
              logger.warn("closing an extra client threw", e);
            }
          }
          extraClients.clear();
        }
      }
    }
  }

  // --- soft assertions ---

  /**
   * Collects assertion failures instead of throwing, so one failing observation does not hide the
   * independent ones taken on the same effect (gate, delta application, unrelax, traffic). Gates
   * that make the rest meaningless still fail fast through plain assertions.
   */
  static final class Observations {

    private final List<Throwable> failures = new ArrayList<>();
    private final Set<String> names = new HashSet<>();

    void check(String what, Executable assertion) {
      names.add(what);
      try {
        assertion.execute();
      } catch (Throwable t) {
        logger.warn("observation failed: {}: {}", what, t.getMessage());
        failures.add(new AssertionError(what + ": " + t.getMessage(), t));
      }
    }

    /** Throws one failure carrying every collected one; a no-op when all observations passed. */
    void assertAllPassed() {
      if (failures.isEmpty()) {
        logger.info("all {} observations passed: {}", names.size(), names);
        return;
      }
      List<Executable> rethrows = new ArrayList<>();
      for (Throwable failure : failures) {
        rethrows.add(() -> {
          throw failure;
        });
      }
      assertAll(failures.size() + " of " + names.size() + " observations failed", rethrows);
    }
  }
}
