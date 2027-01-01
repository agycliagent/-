package cn.local.phoneassist;

import android.app.Activity;
import android.app.KeyguardManager;
import android.content.Context;
import android.content.Intent;
import android.hardware.display.DisplayManager;
import android.graphics.Rect;
import android.os.Build;
import android.os.PowerManager;
import android.os.Handler;
import android.os.Looper;
import android.view.Display;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.view.View;
import android.view.WindowInsets;
import android.graphics.Insets;
import org.json.JSONObject;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/** Keep operations closed and typed. Only the phone UI can dispatch one. */
final class Actions {
    static final class Operation {
        final String title,detail;
        private final String input;
        private Operation(String title,String detail,String input){
            this.title=title;this.detail=detail;this.input=input;
        }
        boolean privileged(){return input!=null;}
    }
    static Rect screen(Activity activity){
        if(Build.VERSION.SDK_INT>=30)return new Rect(activity.getWindowManager().getMaximumWindowMetrics().getBounds());
        DisplayMetrics m=new DisplayMetrics();
        activity.getWindowManager().getDefaultDisplay().getRealMetrics(m);
        return new Rect(0,0,m.widthPixels,m.heightPixels);
    }
    private static int number(JSONObject args,String name,int lo,int hi){
        Object v=args.opt(name);
        if(!(v instanceof Integer)||(int)v<lo||(int)v>hi)throw new IllegalArgumentException("坐标或时长超出允许范围");
        return (Integer)v;
    }
    static boolean sameOutsidePane(Rect app,int x,int y,int u,int v){
        return (x<app.left&&u<app.left)||(x>=app.right&&u>=app.right)
            ||(y<app.top&&v<app.top)||(y>=app.bottom&&v>=app.bottom);
    }
    // Re-evaluate these bounds at approval. The phone owner still needs to
    // check which application and controls are actually visible in the other pane.
    static void validatePane(AssistService.Request req,Rect screen,Rect safe,Rect self,
                             int rotation,int gap,int x,int y,int u,int v){
        if(self.isEmpty()||!screen.contains(self)||!safe.contains(x,y)||!safe.contains(u,v))
            throw new IllegalArgumentException("坐标靠近系统栏或超出屏幕，已拒绝");
        Rect buffer=new Rect(self);buffer.inset(-gap,-gap);
        boolean vertical=buffer.left<=screen.left&&buffer.right>=screen.right&&
                (buffer.top<=screen.top||buffer.bottom>=screen.bottom);
        boolean horizontal=buffer.top<=screen.top&&buffer.bottom>=screen.bottom&&
                (buffer.left<=screen.left||buffer.right>=screen.right);
        if(!vertical&&!horizontal)throw new IllegalArgumentException("请使用系统分屏，暂不支持浮窗");
        if(!sameOutsidePane(buffer,x,y,u,v))throw new IllegalArgumentException("操作与协助窗口或分隔线重叠，已拒绝");
        String shape=screen.toShortString()+self.toShortString()+safe.toShortString()+":"+rotation;
        if(req.geometry==null)req.geometry=shape;
        else if(!req.geometry.equals(shape))throw new IllegalArgumentException("窗口已变化，请重新发起操作");
    }
    static Operation plan(Activity a,AssistService.Request req,boolean gestures){
        JSONObject p=req.params;
        switch(req.tool){
            case "phone_identity":return new Operation("读取应用身份","执行 id，返回本应用的 UID、用户组和安全上下文。",null);
            case "phone_display":return new Operation("读取屏幕尺寸","仅返回当前方向的屏幕宽高，不读取屏幕内容。",null);
            case "phone_settings":return new Operation("打开系统设置","打开设置首页，不更改任何设置。",null);
        }
        if(!gestures)throw new IllegalArgumentException("本次未开启按键与手势");
        if(req.tool.equals("phone_key")){
            String key=p.optString("key","");
            switch(key){
                case "home":return new Operation("返回桌面","通过 Magisk 按一次主页键。","keyevent KEYCODE_HOME");
                case "recents":return new Operation("打开最近任务","通过 Magisk 按一次最近任务键。","keyevent KEYCODE_APP_SWITCH");
                case "back":return new Operation("按返回键","返回键作用于当前焦点窗口，可能关闭协助页面。","keyevent KEYCODE_BACK");
                default:throw new IllegalArgumentException("不支持的按键");
            }
        }
        boolean tap=req.tool.equals("phone_tap");
        if(!tap&&!req.tool.equals("phone_swipe"))throw new IllegalArgumentException("不支持的操作");
        if(!a.isInMultiWindowMode())throw new IllegalArgumentException("需要先将目标应用与手机协助分屏，再核对目标位置");
        Rect screen=screen(a);
        int x=number(p,tap?"x":"x1",0,screen.width()-1);
        int y=number(p,tap?"y":"y1",0,screen.height()-1);
        int u=tap?x:number(p,"x2",0,screen.width()-1);
        int v=tap?y:number(p,"y2",0,screen.height()-1);
        View decor=a.getWindow().getDecorView();
        int[] pos=new int[2];decor.getLocationOnScreen(pos);
        Rect self=new Rect(pos[0],pos[1],pos[0]+decor.getWidth(),pos[1]+decor.getHeight());
        float density=a.getResources().getDisplayMetrics().density;
        int margin=Math.round(12*density),bar=Math.round(28*density);
        Rect safe=new Rect(screen);
        safe.inset(margin,bar);
        if(Build.VERSION.SDK_INT>=30){
            Insets in=a.getWindowManager().getMaximumWindowMetrics().getWindowInsets()
                    .getInsetsIgnoringVisibility(WindowInsets.Type.systemBars()|WindowInsets.Type.displayCutout());
            safe.left=Math.max(safe.left,in.left);safe.top=Math.max(safe.top,in.top);
            safe.right=Math.min(safe.right,screen.right-in.right);
            safe.bottom=Math.min(safe.bottom,screen.bottom-in.bottom);
        }
        if(decor.getDisplay()==null||decor.getDisplay().getDisplayId()!=android.view.Display.DEFAULT_DISPLAY)
            throw new IllegalArgumentException("仅支持手机主屏幕");
        validatePane(req,screen,safe,self,decor.getDisplay().getRotation(),margin,x,y,u,v);
        String from="("+x+", "+y+")";
        if(tap)return new Operation("点击另一窗口","屏幕坐标 "+from+"。请核对该位置。","tap "+x+" "+y);
        int ms=number(p,"duration_ms",50,3000);
        return new Operation("滑动另一窗口",from+" → ("+u+", "+v+")，持续 "+ms+" 毫秒。",
                "swipe "+x+" "+y+" "+u+" "+v+" "+ms);
    }
    static boolean unlocked(Context c){
        KeyguardManager lock=c.getSystemService(KeyguardManager.class);
        return c.getSystemService(PowerManager.class).isInteractive()&&!lock.isDeviceLocked()&&!lock.isKeyguardLocked();
    }
    static boolean testRoot()throws Exception{
        return "0".equals(run(null,18,"su","-c","/system/bin/id -u").trim());
    }
    private static boolean focused(Activity a){
        return a!=null&&a==MainActivity.visible&&a.hasWindowFocus()&&!a.isFinishing()&&!a.isDestroyed();
    }
    private static boolean readOnly(AssistService.Request req){
        return req.tool.equals("phone_identity")||req.tool.equals("phone_display");
    }
    // Only the two fixed, non-root reads can run while the notification
    // is the owner's sole stop control. Never queue a refused request.
    static void dispatch(AssistService svc,AssistService.Request req){
        Activity a=MainActivity.visible;
        if(!unlocked(svc))throw new IllegalArgumentException("请先点亮并解锁手机");
        if(!focused(a)){
            if(!readOnly(req)||!svc.hasAlerts())throw new IllegalArgumentException("请将手机协助切回前台");
            a=null;
        }
        Operation op=plan(a,req,svc.gestures);
        req.label=op.title;
        if(op.privileged()){
            req.preview=op;
            AssistService.status="即将执行 · "+op.title;
            return;
        }
        perform(a,svc,req,op);
    }
    static void perform(Activity a,AssistService svc,AssistService.Request req,Operation reviewed){
        boolean backgroundRead=a==null&&svc.sessionApproved&&readOnly(req)&&svc.hasAlerts();
        if(!unlocked(svc)||!focused(a)&&!backgroundRead){
            svc.answer(req,false,"请解锁并在应用内重新确认");return;
        }
        final Operation op;
        try{
            op=plan(a,req,svc.gestures);
            if(!op.detail.equals(reviewed.detail)||!op.title.equals(reviewed.title)
                    ||!java.util.Objects.equals(op.input,reviewed.input))throw new IllegalArgumentException();
            if(svc.sessionApproved&&op.privileged()&&(reviewed!=req.preview||req.runAt==0||
                    android.os.SystemClock.elapsedRealtime()<req.runAt))throw new IllegalArgumentException();
        }catch(IllegalArgumentException e){svc.answer(req,false,"窗口发生变化，已取消");return;}
        if(!svc.begin(req))return;
        if(req.tool.equals("phone_display")){
            if(a!=null){
                Rect area=screen(a);svc.answer(req,true,area.width()+"x"+area.height());return;
            }
            Display d=svc.getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY);
            if(d==null||!d.isValid()){svc.answer(req,false,"未找到主屏幕");return;}
            DisplayMetrics m=new DisplayMetrics();d.getRealMetrics(m);
            svc.answer(req,true,m.widthPixels+"x"+m.heightPixels);return;
        }
        if(req.tool.equals("phone_settings")){
            try{a.startActivity(new Intent(Settings.ACTION_SETTINGS));svc.answer(req,true,"Opened Android Settings");}
            catch(Exception e){svc.answer(req,false,"无法打开系统设置");}
            return;
        }
        Handler ui=new Handler(Looper.getMainLooper());
        new Thread(()->{
            try{
                final String value;
                if(op.privileged()){
                    // The input tail only consists of fixed literals and bounded Java integers.
                    // No shell text, app package, path or flags come from the peer.
                    run(req,8,"su","-c","/system/bin/input "+op.input);
                    value="Input command completed; verify the screen on the phone.";
                }else if(req.tool.equals("phone_identity")){
                    value=run(req,4,"/system/bin/id").trim();
                    if(!value.contains("uid="))throw new IOException();
                }else throw new IOException();
                ui.post(()->svc.answer(req,true,value));
            }catch(Exception e){ui.post(()->svc.answer(req,false,"未确认操作结果，请先检查手机状态"));}
        },"approved-action").start();
    }
    private static String run(AssistService.Request req,int timeout,String... args)throws Exception{
        if(req!=null&&req.cancelled)throw new IOException();
        java.lang.Process p=new ProcessBuilder(args).redirectErrorStream(true).start();
        try{
            if(req!=null){
                req.process=p;
                if(req.cancelled)throw new IOException();
            }
            p.getOutputStream().close();
            if(!p.waitFor(timeout,TimeUnit.SECONDS)||p.exitValue()!=0)throw new IOException();
            try(InputStream in=p.getInputStream()){
                byte[] data=new byte[4096];int size=0,n;
                while(size<data.length&&(n=in.read(data,size,data.length-size))>0)size+=n;
                if(size==data.length)throw new IOException();
                return new String(data,0,size,StandardCharsets.UTF_8);
            }
        }finally{
            if(p.isAlive())p.destroyForcibly();
            if(req!=null)req.process=null;
        }
    }
}
