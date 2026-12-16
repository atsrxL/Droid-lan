package net.droidlan;

import android.content.Context;
import android.net.wifi.SoftApConfiguration;
import android.net.wifi.WifiManager;
import android.os.Looper;
import java.io.*;
import java.nio.charset.StandardCharsets;
import net.droidlan.LocalApService.Config;

/** One independent Binder owner per local-only AP. Executed from the installed APK. */
public final class RootAp {
    private static PrintStream status;
    private static WifiManager.LocalOnlyHotspotReservation reservation;

    private static void exit(String result){
        status.println(result);
        // A root stopLocalOnlyHotspot() can stop ALL requests. Binder death
        // unregisters just this process's request, even on service/app death.
        System.exit(0);
    }

    static String verify(Config request,SoftApConfiguration actual){
        if(!request.radioProblem(actual).isEmpty())return "RADIO";
        Config issued=Config.issued(actual.getWifiSsid(),actual.getPassphrase(),request.band);
        if(issued==null||!request.name.equals(issued.name)||!request.password.equals(issued.password))
            return "CREDENTIALS";
        return actual.getSecurityType()==SoftApConfiguration.SECURITY_TYPE_WPA2_PSK?"READY WPA2":"READY WPA2/WPA3";
    }

    public static void main(String[] args){
        status=new PrintStream(new FileOutputStream(FileDescriptor.out),true);
        try{
            if(android.os.Process.myUid()!=0){exit("DENIED");return;}
            BufferedReader pipe=new BufferedReader(new InputStreamReader(
                    new FileInputStream(FileDescriptor.in),StandardCharsets.UTF_8));
            status.println("ROOT");
            String band=pipe.readLine();
            if(band==null)return;
            String name=pipe.readLine(),password=pipe.readLine();
            if(name==null||password==null)return;
            Config config=new Config(name,password,Integer.parseInt(band));
            if(!config.problem().isEmpty()){exit("INVALID");return;}
            new Thread(()->{
                try{pipe.read();}catch(IOException ignored){}
                System.exit(0);
            },"owner-pipe").start();

            Looper.prepareMainLooper();
            Class<?> at=Class.forName("android.app.ActivityThread");
            Object thread=at.getMethod("systemMain").invoke(null);
            Context context=(Context)at.getMethod("getSystemContext").invoke(thread);
            WifiManager wifi=context.getSystemService(WifiManager.class);
            wifi.startLocalOnlyHotspotWithConfiguration(config.radio(SoftApConfiguration.SECURITY_TYPE_WPA2_PSK),
                    context.getMainExecutor(),new WifiManager.LocalOnlyHotspotCallback(){
                @Override public void onFailed(int reason){exit("FAILED "+reason);}
                @Override public void onStopped(){exit("STOPPED");}
                @Override public void onStarted(WifiManager.LocalOnlyHotspotReservation value){
                    reservation=value;
                    String result=verify(config,value.getSoftApConfiguration());
                    if(!result.startsWith("READY ")){exit(result);return;}
                    status.println(result);
                }
            });
            Looper.loop();
        }catch(SecurityException denied){exit("DENIED");}
        catch(Exception|LinkageError unavailable){exit("UNAVAILABLE");}
    }
}
