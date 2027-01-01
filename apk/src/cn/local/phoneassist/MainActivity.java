package cn.local.phoneassist;

import android.Manifest;
import android.app.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.graphics.*;
import android.graphics.drawable.*;
import android.os.*;
import android.text.InputType;
import android.view.*;
import android.widget.*;
import java.io.*;
import java.util.Locale;

/** A visible, owner-operated session. Incoming intents cannot start or approve it. */
public final class MainActivity extends Activity {
    private static final int INK=0xFF15312F, MUTED=0xFF506762, TEAL=0xFF10695F,
            PALE=0xFFE4F3EF, MINT=0xFF98F2C9, RED=0xFFA33F31, PAPER=0xFFF4F6F5;
    private final Handler main=new Handler(Looper.getMainLooper());
    private final Runnable observe=this::render;
    private final Runnable tick=new Runnable(){public void run(){clock();main.postDelayed(this,500);}};
    private boolean foreground,root,busy;
    private String key="";
    private SharedPreferences prefs;
    private ScrollView scroll;
    private LinearLayout content;
    private TextView time;
    private Button allow;
    private AssistService.Request review;
    private long safeAfter;
    private int dp(int n){return Math.round(n*getResources().getDisplayMetrics().density);}
    private LinearLayout.LayoutParams lp(int w,int h,int top){
        LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(w,h);
        p.topMargin=dp(top);return p;
    }
    private GradientDrawable bg(int color,int radius){
        GradientDrawable b=new GradientDrawable();b.setColor(color);b.setCornerRadius(dp(radius));return b;
    }
    private LinearLayout panel(LinearLayout parent,int color,int gap,int pad){
        LinearLayout box=new LinearLayout(this);box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(pad),dp(pad),dp(pad),dp(pad));box.setBackground(bg(color,22));
        parent.addView(box,lp(-1,-2,gap));return box;
    }
    private LinearLayout row(LinearLayout parent,int gap){
        LinearLayout line=new LinearLayout(this);line.setGravity(Gravity.CENTER_VERTICAL);
        parent.addView(line,lp(-1,-2,gap));return line;
    }
    private TextView label(LinearLayout parent,String value,int size,int color,boolean bold,int gap){
        TextView t=new TextView(this);t.setText(value);t.setTextColor(color);t.setTextSize(size);
        t.setIncludeFontPadding(false);t.setLineSpacing(dp(3),1);
        if(bold)t.setTypeface(Typeface.create("sans-serif-medium",Typeface.BOLD));
        parent.addView(t,lp(-2,-2,gap));return t;
    }
    private void stretch(View v){LinearLayout.LayoutParams p=(LinearLayout.LayoutParams)v.getLayoutParams();p.width=0;p.weight=1;}
    private Button action(LinearLayout parent,String value,int fill,int ink,int gap,Runnable click){
        Button b=new Button(this);b.setAllCaps(false);b.setText(value);b.setTextSize(16);
        b.setTextColor(ink);b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setElevation(0);b.setStateListAnimator(null);
        b.setMinHeight(dp(50));b.setMinimumWidth(0);b.setMinWidth(0);
        b.setPadding(dp(10),dp(10),dp(10),dp(10));b.setFilterTouchesWhenObscured(true);
        b.setBackground(new RippleDrawable(android.content.res.ColorStateList.valueOf(0x30000000),bg(fill,15),null));
        b.setOnClickListener(v->{if(foreground)click.run();});parent.addView(b,lp(-1,-2,gap));return b;
    }
    private void toast(String s){Toast.makeText(this,s,Toast.LENGTH_SHORT).show();}
    private void space(LinearLayout p){p.addView(new View(this),lp(dp(10),1,0));}
    private AlertDialog show(AlertDialog.Builder b){
        AlertDialog d=b.create();
        d.setOnShowListener(x->d.getButton(AlertDialog.BUTTON_POSITIVE).setFilterTouchesWhenObscured(true));
        d.show();return d;
    }

    @Override protected void onCreate(Bundle saved){
        super.onCreate(saved);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        prefs=getSharedPreferences("controller",MODE_PRIVATE);
        String bundled="";
        try(BufferedReader f=new BufferedReader(new InputStreamReader(getAssets().open("controller.pub")))){
            String v=f.readLine();if(AssistService.validKey(v))bundled=v;
        }catch(IOException ignored){}
        key=prefs.getString("public",bundled);
        scroll=new ScrollView(this);scroll.setBackgroundColor(PAPER);scroll.setFillViewport(true);
        content=new LinearLayout(this);content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(20),dp(20),dp(20),dp(32));
        scroll.addView(content,new ScrollView.LayoutParams(-1,-2));setContentView(scroll);
    }
    @Override protected void onResume(){
        super.onResume();foreground=true;AssistService.observer=observe;render();tick.run();
    }
    @Override protected void onPause(){
        foreground=false;main.removeCallbacks(tick);
        if(AssistService.observer==observe)AssistService.observer=null;
        super.onPause();
    }
    private void render(){
        if(!foreground)return;
        content.removeAllViews();time=null;allow=null;
        AssistService svc=AssistService.active;
        boolean live=svc!=null,ready=live&&!svc.url.isEmpty();
        AssistService.Request prev=review;
        review=live?svc.pending:null;
        LinearLayout brand=row(content,0);
        ImageView icon=new ImageView(this);icon.setImageResource(R.drawable.assist);
        brand.addView(icon,lp(dp(34),dp(34),0));space(brand);
        stretch(label(brand,"手机协助",20,INK,true,0));
        label(brand,"MCP   1.2.0",12,MUTED,true,0);
        if(review!=null){
            View decor=getWindow().getDecorView();
            if((review.tool.equals("phone_tap")||review.tool.equals("phone_swipe"))&&!decor.isLaidOut()){
                final AssistService.Request waiting=review;
                decor.getViewTreeObserver().addOnGlobalLayoutListener(new ViewTreeObserver.OnGlobalLayoutListener(){
                    public void onGlobalLayout(){
                        decor.getViewTreeObserver().removeOnGlobalLayoutListener(this);
                        if(foreground&&svc.pending==waiting)render();
                    }
                });
            }else approval(svc,review);
        }
        LinearLayout hero=panel(content,INK,18,21);
        LinearLayout head=row(hero,0);
        LinearLayout names=new LinearLayout(this);names.setOrientation(LinearLayout.VERTICAL);
        head.addView(names,new LinearLayout.LayoutParams(0,-2,1));
        label(names,ready?"●   在线":live?"●   连接中":"○   待机",13,MINT,true,0);
        label(names,ready?"协助已开启":live?"建立连接中":"准备连接",25,Color.WHITE,true,8);
        if(live&&review==null)time=label(names,"",14,0xFFD0E6DF,false,8);
        if(!live)label(names,"单次会话最长 60 分钟",13,0xFFD0E6DF,false,8);
        head.addView(new Orbit(this,ready),lp(dp(78),dp(90),0));
        if(ready){
            TextView address=label(hero,svc.url,14,Color.WHITE,false,18);
            address.setTypeface(Typeface.MONOSPACE);address.setLineSpacing(dp(3),1);
            action(hero,"复制协助地址",MINT,INK,15,()->copy(svc));
        }else if(!live){
            boolean paired=AssistService.validKey(key);
            Button start=action(hero,AssistService.launching?"正在启动…":paired?"开始协助":"配对控制端",
                    MINT,INK,18,()->{if(paired)confirmStart();else pair();});
            start.setEnabled(!busy&&!AssistService.launching);
        }
        if(live)action(content,"停止协助",0xFFFBE6E1,RED,12,()->svc.finish("协助已停止"));
        if(!AssistService.status.isEmpty()){
            TextView state=label(content,AssistService.status,14,live?TEAL:MUTED,false,12);
            state.setPadding(dp(4),0,dp(4),0);
        }
        if(live&&!getSystemService(NotificationManager.class).areNotificationsEnabled())
            label(content,"未开启通知，请保持此页面可见，以免错过确认。",14,RED,false,10);
        LinearLayout rights=panel(content,Color.WHITE,16,18);
        label(rights,"操作权限",17,INK,true,0);
        label(rights,"基础操作",15,TEAL,true,16);
        label(rights,"读取应用身份、查看屏幕尺寸、打开系统设置。每次操作都由你确认。",14,MUTED,false,5);
        View rule=new View(this);rule.setBackgroundColor(0xFFE9EFED);rights.addView(rule,lp(-1,dp(1),16));
        boolean extra=live?svc.gestures:root;
        LinearLayout line=row(rights,12);
        stretch(label(line,"按键与手势",15,INK,true,0));
        if(live)label(line,extra?"本次已开启":"已关闭",14,TEAL,true,0);
        else {
            Switch sw=new Switch(this);sw.setChecked(root);sw.setEnabled(!busy&&!AssistService.launching);
            sw.setContentDescription("启用 Magisk 按键与手势");
            sw.setFilterTouchesWhenObscured(true);sw.setShowText(false);
            sw.setOnClickListener(v->{sw.setChecked(root);if(root){root=false;render();}else askRoot();});
            line.addView(sw,lp(-2,dp(48),0));
        }
        label(rights,busy?"正在等待 Magisk 授权…":extra?"已允许申请单次按键。点击与滑动仅限分屏的另一侧。":"可选，需要 Magisk 授权。开启后可申请单次按键、点击或滑动。",14,MUTED,false,3);
        LinearLayout profile=panel(content,Color.WHITE,12,18);
        label(profile,"控制端公钥",16,INK,true,0);
        boolean paired=AssistService.validKey(key);
        TextView pin=label(profile,paired?key.substring(0,12)+" ··· "+key.substring(56):"尚未设置",14,MUTED,false,8);
        pin.setTypeface(Typeface.MONOSPACE);
        if(!live)action(profile,paired?"核对或更换公钥":"输入公钥",PALE,TEAL,14,this::pair);
        label(content,"协助地址仅发给可信控制端。Cloudflare 负责加密中转，可见转发内容。请勿用于密码、支付或安全授权。",13,MUTED,false,16);
        clock();
        if(prev!=review||ready)scroll.post(()->scroll.scrollTo(0,0));
    }
    private void clock(){
        AssistService s=AssistService.active;
        if(time==null||s==null)return;
        long now=SystemClock.elapsedRealtime();
        if(review!=null){
            long sec=Math.max(0,(review.deadline-now+999)/1000);
            time.setText(s.executing?"正在执行…":"请在 "+sec+" 秒内确认");
            if(allow!=null){
                boolean enabled=!s.executing&&now>=safeAfter&&sec>0;
                allow.setEnabled(enabled);allow.setAlpha(enabled?1f:.5f);
            }
        }else{
            long left=Math.max(0,(s.expires-now+999)/1000);
            time.setText(String.format(Locale.ROOT,"剩余 %02d:%02d",left/60,left%60));
        }
    }
    private void approval(AssistService svc,AssistService.Request r){
        LinearLayout box=panel(content,0xFFFFF0D5,16,18);
        time=label(box,"等待确认",14,0xFF825210,true,0);
        Actions.Operation op=null;
        try{op=Actions.plan(this,r,svc.gestures);}
        catch(IllegalArgumentException e){label(box,e.getMessage(),15,RED,true,10);}
        if(op!=null){
            label(box,op.title,21,INK,true,9);label(box,op.detail,15,INK,false,8);
            if(op.privileged())label(box,"本次使用 Magisk。请核对当前画面，遇到敏感操作请拒绝。",14,RED,true,10);
        }
        LinearLayout buttons=row(box,16);
        Button reject=action(buttons,"拒绝",Color.WHITE,RED,0,()->svc.answer(r,false,"已在手机拒绝"));
        stretch(reject);reject.setEnabled(!svc.executing);
        if(op!=null){
            space(buttons);final Actions.Operation approved=op;
            safeAfter=SystemClock.elapsedRealtime()+900;
            allow=action(buttons,"允许一次",TEAL,Color.WHITE,0,()->{
                if(SystemClock.elapsedRealtime()<safeAfter||svc.pending!=r||svc.executing)return;
                Actions.perform(this,svc,r,approved);
                if(svc.executing){reject.setEnabled(false);clock();}
            });
            stretch(allow);
        }
    }
    private void copy(AssistService svc){
        if(svc!=AssistService.active||svc.url.isEmpty())return;
        ClipData clip=ClipData.newPlainText("临时协助地址",svc.url);
        PersistableBundle params=new PersistableBundle();
        params.putBoolean("android.content.extra.IS_SENSITIVE",true);
        clip.getDescription().setExtras(params);
        getSystemService(ClipboardManager.class).setPrimaryClip(clip);
        if(Build.VERSION.SDK_INT<33)toast("已复制协助地址");
    }
    private void confirmStart(){
        if(busy||AssistService.active!=null||AssistService.launching)return;
        show(new AlertDialog.Builder(this).setTitle("开始本次协助？")
            .setMessage("将通过 Cloudflare 创建临时公网地址。中转方可看到转发的内容。仅接受已配对控制端的签名请求，所有操作仍需你逐次确认。\n\n"
                +(root?"本次开启 Magisk 按键与手势。":"本次仅开放基础操作。")+"可随时从通知栏停止。")
            .setNegativeButton("取消",null).setPositiveButton("开始连接",(d,w)->{
                if(Build.VERSION.SDK_INT>=33&&checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED)
                    requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS},27);
                else launch();
            }));
    }
    @Override public void onRequestPermissionsResult(int request,String[] perms,int[] results){
        super.onRequestPermissionsResult(request,perms,results);
        if(request==27){
            launch();
        }
    }
    private void launch(){
        if(!AssistService.validKey(key)||AssistService.active!=null||AssistService.launching)return;
        try{
            AssistService.launching=true;
            startForegroundService(new Intent(this,AssistService.class).putExtra("key",key).putExtra("gestures",root));
            root=false;render();
        }catch(Exception e){AssistService.launching=false;AssistService.status="未能启动，请回到前台重试";render();}
    }
    private void askRoot(){
        show(new AlertDialog.Builder(this).setTitle("允许本次使用 Magisk？")
        .setMessage("应用会先请求执行 id -u 验证授权。之后只允许固定按键及分屏手势，仍需你逐次确认。\n\nMagisk 授予的是应用级 Root 权限。建议选择临时授权，结束后可在 Magisk 中撤销。")
        .setNegativeButton("取消",null).setPositiveButton("验证授权",(d,w)->{
            busy=true;render();
            new Thread(()->{
                boolean yes=false;
                try{yes=Actions.testRoot();}catch(Exception ignored){}
                final boolean success=yes;
                runOnUiThread(()->{
                    if(isDestroyed()||isFinishing())return;
                    busy=false;root=success;
                    AssistService.status=success?"已验证 Magisk，下一次连接可用":"未获得 Root，仍可使用基础操作";
                    render();
                });
            },"local-root-check").start();
        }));
    }
    private void pair(){
        if(AssistService.active!=null||AssistService.launching)return;
        EditText text=new EditText(this);text.setText(key);text.setTypeface(Typeface.MONOSPACE);
        text.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS|InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        text.setTextSize(15);text.setMinLines(3);text.setSelectAllOnFocus(true);
        text.setHint("64 位十六进制公钥");
        FrameLayout inputBox=new FrameLayout(this);inputBox.setPadding(dp(22),dp(12),dp(22),dp(4));inputBox.addView(text);
        AlertDialog dialog=show(new AlertDialog.Builder(this).setTitle("配对控制端")
            .setMessage("只填写可信控制端的公钥。请勿粘贴私钥、密码或验证码。")
            .setView(inputBox)
            .setNegativeButton("取消",null).setPositiveButton("保存",null));
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v->{
            String s=text.getText().toString().trim().toLowerCase(Locale.ROOT);
            if(!AssistService.validKey(s)){text.setError("请输入完整的 64 位十六进制公钥");return;}
            if(AssistService.active!=null||AssistService.launching)return;
            prefs.edit().putString("public",s).apply();key=s;root=false;dialog.dismiss();render();
        });
    }
    private static final class Orbit extends View{
        final Paint pen=new Paint(Paint.ANTI_ALIAS_FLAG);final boolean ready;
        Orbit(Context c,boolean ready){super(c);this.ready=ready;}
        @Override protected void onDraw(Canvas c){
            super.onDraw(c);c.save();c.scale(getWidth()/84f,getHeight()/96f);
            pen.setStyle(Paint.Style.STROKE);pen.setStrokeWidth(1.3f);pen.setColor(0xFF32635A);
            c.drawCircle(42,48,39,pen);c.drawCircle(42,48,30,pen);
            pen.setColor(0xFF184F48);pen.setStyle(Paint.Style.FILL);c.drawRoundRect(25,18,59,78,7,7,pen);
            pen.setStrokeWidth(3);pen.setColor(0xFFF0FFFA);pen.setStyle(Paint.Style.STROKE);c.drawRoundRect(25,18,59,78,7,7,pen);
            pen.setStrokeCap(Paint.Cap.ROUND);c.drawLine(38,71,46,71,pen);
            pen.setColor(MINT);c.drawArc(33,40,51,58,215,110,false,pen);c.drawArc(26,33,58,65,215,110,false,pen);
            pen.setStyle(Paint.Style.FILL);c.drawCircle(42,49,2.5f,pen);c.drawCircle(72,23,ready?5:3,pen);c.restore();
        }
    }
}
