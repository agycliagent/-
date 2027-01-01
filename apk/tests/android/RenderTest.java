package cn.local.phoneassist;
import android.app.*;
import android.os.*;
import android.view.*;
import android.widget.*;
import android.graphics.*;
import java.io.*;
import java.util.*;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.android.controller.*;
import org.robolectric.annotation.*;
import org.robolectric.shadows.ShadowLooper;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=33,qualifiers="zh-rCN-w390dp-h844dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class RenderTest {
    void hideFingerprint(View root) {
        if(root instanceof TextView) {
            TextView v=(TextView)root;
            if(v.getText().toString().contains("···"))v.setText("•••••••••••• ··· ••••••••");
        }
        if(root instanceof ViewGroup) {
            ViewGroup g=(ViewGroup)root;
            for(int i=0;i<g.getChildCount();++i) hideFingerprint(g.getChildAt(i));
        }
    }
    void save(View v,String file) throws IOException {
        int width=v.getWidth(), height=v.getHeight();
        System.out.println("Rendering " + width + " x " + height);
        Bitmap out=Bitmap.createBitmap(width,height,Bitmap.Config.ARGB_8888);
        Canvas canvas=new Canvas(out);
        canvas.drawColor(0xFFF4F6F5);
        v.draw(canvas);
        try(FileOutputStream f=new FileOutputStream(file)) {
            if(!out.compress(Bitmap.CompressFormat.PNG,100,f))throw new IOException("PNG");
        }
    }
    @Test public void render() throws Exception {
        try(ActivityController<MainActivity> c = Robolectric.buildActivity(MainActivity.class).setup()) {
            c.windowFocusChanged(true);
            MainActivity a=c.get();
            ViewGroup root=(ViewGroup)a.findViewById(android.R.id.content);
            hideFingerprint(root);
            ShadowLooper.idleMainLooper();
            ScrollView sc=(ScrollView)root.getChildAt(0);
            save(sc,"initial.png");
            save(sc.getChildAt(0),"full.png");
        }
    }
}
