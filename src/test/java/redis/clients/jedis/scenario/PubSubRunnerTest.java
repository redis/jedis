package redis.clients.jedis.scenario;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import redis.clients.jedis.JedisPubSub;
import redis.clients.jedis.exceptions.JedisConnectionException;
import redis.clients.jedis.exceptions.JedisDataException;
import redis.clients.jedis.scenario.PubSubRunner.Subscriber;
import redis.clients.jedis.scenario.PubSubRunner.Termination;

/**
 * The accounting of {@link PubSubRunner} against an in-memory broker, no Redis involved: the
 * scenario tests draw their conclusions from it, so it has to be right on its own.
 */
public class PubSubRunnerTest {

  private static final long TIMEOUT_MS = 5_000;

  /** Delivers a published message to every listener currently subscribed. */
  private final List<JedisPubSub> listeners = new CopyOnWriteArrayList<>();
  private final AtomicBoolean brokerUp = new AtomicBoolean(true);
  private final AtomicBoolean dropSubscriptions = new AtomicBoolean();
  private final AtomicBoolean dropLost = new AtomicBoolean();
  private final PubSubRunner runner = new PubSubRunner((channel, message) -> {
    for (JedisPubSub listener : listeners) {
      listener.onMessage(channel, message);
    }
  });

  @AfterEach
  void stop() {
    runner.stop();
  }

  /** A subscription that lasts until the broker drops it (throws) or the runner stops (returns). */
  private void subscribe(PubSubRunner.Attempt attempt) {
    if (!brokerUp.get()) {
      throw new JedisConnectionException("Connection refused");
    }
    JedisPubSub listener = attempt.classic();
    listener.onSubscribe(attempt.channel(), 1);
    listeners.add(listener);
    try {
      while (runner.isRunning()) {
        if (dropSubscriptions.get()) {
          throw new JedisConnectionException("Unexpected end of stream.");
        }
        sleep(5);
      }
    } finally {
      listeners.remove(listener);
    }
  }

  @Test
  @Timeout(30)
  void anUninterruptedSubscriptionHasNoGapAndNoTermination() {
    Subscriber subscriber = runner.addSubscriber("steady", "ch", this::subscribe, this::subscribe);
    runner.start();

    assertTrue(runner.awaitDeliveredAfter(System.nanoTime(), TIMEOUT_MS).isEmpty());
    runner.stop();

    assertTrue(subscriber.received() > 0);
    assertTrue(subscriber.terminations().isEmpty(), subscriber.toString());
    assertTrue(subscriber.gaps().isEmpty(), subscriber.toString());
    assertEquals(0, subscriber.outOfOrder());
    assertFalse(subscriber.stuck());
  }

  @Test
  @Timeout(30)
  void aDroppedSubscriptionIsRecordedAndReplacedThroughTheSecondOpener() {
    AtomicInteger reopened = new AtomicInteger();
    Subscriber subscriber = runner.addSubscriber("dropped", "ch", this::subscribe, attempt -> {
      reopened.incrementAndGet();
      subscribe(attempt);
    });
    runner.start();
    assertTrue(runner.awaitDeliveredAfter(System.nanoTime(), TIMEOUT_MS).isEmpty());

    // the broker drops the subscription and refuses new ones for a while
    brokerUp.set(false);
    dropSubscriptions.set(true);
    sleep(700);
    dropSubscriptions.set(false);
    brokerUp.set(true);

    assertTrue(runner.awaitDeliveredAfter(System.nanoTime(), TIMEOUT_MS).isEmpty(),
      "delivery did not resume: " + subscriber);
    runner.stop();

    List<Termination> terminations = subscriber.terminations();
    assertEquals(1, terminations.size(), subscriber.toString());
    Termination termination = terminations.get(0);
    assertTrue(termination.error instanceof JedisConnectionException, subscriber.toString());
    assertTrue(termination.resubscribed(), subscriber.toString());
    assertTrue(termination.attemptsToResubscribe > 1,
      "refused attempts are counted: " + subscriber);
    assertEquals(termination.attemptsToResubscribe, reopened.get());
    assertEquals(termination.attemptsToResubscribe - 1, subscriber.failedAttempts().size());
    assertEquals(1, subscriber.gaps().size(), "messages published while down: " + subscriber);
    assertEquals(0, subscriber.outOfOrder());
  }

  @Test
  @Timeout(30)
  void aSubscriberThatNeverComesBackIsReportedAsLagging() {
    Subscriber steady = runner.addSubscriber("steady", "a", this::subscribe, this::subscribe);
    Subscriber lost = runner.addSubscriber("lost", "b", attempt -> {
      JedisPubSub listener = attempt.classic();
      listener.onSubscribe(attempt.channel(), 1);
      listeners.add(listener);
      while (!dropLost.get() && runner.isRunning()) {
        sleep(5);
      }
      listeners.remove(listener);
      throw new JedisConnectionException("Unexpected end of stream.");
    }, attempt -> {
      throw new JedisDataException("MOVED 1 other:1");
    });
    runner.start();
    assertTrue(runner.awaitDeliveredAfter(System.nanoTime(), TIMEOUT_MS).isEmpty());

    dropLost.set(true);
    sleep(300);
    List<Subscriber> lagging = runner.awaitDeliveredAfter(System.nanoTime(), 1_000);

    assertEquals(1, lagging.size(), lagging.toString());
    assertTrue(lagging.contains(lost));
    assertFalse(lagging.contains(steady));
    assertEquals(1, lost.terminations().size());
    assertFalse(lost.terminations().get(0).resubscribed());
    assertFalse(lost.failedAttempts().isEmpty());
  }

  @Test
  @Timeout(30)
  void aSubscriptionThatIgnoresTheUnsubscribeIsEndedByClosingItsConnection() {
    AtomicBoolean closed = new AtomicBoolean();
    PubSubRunner.Opener deaf = attempt -> {
      attempt.closeWith(() -> closed.set(true));
      JedisPubSub listener = attempt.classic();
      listener.onSubscribe(attempt.channel(), 1);
      listeners.add(listener);
      // like a read with no timeout: only the closed connection ends it
      while (!closed.get()) {
        sleep(5);
      }
      listeners.remove(listener);
      throw new JedisConnectionException("Socket closed");
    };
    Subscriber silent = runner.addSubscriber("deaf", "a", deaf, deaf);
    Subscriber steady = runner.addSubscriber("steady", "b", this::subscribe, this::subscribe);
    runner.start();
    assertTrue(runner.awaitDeliveredAfter(System.nanoTime(), TIMEOUT_MS).isEmpty());

    runner.stop();

    assertTrue(closed.get());
    assertTrue(silent.unsubscribeUnanswered(), silent.toString());
    assertFalse(silent.stuck(), silent.toString());
    assertTrue(silent.terminations().isEmpty(), "ending at stop is not a termination: " + silent);
    assertFalse(steady.unsubscribeUnanswered(), steady.toString());
  }

  private static void sleep(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
