package cn.local.phoneassist;

import java.io.IOException;
import java.io.OutputStream;
import java.net.URL;
import java.net.UnknownHostException;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** A non-privileged public round trip. Neither a key nor a tool name goes on the wire. */
final class EndpointCheck {
    static final String OK="手机回测通过";
    static final String DIFFERENT="地址对应的会话不匹配，已停止协助";
    static final String BLOCKED="手机回测被网络拦截，等待控制端验证";
    static final String TLS="手机无法验证网站证书，请检查系统时间和网络";
    static final String WAIT="手机回测未通过，仍可由控制端验证";
    private static final Pattern CHALLENGE=Pattern.compile(
        "PhoneSignature challenge=\"([a-f0-9]{48})[.][0-9]{1,12}\"");
    private final URL endpoint;
    private final String session;
    private volatile boolean stopped;
    private volatile HttpsURLConnection connection;
    interface Result { void accept(String diagnostic); }
    interface Transport { String test() throws IOException; }

    static boolean valid(String url) {
        return url!=null && url.matches("https://[a-z0-9][a-z0-9-]{0,61}[a-z0-9][.]trycloudflare[.]com/mcp");
    }
    EndpointCheck(String address,String session) throws IOException {
        if(!valid(address)||!session.matches("[a-f0-9]{48}"))throw new IOException();
        endpoint=new URL(address);this.session=session;
    }
    static String interpret(String session,int status,String header) {
        if(status==401&&header!=null){
            Matcher m=CHALLENGE.matcher(header);
            if(m.matches())return session.equals(m.group(1))?OK:DIFFERENT;
        }
        if(status==403||status==429)return BLOCKED;
        if(status>=300&&status<400)return WAIT;
        if(status>=500||status==404)return null;
        return WAIT;
    }
    private String post()throws IOException{
        HttpsURLConnection c=(HttpsURLConnection)endpoint.openConnection();
        connection=c;
        try{
            if(stopped)return WAIT;
            c.setConnectTimeout(4000);c.setReadTimeout(4500);
            c.setInstanceFollowRedirects(false);c.setUseCaches(false);
            c.setRequestMethod("POST");c.setRequestProperty("Content-Type","application/json");
            c.setRequestProperty("Cache-Control","no-store");c.setDoOutput(true);
            c.setFixedLengthStreamingMode(2);
            try(OutputStream stream=c.getOutputStream()){stream.write(new byte[]{123,125});}
            return interpret(session,c.getResponseCode(),c.getHeaderField("WWW-Authenticate"));
        }finally{
            connection=null;c.disconnect();
        }
    }
    void start(Result callback){start(callback,this::post,1200);}
    void start(Result callback,Transport transport,int delay){
        new Thread(()->{
            String detail=WAIT;
            for(int i=0;i<3&&!stopped;i++){
                try{
                    if(i!=0)Thread.sleep((long)i*delay);
                    if(stopped)return;
                    String found=transport.test();
                    if(found!=null){detail=found;break;}
                }catch(InterruptedException e){Thread.currentThread().interrupt();return;}
                catch(SSLException e){detail=TLS;break;}
                catch(UnknownHostException e){detail="手机暂时无法解析协助地址，等待控制端验证";}
                catch(IOException | RuntimeException e){detail=WAIT;}
            }
            if(!stopped)callback.accept(detail);
        },"address-check").start();
    }
    void cancel(){
        stopped=true;
        HttpsURLConnection c=connection;
        if(c!=null)new Thread(()->{try{c.disconnect();}catch(RuntimeException ignored){}},"check-stop").start();
    }
}
