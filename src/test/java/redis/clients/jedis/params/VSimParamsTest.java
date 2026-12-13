package redis.clients.jedis.params;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;

import redis.clients.jedis.CommandArguments;
import redis.clients.jedis.Protocol;
import redis.clients.jedis.args.Rawable;
import redis.clients.jedis.util.SafeEncoder;

public class VSimParamsTest {

  private static List<String> toStrings(CommandArguments args) {
    List<String> out = new ArrayList<>();
    for (Rawable r : args) {
      out.add(SafeEncoder.encode(r.getRaw()));
    }
    return out;
  }

  @Test
  public void filterEfIsSentAsHyphenatedToken() {
    CommandArguments args = new CommandArguments(Protocol.Command.VSIM);
    new VSimParams().filter(".year > 2000").filterEf(500).addParams(args);

    // The server accepts only "FILTER-EF"; "FILTER_EF" is a syntax error.
    assertEquals(Arrays.asList("VSIM", "FILTER", ".year > 2000", "FILTER-EF", "500"),
      toStrings(args));
  }
}
