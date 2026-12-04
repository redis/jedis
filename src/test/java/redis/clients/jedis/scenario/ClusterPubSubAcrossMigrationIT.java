package redis.clients.jedis.scenario;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static redis.clients.jedis.JedisClusterInfoCache.getNodeKey;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;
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
import redis.clients.jedis.JedisShardedPubSub;
import redis.clients.jedis.MaintNotificationsTestSupport;
import redis.clients.jedis.MaintNotificationsTestSupport.ReceivedEvent;
import redis.clients.jedis.MaintNotificationsTestSupport.ReceivedEvents;
import redis.clients.jedis.PushMessageTypes;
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
  /** From the partial unsubscribe to the point its effect is measured from. */
  private static final long PARTIAL_UNSUBSCRIBE_SETTLE_MS = 3_000;
  /** How long the kept channel must keep delivering, and the dropped one stay silent. */
  private static final long PARTIAL_UNSUBSCRIBE_WINDOW_MS = 10_000;
  /** With notifications on: from the effect done to the slot map matching the server's. */
  private static final long SMIGRATED_APPLIED_TIMEOUT_MS = 30_000;
  private static final long PUBLISH_INTERVAL_MS = 50;
  private static final long RESUBSCRIBE_PAUSE_MS = 200;
  private static final long UNSUBSCRIBE_GRACE_MS = 3_000;
  private static final long STOP_TIMEOUT_MS = 10_000;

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

  /**
   * S9.3. Partial unsubscribe on a connection that is on the slot's owner after the effect:
   * <ol>
   * <li>two shard channels of one slot are subscribed on one connection per shard;</li>
   * <li>the effect runs;</li>
   * <li>the client's slot map is brought up to date: by a refresh with notifications off, by
   * {@code SMIGRATED} alone with them on (both the push and the resulting map are checked);</li>
   * <li>every pair not connected to its slot's owner is re-opened there with both channels;</li>
   * <li>one channel is unsubscribed: the server confirms it with one subscription left, the other
   * keeps delivering on the same connection and the unsubscribed one goes silent.</li>
   * </ol>
   */
  @ParameterizedTest(name = "{0} sch={1}")
  @MethodSource("allRows")
  @Timeout(900)
  void shardedPartialUnsubscribe(ScenarioKey row, SchMode sch) {
    Scenario scenario = deploy(row);
    RedisClusterClient subject = openSubject(sch);
    List<int[]> ranges = shardRanges(scenario, subject);
    List<String> kept = keysAcrossRanges("keep", ranges);
    List<String> dropped = keysAcrossRanges("drop", ranges);
    List<ChannelPair> pairs = new ArrayList<>();
    for (int i = 0; i < ranges.size(); i++) {
      assertEquals(JedisClusterCRC16.getSlot(kept.get(i)),
        JedisClusterCRC16.getSlot(dropped.get(i)), "both channels of a pair are in one slot");
      // with notifications on, only SMIGRATED may move the client's slot map
      pairs.add(new ChannelPair(subject, kept.get(i), dropped.get(i), sch == SchMode.OFF));
    }

    AtomicBoolean publishing = new AtomicBoolean(true);
    Thread publisher = new Thread(() -> {
      long n = 0;
      while (publishing.get()) {
        for (ChannelPair pair : pairs) {
          for (String channel : Arrays.asList(pair.kept, pair.dropped)) {
            try {
              verification.spublish(channel, Long.toString(n));
            } catch (RuntimeException e) {
              // the publisher's own disruption; delivery is judged on what arrives afterwards
            }
          }
        }
        n++;
        sleepQuietly(PUBLISH_INTERVAL_MS);
      }
    }, "spubsub-pair-publisher");
    publisher.setDaemon(true);

    Observations observations = new Observations();
    try {
      // 1. subscribe
      for (ChannelPair pair : pairs) {
        pair.thread.start();
      }
      publisher.start();
      long started = System.nanoTime();
      List<ChannelPair> silent = lagging(pairs, pair -> pair.deliveredOnBothAfter(started),
        BASELINE_DELIVERY_TIMEOUT_MS);
      assertTrue(silent.isEmpty(), "no delivery before the effect: " + silent);

      // 2. the effect
      faultInjector.triggerEffect(database, scenario);

      // 3. the client's slot map
      if (sch == SchMode.ON) {
        boolean followed = routesLikeServer(subject, SMIGRATED_APPLIED_TIMEOUT_MS);
        List<ReceivedEvent> sMigrated = pairs.stream().flatMap(pair -> pair.events().stream())
            .filter(event -> PushMessageTypes.SMIGRATED.equals(event.type))
            .collect(Collectors.toList());
        log.info("{} sch=ON: SMIGRATED read on the subscription connections: {}", scenario,
          sMigrated);
        observations.check("SMIGRATED is received on a subscription connection",
          () -> assertTrue(!sMigrated.isEmpty(), "events: " + pairs.stream()
              .flatMap(pair -> pair.events().stream()).collect(Collectors.toList())));
        observations.check(
          "the client's slot map follows the server's through SMIGRATED, without a refresh",
          () -> assertTrue(followed, "still routed differently " + SMIGRATED_APPLIED_TIMEOUT_MS
              + " ms after the effect; stale slots of the pairs: " + staleRoutes(subject, pairs)));
        if (!followed) {
          // reported above; refresh so the partial unsubscribe is still measured on the owner
          subject.refreshClusterTopology();
        }
      } else {
        subject.refreshClusterTopology();
      }
      HostAndPort[] server = awaitTopologyConverged(subject);

      // 4. both channels on the slot's owner
      long reconnecting = System.nanoTime();
      for (ChannelPair pair : pairs) {
        if (!server[pair.slot].equals(pair.connectedTo)) {
          log.info("{} sch={}: slot {} is subscribed on {}, its owner is {}; re-opening", scenario,
            sch, pair.slot, pair.connectedTo, server[pair.slot]);
          pair.reopen();
        }
      }
      List<ChannelPair> misplaced = lagging(pairs, pair -> pair.reopened()
          && server[pair.slot].equals(pair.connectedTo) && pair.deliveredOnBothAfter(reconnecting),
        DELIVERY_RESUMES_TIMEOUT_MS);
      assertTrue(misplaced.isEmpty(),
        "not subscribed to both channels on the slot's owner: " + misplaced);

      // 5. partial unsubscribe
      for (ChannelPair pair : pairs) {
        pair.unsubscribeDropped();
      }
      sleepQuietly(PARTIAL_UNSUBSCRIBE_SETTLE_MS);
      for (ChannelPair pair : pairs) {
        pair.markSettled();
      }
      sleepQuietly(PARTIAL_UNSUBSCRIBE_WINDOW_MS);
      for (ChannelPair pair : pairs) {
        String name = "slot " + pair.slot;
        observations.check(name + " got its partial unsubscribe confirmed with one channel left",
          () -> assertEquals(1, pair.remainingAfterUnsubscribe, pair.toString()));
        observations.check(name + " keeps receiving on the channel it kept",
          () -> assertTrue(pair.keptSinceSettled() > 0, pair.toString()));
        observations.check(name + " kept its connection across the partial unsubscribe",
          () -> assertEquals(pair.opensAtUnsubscribe, pair.opens.get(), pair.toString()));
        observations.check(name + " receives nothing more on the channel it unsubscribed",
          () -> assertEquals(0, pair.droppedSinceSettled(), pair.toString()));
      }
    } finally {
      publishing.set(false);
      for (ChannelPair pair : pairs) {
        pair.stop();
      }
    }
    for (ChannelPair pair : pairs) {
      log.info("{} sch={}: {}", scenario, sch, pair);
      if (pair.closedAtStop) {
        log.warn("{}: slot {} got no reply to its final unsubscribe; its connection was closed",
          scenario, pair.slot);
      }
      observations.check("slot " + pair.slot + " did not hang",
        () -> assertTrue(pair.stuckIn == null, pair.toString()));
    }
    observations.assertAllPassed();
  }

  /** Whether {@code client} routes every slot like the server within the timeout. */
  private boolean routesLikeServer(RedisClusterClient client, long timeoutMillis) {
    long deadline = System.nanoTime() + timeoutMillis * 1_000_000L;
    do {
      verification.refreshClusterTopology();
      if (Arrays.equals(ownersBySlot(client), ownersBySlot(verification))) {
        return true;
      }
      sleepQuietly(RESUBSCRIBE_PAUSE_MS);
    } while (System.nanoTime() - deadline < 0);
    return false;
  }

  /** The pairs' slots the client routes to another node than the server, with both owners. */
  private List<String> staleRoutes(RedisClusterClient client, List<ChannelPair> pairs) {
    HostAndPort[] routed = ownersBySlot(client);
    HostAndPort[] server = ownersBySlot(verification);
    List<String> stale = new ArrayList<>();
    for (ChannelPair pair : pairs) {
      if (!server[pair.slot].equals(routed[pair.slot])) {
        stale.add(
          "slot " + pair.slot + ": client " + routed[pair.slot] + ", server " + server[pair.slot]);
      }
    }
    return stale;
  }

  /** The pairs for which {@code done} does not hold within the timeout. */
  private static List<ChannelPair> lagging(List<ChannelPair> pairs, Predicate<ChannelPair> done,
      long timeoutMillis) {
    long deadline = System.nanoTime() + timeoutMillis * 1_000_000L;
    List<ChannelPair> lagging;
    do {
      lagging = pairs.stream().filter(done.negate()).collect(Collectors.toList());
      if (lagging.isEmpty()) {
        break;
      }
      sleepQuietly(PUBLISH_INTERVAL_MS);
    } while (System.nanoTime() - deadline < 0);
    return lagging;
  }

  /**
   * One connection subscribed to two shard channels of one slot, re-opened whenever it ends on the
   * node the client routes the slot to at that moment. Maintenance pushes read on its connections
   * are recorded. Once {@link #unsubscribeDropped()} was called a re-opened connection subscribes
   * to the kept channel only.
   */
  private static final class ChannelPair {
    final String kept;
    final String dropped;
    final int slot;
    private final RedisClusterClient subject;
    private final boolean refreshAfterFailedSubscribe;
    private final Thread thread;
    /** Connections opened, whether or not the subscription was confirmed. */
    private final AtomicInteger opens = new AtomicInteger();
    private final List<ReceivedEvents> recordings = Collections.synchronizedList(new ArrayList<>());
    /** The node the client routed the slot to when the current connection was taken. */
    private volatile HostAndPort connectedTo;
    private volatile int opensBeforeReopen = -1;
    private volatile int opensAtUnsubscribe = -1;
    private final AtomicLong keptCount = new AtomicLong();
    private final AtomicLong droppedCount = new AtomicLong();
    private final AtomicInteger subscriptions = new AtomicInteger();
    private final List<String> notes = Collections.synchronizedList(new ArrayList<>());
    private volatile boolean running = true;
    private volatile JedisShardedPubSub listener;
    private volatile Connection connection;
    private volatile long keptAtNanos;
    private volatile long droppedAtNanos;
    private volatile boolean unsubscribeRequested;
    /** Subscriptions left as the server reported them for the partial unsubscribe; -1 if never. */
    private volatile int remainingAfterUnsubscribe = -1;
    private volatile long keptAtSettle;
    private volatile long droppedAtSettle;
    private volatile boolean closedAtStop;
    private volatile String stuckIn;

    ChannelPair(RedisClusterClient subject, String kept, String dropped,
        boolean refreshAfterFailedSubscribe) {
      this.subject = subject;
      this.refreshAfterFailedSubscribe = refreshAfterFailedSubscribe;
      this.kept = kept;
      this.dropped = dropped;
      this.slot = JedisClusterCRC16.getSlot(kept);
      this.thread = new Thread(this::loop, "spubsub-pair-" + slot);
      this.thread.setDaemon(true);
    }

    private void loop() {
      while (running) {
        AtomicBoolean confirmed = new AtomicBoolean();
        HostAndPort routedTo = MaintNotificationsTestSupport.slotOwner(subject, slot);
        try (Connection opened = subject.getConnectionFromSlot(slot)) {
          recordings.add(MaintNotificationsTestSupport.record(opened));
          connectedTo = routedTo;
          opens.incrementAndGet();
          notes.add("on " + MaintNotificationsTestSupport.remotePeer(opened));
          JedisShardedPubSub opening = new JedisShardedPubSub() {
            @Override
            public void onSSubscribe(String channel, int subscribedChannels) {
              if (confirmed.compareAndSet(false, true)) {
                subscriptions.incrementAndGet();
              }
            }

            @Override
            public void onSUnsubscribe(String channel, int subscribedChannels) {
              if (running && dropped.equals(channel)) {
                remainingAfterUnsubscribe = subscribedChannels;
              }
            }

            @Override
            public void onSMessage(String channel, String message) {
              if (kept.equals(channel)) {
                keptCount.incrementAndGet();
                keptAtNanos = System.nanoTime();
              } else {
                droppedCount.incrementAndGet();
                droppedAtNanos = System.nanoTime();
              }
            }
          };
          connection = opened;
          listener = opening;
          if (unsubscribeRequested) {
            opening.proceed(opened, kept);
          } else {
            opening.proceed(opened, kept, dropped);
          }
          notes.add("returned");
        } catch (RuntimeException e) {
          if (!running) {
            return;
          }
          notes.add(e.getClass().getSimpleName() + ": " + e.getMessage());
          if (!confirmed.get() && refreshAfterFailedSubscribe) {
            try {
              subject.refreshClusterTopology();
            } catch (RuntimeException refreshFailed) {
              // tried again on the next round
            }
          }
        }
        if (running) {
          sleepQuietly(RESUBSCRIBE_PAUSE_MS);
        }
      }
    }

    boolean deliveredOnBothAfter(long sinceNanos) {
      return keptCount.get() > 0 && droppedCount.get() > 0 && keptAtNanos - sinceNanos > 0
          && droppedAtNanos - sinceNanos > 0;
    }

    /** Every maintenance push read on any of this pair's connections. */
    List<ReceivedEvent> events() {
      List<ReceivedEvent> all = new ArrayList<>();
      synchronized (recordings) {
        for (ReceivedEvents recording : recordings) {
          all.addAll(recording.all());
        }
      }
      return all;
    }

    /** Closes the connection so the loop opens a new one where the client routes the slot now. */
    void reopen() {
      opensBeforeReopen = opens.get();
      notes.add("re-opening on the slot's owner");
      try {
        connection.disconnect();
      } catch (RuntimeException e) {
        // already closed
      }
    }

    /** True when no re-open was asked for, or a connection was opened since it was. */
    boolean reopened() {
      return opensBeforeReopen < 0 || opens.get() > opensBeforeReopen;
    }

    void unsubscribeDropped() {
      unsubscribeRequested = true;
      opensAtUnsubscribe = opens.get();
      notes.add("sunsubscribe " + dropped);
      try {
        listener.sunsubscribe(dropped);
      } catch (RuntimeException e) {
        notes.add("sunsubscribe failed: " + e.getClass().getSimpleName() + ": " + e.getMessage());
      }
    }

    void markSettled() {
      keptAtSettle = keptCount.get();
      droppedAtSettle = droppedCount.get();
    }

    long keptSinceSettled() {
      return keptCount.get() - keptAtSettle;
    }

    long droppedSinceSettled() {
      return droppedCount.get() - droppedAtSettle;
    }

    /** Unsubscribes from everything; closes the connection when that is not answered. */
    void stop() {
      running = false;
      try {
        JedisShardedPubSub current = listener;
        if (current != null && current.isSubscribed()) {
          current.sunsubscribe();
        }
      } catch (RuntimeException e) {
        // the connection is already gone
      }
      join(UNSUBSCRIBE_GRACE_MS);
      Connection current = connection;
      if (thread.isAlive() && current != null) {
        closedAtStop = true;
        try {
          current.disconnect();
        } catch (RuntimeException e) {
          // already closed
        }
        join(STOP_TIMEOUT_MS);
      }
      if (thread.isAlive()) {
        stuckIn = Arrays.stream(thread.getStackTrace()).limit(8).map(StackTraceElement::toString)
            .collect(Collectors.joining(" < "));
      }
    }

    private void join(long millis) {
      try {
        thread.join(millis);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }

    @Override
    public String toString() {
      return "slot " + slot + " [" + kept + ", " + dropped + "]: " + keptCount.get() + " kept / "
          + droppedCount.get() + " dropped received, " + subscriptions.get()
          + " subscription(s) on " + opens.get() + " connection(s), now on " + connectedTo
          + ", partial unsubscribe left " + remainingAfterUnsubscribe + ", since settle "
          + keptSinceSettled() + " kept / " + droppedSinceSettled() + " dropped, notes " + notes
          + (closedAtStop ? ", closed at stop" : "")
          + (stuckIn == null ? "" : ", STUCK in " + stuckIn);
    }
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
