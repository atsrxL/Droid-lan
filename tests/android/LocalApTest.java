package net.droidlan;

import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.net.NetworkInfo;
import android.net.wifi.SoftApConfiguration;
import android.net.wifi.WifiManager;
import android.os.Looper;
import android.telephony.TelephonyManager;
import android.view.WindowManager;
import android.view.View;
import android.widget.CompoundButton;
import android.widget.EditText;

import com.google.zxing.Result;
import com.google.zxing.BarcodeFormat;
import com.google.zxing.client.result.ResultParser;
import com.google.zxing.client.result.WifiParsedResult;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.decoder.Decoder;
import com.google.zxing.qrcode.detector.Detector;

import java.time.Duration;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.android.controller.*;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowAlertDialog;
import org.robolectric.shadows.ShadowNetworkCapabilities;
import org.robolectric.shadows.ShadowNetworkInfo;
import static org.junit.Assert.*;
import static android.net.wifi.SoftApConfiguration.*;
import static org.robolectric.Shadows.shadowOf;
import static net.droidlan.UiTestSupport.*;

/** The API 35 test runtime never operates a radio. Reproduce Android callbacks explicitly. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk=35,qualifiers="w360dp-h780dp-mdpi")
public class LocalApTest {
    public static class FakeService extends LocalApService {
        Session asked;
        Runnable ready;
        @Override void startRadio(Session s,Runnable completed){asked=s;ready=completed;}
    }
    private Context context;
    private ServiceController<FakeService> service;
    private LocalApService.Config config;
    @Before public void setup(){
        context=RuntimeEnvironment.getApplication();
        dataHardware(true);
        Profile p=new Profile(context);
        p.prefs.edit().putString("public","test-public").commit();
        config=new LocalApService.Config("小屋;5G,\\:","pass,;:123\\\"",SoftApConfiguration.BAND_5GHZ);
    }
    @After public void end(){
        if(service!=null)service.destroy();
        LocalApService.stop(context);LocalApService.failure="";
    }
    private void assertNoHotspot(MainActivity a){
        for(String label:new String[]{"热点桥接","热点配置","创建专用热点","启用热点桥接","热点桥接预检","关联终端","启动桥接热点","热点终端"})
            assertNull(label,find(a.getWindow().getDecorView(),label));
    }
    @Test public void noDataHardwareIgnoresSavedBridgeAndNotification(){
        // A voice feature and old per-device consent must not stand in for mobile data hardware.
        shadowOf(context.getPackageManager()).setSystemFeature(PackageManager.FEATURE_TELEPHONY,true);
        dataHardware(false);
        new Profile(context).prefs.edit().putBoolean("hotspot",true).putBoolean("localBridge",true).commit();
        Profile p=new Profile(context);
        assertFalse(p.hotspot);assertFalse(p.localBridge);
        assertFalse(p.saveBridge(true,false));assertFalse(p.saveBridge(true,true));
        Intent open=new Intent(context,MainActivity.class).setAction(LocalApService.OPEN);
        try(ActivityController<MainActivity> ui=Robolectric.buildActivity(MainActivity.class,open).setup()){
            MainActivity a=ui.get();
            assertNoHotspot(a);view(a,"连接路径");
            view(a,"配置").performClick();view(a,"家庭网络识别");assertNoHotspot(a);
            a.onNewIntent(open);assertNoHotspot(a);
            ui.recreate();assertNoHotspot(ui.get());
            LocalApService.enqueue(ui.get(),config,true);
            assertNull(LocalApService.session());
            assertNull(shadowOf(RuntimeEnvironment.getApplication()).peekNextStartedService());
        }
    }
    @Test public void restoredHotspotPageFallsBackToDashboardWithoutDataHardware(){
        try(ActivityController<MainActivity> ui=Robolectric.buildActivity(MainActivity.class).setup()){
            view(ui.get(),"热点桥接").performClick();view(ui.get(),"热点桥接预检");
            dataHardware(false);
            ui.recreate();
            assertNoHotspot(ui.get());view(ui.get(),"连接路径");
        }
    }
    @Test public void cellularDeviceShowsHotspotOnWifiWithNoSim(){
        TelephonyManager phone=context.getSystemService(TelephonyManager.class);
        shadowOf(phone).setSimState(TelephonyManager.SIM_STATE_ABSENT);
        ConnectivityManager cm=context.getSystemService(ConnectivityManager.class);
        shadowOf(cm).setActiveNetworkInfo(ShadowNetworkInfo.newInstance(NetworkInfo.DetailedState.CONNECTED,
                ConnectivityManager.TYPE_WIFI,0,true,true));
        NetworkCapabilities wifi=ShadowNetworkCapabilities.newInstance();
        shadowOf(wifi).addTransportType(NetworkCapabilities.TRANSPORT_WIFI);
        shadowOf(cm).setNetworkCapabilities(cm.getActiveNetwork(),wifi);
        assertEquals(TelephonyManager.SIM_STATE_ABSENT,phone.getSimState());
        assertTrue(cm.getNetworkCapabilities(cm.getActiveNetwork()).hasTransport(NetworkCapabilities.TRANSPORT_WIFI));
        try(ActivityController<MainActivity> ui=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity a=ui.get();
            assertTrue(view(a,"热点桥接").performClick());
            view(a,"热点配置");view(a,"创建专用热点");view(a,"启用热点桥接");view(a,"热点桥接预检");
            a.onBackPressed();view(a,"连接路径");
            a.onNewIntent(new Intent(context,MainActivity.class).setAction(LocalApService.OPEN));
            view(a,"热点桥接预检");
            assertNull(LocalApService.session());
        }
    }
    private LocalApService.Session start(){
        LocalApService.enqueue(context,config,false);
        Intent want=shadowOf(RuntimeEnvironment.getApplication()).getNextStartedService();
        assertNotNull(want);assertNull(want.getExtras());
        service=Robolectric.buildService(FakeService.class).create();
        service.get().onStartCommand(want,0,1);
        assertNotNull(service.get().asked);
        assertSame(LocalApService.session(),service.get().asked);
        return service.get().asked;
    }
    @Test public void validateAndDecode()throws Exception{
        assertEquals("",config.problem());
        assertEquals("5 GHz",config.bandLabel());
        for(int i=0;i<20;i++)assertEquals("",LocalApService.Config.random().problem());
        for(String name:new String[]{"","  ","a\nb","一二三四五六七八九十百"})
            assertFalse(new LocalApService.Config(name,"12345678",1).problem().isEmpty());
        for(String pass:new String[]{"","1234567","12345678\n","非英文密码123456","1".repeat(64)})
            assertFalse(new LocalApService.Config("test",pass,1).problem().isEmpty());
        assertFalse(new LocalApService.Config("test","12345678",3).problem().isEmpty());
        BitMatrix image=LocalApPanel.code(config);
        String wifi=new Decoder().decode(new Detector(image).detect().getBits()).getText();
        WifiParsedResult decoded=(WifiParsedResult)ResultParser.parseResult(new Result(wifi,null,null,BarcodeFormat.QR_CODE));
        assertEquals(config.name,decoded.getSsid());assertEquals(config.password,decoded.getPassword());
        assertEquals("WPA",decoded.getNetworkEncryption());
    }
    @Test public void cancelThenLateSuccess(){
        LocalApService.Session old=start();
        LocalApService.stop(context);service.destroy();service=null;
        LocalApService.Session next=start();
        old.started("WPA2","1234:56789");
        old.finish("stale");
        assertFalse(old.active());assertSame(next,LocalApService.session());assertEquals("",LocalApService.failure);
        assertTrue(LocalApService.ownerId().isEmpty());
        next.finish(RootApClient.reason("RADIO"));
        assertNull(LocalApService.session());assertTrue(LocalApService.failure.contains("不符"));
    }
    @Test public void x70TransitionModeKeepsReservationAndShowsSecurity(){
        LocalApService.Session running=start();
        SoftApConfiguration actual=config.radio(SECURITY_TYPE_WPA3_SAE_TRANSITION);
        assertEquals(2,actual.getSecurityType());
        assertEquals("{2=0}",actual.getChannels().toString());
        running.started("WPA2/WPA3","1234:56789");service.get().ready.run();
        assertSame(running,LocalApService.session());assertTrue(running.active());
        assertEquals("WPA2/WPA3",running.securityLabel());assertEquals("",LocalApService.failure);
        try(ActivityController<MainActivity> ui=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity a=ui.get();view(a,"热点桥接").performClick();view(a,"运行中");
            view(a,"连接二维码").performClick();
            AlertDialog dialog=ShadowAlertDialog.getLatestAlertDialog();
            assertNotNull(find(dialog.getWindow().getDecorView(),"WPA2/WPA3"));
            dialog.dismiss();
        }
        LocalApService.stop(context);assertFalse(running.active());
    }
    @Test public void rejectUnusableCredentials(){
        android.net.wifi.WifiSsid name=android.net.wifi.WifiSsid.fromBytes(new byte[]{65});
        assertNull(LocalApService.Config.issued(name,null,config.band));
        assertNull(LocalApService.Config.issued(name,"short",config.band));
        assertNull(LocalApService.Config.issued(null,config.password,config.band));
        assertNull(LocalApService.Config.issued(android.net.wifi.WifiSsid.fromBytes(new byte[]{-1}),config.password,config.band));
    }
    @Test public void transitionModeStillRequiresProtectedVisibleSingleBand()throws Exception{
        int mixed=SECURITY_TYPE_WPA3_SAE_TRANSITION;
        assertEquals("热点频段不符",config.radioProblem(new LocalApService.Config(config.name,config.password,BAND_2GHZ).radio(mixed)));
        assertEquals("热点配置缺失",config.radioProblem(null));
        assertEquals("加密方式不符",config.radioProblem(new SoftApConfiguration.Builder().build()));
        SoftApConfiguration.Builder hidden=SoftApConfiguration.Builder.class.getConstructor(SoftApConfiguration.class)
                .newInstance(config.radio(mixed));
        hidden.getClass().getMethod("setHiddenSsid",boolean.class).invoke(hidden,true);
        assertEquals("热点可见性不符",config.radioProblem(hidden.build()));
    }
    @Test public void timeoutNeverLeavesAnAp(){
        LocalApService.Session old=start();
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(31));
        assertNull(LocalApService.session());assertTrue(LocalApService.failure.contains("超时"));
        old.started("WPA2","1234:56789");assertFalse(old.active());
        assertTrue(LocalApService.reason(WifiManager.LocalOnlyHotspotCallback.ERROR_NO_CHANNEL).contains("频段"));
    }
    @Test public void refuseWhenBridgeSelected(){
        Profile p=new Profile(context);p.hotspot=true;p.save();
        LocalApService.enqueue(context,config,true);assertNull(LocalApService.session());
        LocalApService.enqueue(context,config,false);assertNull(LocalApService.session());
        assertTrue(LocalApService.failure.contains("桥接"));
        assertNull(shadowOf(RuntimeEnvironment.getApplication()).getNextStartedService());
    }
    @Test public void rootChecksExactReservation(){
        assertEquals("1234:56789",RootAp.owner("1234 (name ) with spaces) S 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15 16 17 18 56789 222"));
        assertEquals("READY WPA2",RootAp.verify(config,config.radio(SECURITY_TYPE_WPA2_PSK)));
        assertEquals("READY WPA2/WPA3",RootAp.verify(config,config.radio(SECURITY_TYPE_WPA3_SAE_TRANSITION)));
        assertEquals("CREDENTIALS",RootAp.verify(config,new LocalApService.Config("changed",config.password,config.band).radio(SECURITY_TYPE_WPA2_PSK)));
        assertEquals("CREDENTIALS",RootAp.verify(config,new LocalApService.Config(config.name,"changed1",config.band).radio(SECURITY_TYPE_WPA2_PSK)));
        assertEquals("RADIO",RootAp.verify(config,new SoftApConfiguration.Builder().build()));
        assertEquals("RADIO",RootAp.verify(config,new LocalApService.Config(config.name,config.password,BAND_2GHZ).radio(SECURITY_TYPE_WPA2_PSK)));
    }
    private LocalApService.Session rootSession(String name)throws Exception{
        LocalApService.enqueue(context,new LocalApService.Config(name,"  \\a$; b!  ",BAND_5GHZ),true);
        LocalApService.Session s=LocalApService.session();
        assertNotNull(s);
        s.startRoot("/data/app/fake/base.apk",()->{});
        for(int i=0;i<150&&!s.active()&&LocalApService.session()!=null;i++){
            Thread.sleep(10);shadowOf(Looper.getMainLooper()).idle();
        }
        return s;
    }
    @Test public void rootPipeAndStop()throws Exception{
        LocalApService.Session s=rootSession("  test$;屋  ");
        assertTrue(LocalApService.failure,s.active());assertEquals("WPA2",s.securityLabel());
        assertEquals("1234:56789",LocalApService.ownerId());
        LocalApService.stop(context);
        assertTrue(LocalApService.ownerId().isEmpty());
        assertNull(LocalApService.session());assertFalse(s.active());assertEquals("",LocalApService.failure);
    }
    @Test public void rootDoesNotFallBack()throws Exception{
        rootSession("stale");assertNull(LocalApService.session());assertTrue(LocalApService.ownerId().isEmpty());
        rootSession("assigned");assertNull(LocalApService.session());
        assertTrue(LocalApService.failure.contains("未能保留"));
        rootSession("stopped");
        for(int i=0;i<100&&LocalApService.session()!=null;i++){
            Thread.sleep(10);shadowOf(Looper.getMainLooper()).idle();
        }
        assertNull(LocalApService.session());assertTrue(LocalApService.failure.contains("系统已停止"));
    }
    @Test public void dedicatedProfileRequiresRootAndALiveReservation()throws Exception{
        Profile saved=new Profile(context);
        saved.localBridge=saved.hotspot=true;saved.save();
        assertTrue(rootSession("  test$;屋  ").active());
        LocalApService.stop(context);
        assertTrue(new Profile(context).localBridge);
        assertTrue(LocalApService.ownerId().isEmpty());
        assertFalse(saved.prefs.getAll().containsValue("1234:56789"));
        saved.hotspot=false;saved.save();
        assertFalse(new Profile(context).localBridge);
    }
    private void configureTunnel(){
        Profile p=new Profile(context);
        p.v[0]="home.example.org";p.v[3]="10.20.20.210";p.v[4]="10.20.20.1";
        byte[] key=new byte[32];key[0]=55;p.v[1]=Profile.b64(key);p.v[5]="210";p.save();
    }
    @Test public void overviewStartsDedicatedBridgeWithoutChangingSavedPreference()throws Exception{
        configureTunnel();
        shadowOf(context.getPackageManager()).setSystemFeature(PackageManager.FEATURE_WIFI,true);
        new LocalApSettings(config,false).save(LocalApSettings.prefs(context));
        try(ActivityController<MainActivity> ui=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity a=ui.get();
            int original=android.os.Build.VERSION.SDK_INT;
            assertFalse(view(a,"启动桥接热点").isEnabled());
            try{
                // Exercise only the API-level gate. The test runtime never operates a radio.
                org.robolectric.util.ReflectionHelpers.setStaticField(android.os.Build.VERSION.class,"SDK_INT",37);
                a.refresh();
                tap(a,"启动桥接热点");
                assertTrue(LocalApService.loading());
                view(a,"取消启动");
            }finally{
                org.robolectric.util.ReflectionHelpers.setStaticField(android.os.Build.VERSION.class,"SDK_INT",original);
            }
            waitFor(()->!LocalApService.loading());
            LocalApService.Session radio=LocalApService.session();
            assertNotNull(radio);assertTrue(radio.pending);
            assertEquals(config.name,radio.config.name);
            assertFalse(LocalApSettings.load(LocalApSettings.prefs(a)).autoBridge);
            AlertDialog dialog=ShadowAlertDialog.getLatestAlertDialog();
            assertTrue(dialog==null||!dialog.isShowing());
            Intent request=shadowOf(a.getApplication()).getNextStartedService();
            assertEquals(LocalApService.class.getName(),request.getComponent().getClassName());
            assertNull(request.getExtras());
            assertNull(shadowOf(a.getApplication()).peekNextStartedService());
        }
    }
    @Test public void overviewReadsStandaloneClientsOnlyOnDemandAndReusesRadio()throws Exception{
        configureTunnel();
        LocalApService.Session running=start();running.started("WPA2","1234:56789");service.get().ready.run();
        try(ActivityController<MainActivity> ui=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity a=ui.get();
            view(a,"热点终端");
            assertNull(find(a.getWindow().getDecorView(),"192.168.44.3"));
            tap(a,"读取终端 · Root");
            waitFor(()->find(a.getWindow().getDecorView(),"192.168.44.3")!=null);
            view(a,"刷新终端 · Root");
            tap(a,"启动桥接热点");
            assertTrue(running.pending);
            assertSame(running,LocalApService.session());
            assertNull(find(a.getWindow().getDecorView(),"192.168.44.3"));
            assertNull(find(a.getWindow().getDecorView(),"刷新终端 · Root"));
            assertNull(shadowOf(a.getApplication()).peekNextStartedService());
            tap(a,"取消启动");
            assertNull(LocalApService.session());
            assertNull(find(a.getWindow().getDecorView(),"热点终端"));
        }
    }
    @Test public void shareInspectAndStop()throws Exception{
        LocalApService.Session running=start();running.started("WPA2","1234:56789");service.get().ready.run();
        assertEquals("WPA2",running.securityLabel());
        try(ActivityController<MainActivity> ui=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity a=ui.get();view(a,"热点桥接").performClick();
            view(a,"运行中");assertTrue(view(a,"启用热点桥接").isEnabled());
            view(a,"连接二维码").performClick();
            AlertDialog dialog=ShadowAlertDialog.getLatestAlertDialog();
            assertTrue(dialog.isShowing());assertTrue((dialog.getWindow().getAttributes().flags&WindowManager.LayoutParams.FLAG_SECURE)!=0);
            assertNotNull(find(dialog.getWindow().getDecorView(),"Wi-Fi 连接二维码"));
            dialog.dismiss();
            view(a,"读取终端 · Root").performClick();
            for(int i=0;i<100&&find(a.getWindow().getDecorView(),"192.168.44.3")==null;i++){
                Thread.sleep(15);shadowOf(Looper.getMainLooper()).idle();
            }
            view(a,"192.168.44.3");view(a,"关联终端 · 1");
            view(a,"无线流量   ↑ "+android.text.format.Formatter.formatShortFileSize(a,123)
                    +"    ↓ "+android.text.format.Formatter.formatShortFileSize(a,399));
            assertFalse(TunnelService.logs().contains(config.password));
            ui.recreate();a=ui.get();view(a,"运行中");
            assertNull(find(a.getWindow().getDecorView(),"192.168.44.3"));
            view(a,"停止专用热点").performClick();
            dialog=ShadowAlertDialog.getLatestAlertDialog();find(dialog.getWindow().getDecorView(),"停止热点").performClick();
            assertFalse(running.active());assertNull(LocalApService.session());assertFalse(TunnelService.busy);
            assertFalse(view(a,"连接二维码").isShown());
            service.destroy();service=null;assertFalse(running.active());
        }
    }
    private static void waitFor(java.util.function.BooleanSupplier done)throws Exception{
        for(int i=0;i<250;i++){
            shadowOf(Looper.getMainLooper()).idle();
            if(done.getAsBoolean())return;
            Thread.sleep(10);
        }
        fail("hotspot form did not finish");
    }
    private static boolean hasText(View root,String needle){
        if(root instanceof android.widget.TextView&&((android.widget.TextView)root).getText().toString().contains(needle))return true;
        if(root instanceof android.view.ViewGroup){
            android.view.ViewGroup group=(android.view.ViewGroup)root;
            for(int i=0;i<group.getChildCount();i++)if(hasText(group.getChildAt(i),needle))return true;
        }
        return false;
    }
    static View loadedForm()throws Exception{
        AlertDialog d=ShadowAlertDialog.getLatestAlertDialog();
        View content=d.getWindow().getDecorView();
        waitFor(()->d.isShowing()&&find(content,"保存配置")!=null);
        return content;
    }
    private void submit(View form,String button)throws Exception{
        AlertDialog d=ShadowAlertDialog.getLatestAlertDialog();
        find(form,button).performClick();
        waitFor(()->!d.isShowing());
    }
    @Test public void rememberEditAndForgetWithoutStartingRadio()throws Exception{
        try(ActivityController<MainActivity> ui=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity a=ui.get();
            view(a,"热点桥接").performClick();
            waitFor(()->hasText(ui.get().getWindow().getDecorView(),"尚未配置"));
            view(a,"热点配置").performClick();
            View form=loadedForm();
            ((EditText)find(form,"输入热点名称")).setText(config.name);
            ((EditText)find(form,"输入热点密码")).setText(config.password);
            find(form,"5 GHz").performClick();
            assertNull(find(form,"使用 Root 指定名称和密码"));
            find(form,"启动后自动桥接").performClick();
            find(form,"显示密码").performClick();
            submit(form,"保存配置");
            assertNull(LocalApService.session());
            assertNull(shadowOf(RuntimeEnvironment.getApplication()).getNextStartedService());
            waitFor(()->hasText(ui.get().getWindow().getDecorView(),config.name));
            assertTrue(hasText(a.getWindow().getDecorView(),"5 GHz"));
            assertTrue(hasText(a.getWindow().getDecorView(),"仅本地"));
            assertFalse(hasText(a.getWindow().getDecorView(),config.password));
            ui.recreate();a=ui.get();
            waitFor(()->hasText(ui.get().getWindow().getDecorView(),config.name));
            assertTrue(hasText(a.getWindow().getDecorView(),"5 GHz"));
            assertTrue(hasText(a.getWindow().getDecorView(),"仅本地"));
            assertFalse(hasText(a.getWindow().getDecorView(),config.password));
            view(a,"热点配置").performClick();form=loadedForm();
            assertEquals(config.name,((EditText)find(form,"输入热点名称")).getText().toString());
            EditText password=(EditText)find(form,"输入热点密码");
            assertEquals(config.password,password.getText().toString());
            assertNotNull(password.getTransformationMethod());
            assertFalse(((CompoundButton)find(form,"显示密码")).isChecked());
            assertFalse(((CompoundButton)find(form,"启动后自动桥接")).isChecked());
            assertTrue(((CompoundButton)find(form,"5 GHz")).isChecked());
            password.setText("short");find(form,"保存配置").performClick();
            assertTrue(ShadowAlertDialog.getLatestAlertDialog().isShowing());
            ShadowAlertDialog.getLatestAlertDialog().dismiss();
            assertEquals(config.password,LocalApSettings.load(LocalApSettings.prefs(a)).config.password);
            LocalApPanel panel=new LocalApPanel(a,a.column());
            panel.refresh(false,true,false,false);
            panel.configure();form=loadedForm();
            assertFalse(((CompoundButton)find(form,"启动后自动桥接")).isChecked());
            submit(form,"保存配置");
            assertFalse(LocalApSettings.load(LocalApSettings.prefs(a)).autoBridge);
            view(a,"热点配置").performClick();form=loadedForm();
            submit(form,"忘记配置");
            form=loadedForm();
            assertNull(LocalApSettings.load(LocalApSettings.prefs(a)));
            assertNotEquals(config.password,((EditText)find(form,"输入热点密码")).getText().toString());
            assertTrue(((CompoundButton)find(form,"2.4 GHz")).isChecked());
            assertTrue(((CompoundButton)find(form,"启动后自动桥接")).isChecked());
            ShadowAlertDialog.getLatestAlertDialog().dismiss();
            waitFor(()->hasText(ui.get().getWindow().getDecorView(),"尚未配置"));
        }
    }
    @Test public void startRemembersExactInputBeforeSystemCallback()throws Exception{
        try(ActivityController<MainActivity> ui=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity a=ui.get();
            view(a,"热点桥接").performClick();
            view(a,"热点配置").performClick();View form=loadedForm();
            ((EditText)find(form,"输入热点名称")).setText("  测试屋  ");
            ((EditText)find(form,"输入热点密码")).setText("  \\a$; b!  ");
            find(form,"5 GHz").performClick();
            submit(form,"保存配置");
            LocalApSettings remembered=LocalApSettings.load(LocalApSettings.prefs(a));
            assertEquals("  测试屋  ",remembered.config.name);
            assertEquals("  \\a$; b!  ",remembered.config.password);
            assertEquals(BAND_5GHZ,remembered.config.band);
            assertTrue(remembered.autoBridge);
            assertFalse(TunnelService.logs().contains(remembered.config.password));
            assertNull(LocalApService.session());
            final LocalApSettings[] loaded=new LocalApSettings[1];
            final boolean[] callback=new boolean[2];
            LocalApSettings.loadForStart(a,res->{
                loaded[0]=res;
                callback[0]=true;
                callback[1]=Looper.getMainLooper().isCurrentThread();
            });
            waitFor(()->callback[0]);
            assertTrue(callback[1]);
            assertNotNull(loaded[0]);
            assertEquals("  测试屋  ",loaded[0].config.name);
            assertEquals("  \\a$; b!  ",loaded[0].config.password);
            assertEquals(BAND_5GHZ,loaded[0].config.band);
            assertTrue(loaded[0].autoBridge);
        }
    }
    @Test public void legacySystemPreferenceUpgradesToRootWithAutoBridge()throws Exception{
        android.content.SharedPreferences prefs=LocalApSettings.prefs(context);
        javax.crypto.Cipher cipher=javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(javax.crypto.Cipher.ENCRYPT_MODE,DeviceKey.aes());
        cipher.updateAAD("net.droidlan.local-ap.v1".getBytes("UTF-8"));
        byte[] legacy=new org.json.JSONObject().put("name",config.name).put("password",config.password)
                .put("band",config.band).put("root",false).toString().getBytes("UTF-8");
        prefs.edit().putString("iv",Profile.b64(cipher.getIV())).putString("data",Profile.b64(cipher.doFinal(legacy))).commit();
        LocalApSettings migrated=LocalApSettings.load(prefs);
        assertEquals(config.name,migrated.config.name);
        assertEquals(config.password,migrated.config.password);
        assertEquals(config.band,migrated.config.band);
        assertTrue(migrated.autoBridge);
    }
    @Test public void encryptedLocalMemoryIsSeparateFromProfileExports()throws Exception{
        Profile profile=new Profile(context);profile.generate();
        android.content.SharedPreferences prefs=LocalApSettings.prefs(context);
        LocalApSettings memory=new LocalApSettings(config,true);
        memory.save(prefs);
        String first=prefs.getString("data","");
        assertFalse(first.isEmpty());
        memory.save(prefs);
        assertNotEquals(first,prefs.getString("data",""));
        assertFalse(prefs.getAll().toString().contains(config.name));
        assertFalse(prefs.getAll().toString().contains(config.password));
        char[] key="example-test-password".toCharArray();
        for(byte[] bytes:new byte[][]{ProfileArchive.exportProfiles(context,null),
                BackupCodec.decrypt(ProfileArchive.exportProfiles(context,key),key)}){
            String contents=new String(bytes,java.nio.charset.StandardCharsets.UTF_8);
            assertFalse(contents.contains("小屋"));
            assertFalse(contents.contains("pass,;:123"));
            assertFalse(contents.contains(prefs.getString("data","")));
        }
        prefs.edit().putString("data",first).commit();
        try{LocalApSettings.load(prefs);fail("accepted ciphertext under a different IV");}
        catch(java.security.GeneralSecurityException expected){}
        try(ActivityController<MainActivity> ui=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity a=ui.get();
            view(a,"热点桥接").performClick();
            waitFor(()->hasText(a.getWindow().getDecorView(),"无法解密"));
            assertFalse(hasText(a.getWindow().getDecorView(),config.password));
            view(a,"热点配置").performClick();
            View form=loadedForm();
            assertNotNull(find(form,"忘记配置"));
            assertNotEquals(config.password,((EditText)find(form,"输入热点密码")).getText().toString());
            ShadowAlertDialog.getLatestAlertDialog().dismiss();
            assertEquals(first,prefs.getString("data",""));
        }
    }
    @Test public void legacyAndForm()throws Exception{
        try(ActivityController<MainActivity> ui=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity a=ui.get();view(a,"热点桥接").performClick();
            assertFalse(view(a,"创建专用热点").isEnabled());
            assertTrue(view(a,"热点配置").performClick());
            AlertDialog dialog=ShadowAlertDialog.getLatestAlertDialog();
            android.view.View root=loadedForm();
            assertNull(find(root,"使用 Root 指定名称和密码"));
            assertNull(find(root,"启动专用热点"));
            assertTrue(((CompoundButton)find(root,"启动后自动桥接")).isChecked());
            EditText password=(EditText)find(root,"输入热点密码");
            assertFalse(password.isSaveEnabled());
            assertTrue(password.getTransformationMethod() instanceof android.text.method.PasswordTransformationMethod);
            assertFalse(password.getText().toString().equals(password.getTransformationMethod().getTransformation(password.getText(),password).toString()));
            find(root,"显示密码").performClick();assertNull(password.getTransformationMethod());
            find(root,"显示密码").performClick();
            assertTrue(password.getTransformationMethod() instanceof android.text.method.PasswordTransformationMethod);
            password.setText("short");find(root,"5 GHz").performClick();find(root,"保存配置").performClick();
            assertTrue(dialog.isShowing());assertNotNull(find(root, new LocalApService.Config("ssid","short",1).problem()));
            assertNull(LocalApService.session());
            dialog.dismiss();
        }
    }
    @Test public void loadedFormAllowsKeyboard()throws Exception{
        try(ActivityController<MainActivity> ui=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity a=ui.get();
            new LocalApPanel(a,a.column()).configure();
            loadedForm();
            int flags=ShadowAlertDialog.getLatestAlertDialog().getWindow().getAttributes().flags;
            assertTrue((flags&WindowManager.LayoutParams.FLAG_SECURE)!=0);
            assertEquals(0,flags&WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM);
        }
    }
    private static android.content.SharedPreferences failingPrefs(android.content.SharedPreferences prefs){
        // Mimic a write that became visible in memory before the disk failure.
        return (android.content.SharedPreferences)java.lang.reflect.Proxy.newProxyInstance(
                LocalApTest.class.getClassLoader(),new Class[]{android.content.SharedPreferences.class},(p,m,args)->{
            if(!m.getName().equals("edit"))return m.invoke(prefs,args);
            android.content.SharedPreferences.Editor editor=prefs.edit();
            return java.lang.reflect.Proxy.newProxyInstance(LocalApTest.class.getClassLoader(),
                    new Class[]{android.content.SharedPreferences.Editor.class},(proxy,method,params)->{
                Object result=method.invoke(editor,params);
                if(method.getName().equals("commit"))return false;
                return result==editor?proxy:result;
            });
        });
    }
    @Test public void failedUpdateKeepsEncryptedSettings()throws Exception{
        android.content.SharedPreferences prefs=LocalApSettings.prefs(context);
        new LocalApSettings(config,true).save(prefs);
        java.util.Map<String,?> saved=prefs.getAll();
        try{new LocalApSettings(LocalApService.Config.random(),false).save(failingPrefs(prefs));fail();}
        catch(java.io.IOException expected){}
        assertTrue("failed save must leave old settings in memory",saved.equals(prefs.getAll()));
        try{LocalApSettings.forget(failingPrefs(prefs));fail();}
        catch(java.io.IOException expected){}
        assertEquals(saved,prefs.getAll());
    }
    @Test public void failedUpdateDoesNotEnableBridge(){
        Profile p=new Profile(new android.content.ContextWrapper(context){
            @Override public android.content.SharedPreferences getSharedPreferences(String key,int mode){
                return failingPrefs(super.getSharedPreferences(key,mode));
            }
        });
        assertFalse(p.saveBridge(true,true));
        assertFalse(p.hotspot);assertFalse(new Profile(context).hotspot);
    }
    @Test public void hotspotConfigEntryAboveCreateShowsSummaryWithoutPassword()throws Exception{
        new LocalApSettings(config,false).save(LocalApSettings.prefs(context));
        try(ActivityController<MainActivity> ui=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity a=ui.get();
            view(a,"热点桥接").performClick();
            waitFor(()->hasText(a.getWindow().getDecorView(),config.name));
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100));
            View cfg=view(a,"热点配置"),create=view(a,"创建专用热点");
            int[] cfgPos=new int[2],createPos=new int[2];
            cfg.getLocationOnScreen(cfgPos);create.getLocationOnScreen(createPos);
            assertTrue("hotspot config entry should sit above create button",cfgPos[1]<createPos[1]);
            assertTrue(hasText(a.getWindow().getDecorView(),"5 GHz"));
            assertTrue(hasText(a.getWindow().getDecorView(),"仅本地"));
            assertFalse(hasText(a.getWindow().getDecorView(),config.password));
            cfg.performClick();
            AlertDialog dialog=ShadowAlertDialog.getLatestAlertDialog();
            assertTrue((dialog.getWindow().getAttributes().flags&WindowManager.LayoutParams.FLAG_SECURE)!=0);
            View form=loadedForm();
            find(form,"启动后自动桥接").performClick();
            submit(form,"保存配置");
            waitFor(()->hasText(a.getWindow().getDecorView(),"自动桥接"));
            assertFalse(hasText(a.getWindow().getDecorView(),config.password));
        }
    }
    @Test public void loadForStartGeneratesAndPersistsDefaultWhenEmpty()throws Exception{
        android.content.SharedPreferences prefs=LocalApSettings.prefs(context);
        assertNull(LocalApSettings.load(prefs));
        final LocalApSettings[] first=new LocalApSettings[1],second=new LocalApSettings[1];
        final boolean[] state=new boolean[3];
        LocalApSettings.loadForStart(context,res->{
            first[0]=res;state[0]=true;state[1]=Looper.getMainLooper().isCurrentThread();
        });
        waitFor(()->state[0]);
        assertTrue(state[1]);
        assertNotNull(first[0]);
        assertEquals("",first[0].config.problem());
        assertEquals(BAND_2GHZ,first[0].config.band);
        assertTrue(first[0].autoBridge);
        LocalApSettings stored=LocalApSettings.load(prefs);
        assertNotNull(stored);
        assertEquals(first[0].config.name,stored.config.name);
        assertEquals(first[0].config.password,stored.config.password);
        assertEquals(BAND_2GHZ,stored.config.band);
        assertTrue(stored.autoBridge);
        LocalApSettings.loadForStart(context,res->{second[0]=res;state[2]=true;});
        waitFor(()->state[2]);
        assertNotNull(second[0]);
        assertEquals(first[0].config.name,second[0].config.name);
        assertEquals(first[0].config.password,second[0].config.password);
    }
    @Test public void loadForStartReturnsNullAndPreservesUnreadableRecord()throws Exception{
        android.content.SharedPreferences prefs=LocalApSettings.prefs(context);
        new LocalApSettings(config,true).save(prefs);
        String first=prefs.getString("data","");
        new LocalApSettings(config,false).save(prefs);
        prefs.edit().putString("data",first).commit();
        final LocalApSettings[] result={new LocalApSettings(config,true)};
        final boolean[] state=new boolean[2];
        LocalApSettings.loadForStart(context,res->{
            result[0]=res;state[0]=true;state[1]=Looper.getMainLooper().isCurrentThread();
        });
        waitFor(()->state[0]);
        assertTrue(state[1]);
        assertNull(result[0]);
        assertEquals(first,prefs.getString("data",""));
    }
    @Test public void loadForStartReturnsNullOnWriteFailure()throws Exception{
        Context failing=new android.content.ContextWrapper(context){
            @Override public android.content.SharedPreferences getSharedPreferences(String key,int mode){
                return failingPrefs(super.getSharedPreferences(key,mode));
            }
        };
        final LocalApSettings[] result={new LocalApSettings(config,true)};
        final boolean[] state=new boolean[2];
        LocalApSettings.loadForStart(failing,res->{
            result[0]=res;state[0]=true;state[1]=Looper.getMainLooper().isCurrentThread();
        });
        waitFor(()->state[0]);
        assertTrue(state[1]);
        assertNull(result[0]);
        assertNull(LocalApSettings.load(LocalApSettings.prefs(context)));
    }
    @Test public void loadForStartSerializesAfterFormSave()throws Exception{
        try(ActivityController<MainActivity> ui=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity a=ui.get();
            view(a,"热点桥接").performClick();
            view(a,"热点配置").performClick();
            View form=loadedForm();
            AlertDialog dialog=ShadowAlertDialog.getLatestAlertDialog();
            ((EditText)find(form,"输入热点名称")).setText(config.name);
            ((EditText)find(form,"输入热点密码")).setText(config.password);
            find(form,"5 GHz").performClick();
            find(form,"启动后自动桥接").performClick();
            find(form,"保存配置").performClick();
            final LocalApSettings[] loaded=new LocalApSettings[1];
            final boolean[] state=new boolean[2];
            LocalApSettings.loadForStart(a,res->{
                loaded[0]=res;state[0]=true;state[1]=Looper.getMainLooper().isCurrentThread();
            });
            waitFor(()->!dialog.isShowing()&&state[0]);
            assertTrue(state[1]);
            assertNotNull(loaded[0]);
            assertEquals(config.name,loaded[0].config.name);
            assertEquals(config.password,loaded[0].config.password);
            assertEquals(BAND_5GHZ,loaded[0].config.band);
            assertFalse(loaded[0].autoBridge);
        }
    }
    @Test public void createActionCallsQuickStartWithoutOpeningForm()throws Exception{
        new LocalApSettings(config,false).save(LocalApSettings.prefs(context));
        try(ActivityController<MainActivity> ui=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity a=ui.get();
            view(a,"热点桥接").performClick();
            assertFalse(view(a,"创建专用热点").isEnabled());
            LocalApPanel panel=new LocalApPanel(a,a.column());
            panel.action();
            waitFor(()->!LocalApService.loading());
            AlertDialog dialog=ShadowAlertDialog.getLatestAlertDialog();
            assertTrue(dialog==null||!dialog.isShowing());
            assertNull(LocalApService.session());
            assertFalse(LocalApService.failure.isEmpty());
        }
    }
}
