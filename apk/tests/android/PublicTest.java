package cn.local.phoneassist;
import static org.junit.Assert.*;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.widget.EditText;
import org.junit.Test;
import org.robolectric.annotation.Config;
import org.robolectric.RobolectricTestRunner;
import org.junit.runner.RunWith;
@RunWith(RobolectricTestRunner.class)
@Config(sdk=33,qualifiers="zh-rCN-w390dp-h844dp-xhdpi")
public class PublicTest extends BehaviorTest {
    @Override @org.junit.Before public void setUp(){
        super.setUp();
        text("尚未设置");click("配对控制端");
        AlertDialog d=alert();
        EditText input=find(d.getWindow().getDecorView(),EditText.class,null);
        assertEquals("",input.getText().toString());
        input.setText(sample);confirm(d,DialogInterface.BUTTON_POSITIVE);idle();
        assertFalse(d.isShowing());button("开始协助");
    }
}
