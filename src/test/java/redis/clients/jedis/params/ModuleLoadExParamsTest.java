package redis.clients.jedis.params;

import org.junit.jupiter.api.Test;

import redis.clients.jedis.CommandArguments;
import redis.clients.jedis.Protocol;
import redis.clients.jedis.Protocol.Keyword;
import redis.clients.jedis.args.RawableFactory;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.*;
import static redis.clients.jedis.util.CommandArgumentsMatchers.hasArguments;

public class ModuleLoadExParamsTest {

    @Test
    public void factoryIsStaticAndBuildsArguments() {
        ModuleLoadExParams params = ModuleLoadExParams.moduleLoadexParams()
            .config("k", "v").arg("a");

        CommandArguments args = new CommandArguments(Protocol.Command.MODULE);
        params.addParams(args);

        // Expected: MODULE CONFIG k v ARGS a
        assertThat(args, hasArguments(Protocol.Command.MODULE, Keyword.CONFIG,
            RawableFactory.from("k"), RawableFactory.from("v"),
            Keyword.ARGS, RawableFactory.from("a")));
    }

    @Test
    public void checkEqualsIdenticalParams() {
        ModuleLoadExParams firstParam = getDefaultValue();
        ModuleLoadExParams secondParam = getDefaultValue();
        assertTrue(firstParam.equals(secondParam));
    }

    @Test
    public void checkHashCodeIdenticalParams() {
        ModuleLoadExParams firstParam = getDefaultValue();
        ModuleLoadExParams secondParam = getDefaultValue();
        assertEquals(firstParam.hashCode(), secondParam.hashCode());
    }

    @Test
    public void checkEqualsVariousParams() {
        ModuleLoadExParams firstParam = getDefaultValue();
        firstParam.arg("123");
        ModuleLoadExParams secondParam = getDefaultValue();
        secondParam.arg("234");
        assertFalse(firstParam.equals(secondParam));
    }

    @Test
    public void checkHashCodeVariousParams() {
        ModuleLoadExParams firstParam = getDefaultValue();
        firstParam.arg("123");
        ModuleLoadExParams secondParam = getDefaultValue();
        secondParam.arg("234");
        assertNotEquals(firstParam.hashCode(), secondParam.hashCode());
    }

    @Test
    public void checkEqualsWithNull() {
        ModuleLoadExParams firstParam = getDefaultValue();
        ModuleLoadExParams secondParam = null;
        assertFalse(firstParam.equals(secondParam));
    }

    private ModuleLoadExParams getDefaultValue() {
        return new ModuleLoadExParams();
    }
}
