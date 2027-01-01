package cn.local.phoneassist;

import android.app.*;
import android.content.*;
import android.os.*;
import org.json.JSONObject;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/** The main thread owns the session, the request and all confirmation decisions. */
public final class AssistService extends Service {
    static final String CHANNEL="visible-assistance";
    static final String STOP="cn.local.phoneassist.STOP";
    static final String DENY="cn.local.phoneassist.DENY";
    static AssistService active;
    static Runnable observer;
    static String status="";
    static String lastIssue="";
    static String diagnosticCategory(String reason){
        if(reason.contains("证书"))return "系统证书或时间异常";
        if(reason.contains("域名")||reason.contains("DNS"))return "域名解析失败";
        if(reason.contains("超时"))return "连接超时";
        if(reason.contains("繁忙"))return "中转服务繁忙";
        if(reason.contains("组件"))return "本机组件未能启动";
        if(reason.contains("隧道"))return "临时通道中断";
        if(reason.contains("前台服务"))return "系统拒绝前台服务";
        if(reason.contains("地址对应"))return "会话不匹配";
        if(reason.contains("公钥"))return "控制端未配对";
        if(reason.contains("到期"))return "会话到期";
        if(reason.equals("协助已停止")||reason.equals("本次协助已结束"))return "";
        return "连接已中断";
    }
    static boolean launching;
    // A start Intent is not a reusable permission. Only a live UI decision can
    // issue this one-use ticket. Nothing survives a process restart.
    private static Intent launchGrant;
    static void start(MainActivity owner,Intent intent){
        launching=true;
        intent.putExtra("ticket",java.util.UUID.randomUUID().toString())
            .putExtra("validUntil",SystemClock.elapsedRealtime()+15000);
        launchGrant=new Intent(intent);
        try{
            owner.startForegroundService(intent);
        }catch(RuntimeException e){launchGrant=null;launching=false;throw e;}
    }
    private final Handler main=new Handler(Looper.getMainLooper());
    private volatile boolean closed;
    private volatile java.lang.Process child;
    private volatile BufferedWriter input;
    boolean gestures,verified,autoCopy,copied,sessionApproved,rootDenied;
    String url="",diagnostic="";
    private String previous="",challenge="";
    private EndpointCheck check;
    long expires;
    Request pending;
    boolean executing;
    private Request running;
    private NotificationManager manager;
    private final int sessionToken=new java.security.SecureRandom().nextInt();
    private final Runnable expireRequest=this::checkRequest;

    static void changed(){ if(observer!=null)observer.run(); }
    static final class Request {
        final String id,tool;
        String geometry,label="";
        Actions.Operation preview;
        long runAt;
        volatile boolean cancelled;
        volatile java.lang.Process process;
        void cancel(){
            cancelled=true;
            java.lang.Process p=process;
            if(p!=null&&p.isAlive())p.destroyForcibly();
        }
        final JSONObject params;
        final long deadline=SystemClock.elapsedRealtime()+40000;
        Request(JSONObject json)throws Exception{
            id=json.getString("id");tool=json.getString("tool");params=json.getJSONObject("args");
            if(!id.matches("[0-9a-f]{32}"))throw new IllegalArgumentException();
        }
    }
    @Override public IBinder onBind(Intent intent){return null;}
    @Override public void onCreate(){
        super.onCreate();
        manager=getSystemService(NotificationManager.class);
        NotificationChannel c=new NotificationChannel(CHANNEL,"协助状态与操作确认",NotificationManager.IMPORTANCE_DEFAULT);
        c.setDescription("显示本次授权、操作与停止协助按钮。");
        manager.createNotificationChannel(c);
    }
    boolean hasAlerts(){
        NotificationChannel c=manager.getNotificationChannel(CHANNEL);
        return manager.areNotificationsEnabled()&&c!=null&&c.getImportance()!=NotificationManager.IMPORTANCE_NONE;
    }
    private PendingIntent notificationCommand(String action,Request req){
        Intent intent=new Intent(this,AssistService.class).setAction(action).putExtra("session",sessionToken);
        if(req!=null)intent.putExtra("id",req.id);
        return PendingIntent.getService(this,req==null?sessionToken:req.id.hashCode(),intent,
            PendingIntent.FLAG_IMMUTABLE|(req==null?0:PendingIntent.FLAG_CANCEL_CURRENT));
    }
    private Notification notice(){
        PendingIntent see=PendingIntent.getActivity(this,1,new Intent(this,MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP|Intent.FLAG_ACTIVITY_CLEAR_TOP),PendingIntent.FLAG_IMMUTABLE);
        boolean ask=pending!=null&&!executing&&(!sessionApproved||pending.preview!=null);
        String title=ask?(sessionApproved?"即将执行 · "+pending.preview.title:"请核对本次操作"):
            url.isEmpty()?"正在建立协助连接":verified?(sessionApproved?"手机协助 · 本次已授权":"控制端已验证"):"手机协助已开启";
        String message=ask?(sessionApproved?"可取消本次操作或停止协助":"点击查看请求，40 秒内确认或拒绝"):url.isEmpty()?status:
            verified?(sessionApproved?status+" · 点击管理":"已验证本次会话的签名 · 点击管理"):"点击复制地址，发给配对的控制端";
        Notification.Builder b=new Notification.Builder(this,CHANNEL).setContentTitle(title)
            .setContentText(message).setVisibility(Notification.VISIBILITY_PRIVATE)
            .setSmallIcon(R.drawable.notice).setContentIntent(see).setOngoing(true)
            .setOnlyAlertOnce(!ask).setCategory(Notification.CATEGORY_SERVICE)
            .addAction(new Notification.Action.Builder((android.graphics.drawable.Icon)null,"停止协助",notificationCommand(STOP,null)).build());
        if(ask)b.addAction(new Notification.Action.Builder((android.graphics.drawable.Icon)null,"拒绝本次",notificationCommand(DENY,pending)).build());
        if(Build.VERSION.SDK_INT>=31)b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        return b.build();
    }
    private void publish(){
        if(closed)return;
        try{manager.notify(73,notice());}catch(SecurityException ignored){}
        changed();
    }
    @Override public int onStartCommand(Intent i,int flags,int startId){
        if(i==null){finish("协助已停止");return START_NOT_STICKY;}
        if(STOP.equals(i.getAction())||DENY.equals(i.getAction())){
            if(active!=this){stopSelf(startId);return START_NOT_STICKY;}
            if(!i.hasExtra("session")||i.getIntExtra("session",0)!=sessionToken)return START_NOT_STICKY;
            if(STOP.equals(i.getAction()))finish("协助已停止");
            else if(pending!=null&&!executing&&pending.id.equals(i.getStringExtra("id")))answer(pending,false,"已在通知栏拒绝");
            return START_NOT_STICKY;
        }
        if(active!=null||closed)return START_NOT_STICKY;
        Intent grant=launchGrant;
        boolean issued=launching&&grant!=null&&grant.getStringExtra("ticket").equals(i.getStringExtra("ticket"))
            &&SystemClock.elapsedRealtime()<grant.getLongExtra("validUntil",0);
        launching=false;launchGrant=null;
        if(!validKey(i.getStringExtra("key"))){finish("请核对控制端公钥");return START_NOT_STICKY;}
        if(!issued||!Actions.unlocked(this)){
            finish("启动授权已失效，请重新开始");return START_NOT_STICKY;
        }
        String key=grant.getStringExtra("key");
        gestures=grant.getBooleanExtra("gestures",false);
        sessionApproved=grant.getBooleanExtra("sessionApproved",false);
        rootDenied=grant.getBooleanExtra("rootDenied",false);
        autoCopy=grant.getBooleanExtra("copy",false);
        active=this;lastIssue="";status="正在获取临时地址…";
        expires=SystemClock.elapsedRealtime()+3600000;
        try {startForeground(73,notice());}
        catch(RuntimeException e){finish("系统未允许启动前台服务，请回到应用重试");return START_NOT_STICKY;}
        changed();
        main.postDelayed(this::expiryCheck,15000);
        new Thread(()->pump(key),"phone-transport").start();
        return START_NOT_STICKY;
    }
    void checkRequest(){
        if(closed)return;
        long now=SystemClock.elapsedRealtime();
        if(expires<=now){finish("会话已到期");return;}
        if(pending!=null&&!executing&&now>=pending.deadline)answer(pending,false,"已超时");
    }
    private void expiryCheck(){
        checkRequest();
        if(!closed)main.postDelayed(this::expiryCheck,Math.min(Math.max(1,expires-SystemClock.elapsedRealtime()),15000));
    }
    static boolean validKey(String key){
        return key!=null&&key.matches("[0-9a-f]{64}")&&!key.matches("0+");
    }
    private void pump(String key){
        String error="协助进程已退出，请重新连接";
        java.lang.Process proc=null;
        try{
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
            proc=pb.start();child=proc;
            if(closed)return;
            input=new BufferedWriter(new OutputStreamWriter(proc.getOutputStream(),StandardCharsets.UTF_8));
            final InputStream stderr=proc.getErrorStream();
            new Thread(()->{try(InputStream s=stderr){byte[] b=new byte[4096];while(s.read(b)!=-1){}}
                catch(IOException ignored){}},"transport-stderr").start();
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
        finally{
            if(proc!=null)proc.destroy();
            final String summary=error;
            main.post(()->finish(summary));
        }
    }
    private void cancelCheck(){
        if(check!=null)check.cancel();
        check=null;
    }
    private void checkEndpoint(String session)throws IOException{
        cancelCheck();diagnostic="";
        if(verified||session.isEmpty())return;
        EndpointCheck own=new EndpointCheck(url,session);
        check=own;diagnostic="正在回测地址…";
        own.start(detail->main.post(()->checked(own,detail)));
    }
    private void checked(EndpointCheck source,String detail){
        if(closed||check!=source||verified||url.isEmpty())return;
        check=null;
        if(detail.equals(EndpointCheck.DIFFERENT)){finish(detail);return;}
        diagnostic=detail;
        if(pending==null)changed();
    }
    private void receive(JSONObject msg){
        if(closed||active!=this)return;
        if(SystemClock.elapsedRealtime()>=expires){finish("会话已到期");return;}
        try{
            switch(msg.getString("event")){
                case "listening":return;
                case "retry":
                    if(!url.isEmpty())return;
                    status="连接暂时失败，正在第 "+msg.getInt("attempt")+" 次尝试…";break;
                case "online":
                    String address=msg.getString("url");
                    String session=msg.optString("session","");
                    if(!EndpointCheck.valid(address))throw new IOException();
                    if(sessionApproved&&!previous.isEmpty()&&(!previous.equals(address)||!challenge.equals(session))){
                        finish("协助地址或会话已变更，请重新开始");return;
                    }
                    if(!previous.isEmpty()&&!previous.equals(address)){
                        copied=false;autoCopy=false;verified=false;status="地址已更新，请复制新地址";
                    }else status=verified?"已收到控制端的有效签名":"地址已生成，等待控制端验证";
                    previous=url=address;challenge=session;
                    checkEndpoint(session);break;
                case "verified":
                    if(verified||url.isEmpty())return;
                    verified=true;cancelCheck();diagnostic="";
                    status="已收到控制端的有效签名";
                    if(pending!=null)return;
                    break;
                case "offline":
                    cancelCheck();url="";diagnostic="";verified=false;
                    if(pending!=null){
                        pending.cancel();
                        answer(pending,false,executing?"网络中断，请检查实际结果":"网络中断，已拒绝");
                    }
                    if(closed)return;
                    status="网络中断，正在尝试重新连接…";break;
                case "request":
                    Request r=new Request(msg);
                    if(executing||pending!=null||url.isEmpty()){
                        send(r,false,"当前无法接收新请求");return;
                    }
                    pending=r;
                    main.postDelayed(expireRequest,40000);
                    if(sessionApproved){
                        if(!verified){answer(r,false,"请先验证本次连接");return;}
                        try{Actions.dispatch(this,r);}
                        catch(IllegalArgumentException e){answer(r,false,e.getMessage());return;}
                        if(pending!=r)return;
                    }
                    break;
                case "clear":
                    if(pending==null||!pending.id.equals(msg.optString("id")))return;
                    main.removeCallbacks(expireRequest);
                    pending.cancel();
                    pending=null;
                    status=executing?"请求已断开，请检查实际结果":"控制端已取消请求";
                    break;
                case "error":finish(msg.optString("message","连接已结束"));return;
                default:throw new IOException();
            }
            publish();
        }catch(Exception e){finish("协助通道发生异常，已安全断开");}
    }
    boolean begin(Request r){
        if(closed||pending!=r||executing||r.cancelled||active!=this||url.isEmpty()||sessionApproved&&!verified)return false;
        checkRequest();
        if(closed||pending!=r)return false;
        main.removeCallbacks(expireRequest);
        executing=true;running=r;return true;
    }
    private void send(Request r,boolean ok,String value)throws Exception{
        JSONObject result=new JSONObject().put("id",r.id).put("ok",ok).put("value",value);
        input.write(result.toString());input.newLine();input.flush();
    }
    void answer(Request r,boolean ok,String value){
        if(closed||r==null)return;
        if(running==r){executing=false;running=null;}
        if(pending!=r||executing)return;
        main.removeCallbacks(expireRequest);pending=null;r.cancel();
        try{
            send(r,ok,value);
            status=ok?"上次操作已完成"+(sessionApproved?" · "+r.label:""):value;publish();
        }catch(Exception e){finish("连接已中断");}
    }
    void finish(String reason){
        if(closed)return;
        closed=true;launching=false;launchGrant=null;
        if(active==this)active=null;
        if(pending!=null)pending.cancel();
        if(running!=null&&running!=pending)running.cancel();
        sessionApproved=verified=gestures=autoCopy=false;challenge="";
        pending=null;running=null;executing=false;url="";previous="";status=reason;lastIssue=diagnosticCategory(reason);
        cancelCheck();main.removeCallbacksAndMessages(null);
        java.lang.Process p=child;
        if(p!=null){
            p.destroy();
            new Thread(()->{try{if(!p.waitFor(3,TimeUnit.SECONDS))p.destroyForcibly();}
                catch(InterruptedException e){Thread.currentThread().interrupt();}},"transport-stop").start();
        }
        stopForeground(STOP_FOREGROUND_REMOVE);stopSelf();changed();
    }
    @Override public void onTaskRemoved(Intent root){finish("协助已停止");super.onTaskRemoved(root);}
    @Override public void onDestroy(){finish("协助已停止");super.onDestroy();}
}
