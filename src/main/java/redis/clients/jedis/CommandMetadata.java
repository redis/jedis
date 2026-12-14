package redis.clients.jedis;

import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import redis.clients.jedis.CommandFlagsRegistry.CommandFlag;
import redis.clients.jedis.CommandFlagsRegistry.RequestPolicy;
import redis.clients.jedis.CommandFlagsRegistry.ResponsePolicy;
import redis.clients.jedis.annots.Experimental;
import redis.clients.jedis.args.Rawable;
import redis.clients.jedis.util.JedisAsserts;

/**
 * Metadata of one Redis command, in the normalized shape of the server's {@code COMMAND} reply: its
 * name, command flags, command tips, key positions and container subcommands. Jedis derives
 * client-side caching eligibility and the cluster command flags and request/response policies from
 * these records.
 * <p>
 * Names are upper case and held as a {@link Rawable}; flags and tips are lower case, as the server
 * reports them. The record of a container command holds the records of its subcommands, each named
 * by the subcommand alone (for example {@code STREAM} in the record of {@code XINFO}). A record
 * obtained from a {@link CommandMetadataResolver} or from {@link Builder#build()} is immutable.
 * Create records with {@link #builder(String)} or {@link #builder(Rawable)}, or derive a corrected
 * copy of an existing one with {@link #toBuilder()}.
 * @since 8.2
 */
@Experimental
public final class CommandMetadata {

  private final CommandName name;
  private Set<String> flags;
  private Set<String> tips;
  private final long firstKey;
  private final long lastKey;
  private final long step;
  private final boolean hasKeyNameSpec;

  // keyed by the subcommand's name
  private Map<Rawable, CommandMetadata> subcommands = new LinkedHashMap<>();
  // the subcommands mapped against the Rawable naming them; set once this record is sealed
  private CommandMetadataIndex subcommandIndex;
  private boolean sealed;

  // the flags and the policy tips as constants, each derived on first demand and kept from then on
  private volatile EnumSet<CommandFlag> commandFlags;
  private volatile RequestPolicy requestPolicy;
  private volatile ResponsePolicy responsePolicy;

  // the text is converted to upper case, then to the name
  CommandMetadata(String name, Set<String> flags, Set<String> tips, long firstKey, long lastKey,
      long step, boolean hasKeyNameSpec) {
    this(CommandName.of(name), flags, tips, firstKey, lastKey, step, hasKeyNameSpec);
  }

  CommandMetadata(Rawable name, Set<String> flags, Set<String> tips, long firstKey, long lastKey,
      long step, boolean hasKeyNameSpec) {
    this.name = CommandName.of(name);
    this.flags = flags;
    this.tips = tips;
    this.firstKey = firstKey;
    this.lastKey = lastKey;
    this.step = step;
    this.hasKeyNameSpec = hasKeyNameSpec;
  }

  void additionalTips(String[] additionalTips) {
    Set<String> merged = new HashSet<>(tips);
    for (String tip : additionalTips) {
      merged.add(tip);
    }
    tips = merged;
  }

  // seals this record and the subcommand records below it
  void seal() {
    if (sealed) {
      return;
    }
    flags = Collections.unmodifiableSet(flags);
    tips = Collections.unmodifiableSet(tips);
    subcommands.values().forEach(CommandMetadata::seal);
    subcommands = Collections.unmodifiableMap(subcommands);
    subcommandIndex = CommandMetadataIndex.ofSubcommands(subcommands.values());
    sealed = true;
  }

  void addSubcommand(CommandMetadata subcommand) {
    subcommands.put(subcommand.getName(), subcommand);
  }

  /**
   * Returns the metadata of this container command's subcommands, each named by the subcommand
   * alone.
   * @return the subcommand records; empty when the command has no subcommands
   * @since 8.2
   */
  public Collection<CommandMetadata> getSubcommands() {
    return subcommands.values();
  }

  /**
   * Returns the metadata of one subcommand of this container command.
   * @param subcommand the subcommand, for example {@code Keyword.STREAM}; identified by its name,
   *          ignoring case
   * @return the subcommand record, or {@code null} when the command has no such subcommand
   * @since 8.2
   */
  public CommandMetadata getSubcommand(Rawable subcommand) {
    CommandMetadataIndex index = subcommandIndex;
    if (index == null) {
      // not sealed yet: subcommands can still be added, so the mapping is not kept
      index = CommandMetadataIndex.ofSubcommands(subcommands.values());
    }
    return index.get(subcommand);
  }

  /**
   * Returns the command name in upper case. The record of a container subcommand carries the name
   * of the subcommand alone, for example {@code STREAM}. Two names of the same bytes are equal, so
   * the returned name serves as a map key, and its {@code toString()} is the name as text.
   * @return the command name
   * @since 8.2
   */
  public Rawable getName() {
    return name;
  }

  /**
   * Returns the command flags in lower case, for example {@code readonly}, {@code write} or
   * {@code blocking}.
   * @return the command flags; empty when the command has none
   * @since 8.2
   */
  public Set<String> getFlags() {
    return flags;
  }

  /**
   * Returns the command tips in lower case, for example {@code nondeterministic_output},
   * {@code dont_cache} or {@code request_policy:all_shards}.
   * @return the command tips; empty when the command has none
   * @since 8.2
   */
  public Set<String> getTips() {
    return tips;
  }

  /**
   * Tells whether the command carries the given command flag.
   * @param flag the flag name in lower case, for example {@code readonly}
   * @return true if the command has the flag
   * @since 8.2
   */
  public boolean hasFlag(String flag) {
    return flags.contains(flag);
  }

  /**
   * Tells whether the command carries the given command tip.
   * @param tip the tip in lower case, for example {@code dont_cache}
   * @return true if the command has the tip
   * @since 8.2
   */
  public boolean hasTip(String tip) {
    return tips.contains(tip);
  }

  /**
   * Returns the command flags of this command as {@link CommandFlag} constants, derived from
   * {@link #getFlags()} when first asked for and kept from then on. Flags without a constant, for
   * example {@code script_runner}, are left out.
   * @return the command flags as constants, unmodifiable; empty when the command has none
   * @since 8.2
   */
  public Set<CommandFlag> getCommandFlags() {
    return Collections.unmodifiableSet(commandFlags());
  }

  // the kept set itself, shared by all callers: the command flags registry hands out an EnumSet
  EnumSet<CommandFlag> commandFlags() {
    EnumSet<CommandFlag> mapped = commandFlags;
    if (mapped == null) {
      mapped = EnumSet.noneOf(CommandFlag.class);
      for (String flag : flags) {
        CommandFlag constant = Constants.FLAGS.get(flag);
        if (constant != null) {
          mapped.add(constant);
        }
      }
      if (sealed) {
        commandFlags = mapped;
      }
    }
    return mapped;
  }

  /**
   * Returns the request policy of this command, derived from its {@code request_policy} tip when
   * first asked for and kept from then on.
   * @return the request policy; {@link RequestPolicy#DEFAULT} when the command has no such tip
   * @since 8.2
   */
  public RequestPolicy getRequestPolicy() {
    RequestPolicy policy = requestPolicy;
    if (policy == null) {
      policy = policy(Constants.REQUEST_POLICIES, RequestPolicy.DEFAULT);
      if (sealed) {
        requestPolicy = policy;
      }
    }
    return policy;
  }

  /**
   * Returns the response policy of this command, derived from its {@code response_policy} tip when
   * first asked for and kept from then on.
   * @return the response policy; {@link ResponsePolicy#DEFAULT} when the command has no such tip
   * @since 8.2
   */
  public ResponsePolicy getResponsePolicy() {
    ResponsePolicy policy = responsePolicy;
    if (policy == null) {
      policy = policy(Constants.RESPONSE_POLICIES, ResponsePolicy.DEFAULT);
      if (sealed) {
        responsePolicy = policy;
      }
    }
    return policy;
  }

  private <P> P policy(Map<String, P> policiesByTip, P defaultPolicy) {
    for (String tip : tips) {
      P policy = policiesByTip.get(tip);
      if (policy != null) {
        return policy;
      }
    }
    return defaultPolicy;
  }

  /**
   * Returns the position of the first key argument, as the {@code COMMAND} reply reports it.
   * @return the first key position; 0 when the command declares no key positions
   * @since 8.2
   */
  public long getFirstKey() {
    return firstKey;
  }

  /**
   * Returns the position of the last key argument, as the {@code COMMAND} reply reports it. A
   * negative value counts from the end of the arguments.
   * @return the last key position
   * @since 8.2
   */
  public long getLastKey() {
    return lastKey;
  }

  /**
   * Returns the distance between two consecutive key arguments, as the {@code COMMAND} reply
   * reports it.
   * @return the key step; 0 when the command declares no key positions
   * @since 8.2
   */
  public long getStep() {
    return step;
  }

  /**
   * Tells whether the command has a key specification that names a key, that is one without the
   * {@code not_key} flag. Together with the key positions this is how a command proves that it
   * takes a key.
   * @return true if a key specification of the command names a key
   * @since 8.2
   */
  public boolean hasKeyNameSpec() {
    return hasKeyNameSpec;
  }

  /**
   * Starts a metadata record for the given command, with no flags, tips, key positions or
   * subcommands.
   * @param name the command name, converted to upper case; for the record of a container subcommand
   *          the name of the subcommand alone, for example {@code STREAM}
   * @return a builder for the record
   * @throws IllegalArgumentException if the name is null or blank
   * @since 8.2
   */
  public static Builder builder(String name) {
    JedisAsserts.notNull(name, "name must not be null");
    JedisAsserts.isTrue(!name.trim().isEmpty(), "name must not be empty");
    return new Builder(CommandName.of(name.trim()));
  }

  /**
   * Starts a metadata record for the command the given {@link Rawable} names, for example
   * {@code Command.GET} or a command the application defines, with no flags, tips, key positions or
   * subcommands.
   * @param name the command, whose bytes are taken as the command name and converted to upper case;
   *          for the record of a container subcommand the subcommand alone, for example
   *          {@code Keyword.STREAM}
   * @return a builder for the record
   * @throws IllegalArgumentException if the name is null or has no bytes
   * @since 8.2
   */
  public static Builder builder(Rawable name) {
    JedisAsserts.notNull(name, "name must not be null");
    byte[] raw = name.getRaw();
    JedisAsserts.isTrue(raw != null && raw.length > 0, "name must not be empty");
    return new Builder(CommandName.of(name));
  }

  /**
   * The {@link CommandFlagsRegistry} constants by the flag and tip they stand for. Derived from the
   * enums themselves, so the mapping cannot drift when they change; collected on first use.
   */
  private static final class Constants {

    static final Map<String, CommandFlag> FLAGS = new HashMap<>(64);
    static final Map<String, RequestPolicy> REQUEST_POLICIES = new HashMap<>(16);
    static final Map<String, ResponsePolicy> RESPONSE_POLICIES = new HashMap<>(16);
    static {
      for (CommandFlag flag : CommandFlag.values()) {
        FLAGS.put(flag.name().toLowerCase(Locale.ENGLISH), flag);
      }
      for (RequestPolicy policy : RequestPolicy.values()) {
        REQUEST_POLICIES.put("request_policy:" + policy.name().toLowerCase(Locale.ENGLISH), policy);
      }
      for (ResponsePolicy policy : ResponsePolicy.values()) {
        RESPONSE_POLICIES.put("response_policy:" + policy.name().toLowerCase(Locale.ENGLISH),
          policy);
      }
    }
  }

  /**
   * Starts a metadata record that begins as a copy of this one, to derive a corrected version of an
   * existing command, for example
   * {@code resolver.resolve(new CommandArguments(GET)).toBuilder().tips("dont_cache").build()}.
   * This record is not changed.
   * @return a builder holding this record's name, flags, tips, key positions and subcommands
   * @since 8.2
   */
  public Builder toBuilder() {
    Builder builder = new Builder(name);
    builder.flags.addAll(flags);
    builder.tips.addAll(tips);
    builder.firstKey = firstKey;
    builder.lastKey = lastKey;
    builder.step = step;
    builder.hasKeyNameSpec = hasKeyNameSpec;
    builder.subcommands.putAll(subcommands);
    return builder;
  }

  /**
   * Builds an immutable {@link CommandMetadata} record. Flags and tips are trimmed and converted to
   * lower case, so they match the form the eligibility rules and the flags registry expect.
   * @since 8.2
   */
  @Experimental
  public static final class Builder {

    private final CommandName name;
    private final Set<String> flags = new HashSet<>();
    private final Set<String> tips = new HashSet<>();
    private long firstKey;
    private long lastKey;
    private long step;
    private boolean hasKeyNameSpec;
    private final Map<Rawable, CommandMetadata> subcommands = new LinkedHashMap<>();

    private Builder(CommandName name) {
      this.name = name;
    }

    /**
     * Adds command flags to the record, for example {@code readonly}.
     * @param flags the flags to add; converted to lower case
     * @return this builder
     * @throws IllegalArgumentException if the array or one of its elements is null
     * @since 8.2
     */
    public Builder flags(String... flags) {
      addNormalized(this.flags, flags, "flags");
      return this;
    }

    /**
     * Removes command flags from the record; a flag the record does not have is ignored.
     * @param flags the flags to remove; converted to lower case
     * @return this builder
     * @throws IllegalArgumentException if the array or one of its elements is null
     * @since 8.2
     */
    public Builder removeFlags(String... flags) {
      removeNormalized(this.flags, flags, "flags");
      return this;
    }

    /**
     * Adds command tips to the record, for example {@code dont_cache}.
     * @param tips the tips to add; converted to lower case
     * @return this builder
     * @throws IllegalArgumentException if the array or one of its elements is null
     * @since 8.2
     */
    public Builder tips(String... tips) {
      addNormalized(this.tips, tips, "tips");
      return this;
    }

    /**
     * Removes command tips from the record; a tip the record does not have is ignored.
     * @param tips the tips to remove; converted to lower case
     * @return this builder
     * @throws IllegalArgumentException if the array or one of its elements is null
     * @since 8.2
     */
    public Builder removeTips(String... tips) {
      removeNormalized(this.tips, tips, "tips");
      return this;
    }

    /**
     * Sets where the key arguments are, in the form the {@code COMMAND} reply uses. A command with
     * a first key position and a step above zero is treated as taking a key.
     * @param firstKey position of the first key argument; 0 for none
     * @param lastKey position of the last key argument; negative values count from the end
     * @param step distance between two consecutive key arguments; 0 for none
     * @return this builder
     * @since 8.2
     */
    public Builder keyPositions(long firstKey, long lastKey, long step) {
      this.firstKey = firstKey;
      this.lastKey = lastKey;
      this.step = step;
      return this;
    }

    /**
     * Sets whether the command has a key specification that names a key, that is one without the
     * {@code not_key} flag. A command for which this is true is treated as taking a key.
     * @param hasKeyNameSpec true if a key specification of the command names a key
     * @return this builder
     * @since 8.2
     */
    public Builder keyNameSpec(boolean hasKeyNameSpec) {
      this.hasKeyNameSpec = hasKeyNameSpec;
      return this;
    }

    /**
     * Adds the metadata of a subcommand of this container command. A subcommand added earlier under
     * the same name is replaced.
     * @param subcommand the subcommand record, named by the subcommand alone, for example
     *          {@code STREAM}
     * @return this builder
     * @throws IllegalArgumentException if the record is null
     * @since 8.2
     */
    public Builder subcommand(CommandMetadata subcommand) {
      JedisAsserts.notNull(subcommand, "subcommand must not be null");
      subcommands.put(subcommand.getName(), subcommand);
      return this;
    }

    /**
     * Creates the immutable metadata record from the values set on this builder.
     * @return the metadata record
     * @since 8.2
     */
    public CommandMetadata build() {
      CommandMetadata metadata = new CommandMetadata(name, new HashSet<>(flags),
          new HashSet<>(tips), firstKey, lastKey, step, hasKeyNameSpec);
      subcommands.values().forEach(metadata::addSubcommand);
      metadata.seal();
      return metadata;
    }

    private static void addNormalized(Set<String> target, String[] values, String what) {
      target.addAll(normalize(values, what));
    }

    private static void removeNormalized(Set<String> target, String[] values, String what) {
      target.removeAll(normalize(values, what));
    }

    private static Set<String> normalize(String[] values, String what) {
      JedisAsserts.notNull(values, what + " must not be null");
      Set<String> normalized = new HashSet<>();
      for (String value : Arrays.asList(values)) {
        JedisAsserts.notNull(value, what + " must not contain null elements");
        normalized.add(value.trim().toLowerCase(Locale.ENGLISH));
      }
      return normalized;
    }
  }
}
