package sandbox;

import android.app.Activity;
import android.app.Service;
import android.app.Application;
import android.app.Notification;
import android.app.NotificationManager;
import android.content.Context;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.ServiceInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import android.widget.Button;
import static org.junit.Assert.*;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowService;
import cn.local.phoneassist.MainActivity;
import cn.local.phoneassist.AssistService;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=33)
public class AppProbe {
    static final String pkg = "cn.local.phoneassist";

    @Test public void manifest() throws Exception {
        Application app = RuntimeEnvironment.getApplication();
        assertEquals(33, Build.VERSION.SDK_INT);
        assertEquals(pkg, app.getPackageName());
        PackageManager pm = app.getPackageManager();
        ActivityInfo activity = pm.getActivityInfo(new ComponentName(app, MainActivity.class),0);
        ServiceInfo service = pm.getServiceInfo(new ComponentName(app, AssistService.class),0);
        assertTrue(activity.exported);
        assertFalse(service.exported);
        assertNotNull(pm.getLaunchIntentForPackage(pkg));
        System.out.println("package=" + app.getPackageName() + ", target SDK=" + app.getApplicationInfo().targetSdkVersion + ", launch activity=" + activity.name + ", non-exported service=" + service.name);
    }

    static List<Button> buttons(View view) {
        List<Button> out = new ArrayList<>();
        if (view instanceof Button) out.add((Button)view);
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup)view;
            for (int i=0; i < group.getChildCount(); i++) out.addAll(buttons(group.getChildAt(i)));
        }
        return out;
    }

    @Test public void activity() {
        try (ActivityController<MainActivity> c = Robolectric.buildActivity(MainActivity.class)) {
            c.create().start().resume().visible();
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            MainActivity a = c.get();
            assertEquals(pkg, a.getPackageName());
            List<Button> initial = buttons(a.getWindow().getDecorView());
            assertFalse(initial.isEmpty());
            for (Button b: initial) System.out.println("button=" + b.getText() + " enabled=" + b.isEnabled());
            c.recreate();
            MainActivity b = c.get();
            assertNotSame(a,b);
            assertEquals(initial.size(), buttons(b.getWindow().getDecorView()).size());
            c.pause().stop().destroy();
        }
    }
}
