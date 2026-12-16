package net.droidlan;

import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.os.Looper;
import android.view.*;
import android.widget.*;
import java.time.Duration;
import java.util.function.BooleanSupplier;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowAlertDialog;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=35,qualifiers="w412dp-h900dp-mdpi")
public class TrafficUiTest {
    static View find(View root,Object value){
        if(value instanceof Class&&((Class<?>)value).isInstance(root))return root;
        if(value.equals(root.getContentDescription()))return root;
        if(root instanceof TextView&&value.equals(((TextView)root).getText().toString()))return root;
        if(root instanceof ViewGroup){
            ViewGroup g=(ViewGroup)root;
            for(int i=0;i<g.getChildCount();i++){
                View v=find(g.getChildAt(i),value);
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
    private static void waitFor(BooleanSupplier done)throws Exception{
        for(int i=0;i<100;i++){
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100));
            if(done.getAsBoolean()){
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(400));
                return;
            }
            Thread.sleep(25);
        }
        fail("state="+TrafficService.state+", "+TrafficService.failure);
    }
    private static void setup(){
        Context app=RuntimeEnvironment.getApplication();
        new Profile(app).prefs.edit().putString("public","test-public").apply();
        TrafficService.history.clear();
    }
    @Test public void inspectRequestsAndPause()throws Exception{
        setup();
        ServiceController<TrafficService> control=Robolectric.buildService(TrafficService.class).create();
        TrafficService service=control.get();
        try(ActivityController<MainActivity> ui=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity a=ui.get();
            view(a,"分流查询").performClick();
            view(a,"开始记录");
            assertEquals(TrafficService.State.IDLE,TrafficService.state);
            service.onStartCommand(new Intent(TrafficService.START),0,1);
            waitFor(()->TrafficService.history.size()==3&&TrafficService.state==TrafficService.State.RUNNING);
            view(a,"暂停");
            ListView list=(ListView)view(a,ListView.class);
            assertEquals(3,list.getCount());
            view(a,"DNS，1 条").performClick();assertEquals(1,list.getCount());
            list.performItemClick(list.getAdapter().getView(0,null,list),0,0);
            AlertDialog dns=ShadowAlertDialog.getLatestAlertDialog();
            for(String label:new String[]{"查询域名","nas.home.arpa","解析服务器","192.0.2.1","返回 IP","192.168.123.10","wlan0","实际出口","查看返回 IP"})
                assertNotNull(label,find(dns.getWindow().getDecorView(),label));
            dns.dismiss();
            view(a,"全部，3 条").performClick();
            EditText query=(EditText)view(a,"搜索域名或 IP");
            query.setText("NAS.Home");assertEquals(2,list.getCount());
            view(a,"VXLAN，1 条").performClick();
            assertEquals(1,list.getCount());
            list.performItemClick(list.getAdapter().getView(0,null,list),0,0);
            AlertDialog details=ShadowAlertDialog.getLatestAlertDialog();
            assertNotNull(find(details.getWindow().getDecorView(),"dltap0"));
            assertNotNull(find(details.getWindow().getDecorView(),"192.168.123.0/24 · 表 41980"));
            find(details.getWindow().getDecorView(),"查看同 IP 请求").performClick();
            shadowOf(Looper.getMainLooper()).idle();
            assertEquals("192.168.123.10",query.getText().toString());
            assertEquals(2,list.getCount());
            query.setText("nonexistent.test");assertEquals(0,list.getCount());
            view(a,"清除筛选").performClick();assertEquals(3,list.getCount());
            assertFalse(TunnelService.busy);
            assertFalse(TunnelService.logs().contains("nas.home.arpa"));
            a.navigate(2);assertNull(TrafficService.listener);
            assertEquals(TrafficService.State.RUNNING,TrafficService.state);
            a.navigate(4);assertEquals(3,((ListView)view(a,ListView.class)).getCount());
            ui.recreate();a=ui.get();
            view(a,"暂停");assertEquals(3,((ListView)view(a,ListView.class)).getCount());
            service.onStartCommand(new Intent(TrafficService.CLEAR),0,2);
            waitFor(()->TrafficService.history.size()==0);
            assertEquals(TrafficService.State.RUNNING,TrafficService.state);
            service.onStartCommand(new Intent(TrafficService.STOP),0,3);
            waitFor(()->TrafficService.state==TrafficService.State.IDLE);
            assertEquals("",TrafficService.failure);
            assertFalse(TunnelService.busy);
        }finally{
            control.destroy();
        }
        assertNull(TrafficService.listener);
    }
    @Test @Config(qualifiers="w320dp-h680dp-mdpi")
    public void notificationOpensWithoutStartingCapture(){
        setup();
        Context c=RuntimeEnvironment.getApplication();
        Intent open=new Intent(c,MainActivity.class).setAction(TrafficService.OPEN);
        try(ActivityController<MainActivity> ui=Robolectric.buildActivity(MainActivity.class,open).setup()){
            MainActivity a=ui.get();view(a,"开始记录");
            assertEquals(TrafficService.State.IDLE,TrafficService.state);
            a.navigate(3);view(a,"家庭网络识别");
            a.onNewIntent(open);
            view(a,"开始记录");
            assertEquals(TrafficService.State.IDLE,TrafficService.state);
            a.onBackPressed();
            view(a,"连接路径");
        }
    }
    @Test public void immediatePauseCancelsPendingRoot()throws Exception{
        setup();
        ServiceController<TrafficService> control=Robolectric.buildService(TrafficService.class).create();
        try{
            TrafficService s=control.get();
            s.onStartCommand(new Intent(TrafficService.START),0,1);
            s.onStartCommand(new Intent(TrafficService.STOP),0,2);
            waitFor(()->TrafficService.state==TrafficService.State.IDLE);
            assertEquals("",TrafficService.failure);
        }finally{control.destroy();}
    }
    @Test public void answerArrivingDuringDetails() throws Exception {
        setup();
        TrafficService.history.add(new TrafficHistory.Record("{\"Time\":1700000001000,\"Device\":\"wlan0\",\"Local\":\"192.0.2.210\",\"IP\":\"192.0.2.1\",\"Protocol\":\"UDP\",\"Port\":53,\"Domain\":\"nas.home.arpa\",\"Source\":\"query\",\"Token\":\"abc\",\"Qtype\":\"A\"}"));
        try(ActivityController<MainActivity> ui=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity a=ui.get();
            a.navigate(4);
            ListView list=(ListView)view(a,ListView.class);
            list.performItemClick(list.getAdapter().getView(0,null,list),0,0);
            AlertDialog dialog=ShadowAlertDialog.getLatestAlertDialog();
            View content=dialog.getWindow().getDecorView();
            assertNotNull(find(content,"未观察到完整应答"));
            TrafficService.history.add(new TrafficHistory.Record("{\"Time\":1700000001001,\"Device\":\"wlan0\",\"Local\":\"192.0.2.210\",\"IP\":\"192.0.2.1\",\"Protocol\":\"UDP\",\"Port\":53,\"Domain\":\"nas.home.arpa\",\"Source\":\"dns-result\",\"Token\":\"abc\",\"Qtype\":\"A\",\"Status\":\"NOERROR\",\"Answers\":\"192.168.123.10\"}"));
            TrafficService.listener.run();
            assertNotNull(find(content,"192.168.123.10"));
            View filter=find(content,"查看返回 IP");
            assertNotNull("late reply should update the filter action",filter);
            filter.performClick();
            shadowOf(Looper.getMainLooper()).idle();
            assertEquals("192.168.123.10",((EditText)view(a,"搜索域名或 IP")).getText().toString());
        }
    }

}
