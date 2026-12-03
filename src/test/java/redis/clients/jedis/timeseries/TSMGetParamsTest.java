package redis.clients.jedis.timeseries;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.not;
import static redis.clients.jedis.timeseries.TimeSeriesProtocol.TimeSeriesKeyword.SELECTED_LABELS;
import static redis.clients.jedis.util.CommandArgumentsMatchers.containsArguments;

import org.junit.jupiter.api.Test;
import redis.clients.jedis.CommandArguments;
import redis.clients.jedis.timeseries.TimeSeriesProtocol.TimeSeriesCommand;

public class TSMGetParamsTest {

  @Test
  public void emptySelectedLabelsAreOmitted() {
    CommandArguments args = new CommandArguments(TimeSeriesCommand.MGET);
    TSMGetParams.multiGetParams().selectedLabels().addParams(args);

    assertThat(args, not(containsArguments(SELECTED_LABELS)));
  }

  @Test
  public void selectedLabelsAreSent() {
    CommandArguments args = new CommandArguments(TimeSeriesCommand.MGET);
    TSMGetParams.multiGetParams().selectedLabels("a").addParams(args);

    assertThat(args, containsArguments(SELECTED_LABELS));
  }
}
