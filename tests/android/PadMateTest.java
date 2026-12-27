package net.droidlan;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.IBinder;
import android.os.Looper;
import android.os.Process;
import android.widget.LinearLayout;
import android.widget.Switch;

import java.time.Duration;
import java.util.UUID;

import net.droidlan.ipc.PadMateProtocol;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowAlertDialog;
import org.robolectric.util.ReflectionHelpers;
import static net.droidlan.ipc.PadMateProtocol.*;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=35)
public class PadMateTest {
    private Context app;
    private final String id=UUID.randomUUID().toString();
    private int events;
    private final IBinder listener=PadMateProtocol.listener(()->events++);
    // A real Binder/Parcel round trip with just the caller identity check replaced.
    private final Endpoint endpoint=new Endpoint(){
        @Override protected Result handle(int uid,int op,String key,int band,IBinder callback){
            return PadMateSession.handle(app,op,key,band,callback);
        }
    };
    @Before public void setup(){
        app=RuntimeEnvironment.getApplication();
        UiTestSupport.dataHardware(true);
        shadowOf(app.getPackageManager()).setSystemFeature(PackageManager.FEATURE_WIFI,true);
        Profile p=new Profile(app);
        p.prefs.edit().putString("public","test-public").commit();
        p.v[0]="home.example.org";p.v[3]="10.20.20.210";p.v[4]="10.20.20.1";
        byte[] key=new byte[32];key[0]=55;p.v[1]=Profile.b64(key);p.v[5]="210";p.save();
    }
    @After public void clean(){
        LocalApService.stop(app);
        TunnelService.address=TunnelService.hotspotReport=LocalApService.failure="";
        ReflectionHelpers.setStaticField(TunnelService.class,"active",null);
        ReflectionHelpers.setStaticField(TunnelService.class,"activeOwner","");
    }
    private Result invoke(int op,String key)throws Exception{
        int api=Build.VERSION.SDK_INT;
        try{
            ReflectionHelpers.setStaticField(Build.VERSION.class,"SDK_INT",37);
            return PadMateProtocol.call(endpoint,op,key,0,listener);
        }finally{ReflectionHelpers.setStaticField(Build.VERSION.class,"SDK_INT",api);}
    }
    private LocalApService.Session begin()throws Exception{
        PadMateService.setAllowed(app,true);
        Result r=invoke(REQUEST,id);
        assertEquals(r.error,PENDING,r.state);
        assertEquals("",r.password);
        Intent start=shadowOf(RuntimeEnvironment.getApplication()).getNextStartedService();
        assertNotNull(start);assertNull(start.getExtras());
        return LocalApService.session();
    }
    @Test public void signatureGateAndDefaultDeny()throws Exception{
        assertFalse(PadMateService.trusted(app.getPackageManager(),Process.myUid()));
        assertFalse(PadMateService.allowed(app));
        assertEquals(FAILED,invoke(REQUEST,id).state);
        assertNull(LocalApService.session());
        assertThrows(IllegalArgumentException.class,()->invoke(REQUEST,"invalid"));
        assertThrows(IllegalArgumentException.class,()->PadMateProtocol.call(endpoint,REQUEST,id,3,listener));
        assertNull(LocalApService.session());
    }
    @Test public void switchRequiresConfirmationAndRevokesOnDrag(){
        try(var ui=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity activity=ui.get();
            LinearLayout panel=activity.column();
            int api=Build.VERSION.SDK_INT;
            try{
                ReflectionHelpers.setStaticField(Build.VERSION.class,"SDK_INT",37);
                new LocalApPanel(activity,panel);
            }finally{ReflectionHelpers.setStaticField(Build.VERSION.class,"SDK_INT",api);}
            Switch toggle=(Switch)UiTestSupport.find(panel,Switch.class);
            assertNotNull(toggle);
            toggle.setChecked(true);
            assertFalse(toggle.isChecked());
            assertFalse(PadMateService.allowed(app));
            ShadowAlertDialog.getLatestAlertDialog().dismiss();
            toggle.performClick();
            UiTestSupport.find(ShadowAlertDialog.getLatestAlertDialog().getWindow().getDecorView(),"允许").performClick();
            assertTrue(toggle.isChecked());
            assertTrue(PadMateService.allowed(app));
            toggle.setChecked(false);
            assertFalse(toggle.isChecked());
            assertFalse(PadMateService.allowed(app));
        }
    }
    @Test public void externalFlowRequiresLiveOwnerAndNeverWritesPreferences()throws Exception{
        LocalApService.Config personal=LocalApService.Config.random();
        new LocalApSettings(personal,false).save(LocalApSettings.prefs(app));
        LocalApService.Session radio=begin();
        assertTrue(radio.config.name.matches("PadMate-Y700[a-zA-Z0-9]{6}"));
        assertTrue(radio.config.password.matches("[a-zA-Z0-9]{20}"));
        assertEquals(1,radio.config.band);
        assertEquals(2,PadMateSession.generate(2).band);
        assertEquals(PENDING,invoke(REQUEST,id).state);
        assertSame(radio,LocalApService.session());
        assertEquals(FAILED,invoke(REQUEST,UUID.randomUUID().toString()).state);
        assertEquals(IDLE,invoke(STOP,UUID.randomUUID().toString()).state);
        assertSame(radio,LocalApService.session());
        radio.started("WPA2/WPA3","100:50");
        radio.launched();
        Profile active=new Profile(app);active.hotspot=active.localBridge=true;
        ReflectionHelpers.setStaticField(TunnelService.class,"active",active);
        TunnelService.address="192.168.9.104";
        TunnelService.hotspotReport="{\"State\":\"ready\",\"Guard\":4,\"ApBytes\":12345,\"Clients\":null}";
        assertEquals(PENDING,invoke(STATUS,id).state);
        ReflectionHelpers.setStaticField(TunnelService.class,"activeOwner","100:50");
        assertEquals("",invoke(STATUS,id).password);
        radio.confirmed(app,radio.profileId);
        Result live=invoke(STATUS,id);
        assertEquals(READY,live.state);assertEquals(0,live.clients);assertEquals(12345,live.bytes);
        assertEquals(radio.config.password,live.password);assertEquals(3,live.security);
        assertEquals(radio.config.name,live.name);
        assertFalse(new Profile(app).hotspot);
        LocalApSettings original=LocalApSettings.load(LocalApSettings.prefs(app));
        assertEquals(personal.name,original.config.name);assertFalse(original.autoBridge);
        assertFalse(TunnelService.logs().contains(live.password));
        TunnelService.hotspotReport="{\"State\":\"active\",\"Guard\":4,\"Clients\":[{}]}";
        PadMateSession.refresh();
        assertEquals(1,invoke(STATUS,id).clients);
        TunnelService.hotspotReport="{\"State\":\"ready\",\"Guard\":4,\"Clients\":[]}";
        PadMateSession.refresh();
        assertTrue(invoke(STATUS,id).lastLeft>0);assertTrue(events>=3);
        TunnelService.hotspotReport="{\"State\":\"paused\"}";
        PadMateSession.refresh();
        assertEquals("",invoke(STATUS,id).password);
        assertEquals(IDLE,invoke(STOP,id).state);
        assertEquals("192.168.9.104",TunnelService.address);
        assertNull(LocalApService.session());
        assertEquals(IDLE,invoke(REQUEST,id).state);
        assertNull(LocalApService.session());
    }
    @Test public void failedProbeDoesNotLeaveLocalApOrExposePassphrase()throws Exception{
        LocalApService.Session radio=begin();
        radio.result("共享上行已被占用");
        assertNull(LocalApService.session());
        Result result=invoke(STATUS,id);
        assertEquals(FAILED,result.state);assertEquals("",result.password);
        assertTrue(result.error.contains("占用"));
    }
    @Test public void cancellationDoesNotStopUserRadioOrReplacement()throws Exception{
        LocalApService.Session radio=begin();
        PadMateService.setAllowed(app,false);
        assertNull(LocalApService.session());
        LocalApService.enqueue(app,LocalApService.Config.random(),false);
        LocalApService.Session personal=LocalApService.session();
        assertNotNull(personal);assertNotSame(personal,radio);
        PadMateService.setAllowed(app,true);
        assertEquals(FAILED,invoke(REQUEST,UUID.randomUUID().toString()).state);
        assertEquals(IDLE,invoke(STOP,id).state);
        PadMateService.setAllowed(app,false);
        assertSame(personal,LocalApService.session());
    }
    @Test public void detachedServiceHasBoundedRecoveryWindow()throws Exception{
        LocalApService.Session radio=begin();
        PadMateSession.detached();
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(24));
        assertEquals(PENDING,invoke(STATUS,id).state);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(22));
        assertSame(radio,LocalApService.session());
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(15));
        assertNull(LocalApService.session());
        assertEquals(FAILED,invoke(STATUS,id).state);
    }
    @Test public void pendingReleaseNeverClaimsIdleUntilWorkerHasExited()throws Exception{
        LocalApService.Session radio=begin();
        java.util.concurrent.CountDownLatch release=new java.util.concurrent.CountDownLatch(1);
        Thread worker=new Thread(()->{
            try{release.await();}catch(InterruptedException e){Thread.currentThread().interrupt();}
        });
        ReflectionHelpers.setField(radio,"worker",worker);
        worker.start();
        try{
            assertEquals(STOPPING,invoke(STOP,id).state);
            assertEquals(STOPPING,invoke(STATUS,id).state);
            assertEquals(FAILED,invoke(REQUEST,UUID.randomUUID().toString()).state);
        }finally{release.countDown();worker.join(2000);}
        assertFalse(worker.isAlive());
        assertEquals(IDLE,invoke(STATUS,id).state);
        assertEquals(IDLE,invoke(STOP,id).state);
    }
}
