package redis.clients.jedis.csc;

import java.util.function.Supplier;

import redis.clients.jedis.CommandMetadata;
import redis.clients.jedis.util.JedisAsserts;

public class CacheConfig {

    private int maxSize;
    // the effective policy over the shared default metadata: a CacheabilityResolver (carrying
    // the user intent) unless the user provided a custom Cacheable
    private Cacheable cacheable;
    private EvictionPolicy evictionPolicy;
    private Class cacheClass;
    private Supplier<EvictionPolicy> evictionPolicySupplier;

    public int getMaxSize() {
        return maxSize;
    }

    public Cacheable getCacheable() {
        return cacheable;
    }

    /**
     * @return the configured eviction policy, or null when none was set
     * @deprecated Use {@link #getEvictionPolicySupplier()} instead; a supplier yields a fresh
     *             policy per cache instance.
     */
    @Deprecated
    public EvictionPolicy getEvictionPolicy() {
        return evictionPolicy;
    }

    /**
     * @return supplier of the eviction policy for a new cache instance; never null
     * @since 8.2
     */
    public Supplier<EvictionPolicy> getEvictionPolicySupplier() {
        return evictionPolicySupplier;
    }

    /**
     * @return the custom cache class, or null when the default cache is used
     * @deprecated Reflective cache instantiation is being phased out. Supply a {@link CacheFactory} to
     *             the client builder instead.
     */
    @Deprecated
    public Class getCacheClass() {
        return cacheClass;
    }

    public static Builder builder() {
        return new Builder();
    }

    public static class Builder {
        private final int DEFAULT_MAX_SIZE = 10000;
        private int maxSize = DEFAULT_MAX_SIZE;
        private Cacheable cacheable = DefaultCacheable.INSTANCE;
        // user intent: what the caller does not want cached among the commands the default
        // policy allows
        private Cacheable intentCacheable;
        private EvictionPolicy evictionPolicy;
        private Class cacheClass;
        private Supplier<EvictionPolicy> evictionPolicySupplier;

        public Builder maxSize(int maxSize) {
            this.maxSize = maxSize;
            return this;
        }

        public Builder evictionPolicy(EvictionPolicy policy) {
            this.evictionPolicy = policy;
            return this;
        }

        /**
         * Sets a supplier invoked once per cache instance to create its eviction policy. Takes
         * precedence over {@link #evictionPolicy(EvictionPolicy)} when both are set.
         * @param supplier eviction policy supplier; must not be null
         * @return this builder
         * @since 8.2
         */
        public Builder evictionPolicySupplier(Supplier<EvictionPolicy> supplier) {
            JedisAsserts.notNull(supplier, "supplier cannot be null");
            this.evictionPolicySupplier = supplier;
            return this;
        }

        /**
         * Replaces the default policy with the given one, which then alone decides every command.
         * Cannot be combined with {@link #intent(Cacheable)}.
         * @param cacheable the policy to apply
         * @return this builder
         * @deprecated Provide the intent with {@link #intent(Cacheable)} instead, or introduce a
         *             {@link CommandMetadata} override through the client builder's
         *             {@code commandMetadataResolver(...)} method to change the eligibility of a
         *             command. A policy given here alone decides, and can also allow commands
         *             that are unsafe to cache.
         */
        @Deprecated
        public Builder cacheable(Cacheable cacheable) {
            this.cacheable = cacheable;
            return this;
        }

        /**
         * Sets the intent of the caller: a {@link Cacheable} that tells which command invocations
         * the caller wants cached. The given policy is consulted only for commands the default
         * policy allows; an invocation it reports as not cacheable is not cached. It can only
         * narrow the cached set: a command the default policy denies stays not cacheable whatever
         * the given policy returns. Cannot be combined with {@link #cacheable(Cacheable)}.
         * @param intent decides which eligible invocations stay cacheable; must not be null
         * @return this builder
         * @since 8.2
         */
        public Builder intent(Cacheable intent) {
            JedisAsserts.notNull(intent, "intent cannot be null");
            this.intentCacheable = intent;
            return this;
        }

        /**
         * @param cacheClass a {@link Cache} implementation instantiated reflectively through its
         *            {@code (int, EvictionPolicy)} or {@code (int, EvictionPolicy, Cacheable)}
         *            constructor
         * @return this builder
         * @deprecated Reflective cache instantiation is being phased out. Supply a {@link CacheFactory} 
         *          to the client builder instead.
         */
        @Deprecated
        public Builder cacheClass(Class cacheClass) {
            this.cacheClass = cacheClass;
            return this;
        }

        public CacheConfig build() {
            CacheConfig cacheConfig = new CacheConfig();
            cacheConfig.maxSize = this.maxSize;
            if (this.cacheable != null && this.cacheable.getClass() == DefaultCacheable.class) {
                // no user customization: the metadata-derived policy decides
                cacheConfig.cacheable = CacheabilityResolver.defaultResolver()
                        .withIntent(this.intentCacheable);
            } else {
                JedisAsserts.isTrue(intentCacheable == null,
                    "Cannot provide both a custom Cacheable and an intent. Pick either the custom Cacheable or the intent.");
                // for now a user-provided Cacheable decides alone, to avoid a behavioural
                // breaking change in a minor release; the resolver only reports where they diverge
                if (this.cacheable != null) {
                    cacheConfig.cacheable = new CustomCacheablePolicy(this.cacheable,
                            CacheabilityResolver.defaultResolver());
                }
            }
            cacheConfig.evictionPolicy = this.evictionPolicy;
            if (evictionPolicySupplier != null) {
                cacheConfig.evictionPolicySupplier = evictionPolicySupplier;
            } else {
                cacheConfig.evictionPolicySupplier = cacheConfig.evictionPolicy == null
                        ? () -> new LRUEviction(cacheConfig.maxSize)
                        : () -> cacheConfig.evictionPolicy;
            }
            cacheConfig.cacheClass = this.cacheClass;
            return cacheConfig;
        }

    }
}