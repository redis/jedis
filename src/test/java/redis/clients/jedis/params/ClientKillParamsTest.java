package redis.clients.jedis.params;

import org.junit.jupiter.api.Test;
import redis.clients.jedis.CommandArguments;
import redis.clients.jedis.Protocol.Command;
import redis.clients.jedis.Protocol.Keyword;
import redis.clients.jedis.args.ClientType;
import redis.clients.jedis.args.RawableFactory;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.*;
import static redis.clients.jedis.util.CommandArgumentsMatchers.hasArguments;

public class ClientKillParamsTest {

    @Test
    public void checkEqualsIdenticalParams() {
        ClientKillParams firstParam = getDefaultValue();
        ClientKillParams secondParam = getDefaultValue();
        assertTrue(firstParam.equals(secondParam));
    }

    @Test
    public void checkHashCodeIdenticalParams() {
        ClientKillParams firstParam = getDefaultValue();
        ClientKillParams secondParam = getDefaultValue();
        assertEquals(firstParam.hashCode(), secondParam.hashCode());
    }
    
    @Test
    public void checkEqualsVariousParams() {
        ClientKillParams firstParam = getDefaultValue();
        firstParam.type(ClientType.NORMAL);
        ClientKillParams secondParam = getDefaultValue();
        secondParam.skipMe(ClientKillParams.SkipMe.NO);
        assertFalse(firstParam.equals(secondParam));
    }

    @Test
    public void checkHashCodeVariousParams() {
        ClientKillParams firstParam = getDefaultValue();
        firstParam.type(ClientType.NORMAL);
        ClientKillParams secondParam = getDefaultValue();
        secondParam.skipMe(ClientKillParams.SkipMe.NO);
        assertNotEquals(firstParam.hashCode(), secondParam.hashCode());
    }

    @Test
    public void checkEqualsWithNull() {
        ClientKillParams firstParam = getDefaultValue();
        ClientKillParams secondParam = null;
        assertFalse(firstParam.equals(secondParam));
    }

    @Test
    public void addrWithIpv4HostAndPort() {
        assertThat(killArgs(new ClientKillParams().addr("127.0.0.1", 6379)),
            hasArguments(Command.CLIENT, Keyword.KILL, Keyword.ADDR,
                RawableFactory.from("127.0.0.1:6379")));
    }

    @Test
    public void addrWithIpv6HostAndPortIsBracketed() {
        // Redis formats IPv6 peer addresses as [ip]:port and matches ADDR by exact string
        assertThat(killArgs(new ClientKillParams().addr("::1", 6379)),
            hasArguments(Command.CLIENT, Keyword.KILL, Keyword.ADDR,
                RawableFactory.from("[::1]:6379")));
    }

    @Test
    public void laddrWithIpv6HostAndPortIsBracketed() {
        assertThat(killArgs(new ClientKillParams().laddr("2001:db8::1", 6379)),
            hasArguments(Command.CLIENT, Keyword.KILL, Keyword.LADDR,
                RawableFactory.from("[2001:db8::1]:6379")));
    }

    @Test
    public void addrWithBracketedIpv6IsNotBracketedTwice() {
        assertThat(killArgs(new ClientKillParams().addr("[::1]", 6379)),
            hasArguments(Command.CLIENT, Keyword.KILL, Keyword.ADDR,
                RawableFactory.from("[::1]:6379")));
    }

    private static CommandArguments killArgs(ClientKillParams params) {
        return new CommandArguments(Command.CLIENT).add(Keyword.KILL).addParams(params);
    }

    private ClientKillParams getDefaultValue() {
        return new ClientKillParams();
    }
}
