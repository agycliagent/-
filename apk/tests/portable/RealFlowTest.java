package cn.local.phoneassist;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

import android.Manifest;
import android.app.*;
import android.content.*;
import android.os.*;
import android.provider.Settings;
import android.view.*;
import android.widget.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.concurrent.TimeUnit;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.android.controller.*;
import org.robolectric.annotation.*;
import org.robolectric.shadows.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, qualifiers = "zh-rCN-w390dp-h844dp-xhdpi")
public class RealFlowTest {
  static final String post = Manifest.permission.POST_NOTIFICATIONS;
  ActivityController<MainActivity> ac;
  MainActivity a;
  ServiceController<AssistService> sc;
  AssistService s;
  Application app;

  void idle() {
    shadowOf(Looper.getMainLooper()).idle();
  }

  void waitMs(int n) {
    shadowOf(Looper.getMainLooper()).idleFor(n, TimeUnit.MILLISECONDS);
  }

  @Before
  public void setUp() {
    app = RuntimeEnvironment.getApplication();
    ac = Robolectric.buildActivity(MainActivity.class).setup().windowFocusChanged(true);
    a = ac.get();
    idle();
  }

  @After
  public void tearDown() {
    if (sc != null) sc.destroy();
    if (ac != null) ac.close();
    AssistService.launching = false;
    AssistService.active = null;
    AssistService.status = "";
  }

  <T extends View> T find(View v, Class<T> type, String title) {
    if (type.isInstance(v)
        && (title == null || ((TextView) v).getText().toString().contains(title)))
      return type.cast(v);
    if (v instanceof ViewGroup) {
      ViewGroup g = (ViewGroup) v;
      for (int n = 0; n < g.getChildCount(); n++) {
        T match = find(g.getChildAt(n), type, title);
        if (match != null) return match;
      }
    }
    return null;
  }

  View root() {
    return a.getWindow().getDecorView();
  }

  TextView text(String title) {
    TextView t = find(root(), TextView.class, title);
    assertNotNull("missing label " + title, t);
    return t;
  }

  Button button(String title) {
    Button t = find(root(), Button.class, title);
    assertNotNull("missing button " + title, t);
    return t;
  }

  void click(String title) {
    Button b = button(title);
    assertTrue(b.isEnabled());
    assertTrue(b.performClick());
    idle();
  }

  AlertDialog alert() {
    idle();
    AlertDialog d = ShadowAlertDialog.getLatestAlertDialog();
    assertTrue(d != null && d.isShowing());
    return d;
  }

  void confirm(AlertDialog dialog, int which) {
    assertTrue(dialog.getButton(which).performClick());
    idle();
  }

  void prepareService() {
    sc = Robolectric.buildService(AssistService.class).create();
    s = sc.get();
  }

  final Path td = Paths.get(System.getenv("FLOW_DIR"));

  String read(String fn) throws Exception {
    return new String(Files.readAllBytes(td.resolve(fn)), StandardCharsets.UTF_8).trim();
  }

  void signal(String which) throws IOException {
    Files.createFile(td.resolve(which));
  }

  interface IsReady {
    boolean ok() throws Exception;
  }

  void await(String label, IsReady f) throws Exception {
    long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
    do {
      idle();
      if (f.ok()) return;
      Thread.sleep(20);
    } while (System.nanoTime() < limit);
    throw new AssertionError(label + " timed out, UI status: " + AssistService.status);
  }

  java.lang.Process controller(String type) throws IOException {
    String py = System.getenv("FLOW_PYTHON"), ctl = System.getenv("FLOW_CTL");
    return new ProcessBuilder(py, "-I", "-B", ctl, "--fixture-client", type).inheritIO().start();
  }

  void reconnect() throws Exception {
    String before = System.clearProperty("phone.mock.session");
    assertNotNull(before);
    signal("simulate-offline");
    await("offline", () -> s.url.isEmpty());
    text("网络中断");
    assertFalse(s.verified);
    signal("simulate-online");
    await("online", () -> !s.url.isEmpty());
    await("reconnected self-check", () -> s.diagnostic.equals(EndpointCheck.OK));
    assertTrue(before.equals(System.getProperty("phone.mock.session")));
    assertFalse(s.verified);
    System.out.println(
        "Reconnected: app rechecked challenge and still requires verified controller");
  }

  void withoutReview(String type) throws Exception {
    java.lang.Process client = controller(type);
    try {
      await(
          type,
          () -> {
            assertNull("unexpected review prompt", find(root(), Button.class, "允许一次"));
            return !client.isAlive();
          });
      assertEquals(0, client.exitValue());
      assertNull(s.pending);
      assertEquals(!type.equals("unpaired"), s.verified);
    } finally {
      if (client.isAlive()) client.destroyForcibly();
    }
  }

  void request(String type) throws Exception {
    java.lang.Process client = controller(type);
    try {
      await("Signed request", () -> s.pending != null || !client.isAlive());
      assertNotNull(s.pending);
      assertEquals("phone_display", s.pending.tool);
      assertTrue("Controller not verified", s.verified);
      text("读取屏幕尺寸");
      assertFalse(button("允许一次").isEnabled());
      if (type.equals("approve")) {
        waitMs(1500);
        click("允许一次");
      } else if (type.equals("reject")) {
        click("拒绝");
      } else if (type.equals("notify")) {
        Notification n =
            shadowOf(app.getSystemService(NotificationManager.class)).getNotification(73);
        assertEquals(2, n.actions.length);
        assertEquals("拒绝本次", n.actions[1].title.toString());
        Intent deny = shadowOf(n.actions[1].actionIntent).getSavedIntent();
        s.onStartCommand(deny, 0, 3);
        idle();
        assertNull(s.pending);
      } else if (type.equals("offline")) {
        reconnect();
      }
      assertTrue(client.waitFor(10, TimeUnit.SECONDS));
      assertEquals(0, client.exitValue());
      idle();
      assertNull(s.pending);
    } finally {
      if (client.isAlive()) client.destroyForcibly();
    }
  }

  Intent start(boolean once) throws Exception {
    System.clearProperty("phone.mock.session");
    Files.deleteIfExists(td.resolve("startup-attempt"));
    click("开始协助并复制地址");
    AlertDialog permission = alert();
    assertNull(shadowOf(app).getNextStartedService());
    int choice = once ? DialogInterface.BUTTON_POSITIVE : DialogInterface.BUTTON_NEUTRAL;
    assertEquals(once ? "确定" : "逐次确认", permission.getButton(choice).getText().toString());
    confirm(permission, choice);
    Intent launch = shadowOf(app).getNextStartedService();
    assertNotNull(launch);
    assertTrue(read("temp-public").equals(launch.getStringExtra("key")));
    assertTrue(launch.getBooleanExtra("copy", false));
    assertFalse(launch.getBooleanExtra("gestures", true));
    assertEquals(once, launch.getBooleanExtra("sessionApproved", false));
    prepareService();
    s.getApplicationInfo().nativeLibraryDir = td.toString();
    s.onStartCommand(launch, 0, 1);
    assertNotNull(shadowOf(s).getLastForegroundNotification());
    await("first transient failure", () -> AssistService.status.contains("第 2 次"));
    System.out.println("Retried transient startup failure");
    await("ready", () -> !s.url.isEmpty() || AssistService.active == null);
    assertSame(AssistService.status, s, AssistService.active);
    await("self-check", () -> s.diagnostic.equals(EndpointCheck.OK));
    assertTrue("clipboard auto-copy", s.copied);
    ClipData clip = a.getSystemService(ClipboardManager.class).getPrimaryClip();
    assertTrue(clip.getDescription().getExtras().getBoolean("android.content.extra.IS_SENSITIVE"));
    assertTrue(s.url.equals(clip.getItemAt(0).getText().toString()));
    assertFalse(s.verified);
    System.out.println(
        "Matched local session with empty unsigned challenge. Controller remains unverified.");
    return launch;
  }

  void stop() throws Exception {
    long bridge = Long.parseLong(read("bridge-pid")), relay = Long.parseLong(read("stub-pid"));
    assertTrue(
        Files.exists(Paths.get("/proc/" + relay)) && Files.exists(Paths.get("/proc/" + bridge)));
    click("停止协助");
    assertNull(AssistService.active);
    await(
        "both children stopped",
        () ->
            !Files.exists(Paths.get("/proc/" + relay))
                && !Files.exists(Paths.get("/proc/" + bridge)));
    assertTrue(shadowOf(s).isStoppedBySelf());
    sc.destroy();
    sc = null;
    System.out.println(
        "Android service, real ARM64 bridge, stub relay: both child processes stopped");
  }

  @Test
  public void signedMcpWithRealBridge() throws Exception {
    assertEquals(
        "Run via the isolated local_flow.py harness",
        "ready",
        System.getProperty("phone.mock.https"));
    if (find(root(), Button.class, "配对控制端") != null) click("配对控制端");
    else click("核对或更换公钥");
    AlertDialog d = alert();
    EditText field = find(d.getWindow().getDecorView(), EditText.class, null);
    field.setText(read("temp-public"));
    confirm(d, DialogInterface.BUTTON_POSITIVE);
    shadowOf(app).grantPermissions(post);

    Intent firstLaunch = start(true);
    String firstSession = System.getProperty("phone.mock.session");
    assertNotNull(firstSession);
    withoutReview("unpaired");
    withoutReview("display");
    assertTrue(s.hasAlerts());
    ac.pause();
    withoutReview("display");
    KeyguardManager lock = app.getSystemService(KeyguardManager.class);
    shadowOf(lock).setIsDeviceLocked(true);
    withoutReview("locked");
    shadowOf(lock).setIsDeviceLocked(false);
    withoutReview("background-settings");
    ac.resume().windowFocusChanged(true);
    idle();
    assertNull(shadowOf(a).getNextStartedActivity());
    reconnect();
    withoutReview("unpaired");
    withoutReview("display");
    withoutReview("settings");
    Intent settings = shadowOf(a).getNextStartedActivity();
    assertNotNull(settings);
    assertEquals(Settings.ACTION_SETTINGS, settings.getAction());
    assertNull(shadowOf(a).getNextStartedActivity());
    System.out.println("Repeated signed calls and foreground Settings intent with one consent");
    stop();

    // Same activity, same controller. A stopped grant may not survive the next Start.
    prepareService();
    s.getApplicationInfo().nativeLibraryDir = td.toString();
    s.onStartCommand(new Intent(firstLaunch), 0, 1);
    assertNull(AssistService.active);
    assertNull(shadowOf(s).getLastForegroundNotification());
    assertTrue(shadowOf(s).isStoppedBySelf());
    sc.destroy();
    sc = null;
    System.out.println("Restart with stale Android launch intent rejected");

    click("开始协助并复制地址");
    confirm(alert(), DialogInterface.BUTTON_NEGATIVE);
    assertNull(shadowOf(app).getNextStartedService());
    assertNull(AssistService.active);
    assertFalse(AssistService.launching);
    start(false);
    assertNotNull(System.getProperty("phone.mock.session"));
    assertFalse(firstSession.equals(System.getProperty("phone.mock.session")));
    request("approve");
    request("reject");
    request("notify");
    request("offline");
    request("approve");
    stop();
  }
}
