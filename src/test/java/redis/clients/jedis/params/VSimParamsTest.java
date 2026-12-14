package redis.clients.jedis.params;

import static org.hamcrest.MatcherAssert.assertThat;
import static redis.clients.jedis.util.CommandArgumentsMatchers.hasArguments;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import redis.clients.jedis.CommandArguments;
import redis.clients.jedis.Protocol.Command;
import redis.clients.jedis.Protocol.Keyword;
import redis.clients.jedis.args.RawableFactory;

public class VSimParamsTest {

  @Nested
  class AddParamsTests {

    @Test
    public void filterEfAddsKeywordAndValue() {
      VSimParams params = new VSimParams().filterEf(500);
      CommandArguments args = new CommandArguments(Command.VSIM);
      params.addParams(args);

      // Expected: VSIM FILTER-EF 500
      assertThat(args, hasArguments(Command.VSIM, Keyword.FILTER_EF, RawableFactory.from(500)));
    }
  }
}
