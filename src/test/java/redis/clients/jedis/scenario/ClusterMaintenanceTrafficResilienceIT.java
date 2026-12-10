package redis.clients.jedis.scenario;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static redis.clients.jedis.JedisClusterInfoCache.getNodeKey;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import com.redis.test.fi.Scenario;
import com.redis.test.fi.ScenarioKey;
import com.redis.test.fi.SlotMigrateEffect;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import redis.clients.jedis.HostAndPort;
import redis.clients.jedis.RedisClusterClient;
import redis.clients.jedis.exceptions.JedisConnectionException;
import redis.clients.jedis.exceptions.JedisMovedDataException;
import redis.clients.jedis.scenario.TrafficRunner.Failure;

/**
 * S5, the black-box guarantee, with maintenance notifications on and off: a
 * {@link RedisClusterClient} with default retries drives traffic over every shard before, during
 * and after a slot migration, and every key written is readable afterwards. One row per matrix
 * effect ({@link #workloadRows()}), each run under both {@link SchMode}s.
 * <ul>
 * <li>ON (S5.1): zero command errors over the whole run.</li>
 * <li>OFF (S5.3): the client follows the move through MOVED handling alone, and no command fails
 * once its topology matches the server's. Failures while the effect runs must be of a kind
 * {@link #toleratedWithoutNotifications} names.</li>
 * </ul>
 * No notification or timeout is asserted; the functional suite does that. A second client with
 * {@code maxAttempts(1)} runs alongside and reports what an application without retries would have
 * seen fail (S5.2).
 */
@Tag("scenario")
public class ClusterMaintenanceTrafficResilienceIT extends ClusterMaintNotificationsScenarioBase {

  private static final Logger log = LoggerFactory
      .getLogger(ClusterMaintenanceTrafficResilienceIT.class);

  private static final int WORKERS = 6;
  private static final int METER_WORKERS = 2;

  static Stream<Arguments> rows() {
    return bySchMode(workloadRows());
  }

  @ParameterizedTest(name = "{0} sch={1}")
  @MethodSource("rows")
  @Timeout(900)
  void trafficContinues(ScenarioKey row, SchMode sch) {
    Scenario scenario = assumeOffered(row);
    assumeFalse(scenario.requirement().asm() && Boolean.getBoolean("sch.skipAsm"),
      "ASM rows skipped by -Dsch.skipAsm=true");
    deployDatabase(scenario);
    RedisClusterClient stock = openClient(database, sch.config(), config -> {
    }, builder -> {
    });
    RedisClusterClient meter = openClient(database, sch.config(), config -> {
    }, builder -> builder.maxAttempts(1));
    HostAndPort[] owners = ownersBySlot(stock);
    int nodesBefore = nodeKeys(stock).size();
    List<int[]> shards = shardRanges(scenario, stock);

    TrafficRunner traffic = new TrafficRunner(stock, WORKERS,
        worker -> keysAcrossRanges("traffic:" + worker, shards));
    TrafficRunner metered = new TrafficRunner(meter, METER_WORKERS,
        worker -> keysAcrossRanges("meter:" + worker, shards));
    long convergedAtNanos = runAcrossEffect(scenario, stock, traffic, metered);

    log.info("{} sch={}: stock client {}", scenario, sch, traffic.summary());
    Observations observations = new Observations();
    if (sch == SchMode.ON) {
      // S5.1
      observations.check("S5.1 the migration is hitless for the stock client", () -> {
        if (traffic.errorCount() != 0) {
          fail(traffic.summary(), traffic.firstError());
        }
      });
    } else {
      // S5.3
      List<Failure> afterConvergence = new ArrayList<>();
      List<Failure> untolerated = new ArrayList<>();
      for (Failure failure : traffic.failures()) {
        if (failure.atNanos - convergedAtNanos > 0) {
          afterConvergence.add(failure);
        } else if (!toleratedWithoutNotifications(failure)) {
          untolerated.add(failure);
        }
      }
      observations.check("S5.3 no command fails once the client's topology matches the server's",
        () -> assertTrue(afterConvergence.isEmpty(), afterConvergence.toString()));
      observations.check("S5.3 failures during the effect are of a tolerated kind",
        () -> assertTrue(untolerated.isEmpty(), untolerated.toString()));
    }
    observations.check("every key written during the effect exists", () -> {
      for (String key : traffic.keys()) {
        assertTrue(stock.exists(key), "gone: " + key);
      }
    });
    observations.check("the stock client is healthy after the effect",
      () -> assertEquals("PONG", stock.ping()));
    observations.check("the node set changed by the effect's endpoint delta",
      () -> assertEquals(nodesBefore + ((SlotMigrateEffect) row.effect()).endpointDelta(),
        nodeKeys(stock).size(), "nodes: " + nodeKeys(stock)));

    // S5.2: what an application without retries saw, classified by what happened to the key's slot
    HostAndPort[] ownersAfter = ownersBySlot(stock);
    Set<String> nodesAfter = nodeKeys(stock);
    List<Failure> unexpected = new ArrayList<>();
    int exemptMoved = 0;
    int exemptPool = 0;
    int exemptConnection = 0;
    int exemptStall = 0;
    for (Failure failure : metered.failures()) {
      HostAndPort ownerBefore = owners[failure.slot];
      boolean slotMoved = !ownerBefore.equals(ownersAfter[failure.slot]);
      boolean ownerLeft = !nodesAfter.contains(getNodeKey(ownerBefore));
      if (ownerLeft && isDestroyedPoolBorrow(failure)) {
        exemptPool++;
      } else
        if (slotMoved && isMoved(failure) && (scenario.requirement().asm() || sch == SchMode.OFF)) {
          exemptMoved++;
        } else if (slotMoved && sch == SchMode.OFF && isConnectionFailure(failure)) {
          exemptConnection++;
        } else if (sch == SchMode.OFF && failure.atNanos - convergedAtNanos <= 0
            && isConnectionFailure(failure)) {
              // a node that stays can stop answering while a shard fails over behind it
              exemptStall++;
            } else {
              unexpected.add(failure);
            }
    }
    log.info(
      "{} sch={}: maxAttempts(1) client {}; exempt: {} MOVED on moved slots, {} borrows from the"
          + " destroyed pool of a departed node, {} connection failures on moved slots,"
          + " {} connection failures on unmoved slots before convergence; unexpected: {}",
      scenario, sch, metered.summary(), exemptMoved, exemptPool, exemptConnection, exemptStall,
      unexpected);
    observations.check("S5.2 failures without retries are ones the design accounts for",
      () -> assertTrue(unexpected.isEmpty(), unexpected.toString()));
    observations.assertAllPassed();
  }

  /**
   * Failures a client with default retries may surface while a migration runs with notifications
   * off. None is known: add a kind here only together with the Redis Enterprise observation that
   * shows it cannot be avoided (date, row, error).
   */
  private static boolean toleratedWithoutNotifications(Failure failure) {
    return false;
  }

  /** A redirect the client ran out of attempts to follow. */
  private static boolean isMoved(Failure failure) {
    return hasCause(failure, JedisMovedDataException.class);
  }

  /** A connection the server closed, refused or stopped answering under the command. */
  private static boolean isConnectionFailure(Failure failure) {
    return hasCause(failure, JedisConnectionException.class)
        || failure.rootCause() instanceof IOException;
  }

  private static boolean hasCause(Failure failure, Class<? extends Throwable> type) {
    for (Throwable t = failure.error; t != null; t = t.getCause()) {
      if (type.isInstance(t)) {
        return true;
      }
    }
    return false;
  }

  /** A borrow from the pool of a node the delta had just dropped (commons-pool "Pool not open"). */
  private static boolean isDestroyedPoolBorrow(Failure failure) {
    Throwable root = failure.rootCause();
    return root instanceof IllegalStateException && "Pool not open".equals(root.getMessage());
  }
}
