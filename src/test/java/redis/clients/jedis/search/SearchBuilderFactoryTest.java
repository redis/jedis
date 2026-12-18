package redis.clients.jedis.search;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.ByteArrayInputStream;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.Map;
import org.junit.jupiter.api.Test;
import redis.clients.jedis.Protocol;
import redis.clients.jedis.util.RedisInputStream;
import redis.clients.jedis.util.SafeEncoder;

public class SearchBuilderFactoryTest {

  private static Object parse(String resp) {
    return Protocol.read(new RedisInputStream(new ByteArrayInputStream(SafeEncoder.encode(resp))));
  }

  // FT.SPELLCHECK orders the suggestions of a term by descending score.
  private static final String RESP2_SPELLCHECK = "*1\r\n*3\r\n$4\r\nTERM\r\n$4\r\nheld\r\n*3\r\n"
      + "*2\r\n$3\r\n0.6\r\n$5\r\nhello\r\n*2\r\n$3\r\n0.3\r\n$4\r\nhelp\r\n"
      + "*2\r\n$3\r\n0.1\r\n$4\r\nhell\r\n";

  private static final String RESP3_SPELLCHECK = "%1\r\n$7\r\nresults\r\n%1\r\n$4\r\nheld\r\n*3\r\n"
      + "%1\r\n$5\r\nhello\r\n,0.6\r\n%1\r\n$4\r\nhelp\r\n,0.3\r\n%1\r\n$4\r\nhell\r\n,0.1\r\n";

  @Test
  public void spellCheckResp2KeepsSuggestionOrder() {
    Map<String, Map<String, Double>> result = SearchBuilderFactory.SEARCH_SPELLCHECK_RESPONSE
        .build(parse(RESP2_SPELLCHECK));
    assertEquals(Arrays.asList("hello", "help", "hell"),
      new ArrayList<>(result.get("held").keySet()));
  }

  @Test
  public void spellCheckResp3KeepsSuggestionOrder() {
    Map<String, Map<String, Double>> result = SearchBuilderFactory.SEARCH_SPELLCHECK_RESPONSE
        .build(parse(RESP3_SPELLCHECK));
    assertEquals(Arrays.asList("hello", "help", "hell"),
      new ArrayList<>(result.get("held").keySet()));
    assertEquals(0.6, result.get("held").get("hello"), 0.0);
  }
}
