package redis.clients.jedis.scenario;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static redis.clients.jedis.JedisClusterInfoCache.getNodeKey;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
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

import redis.clients.jedis.Connection;
import redis.clients.jedis.HostAndPort;
import redis.clients.jedis.MaintNotificationsTestSupport;
import redis.clients.jedis.RedisClusterClient;
import redis.clients.jedis.exceptions.JedisConnectionException;
import redis.clients.jedis.scenario.PubSubRunner.Subscriber;
import redis.clients.jedis.scenario.PubSubRunner.Termination;
import redis.clients.jedis.util.JedisClusterCRC16;

/**
 * S9: pub/sub and sharded pub/sub subscriptions held on a {@link RedisClusterClient} across a slot
 * migration, with maintenance notifications on and off. Jedis does not re-subscribe by itself, so
 * what is asserted is what an application can rely on: a subscription the effect does not touch
 * keeps delivering without a gap; one it does touch ends (it never hangs), and a new subscription
 * through the same client delivers again within {@link #RESUBSCRIBE_BUDGET_MS}. No other traffic
 * runs on the client, so its recovery is not helped by a command refreshing the slot map. At the
 * end a subscription that does not answer its unsubscribe is ended by closing its connection and
 * logged; only one that survives the close counts as hung.
 */
@Tag("scenario")
public class ClusterPubSubAcrossMigrationIT extends ClusterMaintNotificationsScenarioBase {

  private static final Logger log = LoggerFactory.getLogger(ClusterPubSubAcrossMigrationIT.class);

  /** From the end of a subscription to the next one being confirmed. */
  private static final long RESUBSCRIBE_BUDGET_MS = 30_000;
  /** From the FI reporting the effect done to every subscriber receiving a newer message. */
  private static final long DELIVERY_RESUMES_TIMEOUT_MS = 60_000;
  private static final long BASELINE_DELIVERY_TIMEOUT_MS = 10_000;

  /** Classic pub/sub is not tied to a slot: only the rows that change the endpoint set. */
  static Stream<Arguments> endpointChangingRows() {
    return bySchMode(
      workloadRows().stream().filter(row -> row.effect() != SlotMigrateEffect.SLOT_SHUFFLE)
          .collect(Collectors.toList()));
  }

  static Stream<Arguments> allRows() {
    return bySchMode(workloadRows());
  }

  /**
   * S9.1. One classic subscriber on a connection to each node, and one through
   * {@code client.subscribe}, which picks a node itself.
   */
  @ParameterizedTest(name = "{0} sch={1}")
  @MethodSource("endpointChangingRows")
  @Timeout(900)
  void pubSubRecovers(ScenarioKey row, SchMode sch) {
    Scenario scenario = deploy(row);
    RedisClusterClient subject = openSubject(sch);
    HostAndPort[] owners = ownersBySlot(subject);

    PubSubRunner runner = new PubSubRunner(verification::publish);
    int index = 0;
    for (String node : nodeKeys(subject)) {
      int slot = slotOwnedBy(owners, node, s -> false);
      runner.addSubscriber("on " + node, "pubsub:" + index++, attempt -> {
        try (Connection connection = subject.getConnectionFromSlot(slot)) {
          attempt.closeWith(connection::disconnect);
          attempt.classic().proceed(connection, attempt.channel());
        }
      }, attempt -> subject.subscribe(attempt.classic(), attempt.channel()));
    }
    runner.addSubscriber("client.subscribe", "pubsub:any",
      attempt -> subject.subscribe(attempt.classic(), attempt.channel()),
      attempt -> subject.subscribe(attempt.classic(), attempt.channel()));

    Observations observations = new Observations();
    runAcrossEffect(scenario, runner, observations);

    // No subscriber is expected to stay untouched: the DMC closes classic pub/sub connections on
    // nodes that keep their shards too (observed 2026-12-03 on RE 8.0.22, every row, both modes).
    for (Subscriber subscriber : runner.subscribers()) {
      observeRecovered(observations, subscriber);
    }
    observations.assertAllPassed();
  }

  /**
   * S9.2. One sharded subscriber per shard, on a channel in that shard's slot range. A failed
   * re-subscribe is followed by a topology refresh, as an application has to do: {@code ssubscribe}
   * goes to the slot's owner as the client knows it and does not follow a redirect. How often that
   * was needed is logged per run.
   */
  @ParameterizedTest(name = "{0} sch={1}")
  @MethodSource("allRows")
  @Timeout(900)
  void shardedPubSubRecovers(ScenarioKey row, SchMode sch) {
    Scenario scenario = deploy(row);
    RedisClusterClient subject = openSubject(sch);
    HostAndPort[] owners = ownersBySlot(subject);
    AtomicInteger refreshes = new AtomicInteger();

    PubSubRunner runner = new PubSubRunner(verification::spublish);
    for (String channel : keysAcrossRanges("spubsub", shardRanges(scenario, subject))) {
      runner.addSubscriber("slot " + JedisClusterCRC16.getSlot(channel), channel,
        attempt -> ssubscribe(subject, attempt), attempt -> {
          try {
            ssubscribe(subject, attempt);
          } catch (RuntimeException e) {
            if (!attempt.subscribed()) {
              refreshes.incrementAndGet();
              subject.refreshClusterTopology();
            }
            throw e;
          }
        });
    }

    Observations observations = new Observations();
    runAcrossEffect(scenario, runner, observations);
    log.info("{} sch={}: {} topology refresh(es) after a failed re-subscribe", scenario, sch,
      refreshes.get());

    verification.refreshClusterTopology();
    HostAndPort[] ownersAfter = ownersBySlot(verification);
    for (Subscriber subscriber : runner.subscribers()) {
      int slot = JedisClusterCRC16.getSlot(subscriber.channel);
      if (owners[slot].equals(ownersAfter[slot])) {
        observeUntouched(observations, subscriber);
      }
      observeRecovered(observations, subscriber);
      String routedTo = getNodeKey(ownersBySlot(subject)[slot]);
      if (sch == SchMode.ON) {
        observations.check(subscriber.name + " is routed to the slot's owner on the server",
          () -> assertEquals(getNodeKey(ownersAfter[slot]), routedTo));
      } else if (!getNodeKey(ownersAfter[slot]).equals(routedTo)) {
        // nothing tells a client without notifications and without commands that the slot moved
        log.info("{} sch=OFF: {} is still routed to {}, the server's owner is {}", scenario,
          subscriber.name, routedTo, getNodeKey(ownersAfter[slot]));
      }
    }
    observations.assertAllPassed();
  }

  /** What {@code client.ssubscribe} does, noting the node the subscription is opened on. */
  private static void ssubscribe(RedisClusterClient subject, PubSubRunner.Attempt attempt) {
    int slot = JedisClusterCRC16.getSlot(attempt.channel());
    try (Connection connection = subject.getConnectionFromSlot(slot)) {
      attempt.note("on " + MaintNotificationsTestSupport.remotePeer(connection));
      attempt.closeWith(connection::disconnect);
      attempt.sharded().proceed(connection, attempt.channel());
    }
  }

  private Scenario deploy(ScenarioKey row) {
    Scenario scenario = assumeOffered(row);
    assumeFalse(scenario.requirement().asm() && Boolean.getBoolean("sch.skipAsm"),
      "ASM rows skipped by -Dsch.skipAsm=true");
    deployDatabase(scenario);
    return scenario;
  }

  /** The client holding the subscriptions; the verification client publishes. */
  private RedisClusterClient openSubject(SchMode sch) {
    openVerificationClient(database);
    return openClient(database, sch.config(), config -> {
    }, builder -> {
    });
  }

  /**
   * Starts the subscriptions, checks messages arrive, runs the effect to completion, then gives
   * every subscriber {@link #DELIVERY_RESUMES_TIMEOUT_MS} to receive a message published after it
   * and keeps publishing through the post-effect tail.
   */
  private void runAcrossEffect(Scenario scenario, PubSubRunner runner, Observations observations) {
    runner.start();
    try {
      List<Subscriber> silent = runner.awaitDeliveredAfter(System.nanoTime(),
        BASELINE_DELIVERY_TIMEOUT_MS);
      assertTrue(silent.isEmpty(), "no delivery before the effect: " + silent);

      faultInjector.triggerEffect(database, scenario);

      List<Subscriber> lagging = runner.awaitDeliveredAfter(System.nanoTime(),
        DELIVERY_RESUMES_TIMEOUT_MS);
      observations.check("every subscriber receives messages again after the effect",
        () -> assertTrue(lagging.isEmpty(), lagging.toString()));
      sleepQuietly(POST_EFFECT_TRAFFIC_MS);
    } finally {
      runner.stop();
    }
    log.info("{}: {}", scenario, runner.summary());
    for (Subscriber subscriber : runner.subscribers()) {
      if (subscriber.unsubscribeUnanswered()) {
        // Reported, not asserted: recovery of delivery is what the row is about. Seen on RE 8.0.22
        // for a sharded subscription re-opened on the node it was on before the effect.
        log.warn("{}: {} got no reply to its unsubscribe; its connection was closed instead",
          scenario, subscriber.name);
      }
      observations.check(subscriber.name + " did not hang",
        () -> assertTrue(!subscriber.stuck(), subscriber.toString()));
      observations.check(subscriber.name + " received its messages in order",
        () -> assertEquals(0, subscriber.outOfOrder(), subscriber.toString()));
    }
  }

  /** A subscription the effect does not concern: never ended, no message missed. */
  private static void observeUntouched(Observations observations, Subscriber subscriber) {
    observations.check(subscriber.name + " was not interrupted",
      () -> assertTrue(subscriber.terminations().isEmpty() && subscriber.gaps().isEmpty(),
        subscriber.toString()));
  }

  /**
   * Every subscription that ended did so in a defined way (the server closed the connection or
   * unsubscribed it), was replaced within the budget, and accounts for at most one gap.
   */
  private static void observeRecovered(Observations observations, Subscriber subscriber) {
    List<Termination> undefined = new ArrayList<>();
    List<Termination> slow = new ArrayList<>();
    for (Termination termination : subscriber.terminations()) {
      if (termination.error != null && !(termination.error instanceof JedisConnectionException)) {
        undefined.add(termination);
      }
      if (!termination.resubscribed()
          || termination.resubscribedAfterMillis > RESUBSCRIBE_BUDGET_MS) {
        slow.add(termination);
      }
    }
    observations.check(subscriber.name + " ended only on a closed connection or an unsubscribe",
      () -> assertTrue(undefined.isEmpty(), undefined.toString()));
    observations.check(
      subscriber.name + " was subscribed again within " + RESUBSCRIBE_BUDGET_MS + " ms",
      () -> assertTrue(slow.isEmpty(), subscriber.toString()));
    observations.check(subscriber.name + " missed messages only while it was not subscribed",
      () -> assertTrue(subscriber.gaps().size() <= subscriber.terminations().size(),
        subscriber.toString()));
  }
}
