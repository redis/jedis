package redis.clients.jedis.timeseries;

import static org.hamcrest.MatcherAssert.assertThat;
import static redis.clients.jedis.timeseries.TimeSeriesProtocol.TimeSeriesKeyword.SELECTED_LABELS;
import static redis.clients.jedis.util.CommandArgumentsMatchers.hasArguments;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import redis.clients.jedis.CommandArguments;
import redis.clients.jedis.args.RawableFactory;
import redis.clients.jedis.timeseries.TimeSeriesProtocol.TimeSeriesCommand;

public class TSMGetParamsTest {

  @Nested
  class AddParamsTests {

    @Test
    public void emptySelectedLabelsAreOmitted() {
      TSMGetParams params = TSMGetParams.multiGetParams().selectedLabels();
      CommandArguments args = new CommandArguments(TimeSeriesCommand.MGET);
      params.addParams(args);

      // Expected: TS.MGET (no SELECTED_LABELS)
      assertThat(args, hasArguments(TimeSeriesCommand.MGET));
    }

    @Test
    public void selectedLabelsAreEmittedInOrder() {
      TSMGetParams params = TSMGetParams.multiGetParams().selectedLabels("a", "b");
      CommandArguments args = new CommandArguments(TimeSeriesCommand.MGET);
      params.addParams(args);

      // Expected: TS.MGET SELECTED_LABELS a b
      assertThat(args, hasArguments(TimeSeriesCommand.MGET, SELECTED_LABELS,
        RawableFactory.from("a"), RawableFactory.from("b")));
    }
  }
}
