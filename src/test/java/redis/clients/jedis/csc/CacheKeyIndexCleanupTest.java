package redis.clients.jedis.csc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Collections;
import java.util.Map;

import org.junit.jupiter.api.Test;

import redis.clients.jedis.BuilderFactory;
import redis.clients.jedis.CommandArguments;
import redis.clients.jedis.CommandObject;
import redis.clients.jedis.Protocol.Command;
import redis.clients.jedis.util.ReflectionTestUtil;

/**
 * The Redis key to cache key index of {@link AbstractCache} must not outlive the cached entries.
 */
public class CacheKeyIndexCleanupTest {

  @Test
  public void evictionRemovesRedisKeyFromIndex() {
    Cache cache = new TestCache(10, new LRUEviction(10));

    for (int i = 0; i < 1000; i++) {
      put(cache, get("key:" + i));
    }

    assertEquals(10, cache.getSize());
    assertEquals(10, index(cache).size());
  }

  @Test
  public void deleteRemovesRedisKeyFromIndex() {
    Cache cache = new TestCache();
    CacheKey<?> cacheKey = put(cache, get("foo"));

    assertTrue(cache.delete(cacheKey));

    assertTrue(index(cache).isEmpty());
  }

  @Test
  public void deleteKeepsIndexOfOtherCommandsOnSameKey() {
    Cache cache = new TestCache();
    CacheKey<?> get = put(cache, get("foo"));
    CacheKey<?> mget = put(cache, mget("foo", "bar"));

    cache.delete(get);

    assertEquals(2, index(cache).size());
    cache.deleteByRedisKey("foo");
    assertFalse(cache.hasCacheKey(mget));
    assertTrue(index(cache).isEmpty());
  }

  @Test
  public void invalidationRemovesMultiKeyCommandFromIndexOfItsOtherKeys() {
    Cache cache = new TestCache();
    CacheKey<?> mget = put(cache, mget("foo", "bar", "foo"));

    assertEquals(Collections.singletonList(mget), cache.deleteByRedisKey("foo"));

    assertTrue(index(cache).isEmpty());
  }

  @Test
  public void invalidationKeepsIndexOfOtherCommandsOnSharedKey() {
    Cache cache = new TestCache();
    put(cache, mget("foo", "bar"));
    CacheKey<?> bar = put(cache, get("bar"));

    cache.deleteByRedisKey("foo");

    assertTrue(cache.hasCacheKey(bar));
    assertEquals(Collections.singletonList(bar), cache.deleteByRedisKey("bar"));
    assertTrue(index(cache).isEmpty());
  }

  private static CacheKey<?> get(String key) {
    return new CacheKey<>(
        new CommandObject<>(new CommandArguments(Command.GET).key(key), BuilderFactory.STRING));
  }

  private static CacheKey<?> mget(String... keys) {
    return new CacheKey<>(new CommandObject<>(
        new CommandArguments(Command.MGET).keys((Object[]) keys), BuilderFactory.STRING_LIST));
  }

  private static CacheKey<?> put(Cache cache, CacheKey<?> cacheKey) {
    cache.set(cacheKey, new CacheEntry<>((CacheKey) cacheKey, "value", null));
    return cacheKey;
  }

  private static Map<?, ?> index(Cache cache) {
    return ReflectionTestUtil.getField(cache, "redisKeysToCacheKeys");
  }
}
