package net.droidlan;

import android.content.pm.PackageManager;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import org.robolectric.RuntimeEnvironment;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

final class UiTestSupport {
    private UiTestSupport(){}

    static void dataHardware(boolean supported){
        shadowOf(RuntimeEnvironment.getApplication().getPackageManager())
                .setSystemFeature(PackageManager.FEATURE_TELEPHONY_DATA,supported);
    }

    static View find(View root,Object value){
        return find(root,value,false);
    }
    private static View find(View root,Object value,boolean button){
        if(!button||root.isClickable()&&root.isShown()){
            if(value instanceof Class&&((Class<?>)value).isInstance(root))return root;
            if(value.equals(root.getContentDescription()))return root;
            if(root instanceof TextView&&value.equals(((TextView)root).getText().toString()))return root;
        }
        if(root instanceof ViewGroup){
            ViewGroup g=(ViewGroup)root;
            for(int i=0;i<g.getChildCount();i++){
                View v=find(g.getChildAt(i),value,button);
                if(v!=null)return v;
            }
        }
        return null;
    }
    static View view(MainActivity a,Object value){
        View v=find(a.getWindow().getDecorView(),value);
        assertNotNull("missing "+value,v);
        return v;
    }
    // The wizard's step title and its footer button can have identical text.
    static void tap(MainActivity a,String label){
        View button=find(a.getWindow().getDecorView(),label,true);
        assertNotNull("missing button "+label,button);
        assertTrue(label,button.isEnabled());
        assertTrue(label,button.performClick());
    }
}
