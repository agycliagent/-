package cn.local.phoneassist;

import android.app.*;
import android.content.*;
import android.os.*;
import org.json.JSONObject;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/** All state transitions run on the application's main thread. */
public final class AssistService extends Service {
    private static final String CHANNEL="visible-assistance";
    static final String STOP="cn.local.phoneassist.STOP";
    static AssistService active;
    static Runnable observer;
    static String status="";
    static boolean launching;
    private final Handler main=new Handler(Looper.getMainLooper());
    private volatile boolean closed;
    private volatile java.lang.Process child;
    private BufferedWriter input;
    boolean gestures;
    String url="";
    long expires;
    Request pending;
    boolean executing;
    private NotificationManager manager;

    static void changed(){ if(observer!=null) observer.run(); }
    static final class Request {
        final String id,tool;
        final JSONObject params;
        final long deadline=SystemClock.elapsedRealtime()+40000;
        Request(JSONObject json) throws Exception{
            id=json.getString("id");tool=json.getString("tool");params=json.getJSONObject("args");
            if(!id.matches("[0-9a-f]{32}"))throw new IllegalArgumentException();
        }
    }

    @Override public IBinder onBind(Intent intent){ return null; }
    @Override public void onCreate(){
        super.onCreate();
        manager=getSystemService(NotificationManager.class);
        NotificationChannel c=new NotificationChannel(CHANNEL,"协助状态与操作确认",NotificationManager.IMPORTANCE_DEFAULT);
        c.setDescription("显示连接状态，点击返回应用核对每次请求。");
        manager.createNotificationChannel(c);
    }
    private Notification notice(){
        PendingIntent see=PendingIntent.getActivity(this,1,new Intent(this,MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP|Intent.FLAG_ACTIVITY_CLEAR_TOP),PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop=PendingIntent.getService(this,2,new Intent(this,AssistService.class)
                .setAction(STOP),PendingIntent.FLAG_IMMUTABLE);
        String title=pending!=null?"请核对本次操作":url.isEmpty()?"正在建立协助连接":"手机协助已开启";
        return new Notification.Builder(this,CHANNEL).setContentTitle(title)
                .setContentText(pending!=null?"点击打开手机协助，40 秒内确认或拒绝":"仅限本次会话 · 点击管理或停止")
                .setVisibility(Notification.VISIBILITY_PRIVATE).setSmallIcon(R.drawable.notice)
                .setContentIntent(see).setOngoing(true).setOnlyAlertOnce(pending==null)
                .setCategory(Notification.CATEGORY_SERVICE)
                .addAction(new Notification.Action.Builder((android.graphics.drawable.Icon)null,"停止协助",stop).build())
                .build();
    }
    @Override public int onStartCommand(Intent i,int flags,int startId){
        launching=false;
        if(i==null||STOP.equals(i.getAction())){finish("协助已停止");return START_NOT_STICKY;}
        if(active!=null||closed)return START_NOT_STICKY;
        String key=i.getStringExtra("key");
        if(!validKey(key)){finish("请核对控制端公钥");return START_NOT_STICKY;}
        gestures=i.getBooleanExtra("gestures",false);
        active=this;status="正在连接 Cloudflare…";
        expires=SystemClock.elapsedRealtime()+3600000;
        startForeground(73,notice());
        changed();
        main.postDelayed(this::expiryCheck,15000);
        new Thread(()->pump(key),"phone-transport").start();
        return START_NOT_STICKY;
    }
    private void expiryCheck(){
        if(closed)return;
        long left=expires-SystemClock.elapsedRealtime();
        if(left<=0){finish("会话已到期");return;}
        main.postDelayed(this::expiryCheck,Math.min(left,15000));
    }
    static boolean validKey(String key){
        return key!=null && key.matches("[0-9a-f]{64}") && !key.matches("0+");
    }
    private void pump(String key){
        String error="协助进程已退出，请重新连接";
        java.lang.Process proc=null;
        try {
            File dir=new File(getApplicationInfo().nativeLibraryDir);
            File bridge=new File(dir,"libassist.so"),tunnel=new File(dir,"libtunnel.so");
            if(!bridge.canExecute()||!tunnel.canExecute()){
                main.post(()->finish("安装包组件不可执行，请检查是否为 ARM64 系统"));return;
            }
            ProcessBuilder pb=new ProcessBuilder(bridge.getAbsolutePath(),key,gestures?"gestures":"basic");
            pb.directory(getCacheDir());
            pb.environment().put("HOME",getFilesDir().getAbsolutePath());
            pb.environment().put("TMPDIR",getCacheDir().getAbsolutePath());
            if(closed)return;
            proc=pb.start();
            child=proc;
            if(closed)return;
            input=new BufferedWriter(new OutputStreamWriter(proc.getOutputStream(),StandardCharsets.UTF_8));
            final InputStream stderr=proc.getErrorStream();
            new Thread(()->{try{byte[] b=new byte[4096];while(stderr.read(b)!=-1){}}
                catch(IOException ignored){}}, "transport-stderr").start();
            try(BufferedReader reader=new BufferedReader(new InputStreamReader(proc.getInputStream(),StandardCharsets.UTF_8))){
                String line;
                while(!closed&&(line=reader.readLine())!=null){
                    if(line.length()>8192)throw new IOException();
                    JSONObject message=new JSONObject(line);
                    main.post(()->receive(message));
                }
            }
            if(proc.waitFor(1,TimeUnit.SECONDS)&&proc.exitValue()==0)error="本次协助已结束";
        }catch(Exception e){error="协助组件启动失败，请检查安装包和网络";}
        finally {
            if(proc!=null)proc.destroy();
            final String summary=error;
            main.post(()->finish(summary));
        }
    }
    private void receive(JSONObject msg){
        if(closed||active!=this)return;
        if(SystemClock.elapsedRealtime()>=expires){finish("会话已到期");return;}
        try{
            switch(msg.getString("event")){
                case "listening":return;
                case "online":
                    String address=msg.getString("url");
                    if(!address.matches("https://[a-z0-9-]+[.]trycloudflare[.]com/mcp"))throw new IOException();
                    url=address;status="已连接，等待控制端请求";break;
                case "offline":
                    url="";
                    if(pending!=null&&!executing)answer(pending,false,"网络中断，已拒绝");
                    status="网络中断，正在尝试重新连接…";break;
                case "request":
                    if(pending!=null||executing)throw new IOException();
                    Request r=new Request(msg);
                    pending=r;
                    main.postDelayed(()->{if(pending==r&&!executing)answer(r,false,"已超时");},40000);
                    break;
                case "clear":
                    if(pending!=null&&pending.id.equals(msg.optString("id"))){
                        pending=null;
                        status=executing?"请求已断开，请检查实际结果":"控制端已取消请求";
                    }
                    break;
                case "error":finish(msg.optString("message","连接已结束"));return;
                default:throw new IOException();
            }
            manager.notify(73,notice());changed();
        }catch(Exception e){finish("协助通道发生异常，已安全断开");}
    }
    boolean begin(Request r){
        if(closed||pending!=r||executing)return false;
        if(SystemClock.elapsedRealtime()>=r.deadline||SystemClock.elapsedRealtime()>=expires){
            answer(r,false,"已超时");return false;
        }
        executing=true;return true;
    }
    void answer(Request r,boolean ok,String value){
        executing=false;
        if(closed||pending!=r)return;
        pending=null;
        try{
            JSONObject result=new JSONObject().put("id",r.id).put("ok",ok).put("value",value);
            input.write(result.toString());input.newLine();input.flush();
            status=ok?"上次操作已完成":value;
            manager.notify(73,notice());changed();
        }catch(Exception e){finish("连接已中断");}
    }
    void finish(String reason){
        if(closed)return;
        closed=true;launching=false;
        if(active==this)active=null;
        pending=null;url="";status=reason;
        main.removeCallbacksAndMessages(null);
        java.lang.Process p=child;
        if(p!=null){
            // SIGTERM and pipe closure cancel both the HTTP listener and the relay.
            p.destroy();
            new Thread(()->{try{if(!p.waitFor(3,TimeUnit.SECONDS))p.destroyForcibly();}
                catch(InterruptedException e){Thread.currentThread().interrupt();}},"transport-stop").start();
        }
        stopForeground(STOP_FOREGROUND_REMOVE);stopSelf();changed();
    }
    @Override public void onTaskRemoved(Intent root){finish("协助已停止");super.onTaskRemoved(root);}
    @Override public void onDestroy(){finish("协助已停止");super.onDestroy();}
}
