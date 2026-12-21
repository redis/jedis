package redis.clients.jedis.scenario;

import static org.awaitility.Awaitility.await;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

import org.awaitility.core.ConditionTimeoutException;

import redis.clients.jedis.JedisPubSub;
import redis.clients.jedis.JedisShardedPubSub;

/**
 * Pub/sub counterpart of {@link TrafficRunner}: one publisher sending numbered messages to every
 * channel at a fixed rate, and subscribers that each hold one blocking subscription on their own
 * thread. Jedis does not re-subscribe by itself, so the runner does what an application would: when
 * a subscription ends it opens a new one, and records how the old one ended and how long the new
 * one took. Per subscriber it tracks delivery gaps and ordering from the message numbers.
 */
final class PubSubRunner {

  private static final long PUBLISH_INTERVAL_MS = 50;
  private static final long RESUBSCRIBE_PAUSE_MS = 200;
  private static final long SUBSCRIBED_TIMEOUT_SECONDS = 30;
  private static final long STOP_TIMEOUT_MS = 10_000;
  /** From the unsubscribe sent at stop to closing the connection of a subscriber still reading. */
  private static final long UNSUBSCRIBE_GRACE_MS = 3_000;
  private static final long POLL_INTERVAL_MS = 50;

  /** Sends one message; classic {@code publish} or sharded {@code spublish} of any client. */
  interface Publisher {
    void publish(String channel, String message);
  }

  /** Opens a blocking subscription with the attempt's listener; returns or throws when it ends. */
  interface Opener {
    void open(Attempt attempt);
  }

  private final Publisher publisher;
  private final List<Subscriber> subscribers = new ArrayList<>();
  private final Map<String, AtomicLong> nextSeq = new LinkedHashMap<>();
  private final AtomicLong publishErrors = new AtomicLong();
  private Thread publisherThread;
  private volatile boolean running = true;

  PubSubRunner(Publisher publisher) {
    this.publisher = publisher;
  }

  /**
   * Adds a subscriber on {@code channel}. {@code first} opens its initial subscription (e.g. on a
   * connection to one chosen node), {@code again} every later one, the way the application would
   * re-subscribe through the client.
   */
  Subscriber addSubscriber(String name, String channel, Opener first, Opener again) {
    Subscriber subscriber = new Subscriber(name, channel, first, again);
    subscribers.add(subscriber);
    nextSeq.putIfAbsent(channel, new AtomicLong());
    return subscriber;
  }

  /** Starts the subscribers, waits until each is subscribed, then starts publishing. */
  void start() {
    for (Subscriber subscriber : subscribers) {
      subscriber.thread.start();
    }
    await().atMost(SUBSCRIBED_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .pollInterval(POLL_INTERVAL_MS, TimeUnit.MILLISECONDS)
        .until(() -> subscribers.stream().allMatch(s -> s.subscriptions.get() > 0));
    publisherThread = new Thread(this::publishLoop, "pubsub-publisher");
    publisherThread.setDaemon(true);
    publisherThread.start();
  }

  private void publishLoop() {
    while (running) {
      for (Map.Entry<String, AtomicLong> channel : nextSeq.entrySet()) {
        try {
          publisher.publish(channel.getKey(), Long.toString(channel.getValue().get()));
          channel.getValue().incrementAndGet();
        } catch (RuntimeException e) {
          // the same number is sent again on the next round; a subscriber skips a repeat
          publishErrors.incrementAndGet();
        }
      }
      sleep(PUBLISH_INTERVAL_MS);
    }
  }

  /**
   * Waits until every subscriber has received a message after {@code sinceNanos}, and returns the
   * subscribers that had not within {@code timeoutMillis}: a subscription that hung or never came
   * back.
   */
  List<Subscriber> awaitDeliveredAfter(long sinceNanos, long timeoutMillis) {
    try {
      await().atMost(timeoutMillis, TimeUnit.MILLISECONDS)
          .pollInterval(POLL_INTERVAL_MS, TimeUnit.MILLISECONDS)
          .until(() -> lagging(sinceNanos).isEmpty());
    } catch (ConditionTimeoutException e) {
      // reported through the return value
    }
    return lagging(sinceNanos);
  }

  private List<Subscriber> lagging(long sinceNanos) {
    List<Subscriber> lagging = new ArrayList<>();
    for (Subscriber subscriber : subscribers) {
      if (subscriber.received.get() == 0 || subscriber.lastReceivedAtNanos - sinceNanos <= 0) {
        lagging.add(subscriber);
      }
    }
    return lagging;
  }

  /**
   * Stops publishing and ends every subscription. Each is asked to unsubscribe first; a subscribed
   * one whose thread has not ended {@link #UNSUBSCRIBE_GRACE_MS} later never got the reply (Jedis
   * reads with no timeout while subscribed), so its connection is closed instead, when the opener
   * gave a way to ({@link Attempt#closeWith}), and it is flagged
   * {@link Subscriber#unsubscribeUnanswered}. A thread alive even after that is flagged
   * {@link Subscriber#stuck} and left behind as a daemon.
   */
  void stop() {
    running = false;
    join(publisherThread, STOP_TIMEOUT_MS);
    for (Subscriber subscriber : subscribers) {
      Attempt attempt = subscriber.current;
      if (attempt != null) {
        attempt.cancel();
      }
    }
    long graceEndsAt = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(UNSUBSCRIBE_GRACE_MS);
    for (Subscriber subscriber : subscribers) {
      join(subscriber.thread,
        Math.max(1, TimeUnit.NANOSECONDS.toMillis(graceEndsAt - System.nanoTime())));
    }
    for (Subscriber subscriber : subscribers) {
      Attempt attempt = subscriber.current;
      if (subscriber.thread.isAlive() && attempt != null && attempt.subscribed
          && attempt.closer != null) {
        subscriber.unsubscribeUnanswered = true;
        attempt.close();
      }
    }
    for (Subscriber subscriber : subscribers) {
      join(subscriber.thread, STOP_TIMEOUT_MS);
      if (subscriber.thread.isAlive()) {
        subscriber.stuckIn = Arrays.stream(subscriber.thread.getStackTrace()).limit(8)
            .map(StackTraceElement::toString).collect(Collectors.joining(" < "));
      }
    }
  }

  private static void join(Thread thread, long timeoutMillis) {
    if (thread == null) {
      return;
    }
    try {
      thread.join(timeoutMillis);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  List<Subscriber> subscribers() {
    return new ArrayList<>(subscribers);
  }

  /** False once {@link #stop()} was called. */
  boolean isRunning() {
    return running;
  }

  String summary() {
    StringBuilder summary = new StringBuilder("publish errors: " + publishErrors.get());
    for (Subscriber subscriber : subscribers) {
      summary.append("; ").append(subscriber);
    }
    return summary.toString();
  }

  private static void sleep(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  /** One subscription that had been established and then ended while the runner was running. */
  static final class Termination {
    final long atNanos = System.nanoTime();
    /** What the blocking call threw, or null when it returned (the server unsubscribed it). */
    final Throwable error;
    /** Attempts until subscribed again, the successful one included; 0 while not yet. */
    volatile int attemptsToResubscribe;
    /** Time from the end of the subscription to the next one; -1 while not yet. */
    volatile long resubscribedAfterMillis = -1;

    Termination(Throwable error) {
      this.error = error;
    }

    boolean resubscribed() {
      return resubscribedAfterMillis >= 0;
    }

    @Override
    public String toString() {
      return (error == null ? "returned"
          : error.getClass().getSimpleName() + ": " + error.getMessage())
          + (resubscribed()
              ? ", resubscribed after " + resubscribedAfterMillis + " ms in "
                  + attemptsToResubscribe + " attempt(s)"
              : ", not resubscribed");
    }
  }

  /** Message numbers {@code from..to} a subscriber never received. */
  static final class Gap {
    final long from;
    final long to;

    Gap(long from, long to) {
      this.from = from;
      this.to = to;
    }

    @Override
    public String toString() {
      return from + ".." + to;
    }
  }

  /** One try at subscribing; hands the opener a fresh listener bound to its subscriber. */
  final class Attempt {
    private final Subscriber subscriber;
    private volatile boolean subscribed;
    private volatile JedisPubSub classic;
    private volatile JedisShardedPubSub sharded;
    private volatile Runnable closer;

    private Attempt(Subscriber subscriber) {
      this.subscriber = subscriber;
    }

    /**
     * How to end this subscription when it does not end on an unsubscribe: closing its connection,
     * which is what makes the blocked read return.
     */
    void closeWith(Runnable closer) {
      this.closer = closer;
    }

    private void close() {
      try {
        closer.run();
      } catch (RuntimeException e) {
        // already closed
      }
    }

    String channel() {
      return subscriber.channel;
    }

    /** Records a detail of this attempt, e.g. the node it connected to, for the summary. */
    void note(String detail) {
      subscriber.notes.add(detail);
    }

    /** Whether the server confirmed this attempt's subscription. */
    boolean subscribed() {
      return subscribed;
    }

    /** The listener for a classic {@code SUBSCRIBE}. */
    JedisPubSub classic() {
      classic = new JedisPubSub() {
        @Override
        public void onSubscribe(String channel, int subscribedChannels) {
          confirmed();
        }

        @Override
        public void onMessage(String channel, String message) {
          subscriber.received(message);
        }
      };
      return classic;
    }

    /** The listener for a sharded {@code SSUBSCRIBE}. */
    JedisShardedPubSub sharded() {
      sharded = new JedisShardedPubSub() {
        @Override
        public void onSSubscribe(String channel, int subscribedChannels) {
          confirmed();
        }

        @Override
        public void onSMessage(String channel, String message) {
          subscriber.received(message);
        }
      };
      return sharded;
    }

    private void confirmed() {
      subscribed = true;
      subscriber.subscribed();
    }

    private void cancel() {
      try {
        if (classic != null && classic.isSubscribed()) {
          classic.unsubscribe();
        }
        if (sharded != null && sharded.isSubscribed()) {
          sharded.sunsubscribe();
        }
      } catch (RuntimeException e) {
        // the connection is already gone; the subscriber thread sees the same failure
      }
    }
  }

  final class Subscriber {
    final String name;
    final String channel;
    private final Opener first;
    private final Opener again;
    private final Thread thread;
    private final AtomicInteger subscriptions = new AtomicInteger();
    private final AtomicLong received = new AtomicLong();
    private final AtomicLong outOfOrder = new AtomicLong();
    private final List<Termination> terminations = Collections.synchronizedList(new ArrayList<>());
    private final List<Gap> gaps = Collections.synchronizedList(new ArrayList<>());
    /** Subscribe attempts that failed before the server confirmed them, by error signature. */
    private final List<String> failedAttempts = Collections.synchronizedList(new ArrayList<>());
    private volatile Attempt current;
    private volatile Termination pending;
    private volatile int attemptsSinceTermination;
    private volatile long lastSeq = -1;
    private volatile long lastReceivedAtNanos;
    /** Free-form details the openers recorded, in order. */
    private final List<String> notes = Collections.synchronizedList(new ArrayList<>());
    /** Where the thread was blocked when it did not end at stop; null when it ended. */
    private volatile String stuckIn;
    private volatile boolean unsubscribeUnanswered;

    private Subscriber(String name, String channel, Opener first, Opener again) {
      this.name = name;
      this.channel = channel;
      this.first = first;
      this.again = again;
      this.thread = new Thread(this::loop, "pubsub-" + name);
      this.thread.setDaemon(true);
    }

    private void loop() {
      while (running) {
        Attempt attempt = new Attempt(this);
        current = attempt;
        attemptsSinceTermination++;
        Throwable error = null;
        try {
          (subscriptions.get() == 0 ? first : again).open(attempt);
        } catch (Throwable t) {
          error = t;
        }
        if (!running) {
          return;
        }
        if (attempt.subscribed) {
          Termination termination = new Termination(error);
          terminations.add(termination);
          pending = termination;
          attemptsSinceTermination = 0;
        } else {
          failedAttempts.add(error == null ? "returned without subscribing"
              : error.getClass().getSimpleName() + ": " + error.getMessage());
        }
        sleep(RESUBSCRIBE_PAUSE_MS);
      }
    }

    private void subscribed() {
      subscriptions.incrementAndGet();
      Termination termination = pending;
      if (termination != null) {
        termination.attemptsToResubscribe = attemptsSinceTermination;
        termination.resubscribedAfterMillis = TimeUnit.NANOSECONDS
            .toMillis(System.nanoTime() - termination.atNanos);
        pending = null;
      }
    }

    private void received(String message) {
      long seq = Long.parseLong(message);
      long last = lastSeq;
      received.incrementAndGet();
      lastReceivedAtNanos = System.nanoTime();
      if (last < 0 || seq == last) {
        // the first message sets the baseline; a repeat is a publish retried after an error
      } else if (seq < last) {
        outOfOrder.incrementAndGet();
        return;
      } else if (seq > last + 1) {
        gaps.add(new Gap(last + 1, seq - 1));
      }
      lastSeq = seq;
    }

    /** Subscriptions that ended while the runner was running, in order. */
    List<Termination> terminations() {
      return new ArrayList<>(terminations);
    }

    List<Gap> gaps() {
      return new ArrayList<>(gaps);
    }

    List<String> failedAttempts() {
      return new ArrayList<>(failedAttempts);
    }

    long outOfOrder() {
      return outOfOrder.get();
    }

    long received() {
      return received.get();
    }

    /** True when the subscriber's thread did not end at {@link PubSubRunner#stop()}. */
    boolean stuck() {
      return stuckIn != null;
    }

    /**
     * True when the subscription did not end on the unsubscribe sent at {@link PubSubRunner#stop()}
     * and its connection had to be closed.
     */
    boolean unsubscribeUnanswered() {
      return unsubscribeUnanswered;
    }

    @Override
    public String toString() {
      return name + " [" + channel + "]: " + received.get() + " received, " + subscriptions.get()
          + " subscription(s), ended " + terminations + ", gaps " + gaps + ", out of order "
          + outOfOrder.get() + ", failed attempts " + failedAttempts + ", notes " + notes
          + (unsubscribeUnanswered ? ", unsubscribe unanswered, connection closed" : "")
          + (stuckIn == null ? "" : ", STUCK in " + stuckIn);
    }
  }
}
