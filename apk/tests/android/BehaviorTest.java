package cn.local.phoneassist;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;
import android.Manifest;
import android.app.*;
import android.content.*;
import android.content.pm.*;
import android.graphics.Rect;
import android.os.*;
import android.view.*;
import android.widget.*;
import org.json.JSONObject;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.android.controller.*;
import org.robolectric.annotation.*;
import org.robolectric.shadows.*;
import java.io.*;
import java.util.*;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.lang.reflect.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=33,qualifiers="zh-rCN-w390dp-h844dp-xhdpi")
public class BehaviorTest {
    static final String sample=String.join("",Collections.nCopies(32,"ab"));
    static final String zero=String.join("",Collections.nCopies(64,"0"));
    static final String id=String.join("",Collections.nCopies(32,"3"));
    static final String post=Manifest.permission.POST_NOTIFICATIONS;
    ActivityController<MainActivity> ac;
    MainActivity a;
    ServiceController<AssistService> sc;
    AssistService s;
    Application app;
    StringWriter remote;
    void idle() { shadowOf(Looper.getMainLooper()).idle(); }
    void waitMs(int n) { shadowOf(Looper.getMainLooper()).idleFor(n,TimeUnit.MILLISECONDS); }
    @Before public void setUp() {
        app=RuntimeEnvironment.getApplication();
        ac=Robolectric.buildActivity(MainActivity.class).setup().windowFocusChanged(true);
        a=ac.get();
        idle();
    }
    @After public void tearDown() {
        if(sc!=null)sc.destroy();
        if(ac!=null)ac.close();
        AssistService.launching=false;
        AssistService.active=null;
        AssistService.status="";
    }
    <T extends View> T find(View v,Class<T> type,String title) {
        if(type.isInstance(v)&&(title==null||((TextView)v).getText().toString().contains(title)))return type.cast(v);
        if(v instanceof ViewGroup) {
            ViewGroup g=(ViewGroup)v;
            for(int n=0;n<g.getChildCount();n++){
                T match=find(g.getChildAt(n),type,title);
                if(match!=null)return match;
            }
        }
        return null;
    }
    View root(){return a.getWindow().getDecorView();}
    TextView text(String title){TextView t=find(root(),TextView.class,title);assertNotNull("missing label "+title,t);return t;}
    Button button(String title){Button t=find(root(),Button.class,title);assertNotNull("missing button "+title,t);return t;}
    void click(String title){Button b=button(title);assertTrue(b.isEnabled());assertTrue(b.performClick());idle();}
    AlertDialog alert(){idle();AlertDialog d=ShadowAlertDialog.getLatestAlertDialog();assertTrue(d!=null && d.isShowing());return d;}
    void confirm(AlertDialog dialog, int which) {assertTrue(dialog.getButton(which).performClick());idle();}
    AlertDialog startDialog(){
        click("开始协助并复制地址");
        AlertDialog d=alert();
        assertFalse(AssistService.launching);
        assertNull(shadowOf(app).getNextStartedService());
        assertEquals("确定",d.getButton(DialogInterface.BUTTON_POSITIVE).getText().toString());
        assertEquals("取消",d.getButton(DialogInterface.BUTTON_NEGATIVE).getText().toString());
        assertEquals("逐次确认",d.getButton(DialogInterface.BUTTON_NEUTRAL).getText().toString());
        return d;
    }
    void acceptSession(){confirm(startDialog(),DialogInterface.BUTTON_POSITIVE);}
    void prepareService(){
        sc=Robolectric.buildService(AssistService.class).create();s=sc.get();
    }
    // Only inert protocol data is injected. No relay, root commands, or remote clients are used.
    void session(boolean gestures) throws Exception {
        prepareService();
        AssistService.active=s; s.gestures=gestures;s.expires=SystemClock.elapsedRealtime()+3600000;
        remote=new StringWriter();
        Field input=AssistService.class.getDeclaredField("input");
        input.setAccessible(true);input.set(s,new BufferedWriter(remote));
        AssistService.changed();idle();
        text("建立连接中");text("剩余");
        receive(new JSONObject().put("event","online").put("url","https://example-test.trycloudflare.com/mcp"));
        text("协助已开启");text("复制协助地址");
    }
    void receive(JSONObject json) throws Exception {
        Method method=AssistService.class.getDeclaredMethod("receive",JSONObject.class);
        method.setAccessible(true);
        method.invoke(s,json);
        idle();
    }
    JSONObject request(String tool,String args) throws Exception {
        return new JSONObject().put("event","request").put("tool",tool).put("id",id).put("args",new JSONObject(args));
    }
    JSONObject result() throws Exception {return new JSONObject(remote.toString().trim());}
    void approvedSession() throws Exception {
        session(false);s.sessionApproved=true;
        receive(new JSONObject().put("event","verified"));
        assertTrue(s.verified);
    }
    Notification notification(){return shadowOf(app.getSystemService(NotificationManager.class)).getNotification(73);}

    @Test public void pairAndPersist() throws Exception {
        assertTrue((a.getWindow().getAttributes().flags & WindowManager.LayoutParams.FLAG_SECURE)!=0);
        text("准备连接");button("开始协助");
        click("核对或更换公钥");
        AlertDialog d=alert();
        EditText input=find(d.getWindow().getDecorView(),EditText.class,null);
        assertNotNull(input);
        assertTrue(AssistService.validKey(input.getText().toString()));
        for (String bad:new String[]{"",zero,"abcd",sample+"a",sample.substring(1)+"h"}) {
            input.setText(bad);confirm(d,DialogInterface.BUTTON_POSITIVE);
            assertTrue(d.isShowing());assertNotNull(input.getError());
        }
        input.setText(" "+sample.toUpperCase(Locale.ROOT)+" ");
        confirm(d,DialogInterface.BUTTON_POSITIVE);
        assertFalse(d.isShowing());
        assertTrue(sample.equals(a.getSharedPreferences("controller",0).getString("public","")));
        ac.recreate();a=ac.get();idle();click("核对或更换公钥");
        AlertDialog again=alert();
        assertTrue(sample.equals(find(again.getWindow().getDecorView(),EditText.class,null).getText().toString()));
        confirm(again,DialogInterface.BUTTON_NEGATIVE);
    }

    @Test public void cancelRootAndNoAutoStart() {
        Switch sw=find(root(),Switch.class,null);
        assertFalse(sw.isChecked());sw.performClick();idle();
        assertTrue(find(root(),Switch.class,null).isChecked());
        AlertDialog d=ShadowAlertDialog.getLatestAlertDialog();
        assertTrue(d==null||!d.isShowing());
        confirm(startDialog(),DialogInterface.BUTTON_NEGATIVE);
        a.onRequestPermissionsResult(27,new String[]{post},new int[]{PackageManager.PERMISSION_GRANTED});idle();
        assertFalse(AssistService.launching);
        assertNull(AssistService.active);
        assertNull(shadowOf(app).getNextStartedService());
    }

    @Test public void launchWithoutNotificationPermission() throws Exception {
        shadowOf(app).denyPermissions(post);
        acceptSession();
        assertFalse(AssistService.launching);
        a.onRequestPermissionsResult(27,new String[]{post},new int[]{PackageManager.PERMISSION_DENIED});idle();
        assertTrue(AssistService.launching);
        Intent i=shadowOf(app).getNextStartedService();
        assertNotNull(i);
        assertTrue(AssistService.validKey(i.getStringExtra("key")));
        assertTrue(i.getBooleanExtra("sessionApproved",false));
        assertFalse(i.getBooleanExtra("gestures",true));assertTrue(i.getBooleanExtra("copy",false));
        assertFalse(button("正在启动").isEnabled());
        shadowOf(a.getSystemService(NotificationManager.class)).setNotificationsEnabled(false);
        AssistService.launching=false;
        session(false);
        text("未开启通知");
    }
    @Test public void launchWithNotificationPermission() {
        shadowOf(app).grantPermissions(post);
        acceptSession();
        Intent i=shadowOf(app).getNextStartedService();
        assertNotNull(i);assertEquals(AssistService.class.getName(),i.getComponent().getClassName());
        assertTrue(i.getBooleanExtra("sessionApproved",false));
        assertTrue(AssistService.launching);
        assertNull(shadowOf(app).getNextStartedService());
    }
    @Test public void manualModeRemainsAvailable() {
        shadowOf(app).grantPermissions(post);
        confirm(startDialog(),DialogInterface.BUTTON_NEUTRAL);
        Intent i=shadowOf(app).getNextStartedService();
        assertNotNull(i);assertFalse(i.getBooleanExtra("sessionApproved",false));
        assertFalse(i.getBooleanExtra("gestures",true));
        assertNull(shadowOf(app).getNextStartedService());
    }
    @Test public void dismissDoesNotSilentlyChooseConsent(){
        shadowOf(app).denyPermissions(post);
        startDialog().cancel();idle();
        assertFalse(a.getSharedPreferences("controller",0).getBoolean("askedNotification",false));
        ac.recreate();a=ac.get();idle();
        confirm(startDialog(),DialogInterface.BUTTON_NEGATIVE);
        assertFalse(AssistService.launching);assertNull(shadowOf(app).getNextStartedService());
    }
    @Test public void lockDuringAndroidPromptCancelsStart(){
        shadowOf(app).denyPermissions(post);
        acceptSession();
        shadowOf(a.getSystemService(KeyguardManager.class)).setIsDeviceLocked(true);
        a.onRequestPermissionsResult(27,new String[]{post},new int[]{PackageManager.PERMISSION_GRANTED});idle();
        assertFalse(AssistService.launching);assertNull(shadowOf(app).getNextStartedService());
        shadowOf(a.getSystemService(KeyguardManager.class)).setIsDeviceLocked(false);
        confirm(startDialog(),DialogInterface.BUTTON_NEGATIVE);
        assertNull(shadowOf(app).getNextStartedService());
    }
    @Test public void rejectInvalidKey() {
        prepareService();
        s.onStartCommand(new Intent().putExtra("key",zero),0,1);idle();
        assertNull(AssistService.active);
        assertTrue(shadowOf(s).isStoppedBySelf());
        text("请核对控制端公钥");
    }
    @Test public void missingBinariesFailsClosed() throws Exception {
        prepareService();
        File empty=Files.createTempDirectory("no-binaries").toFile();
        s.getApplicationInfo().nativeLibraryDir=empty.getAbsolutePath();
        shadowOf(app).grantPermissions(post);acceptSession();
        s.onStartCommand(shadowOf(app).getNextStartedService(),0,1);
        assertNotNull(shadowOf(s).getLastForegroundNotification());
        for(int n=0;n<100&&AssistService.active!=null;n++){Thread.sleep(10);idle();}
        assertNull(AssistService.active);
        assertTrue(shadowOf(s).isStoppedBySelf());
        text("安装包组件不可执行");
    }

    @Test public void rejectAndStop() throws Exception {
        session(false);
        click("复制协助地址");
        ClipData clip=a.getSystemService(ClipboardManager.class).getPrimaryClip();
        assertTrue(clip.getDescription().getExtras().getBoolean("android.content.extra.IS_SENSITIVE"));
        assertTrue(s.url.equals(clip.getItemAt(0).getText().toString()));
        receive(request("phone_identity","{}"));text("读取应用身份");
        assertFalse(button("允许一次").isEnabled());
        Notification n=notification();assertNotNull(n);
        assertEquals("请核对本次操作",n.extras.getString(Notification.EXTRA_TITLE));
        assertTrue(shadowOf(n.contentIntent).isImmutable());
        assertTrue(shadowOf(n.actions[0].actionIntent).isImmutable());
        Intent stop=shadowOf(n.actions[0].actionIntent).getSavedIntent();
        assertEquals(AssistService.STOP,stop.getAction());
        click("拒绝");
        assertNull(s.pending);
        assertFalse(result().getBoolean("ok"));assertEquals(id,result().getString("id"));
        assertEquals("手机协助已开启",notification().extras.getString(Notification.EXTRA_TITLE));
        s.onStartCommand(stop,0,2);idle();
        assertNull(AssistService.active);text("协助已停止");
    }

    @Test public void approvalDelayThenDisplay() throws Exception {
        session(false);receive(request("phone_display","{}"));
        Button allow=button("允许一次");
        assertFalse(allow.isEnabled());
        allow.performClick();idle();
        assertTrue(remote.toString().isEmpty());assertNotNull(s.pending);
        waitMs(1100);assertTrue(allow.isEnabled());
        assertTrue(a.hasWindowFocus());click("允许一次");
        assertNull(s.pending);assertTrue(result().getBoolean("ok"));
        assertTrue(result().getString("value").matches("[0-9]+x[0-9]+"));
        text("上次操作已完成");
        String prev=remote.toString();allow.performClick();idle();
        assertEquals(prev,remote.toString());
        click("停止协助");assertNull(AssistService.active);text("准备连接");
    }

    @Test public void sessionAllowsRepeatedDisplayCallsUntilStopped() throws Exception {
        approvedSession();
        for(int n=1;n<=3;n++){
            String token=String.format(Locale.ROOT,"%032x",n);
            receive(request("phone_display","{}").put("id",token));
            assertNull(s.pending);assertNull(find(root(),Button.class,"允许一次"));
            assertEquals(1,remote.toString().trim().split("\\r?\\n").length);
            JSONObject out=result();
            assertTrue(out.getBoolean("ok"));assertEquals(token,out.getString("id"));
            assertTrue(out.getString("value").matches("[0-9]+x[0-9]+"));
            assertEquals(1,notification().actions.length);
            remote.getBuffer().setLength(0);
        }
        click("停止协助");assertFalse(s.sessionApproved);assertNull(AssistService.active);
        receive(new JSONObject().put("event","verified"));
        receive(request("phone_settings","{}"));
        assertTrue(remote.toString().isEmpty());assertNull(shadowOf(a).getNextStartedActivity());
        confirm(startDialog(),DialogInterface.BUTTON_NEGATIVE);
        assertNull(shadowOf(app).getNextStartedService());
    }
    @Test public void notificationStopAlsoRevokesSessionConsent() throws Exception {
        approvedSession();
        Intent stop=shadowOf(notification().actions[0].actionIntent).getSavedIntent();
        s.onStartCommand(stop,0,2);idle();
        assertFalse(s.sessionApproved);assertNull(AssistService.active);
        receive(request("phone_display","{}"));
        assertTrue(remote.toString().isEmpty());
    }
    @Test public void expiredSessionCannotRunOrCarryConsent() throws Exception {
        approvedSession();
        s.expires=SystemClock.elapsedRealtime();
        receive(request("phone_settings","{}"));
        assertNull(AssistService.active);assertFalse(s.sessionApproved);assertNull(s.pending);
        assertNull(shadowOf(a).getNextStartedActivity());assertTrue(remote.toString().isEmpty());
    }
    @Test public void sessionRequiresVerifiedController() throws Exception {
        session(false);s.sessionApproved=true;
        receive(request("phone_settings","{}"));
        assertFalse(result().getBoolean("ok"));assertNull(s.pending);
        receive(new JSONObject().put("event","verified"));
        assertNull(shadowOf(a).getNextStartedActivity());
    }
    @Test public void sessionOpensSettingsOnceInForeground() throws Exception {
        approvedSession();
        receive(request("phone_settings","{}"));
        assertTrue(result().getBoolean("ok"));assertNull(s.pending);
        Intent settings=shadowOf(a).getNextStartedActivity();
        assertNotNull(settings);
        assertEquals(android.provider.Settings.ACTION_SETTINGS,settings.getAction());
        assertNull(shadowOf(a).getNextStartedActivity());
    }
    @Test public void sessionNeverOpensSettingsFromBackground() throws Exception {
        approvedSession();ac.pause();
        receive(request("phone_settings","{}"));
        assertFalse(result().getBoolean("ok"));assertNull(s.pending);
        ac.resume().windowFocusChanged(true);idle();
        assertNull(shadowOf(a).getNextStartedActivity());
    }
    @Test public void noSessionReadInBackgroundWithoutNotification() throws Exception {
        approvedSession();
        shadowOf(a.getSystemService(NotificationManager.class)).setNotificationsEnabled(false);
        ac.pause();receive(request("phone_display","{}"));
        assertFalse(result().getBoolean("ok"));assertNull(s.pending);
        String refusal=remote.toString();
        ac.resume().windowFocusChanged(true);idle();
        assertEquals(refusal,remote.toString());
    }
    @Test public void sessionRejectsWhileLockedWithoutReplayingOnUnlock() throws Exception {
        approvedSession();
        KeyguardManager km=a.getSystemService(KeyguardManager.class);
        shadowOf(km).setIsDeviceLocked(true);
        receive(request("phone_display","{}"));
        assertFalse(result().getBoolean("ok"));assertNull(s.pending);
        String refusal=remote.toString();
        shadowOf(km).setIsDeviceLocked(false);
        AssistService.changed();idle();assertEquals(refusal,remote.toString());
    }

    @Test public void refusalOnLockedDevice() throws Exception {
        session(false);receive(request("phone_display","{}"));waitMs(1100);
        shadowOf(a.getSystemService(KeyguardManager.class)).setIsDeviceLocked(true);
        click("允许一次");assertFalse(result().getBoolean("ok"));text("请解锁");
    }

    @Test public void requestDismissAndTimeout() throws Exception {
        session(false);receive(request("phone_display","{}"));waitMs(1100);
        Button allow=button("允许一次");
        receive(new JSONObject().put("event","clear").put("id",id));
        assertNull(s.pending);
        allow.performClick();idle();assertTrue(remote.toString().isEmpty());
        text("控制端已取消请求");
        receive(request("phone_display","{}"));waitMs(40100);
        assertNull(s.pending);
        assertFalse(result().getBoolean("ok"));text("已超时");
    }

    @Test public void failClosedMalformedRelayAddress() throws Exception {
        session(false);receive(new JSONObject().put("event","online").put("url","http://invalid.invalid/mcp"));
        assertNull(AssistService.active);text("协助通道发生异常");
    }
    @Test public void requestInBackground() throws Exception {
        session(false);ac.pause();
        assertNull(AssistService.observer);
        receive(request("phone_display","{}"));assertNotNull(s.pending);
        assertNull(find(root(),Button.class,"允许一次"));
        ac.resume().windowFocusChanged(true);idle();assertNotNull(button("允许一次"));
        assertFalse(button("允许一次").isEnabled());click("拒绝");
    }
    @Test public void disabledGesturesAndNoSplit() throws Exception {
        session(false);receive(request("phone_key","{key:'home'}"));
        assertNull(find(root(),Button.class,"允许一次"));text("本次未开启按键与手势");click("拒绝");
        s.gestures=true;
        receive(request("phone_swipe","{x1:1,y1:2,x2:3,y2:4,duration_ms:100}"));
        assertNull(find(root(),Button.class,"允许一次"));text("需要先将目标应用与手机协助分屏");click("拒绝");
    }
    @Test public void gestureValidationOnly() throws Exception {
        Rect appPane=new Rect(120,240,400,740);
        assertTrue(Actions.sameOutsidePane(appPane,10,300,119,300));
        assertTrue(Actions.sameOutsidePane(appPane,400,300,520,300));
        assertFalse(Actions.sameOutsidePane(appPane,119,300,400,300));
        assertFalse(Actions.sameOutsidePane(appPane,180,240,180,240));
        assertFalse(Actions.sameOutsidePane(appPane,120,200,100,300));
        shadowOf(a).setInMultiWindowMode(true);
        Rect screen=Actions.screen(a);
        assertTrue(screen.height()>0&&screen.width()>0);
        for(String[] denied:new String[][]{
                {"phone_key","{key:'unknown'}"},{"phone_tap","{x:-1,y:1}"},{"phone_tap","{x:1.5,y:1}"},
                {"phone_tap","{x:1,y:1}"},{"phone_tap","{x:"+screen.width()+",y:1}"},{"phone_tap","{x:1,y:"+screen.height()+"}"},
                {"phone_swipe","{x1:0,y1:0,x2:1,y2:1,duration_ms:49}"},{"unknown","{}"}}) {
            final AssistService.Request r=new AssistService.Request(request(denied[0],denied[1]));
            assertThrows(IllegalArgumentException.class,()->Actions.plan(a,r,true));
        }
        for(String key:new String[]{"home","back","recents"}) {
            AssistService.Request r=new AssistService.Request(request("phone_key","{key:'"+key+"'}"));
            assertTrue(Actions.plan(a,r,true).privileged());
        }
    }

    @Test public void offlineReconnection() throws Exception {
        session(false);
        long expires=s.expires;
        receive(request("phone_display","{}"));waitMs(1100);
        assertTrue(button("允许一次").isEnabled());
        receive(new JSONObject().put("event","offline"));
        assertSame(s,AssistService.active);
        assertTrue(s.url.isEmpty());assertNull(s.pending);
        assertNull(find(root(),Button.class,"允许一次"));
        assertNull(find(root(),Button.class,"复制协助地址"));
        text("网络中断");text("建立连接中");
        assertFalse(result().getBoolean("ok"));assertEquals(id,result().getString("id"));
        String testUrl="https://example-reconnected.trycloudflare.com/mcp";
        receive(new JSONObject().put("event","online").put("url",testUrl));
        assertSame(s,AssistService.active);assertEquals(expires,s.expires);
        assertEquals(testUrl,s.url);text("协助已开启");text("等待验证");
        assertNotNull(button("复制协助地址"));assertNull(s.pending);
        assertNull(find(root(),Button.class,"允许一次"));
    }
    @Test public void expiryTimer() throws Exception {
        session(false);receive(request("phone_display","{}"));
        s.expires=SystemClock.elapsedRealtime()+17500;
        Method tick=AssistService.class.getDeclaredMethod("expiryCheck");
        tick.setAccessible(true);tick.invoke(s);
        waitMs(17499);assertSame(s,AssistService.active);assertNotNull(s.pending);
        waitMs(1);assertNull(AssistService.active);assertNull(s.pending);
        assertTrue(s.url.isEmpty());text("会话已到期");text("准备连接");assertTrue(shadowOf(s).isStoppedBySelf());
        assertTrue(remote.toString().isEmpty());
    }
    @Test public void lateEventAfterWake() throws Exception {
        session(false);
        s.expires=SystemClock.elapsedRealtime();
        receive(request("phone_display","{}"));
        assertNull(AssistService.active);assertNull(s.pending);
        assertNull(find(root(),Button.class,"允许一次"));
        text("会话已到期");assertTrue(shadowOf(s).isStoppedBySelf());
    }

    @Test public void rotatedDuringPermission() throws Exception {
        shadowOf(app).denyPermissions(post);acceptSession();assertFalse(AssistService.launching);
        ac.recreate();a=ac.get();idle();
        a.onRequestPermissionsResult(27,new String[]{post},new int[]{PackageManager.PERMISSION_GRANTED});idle();
        Intent launch=shadowOf(app).getNextStartedService();
        assertNotNull(launch);
        assertTrue(launch.getBooleanExtra("sessionApproved",false));
        assertFalse(launch.getBooleanExtra("gestures",true));
        a.onRequestPermissionsResult(27,new String[]{post},new int[]{PackageManager.PERMISSION_GRANTED});idle();
        assertNull(shadowOf(app).getNextStartedService());
    }
    @Test public void notifyPermissionNotAskedAgain(){
        shadowOf(app).denyPermissions(post);
        a.getSharedPreferences("controller",0).edit().putBoolean("askedNotification",true).commit();
        acceptSession();assertTrue(AssistService.launching);
        assertNotNull(shadowOf(app).getNextStartedService());
    }
    @Test public void channelMuted() throws Exception {
        session(false);
        NotificationManager nm=a.getSystemService(NotificationManager.class);
        nm.deleteNotificationChannel(AssistService.CHANNEL);
        nm.createNotificationChannel(new NotificationChannel(AssistService.CHANNEL,"test",NotificationManager.IMPORTANCE_NONE));
        AssistService.changed();idle();
        text("未开启通知");click("打开通知设置");
        Intent settings=shadowOf(a).getNextStartedActivity();
        assertEquals(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS,settings.getAction());
    }
    @Test public void onlineDoesNotImplyVerified()throws Exception{
        session(false);assertFalse(s.verified);text("等待验证");
        receive(new JSONObject().put("event","verified"));assertTrue(s.verified);text("控制端已验证");
        receive(new JSONObject().put("event","offline"));assertFalse(s.verified);
        receive(new JSONObject().put("event","retry").put("attempt",2));text("第 2 次");
        receive(request("phone_display","{}"));assertNull(s.pending);assertFalse(result().getBoolean("ok"));
    }
    @Test public void clipboardAndShare()throws Exception{
        session(false);
        ClipboardManager cb=a.getSystemService(ClipboardManager.class);
        cb.setPrimaryClip(ClipData.newPlainText("existing","preserve"));
        assertFalse(s.copied);s.autoCopy=true;AssistService.changed();idle();
        assertTrue(s.copied);assertFalse(s.autoCopy);
        assertEquals(s.url,cb.getPrimaryClip().getItemAt(0).getText().toString());
        assertTrue(cb.getPrimaryClip().getDescription().getExtras().getBoolean("android.content.extra.IS_SENSITIVE"));
        text("地址已复制");
        cb.setPrimaryClip(ClipData.newPlainText("existing","preserve"));
        receive(new JSONObject().put("event","verified"));
        assertEquals("preserve",cb.getPrimaryClip().getItemAt(0).getText().toString());
        click("分享地址");Intent chooser=shadowOf(a).getNextStartedActivity();
        assertEquals(Intent.ACTION_CHOOSER,chooser.getAction());
        Intent send=chooser.getParcelableExtra(Intent.EXTRA_INTENT);
        assertEquals(s.url,send.getStringExtra(Intent.EXTRA_TEXT));
        assertNull(send.getPackage());
    }
    @Test public void hiddenNeverCopies()throws Exception{
        session(false);
        ClipboardManager cb=a.getSystemService(ClipboardManager.class);
        cb.setPrimaryClip(ClipData.newPlainText("existing","preserve"));
        s.autoCopy=true;a.onUserLeaveHint();ac.pause();AssistService.changed();idle();
        ac.resume().windowFocusChanged(true);idle();
        assertFalse(s.copied);
        assertEquals("preserve",cb.getPrimaryClip().getItemAt(0).getText().toString());
    }
    @Test public void rejectFromNotificationOnlyOnce()throws Exception{
        session(false);receive(request("phone_display","{}"));
        Notification n=notification();assertEquals(2,n.actions.length);
        Intent reject=shadowOf(n.actions[1].actionIntent).getSavedIntent();
        assertEquals(AssistService.DENY,reject.getAction());assertTrue(shadowOf(n.actions[1].actionIntent).isImmutable());
        s.onStartCommand(reject,0,2);idle();assertNull(s.pending);assertFalse(result().getBoolean("ok"));
        receive(request("phone_display","{}").put("id",String.join("",Collections.nCopies(32,"4"))));
        s.onStartCommand(reject,0,3);assertNotNull(s.pending);
        click("拒绝");
    }
    @Test public void disconnectAndPipeBreak()throws Exception{
        session(false);receive(request("phone_display","{}"));
        Field input=AssistService.class.getDeclaredField("input");
        input.setAccessible(true);((BufferedWriter)input.get(s)).close();
        receive(new JSONObject().put("event","offline"));
        assertNull(AssistService.active);assertEquals("连接已中断",AssistService.status);
    }
    @Test public void resizeAndSystemBarsAreRejected()throws Exception{
        AssistService.Request r=new AssistService.Request(request("phone_tap","{x:500,y:1350}"));
        Rect screen=new Rect(0,0,1080,1920),safe=new Rect(30,90,1050,1830);
        Rect own=new Rect(0,0,1080,900);
        Actions.validatePane(r,screen,safe,own,0,24,500,1350,500,1350);
        assertThrows(IllegalArgumentException.class,()->Actions.validatePane(r,screen,safe,new Rect(0,0,1080,770),0,24,500,1350,500,1350));
        assertThrows(IllegalArgumentException.class,()->Actions.validatePane(r,screen,safe,own,2,24,500,1350,500,1350));
        assertThrows(IllegalArgumentException.class,()->Actions.validatePane(r,screen,safe,own,0,24,500,1350,500,1885));
        assertThrows(IllegalArgumentException.class,()->Actions.validatePane(r,screen,safe,own,0,24,500,917,500,1350));
        assertThrows(IllegalArgumentException.class,()->Actions.validatePane(r,screen,safe,new Rect(50,100,800,900),0,24,500,1350,500,1350));
    }
    @Test public void suspendedRequestExpiresOnResume()throws Exception{
        session(false);receive(request("phone_display","{}"));ac.pause();
        waitMs(42000);ac.resume().windowFocusChanged(true);idle();
        assertNull(s.pending);assertFalse(result().getBoolean("ok"));
    }

    @Test public void diagnosticsExcludeRawData() throws Exception {
        session(false);
        receive(new JSONObject().put("event","error").put("message","域名异常 https://example-test.trycloudflare.com/mcp private-marker"));
        click("复制诊断信息");
        String report=a.getSystemService(ClipboardManager.class).getPrimaryClip().getItemAt(0).getText().toString();
        assertTrue(report.contains("域名解析失败"));
        assertFalse(report.contains("example-test"));assertFalse(report.contains("private-marker"));
    }
    @Test public void staleStopCannotCloseNewSession() throws Exception {
        session(false);
        Intent old=shadowOf(notification().actions[0].actionIntent).getSavedIntent();
        old.putExtra("session",old.getIntExtra("session",0)+1);
        s.onStartCommand(old,0,2);
        assertSame(s,AssistService.active);
    }
    @Test public void userLeavingDuringPromptCancelsStart(){
        shadowOf(app).denyPermissions(post);
        acceptSession();a.onUserLeaveHint();ac.pause().stop();
        a.onRequestPermissionsResult(27,new String[]{post},new int[]{PackageManager.PERMISSION_GRANTED});
        ac.restart().start().resume().windowFocusChanged(true);idle();
        assertNull(shadowOf(app).getNextStartedService());
        assertFalse(AssistService.launching);
        confirm(startDialog(),DialogInterface.BUTTON_NEGATIVE);
    }
    @Test public void permissionOverlayDoesNotCancelStart() {
        shadowOf(app).denyPermissions(post);acceptSession();
        a.onUserLeaveHint();ac.pause();
        a.onRequestPermissionsResult(27,new String[]{post},new int[]{PackageManager.PERMISSION_GRANTED});
        assertNull(shadowOf(app).getNextStartedService());
        ac.resume().windowFocusChanged(true);idle();
        Intent started=shadowOf(app).getNextStartedService();
        assertNotNull(started);assertTrue(started.getBooleanExtra("sessionApproved",false));
        assertNull(shadowOf(app).getNextStartedService());
    }
    @Test public void grantsCannotBeReused() throws Exception {
        shadowOf(app).grantPermissions(post);acceptSession();
        Intent launch=shadowOf(app).getNextStartedService();
        assertNotNull(launch);
        prepareService();
        s.getApplicationInfo().nativeLibraryDir=Files.createTempDirectory("no-components").toString();
        s.onStartCommand(launch,0,1);
        for(int n=0;n<100&&AssistService.active!=null;n++){Thread.sleep(10);idle();}
        assertNull(AssistService.active);sc.destroy();
        prepareService();s.onStartCommand(launch,0,2);idle();
        assertNull(AssistService.active);assertFalse(s.sessionApproved);
        text("启动授权已失效");
    }
    @Test public void stopNotificationRemainsValidAcrossUpdates() throws Exception {
        approvedSession();
        PendingIntent stop=notification().actions[0].actionIntent;
        receive(request("phone_display","{}"));
        assertFalse(shadowOf(stop).isCanceled());
        assertEquals(stop,notification().actions[0].actionIntent);
        s.onStartCommand(shadowOf(stop).getSavedIntent(),0,1);idle();
        assertNull(AssistService.active);
    }
    @Test public void approvedReconnectRequiresSameAddressAndVerification() throws Exception {
        approvedSession();long expiry=s.expires;
        receive(new JSONObject().put("event","offline"));
        receive(new JSONObject().put("event","online").put("url","https://example-test.trycloudflare.com/mcp"));
        receive(request("phone_display","{}"));
        assertFalse(result().getBoolean("ok"));assertFalse(s.verified);
        remote.getBuffer().setLength(0);
        receive(new JSONObject().put("event","verified"));
        receive(request("phone_display","{}"));assertTrue(result().getBoolean("ok"));
        assertEquals(expiry,s.expires);
        receive(new JSONObject().put("event","offline"));
        receive(new JSONObject().put("event","online").put("url","https://other.trycloudflare.com/mcp"));
        assertNull(AssistService.active);assertFalse(s.sessionApproved);
    }
    @Test public void challengeRotationEndsPriorApproval() throws Exception {
        approvedSession();
        receive(new JSONObject().put("event","offline"));
        receive(new JSONObject().put("event","online").put("url","https://example-test.trycloudflare.com/mcp")
            .put("session",String.join("",Collections.nCopies(48,"a"))));
        assertNull(AssistService.active);assertFalse(s.sessionApproved);
    }
    @Test public void unselectedInputIsNotGranted() throws Exception {
        approvedSession();receive(request("phone_key","{key:'home'}"));
        assertNull(s.pending);assertFalse(result().getBoolean("ok"));
        assertNull(find(root(),Button.class,"允许一次"));
    }
    void previewOnly()throws Exception{
        approvedSession();s.gestures=true;
        receive(request("phone_key","{key:'home'}"));waitMs(100);
        assertNotNull(s.pending);assertNotNull(s.pending.preview);
        assertTrue(s.pending.runAt>SystemClock.elapsedRealtime());
        assertFalse(s.executing);
        assertNull(find(root(),Button.class,"允许一次"));
        button("取消本次操作");text("返回桌面");
    }
    @Test public void cancelPreviewKeepsSession() throws Exception {
        previewOnly();waitMs(1000);
        click("取消本次操作");assertTrue(s.sessionApproved);assertNull(s.pending);
        waitMs(4000);assertFalse(result().getBoolean("ok"));assertFalse(s.executing);
    }
    @Test public void stopRevokesPreviewAndDelayedWork() throws Exception {
        previewOnly();waitMs(500);
        AssistService.Request r=s.pending;click("停止协助");waitMs(4000);
        assertNull(s.pending);assertTrue(r.cancelled);
        assertNull(AssistService.active);assertFalse(s.sessionApproved);
        assertTrue(remote.toString().isEmpty());
    }
    @Test public void focusLossDiscardsInputPreview()throws Exception{
        previewOnly();a.onWindowFocusChanged(false);assertNull(s.pending);
        a.onWindowFocusChanged(true);waitMs(4000);
        assertFalse(result().getBoolean("ok"));assertFalse(s.executing);
    }
    @Test public void networkLossDiscardsInputPreview()throws Exception{
        previewOnly();receive(new JSONObject().put("event","offline"));
        assertNull(s.pending);waitMs(4000);assertFalse(result().getBoolean("ok"));
        assertFalse(s.verified);assertFalse(s.executing);
    }
    @Test public void controllerCancellationDiscardsPreview()throws Exception{
        previewOnly();receive(new JSONObject().put("event","clear").put("id",id));
        assertNull(s.pending);waitMs(4000);assertFalse(s.executing);
        assertTrue(remote.toString().isEmpty());
    }
}
