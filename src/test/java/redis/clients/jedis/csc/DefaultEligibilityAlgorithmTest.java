package redis.clients.jedis.csc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import redis.clients.jedis.CommandArguments;
import redis.clients.jedis.CommandMetadata;
import redis.clients.jedis.Protocol.Command;

/**
 * The verdicts the built-in algorithm keeps: one per metadata record, by the record itself. The
 * rules it applies are covered rule by rule in {@link CacheabilityResolverTest}.
 */
public class DefaultEligibilityAlgorithmTest {

  private static final CommandArguments GET = new CommandArguments(Command.GET).key("k");

  private static CommandMetadata cacheableRead(String name) {
    return CommandMetadata.builder(name).flags("readonly").keyPositions(1, 1, 1).build();
  }

  @Test
  public void verdictIsKeptPerRecord() {
    DefaultEligibilityAlgorithm algorithm = new DefaultEligibilityAlgorithm();
    CommandMetadata read = cacheableRead("GET");
    CommandMetadata write = CommandMetadata.builder("SET").flags("write").keyPositions(1, 1, 1)
        .build();

    for (int i = 0; i < 3; i++) {
      assertTrue(algorithm.isEligible(read, GET));
      assertFalse(algorithm.isEligible(write, GET));
    }
    assertEquals(2, algorithm.keptVerdicts());
  }

  @Test
  public void verdictBelongsToTheRecordNotToItsContent() {
    DefaultEligibilityAlgorithm algorithm = new DefaultEligibilityAlgorithm();
    CommandMetadata read = cacheableRead("GET");

    assertTrue(algorithm.isEligible(read, GET));
    // an equal record is another record: judged, and kept, on its own
    assertTrue(algorithm.isEligible(read.toBuilder().build(), GET));
    assertEquals(2, algorithm.keptVerdicts());
    // a record replacing the first one gets its own verdict
    assertFalse(algorithm.isEligible(read.toBuilder().tips("dont_cache").build(), GET));
    assertEquals(3, algorithm.keptVerdicts());
  }

  @Test
  public void invocationPlaysNoPartInTheVerdict() {
    DefaultEligibilityAlgorithm algorithm = new DefaultEligibilityAlgorithm();
    CommandMetadata read = cacheableRead("GET");

    assertTrue(algorithm.isEligible(read, GET));
    assertTrue(algorithm.isEligible(read, new CommandArguments(Command.SET).key("other").add("v")));
    assertEquals(1, algorithm.keptVerdicts());
  }

  @Test
  public void keptVerdictsAreBounded() {
    DefaultEligibilityAlgorithm algorithm = new DefaultEligibilityAlgorithm();
    CommandMetadata read = cacheableRead("GET");

    for (int i = 0; i <= DefaultEligibilityAlgorithm.MAX_KEPT_VERDICTS; i++) {
      assertTrue(algorithm.isEligible(read.toBuilder().build(), GET));
    }
    assertTrue(algorithm.keptVerdicts() <= DefaultEligibilityAlgorithm.MAX_KEPT_VERDICTS);
    // still judged correctly after the kept verdicts were dropped
    assertTrue(algorithm.isEligible(read, GET));
    assertFalse(algorithm.isEligible(read.toBuilder().tips("dont_cache").build(), GET));
  }
}
