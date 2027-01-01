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
    // Survives rotation only. Never restore a launch or Magisk choice after process death.
    private static final class StartState {
        MainActivity owner;
        boolean root,busy,requesting,afterPermission,sessionApproved,rootDenied,rootChecked;
        long validUntil;
        String expectedKey="";
    }
    private StartState startState;
    private boolean foreground;
    // Available only while resumed. The service never launches UI from the background.
    static MainActivity visible;
    private String bundled="";
    private AlertDialog dialog;
    @Override public Object onRetainNonConfigurationInstance(){return startState;}
    @Override protected void onDestroy(){
        if(startState.owner==this)startState.owner=null;
        if(dialog!=null)dialog.dismiss();
        super.onDestroy();
    }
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
        d.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        d.setOnShowListener(x->{
            for(int w:new int[]{-1,-2,-3}){
                Button btt=d.getButton(w);
                if(btt!=null)btt.setFilterTouchesWhenObscured(true);
            }
        });
        d.show();dialog=d;return d;
    }

    @Override protected void onCreate(Bundle saved){
        super.onCreate(saved);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        prefs=getSharedPreferences("controller",MODE_PRIVATE);
        Object kept=getLastNonConfigurationInstance();
        startState=kept instanceof StartState?(StartState)kept:new StartState();
        startState.owner=this;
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
        super.onResume();foreground=true;visible=this;
        if(AssistService.active!=null)AssistService.active.checkRequest();
        AssistService.observer=observe;
        if(startState.afterPermission)continueLaunch();
        render();tick.run();
    }
    @Override protected void onPause(){
        foreground=false;main.removeCallbacks(tick);
        if(AssistService.observer==observe)AssistService.observer=null;
        if(visible==this){
            visible=null;
            cancelPreview();
        }
        super.onPause();
    }
    @Override protected void onUserLeaveHint(){
        if(AssistService.active!=null)AssistService.active.autoCopy=false;
        super.onUserLeaveHint();
    }
    @Override protected void onStop(){
        // An Android or Magisk permission dialog can pause this Activity
        // and send a leave hint without hiding the application.
        if(!isChangingConfigurations()&&!startState.expectedKey.isEmpty()){
            startState.expectedKey="";startState.sessionApproved=false;
            startState.afterPermission=false;startState.requesting=false;
            AssistService.status="已离开协助页面，启动已取消";
        }
        super.onStop();
    }
    @Override public void onWindowFocusChanged(boolean focused){
        super.onWindowFocusChanged(focused);
        if(!focused&&visible==this)cancelPreview();
        if(focused&&foreground&&AssistService.active!=null&&AssistService.active.autoCopy)render();
    }
    private void cancelPreview(){
        AssistService svc=AssistService.active;
        if(svc!=null&&svc.pending!=null&&svc.pending.preview!=null&&!svc.executing)
            svc.answer(svc.pending,false,"协助窗口已离开前台，本次操作已取消");
    }
    private void render(){
        if(!foreground)return;
        content.removeAllViews();time=null;allow=null;
        scroll.setOnScrollChangeListener(null);
        AssistService svc=AssistService.active;
        boolean live=svc!=null,ready=live&&!svc.url.isEmpty();
        boolean paired=AssistService.validKey(key);
        boolean waiting=startState.requesting||startState.busy||AssistService.launching;
        if(ready&&svc.autoCopy&&!svc.verified&&svc.pending==null&&SystemClock.elapsedRealtime()<svc.expires&&hasWindowFocus()
                &&Actions.unlocked(this))copy(svc,false);
        AssistService.Request prev=review;
        review=live&&(!svc.sessionApproved||svc.pending!=null&&svc.pending.preview!=null)?svc.pending:null;
        LinearLayout brand=row(content,0);
        ImageView icon=new ImageView(this);icon.setImageResource(R.drawable.assist);
        brand.addView(icon,lp(dp(34),dp(34),0));space(brand);
        stretch(label(brand,"手机协助",20,INK,true,0));
        label(brand,"MCP   1.4.0",12,MUTED,true,0);
        boolean previewing=review!=null&&review.preview!=null;
        if(previewing){
            preview(svc,review);
            action(content,"停止协助",0xFFFBE6E1,RED,10,()->svc.finish("协助已停止"));
        }
        else if(review!=null){
            View decor=getWindow().getDecorView();
            if((review.tool.equals("phone_tap")||review.tool.equals("phone_swipe"))&&!decor.isLaidOut()){
                final AssistService.Request waitingReview=review;
                decor.getViewTreeObserver().addOnGlobalLayoutListener(new ViewTreeObserver.OnGlobalLayoutListener(){
                    public void onGlobalLayout(){
                        decor.getViewTreeObserver().removeOnGlobalLayoutListener(this);
                        if(foreground&&svc.pending==waitingReview)render();
                    }
                });
            }else approval(svc,review);
        }
        LinearLayout hero=panel(content,INK,18,21);
        LinearLayout head=row(hero,0);
        LinearLayout names=new LinearLayout(this);names.setOrientation(LinearLayout.VERTICAL);
        head.addView(names,new LinearLayout.LayoutParams(0,-2,1));
        boolean linked=ready&&svc.verified;
        label(names,linked?"●   签名有效":ready?"●   等待验证":live?"●   连接中":"○   待机",13,MINT,true,0);
        label(names,linked?"控制端已验证":ready?"协助已开启":live?"建立连接中":paired?"准备连接":"首次配对",
                24,Color.WHITE,true,8);
        if(live&&review==null)time=label(names,"",14,0xFFD0E6DF,false,8);
        if(live)label(names,svc.sessionApproved?"本次已授权":"逐次确认",14,MINT,true,6);
        if(!live)label(names,paired?"单次会话最长 60 分钟":"仅需设置一次",13,0xFFD0E6DF,false,8);
        if(getResources().getConfiguration().screenWidthDp>=340)
            head.addView(new Orbit(this,linked),lp(dp(73),dp(81),0));
        if(ready){
            if(!linked){
                label(hero,svc.copied?"地址已复制，回到原对话粘贴并发送。":"把临时地址发到原对话，等待控制端验证。",15,Color.WHITE,true,14);
                if(!svc.diagnostic.isEmpty())label(hero,svc.diagnostic,13,0xFFD0E6DF,false,6);
            }else label(hero,"已收到配对控制端的签名请求，无需重复发送地址。",14,Color.WHITE,false,14);
            TextView address=label(hero,svc.url,13,0xFFD0E6DF,false,12);
            address.setTypeface(Typeface.MONOSPACE);address.setLineSpacing(dp(2),1);
            LinearLayout options=row(hero,14);
            Button again=action(options,"复制协助地址",MINT,INK,0,()->copy(svc,true));
            stretch(again);space(options);
            Button share=action(options,"分享地址",0xFF30534F,Color.WHITE,0,()->share(svc));
            stretch(share);
        }else if(!live){
            if(paired){
                label(hero,"开始时可一次授权，停止后失效。Cloudflare 提供临时地址并可见转发内容。",14,0xFFDAEBE6,false,12);
                if(startState.root)label(hero,"本次将申请 Magisk 按键与手势",14,MINT,true,8);
            }else label(hero,"粘贴可信控制端的公钥即可配对，不需要密码。",14,0xFFDAEBE6,false,14);
            String primary=AssistService.launching?"正在启动…":startState.requesting?"等待系统授权…":
                    startState.busy?"等待 Magisk…":paired?"开始协助并复制地址":"配对控制端";
            Button start=action(hero,primary,MINT,INK,16,()->{if(paired)askConsent();else pair();});
            start.setEnabled(!waiting);start.setAlpha(waiting?.72f:1f);
        }else label(hero,AssistService.status,14,0xFFDAEBE6,false,12);
        if(live&&!previewing)action(content,"停止协助",0xFFFBE6E1,RED,12,()->svc.finish("协助已停止"));
        if(live&&svc.rootDenied)label(content,"未获得 Magisk 授权，本次只开放基础操作。",14,RED,true,10);
        if(!AssistService.status.isEmpty()&&(!live||ready)
                &&!AssistService.status.equals("地址已生成，等待控制端验证")
                &&!AssistService.status.equals("已收到控制端的有效签名")){
            TextView state=label(content,AssistService.status,14,live?TEAL:MUTED,false,12);
            state.setPadding(dp(4),0,dp(4),0);
        }
        if((!live&&!AssistService.lastIssue.isEmpty())||
                (live&&!linked&&(!svc.diagnostic.isEmpty()&&!EndpointCheck.OK.equals(svc.diagnostic)
                &&!svc.diagnostic.contains("正在")||AssistService.status.contains("中断")))){
            action(content,"复制诊断信息",PALE,TEAL,10,this::diagnostics);
        }
        if(live&&!svc.hasAlerts()){
            label(content,"未开启通知，请保持此页面在前台。",14,RED,false,10);
            action(content,"打开通知设置",PALE,TEAL,10,this::notifications);
        }
        LinearLayout rights=panel(content,Color.WHITE,16,18);
        label(rights,"操作权限",17,INK,true,0);
        label(rights,"基础操作",15,TEAL,true,14);
        label(rights,"无需 Root，可查身份和屏幕尺寸或打开设置。",14,MUTED,false,5);
        View rule=new View(this);rule.setBackgroundColor(0xFFE9EFED);rights.addView(rule,lp(-1,dp(1),14));
        boolean extra=live?svc.gestures:startState.root;
        LinearLayout line=row(rights,10);
        stretch(label(line,"按键与手势",15,INK,true,0));
        if(live)label(line,extra?"本次已开启":"已关闭",14,TEAL,true,0);
        else{
            Switch sw=new Switch(this);sw.setChecked(startState.root);sw.setEnabled(!waiting&&paired);
            sw.setContentDescription("启用 Magisk 按键与手势");
            sw.setFilterTouchesWhenObscured(true);sw.setShowText(false);
            sw.setOnClickListener(v->{
                if(!foreground||waiting||AssistService.active!=null)return;
                startState.root=sw.isChecked();AssistService.status="";render();
            });
            line.addView(sw,lp(dp(60),dp(48),0));
        }
        label(rights,startState.busy?"正在等待 Magisk 授权…":extra?"点击、滑动仅限分屏另一侧。操作时请保持本页在前台。":
                live?"如需手势，请停止后再打开此开关。":"可选。打开后，开始时自动申请 Magisk 授权。",14,MUTED,false,3);
        if(paired){
            LinearLayout profile=panel(content,Color.WHITE,12,18);
            label(profile,"控制端公钥",16,INK,true,0);
            TextView pin=label(profile,key.substring(0,12)+" ··· "+key.substring(56),14,MUTED,false,8);
            pin.setTypeface(Typeface.MONOSPACE);
            if(!live){
                Button edit=action(profile,"核对或更换公钥",PALE,TEAL,14,this::pair);edit.setEnabled(!waiting);
            }
        }
        label(content,"只把地址发给可信控制端。请勿通过协助操作密码、支付或安全授权。",13,MUTED,false,16);
        clock();
        if(prev!=review||ready||!live)scroll.post(()->scroll.scrollTo(0,0));
    }
    private void clock(){
        AssistService s=AssistService.active;
        if(s==null)return;
        if(SystemClock.elapsedRealtime()>=s.expires){s.finish("会话已到期");return;}
        if(time==null)return;
        long now=SystemClock.elapsedRealtime();
        if(review!=null){
            if(review.preview!=null){
                long left=Math.max(0,(review.runAt-now+999)/1000);
                time.setText(s.executing?"正在执行…":review.runAt==0?"正在预览":left+" 秒后执行 · 可取消");
                return;
            }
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
    private boolean fullyVisible(View v){
        Rect onScreen=new Rect();
        return v.isShown()&&v.getLocalVisibleRect(onScreen)
            &&onScreen.width()==v.getWidth()&&onScreen.height()==v.getHeight();
    }
    private void preview(AssistService svc,AssistService.Request r){
        LinearLayout box=panel(content,0xFFFFF0D5,12,14);
        time=label(box,"正在预览",14,0xFF825210,true,0);
        label(box,r.preview.title+" · Magisk",18,INK,true,5);
        label(box,r.preview.detail,14,INK,false,6);
        Button cancel=action(box,"取消本次操作",Color.WHITE,RED,10,()->{
            if(!svc.executing)svc.answer(r,false,"已在手机取消");
        });
        cancel.setEnabled(!svc.executing);
        // Only start the countdown when the entire preview, including
        // the cancel button, is laid out on the focused phone screen.
        if(svc.executing||r.runAt!=0)return;
        scroll.scrollTo(0,0);
        scroll.setOnScrollChangeListener((v,x,y,oldX,oldY)->{
            if(svc.pending==r&&r.runAt!=0&&!svc.executing&&!fullyVisible(box)){
                r.cancel();
                main.post(()->svc.answer(r,false,"操作预告已移出画面，本次操作已取消"));
            }
        });
        box.getViewTreeObserver().addOnPreDrawListener(new ViewTreeObserver.OnPreDrawListener(){
            public boolean onPreDraw(){
                box.getViewTreeObserver().removeOnPreDrawListener(this);
                if(svc.pending!=r||r.runAt!=0||review!=r)return true;
                if(!foreground||!hasWindowFocus()||!fullyVisible(box)){
                    main.post(()->{if(svc.pending==r&&!svc.executing)svc.answer(r,false,"请让协助窗口完整显示操作预告");});
                    return true;
                }
                r.runAt=SystemClock.elapsedRealtime()+3000;
                clock();
                main.postDelayed(()->{
                    if(svc!=AssistService.active||svc.pending!=r||svc.executing||r.cancelled)return;
                    if(!foreground||!hasWindowFocus()||!fullyVisible(box)||!svc.sessionApproved||!svc.verified||
                            SystemClock.elapsedRealtime()>r.runAt+1000){
                        svc.answer(r,false,"操作预告已失效，请核对当前窗口");return;
                    }
                    Actions.perform(MainActivity.this,svc,r,r.preview);
                    cancel.setEnabled(false);
                    clock();
                },3000);
                return true;
            }
        });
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
    private void copy(AssistService svc,boolean explicit){
        if(svc!=AssistService.active||svc.url.isEmpty())return;
        svc.autoCopy=false;
        try{
            ClipData clip=ClipData.newPlainText("临时协助地址",svc.url);
            PersistableBundle params=new PersistableBundle();
            params.putBoolean("android.content.extra.IS_SENSITIVE",true);
            clip.getDescription().setExtras(params);
            getSystemService(ClipboardManager.class).setPrimaryClip(clip);
            svc.copied=true;
            if(explicit){if(Build.VERSION.SDK_INT<33)toast("已复制协助地址");render();}
        }catch(RuntimeException e){svc.copied=false;toast("无法复制，请使用分享地址");}
    }
    private void share(AssistService svc){
        if(svc!=AssistService.active||svc.url.isEmpty())return;
        Intent send=new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT,svc.url);
        try{startActivity(Intent.createChooser(send,"仅分享给可信控制端"));}
        catch(RuntimeException e){toast("无法打开分享菜单，请复制地址");}
    }
    // Diagnostic fields are allowlisted. Never copy raw errors, addresses, keys or tool arguments.
    private void diagnostics(){
        AssistService svc=AssistService.active;
        String phase=svc==null?AssistService.lastIssue:svc.verified?"已验证":svc.url.isEmpty()?"中继未连接":
            EndpointCheck.OK.equals(svc.diagnostic)?"手机已回测":EndpointCheck.BLOCKED.equals(svc.diagnostic)?"网络拦截":
            EndpointCheck.TLS.equals(svc.diagnostic)?"证书错误":"外网未验证";
        String report="手机协助 1.4.0 · Android API "+Build.VERSION.SDK_INT+" · "+phase+
            (svc==null?"":svc.hasAlerts()?" · 通知已开":" · 通知已关");
        try{
            getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("协助诊断",report));
            toast("已复制诊断，不含地址和公钥");
        }catch(RuntimeException e){toast(report);}
    }
    private void notifications(){
        Intent i=new Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE,getPackageName());
        try{startActivity(i);}catch(RuntimeException e){toast("请在系统设置中开启应用通知");}
    }
    private boolean canAsk(){
        return foreground&&startState.owner==this&&!isFinishing()&&!isDestroyed()&&Actions.unlocked(this)
                &&!startState.busy&&!startState.requesting&&AssistService.active==null
                &&!AssistService.launching&&AssistService.validKey(key);
    }
    private void askConsent(){
        if(!canAsk()||dialog!=null&&dialog.isShowing())return;
        final String selected=key;
        final boolean extra=startState.root;
        String scope="配对控制端 "+selected.substring(0,8)+"…"+selected.substring(56)
            +" 可在解锁后查询应用身份和屏幕尺寸，协助窗口在前台时可打开设置首页。";
        if(extra)scope+="\n\n还可使用主页、返回、最近任务键及分屏点击和滑动。将向 Magisk 申请应用级 Root，拒绝则只开基础操作。点「确定」后按键和手势会在本页预告 3 秒，可取消。";
        show(new AlertDialog.Builder(this).setTitle("允许本次协助？")
            .setMessage(scope+"\n\n点「确定」后本次无需逐次确认。可随时停止，最长 60 分钟。请勿操作密码、支付或授权页面。")
            .setNegativeButton("取消",null)
            .setNeutralButton("逐次确认",(d,w)->beginLaunch(selected,extra,false))
            .setPositiveButton("确定",(d,w)->beginLaunch(selected,extra,true)));
    }
    private void beginLaunch(String selected,boolean extra,boolean session){
        if(!canAsk()||!key.equals(selected)||extra!=startState.root)return;
        startState.expectedKey=key;
        startState.sessionApproved=session;
        startState.rootDenied=false;startState.rootChecked=false;
        startState.validUntil=SystemClock.elapsedRealtime()+120000;
        if(Build.VERSION.SDK_INT>=33&&checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED
                &&!prefs.getBoolean("askedNotification",false)){
            prefs.edit().putBoolean("askedNotification",true).apply();
            startState.requesting=true;render();
            try{requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS},27);return;}
            catch(RuntimeException e){startState.requesting=false;}
        }
        continueLaunch();
    }
    @Override public void onRequestPermissionsResult(int request,String[] perms,int[] results){
        super.onRequestPermissionsResult(request,perms,results);
        if(request!=27||!startState.requesting)return;
        startState.requesting=false;
        if(foreground)continueLaunch();else startState.afterPermission=true;
    }
    private boolean stillApproved(){
        if(canAsk()&&key.equals(startState.expectedKey)&&key.equals(prefs.getString("public",bundled))
                &&SystemClock.elapsedRealtime()<startState.validUntil)return true;
        startState.expectedKey="";startState.sessionApproved=false;
        if(AssistService.active==null)AssistService.status="已取消启动，请解锁后重新点击";
        render();return false;
    }
    private void continueLaunch(){
        startState.afterPermission=false;
        if(!stillApproved())return;
        if(!startState.root||startState.rootChecked){launch();return;}
        final StartState state=startState;
        state.busy=true;render();
        new Thread(()->{
            boolean yes=false;
            try{yes=Actions.testRoot();}catch(Exception ignored){}
            final boolean success=yes;
            main.post(()->{
                state.busy=false;
                if(state.expectedKey.isEmpty()){
                    if(state.owner!=null)state.owner.render();
                    return;
                }
                state.rootChecked=true;state.root=success;state.rootDenied=!success;
                MainActivity current=state.owner;
                if(current!=null&&current.foreground)current.launch();
                else state.afterPermission=true;
            });
        },"local-root-check").start();
    }
    private void launch(){
        if(!stillApproved())return;
        startState.expectedKey="";
        boolean session=startState.sessionApproved;
        startState.sessionApproved=false;
        try{
            Intent i=new Intent(this,AssistService.class).putExtra("key",key)
                .putExtra("gestures",startState.root).putExtra("rootDenied",startState.rootDenied)
                .putExtra("sessionApproved",session).putExtra("copy",true);
            AssistService.start(this,i);
            startState.root=false;render();
        }catch(RuntimeException e){AssistService.launching=false;AssistService.status="未能启动，请回到前台重试";render();}
    }
    private void pair(){
        if(AssistService.active!=null||AssistService.launching||startState.busy||startState.requesting)return;
        EditText text=new EditText(this);text.setText(key);text.setTypeface(Typeface.MONOSPACE);
        text.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS|InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        text.setTextSize(15);text.setMinLines(3);text.setSelectAllOnFocus(true);
        text.setHint("64 位十六进制公钥");
        FrameLayout inputBox=new FrameLayout(this);inputBox.setPadding(dp(22),dp(12),dp(22),dp(4));inputBox.addView(text);
        AlertDialog.Builder builder=new AlertDialog.Builder(this).setTitle("配对控制端")
            .setMessage("只填写可信控制端的公钥。请勿粘贴私钥、密码或验证码。")
            .setView(inputBox)
            .setNegativeButton("取消",null).setPositiveButton("保存",null);
        if(AssistService.validKey(bundled)&&!bundled.equals(key))builder.setNeutralButton("恢复预置",null);
        AlertDialog dialog=show(builder);
        if(dialog.getButton(AlertDialog.BUTTON_NEUTRAL)!=null)dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v->text.setText(bundled));
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v->{
            String s=text.getText().toString().trim().toLowerCase(Locale.ROOT);
            if(!AssistService.validKey(s)){text.setError("请输入完整的 64 位十六进制公钥");return;}
            if(AssistService.active!=null||AssistService.launching)return;
            prefs.edit().putString("public",s).apply();key=s;startState.root=false;AssistService.status="公钥已保存";dialog.dismiss();render();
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
