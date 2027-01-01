package cn.local.phoneassist;
import static org.junit.Assert.*;
import org.junit.Test;
import java.util.Collections;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.io.IOException;
import javax.net.ssl.SSLException;

public class EndpointTest {
    private static final String token=String.join("",Collections.nCopies(48,"a"));
    private static final String url="https://offline-check.trycloudflare.com/mcp";
    @Test public void hosts()throws Exception{
        assertTrue(EndpointCheck.valid(url));
        for(String bad:new String[]{url+"/",url+"?a=1",url+"#test",url+"\n",
                "http://offline-check.trycloudflare.com/mcp",
                "https://offline-check.trycloudflare.com.invalid/mcp",
                "https://x.invalid@offline-check.trycloudflare.com/mcp",
                "https://one.two.trycloudflare.com/mcp",
                "https://-example.trycloudflare.com/mcp"}){
            assertThrows(IOException.class,()->new EndpointCheck(bad,token));
        }
        assertThrows(IOException.class,()->new EndpointCheck(url,"wrong"));
    }
    @Test public void realChallengeRequired(){
        String header="PhoneSignature challenge=\""+token+".1700000000\"";
        assertEquals(EndpointCheck.OK,EndpointCheck.interpret(token,401,header));
        assertEquals(EndpointCheck.DIFFERENT,EndpointCheck.interpret(token,401,header.replace(token,token.replace("a","b"))));
        assertEquals(EndpointCheck.WAIT,EndpointCheck.interpret(token,401,null));
        assertEquals(EndpointCheck.WAIT,EndpointCheck.interpret(token,200,header));
        assertEquals(EndpointCheck.WAIT,EndpointCheck.interpret(token,302,header));
        assertEquals(EndpointCheck.BLOCKED,EndpointCheck.interpret(token,403,header));
        assertEquals(EndpointCheck.BLOCKED,EndpointCheck.interpret(token,429,header));
        assertNull(EndpointCheck.interpret(token,502,null));
    }
    @Test public void boundedRetryOnly()throws Exception{
        EndpointCheck check=new EndpointCheck(url,token);
        AtomicInteger times=new AtomicInteger();
        BlockingQueue<String> replies=new ArrayBlockingQueue<>(4);
        check.start(replies::add,()->times.incrementAndGet()==3?EndpointCheck.OK:null,5);
        assertEquals(EndpointCheck.OK,replies.poll(3,TimeUnit.SECONDS));assertEquals(3,times.get());
        times.set(0);
        check.start(replies::add,()->{times.incrementAndGet();throw new SSLException("fixture");},5);
        assertEquals(EndpointCheck.TLS,replies.poll(3,TimeUnit.SECONDS));assertEquals(1,times.get());
        check.cancel();
        check.start(replies::add,()->{times.incrementAndGet();return EndpointCheck.OK;},5);
        assertNull(replies.poll(150,TimeUnit.MILLISECONDS));assertEquals(1,times.get());
    }
}
