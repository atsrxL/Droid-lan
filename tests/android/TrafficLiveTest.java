package net.droidlan;

import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.os.Looper;
import android.view.*;
import android.widget.ListView;
import android.widget.TextView;
import java.io.FileOutputStream;
import java.net.*;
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
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.shadows.ShadowAlertDialog;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

/** Run only with tests/traffic.sh --android in its disposable network namespace. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk=35,qualifiers="w412dp-h900dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class TrafficLiveTest {
    private void await(BooleanSupplier ready)throws Exception{
        for(int i=0;i<100;i++){
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100));
            if(ready.getAsBoolean())return;
            Thread.sleep(25);
        }
        fail("Traffic observer: "+TrafficService.state+" "+TrafficService.failure);
    }
    private void preview(MainActivity activity)throws Exception{
        View screen=activity.getWindow().getDecorView();
        int w=screen.getWidth(),h=screen.getHeight();
        assertTrue(w>0&&h>0);
        Bitmap picture=Bitmap.createBitmap(w,h,Bitmap.Config.ARGB_8888);
        screen.draw(new Canvas(picture));
        try(FileOutputStream out=new FileOutputStream("build/traffic-preview.png")){
            assertTrue(picture.compress(Bitmap.CompressFormat.PNG,100,out));
        }
        picture.recycle();
    }
    @Test public void systemFlowsReachPage()throws Exception{
        assertNotNull(System.getenv("DROIDLAN_TEST_NS"));
        new Profile(RuntimeEnvironment.getApplication()).prefs.edit().putString("public","test-public").apply();
        ServiceController<TrafficService> control=Robolectric.buildService(TrafficService.class).create();
        TrafficService service=control.get();
        try(ActivityController<MainActivity> ui=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity a=ui.get();
            a.navigate(4);
            service.onStartCommand(new Intent(TrafficService.START),0,1);
            await(()->TrafficService.state==TrafficService.State.RUNNING);
            ui.pause().stop();
            try(DatagramSocket socket=new DatagramSocket()){
                byte[] query={0,42,1,0,0,1,0,0,0,0,0,0,3,'n','a','s',4,'h','o','m','e',4,'a','r','p','a',0,0,1,0,1};
                socket.setSoTimeout(2500);
                socket.send(new DatagramPacket(query,query.length,InetAddress.getByName("192.0.2.1"),53));
                socket.receive(new DatagramPacket(new byte[1024],1024));
            }
            try(Socket socket=new Socket()){
                socket.connect(new InetSocketAddress("192.168.123.1",443),1000);
            }catch(ConnectException closed){
                // The peer deliberately has no HTTPS server. Its TCP SYN must still be visible.
            }
            for(String addr:new String[]{"10.20.20.1","198.51.100.92","2001:db8::1"}){
                try(DatagramSocket socket=new DatagramSocket()){
                    socket.send(new DatagramPacket(new byte[8],8,InetAddress.getByName(addr),8443));
                }
            }
            await(()->TrafficService.history.size()>=5);
            ui.restart().start().resume().visible();
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500));
            ListView list=(ListView)TrafficUiTest.view(a,ListView.class);
            assertTrue(list.getCount()>=5);
            int hit=-1,dns=-1;
            boolean wg=false,direct=false,gateway=false;
            for(int i=0;i<list.getCount();i++){
                TrafficHistory.Record e=(TrafficHistory.Record)list.getItemAtPosition(i);
                if(e.query()&&e.domain.equals("nas.home.arpa")&&e.ip.equals("192.0.2.1")&&e.device.equals("wlan0")&&e.ips().equals("192.168.123.1"))dns=i;
                if(e.ip.equals("192.168.123.1")&&e.domain.equals("nas.home.arpa")&&e.device.equals("dltap0")&&e.table==41980)hit=i;
                if(e.device.equals("dlwg0")&&e.ip.equals("10.20.20.1"))wg=true;
                if(e.device.equals("wlan0")&&e.ip.equals("2001:db8::1"))direct=true;
                if(e.table==41981&&e.gateway.equals("192.168.123.1"))gateway=true;
            }
            assertTrue(hit>=0&&dns>=0&&wg&&direct&&gateway);
            for(int i=0;i<list.getChildCount();i++){
                ViewGroup row=(ViewGroup)list.getChildAt(i);
                ViewGroup meta=(ViewGroup)row.getChildAt(2);
                for(int j:new int[]{0,2}){
                    TextView t=(TextView)meta.getChildAt(j);
                    float width=t.getPaint().measureText(t.getText().toString());
                    assertTrue("route and timestamp must fit",t.getWidth()-t.getPaddingLeft()-t.getPaddingRight()>=width-1);
                }
            }
            preview(a);
            list.performItemClick(list.getAdapter().getView(dns,null,list),dns,dns);
            AlertDialog answer=ShadowAlertDialog.getLatestAlertDialog();
            assertNotNull(TrafficUiTest.find(answer.getWindow().getDecorView(),"192.168.123.1"));
            assertNotNull(TrafficUiTest.find(answer.getWindow().getDecorView(),"192.0.2.1"));
            answer.dismiss();
            list.performItemClick(list.getAdapter().getView(hit,null,list),hit,hit);
            AlertDialog details=ShadowAlertDialog.getLatestAlertDialog();
            assertTrue(details.isShowing());
            details.dismiss();
            service.onStartCommand(new Intent(TrafficService.STOP),0,2);
            await(()->TrafficService.state==TrafficService.State.IDLE);
            assertTrue(TrafficService.failure.isEmpty());
        }finally{
            control.destroy();
        }
    }
}
