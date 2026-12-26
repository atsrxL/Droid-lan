package net.droidlan;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/** Request a flush only for the currently selected Android network. */
public final class ResolverFlush {
    private ResolverFlush(){}
    private static int generation;

    // Started by app_process from this installed APK. Use the platform's typed
    // stub when available. Never guess a Binder transaction or change settings.
    public static void main(String[] args){
        if(args.length!=1||!validId(args[0])||android.os.Process.myUid()!=0)return;
        try{
            Object binder=Class.forName("android.os.ServiceManager").getMethod("getService",String.class)
                    .invoke(null,"dnsresolver");
            if(!(binder instanceof IBinder)||!"android.net.IDnsResolver".equals(((IBinder)binder).getInterfaceDescriptor()))return;
            String type="android.net.IDnsResolver";
            Class<?> stub;
            try{stub=Class.forName(type+"$Stub");}
            catch(ClassNotFoundException split){
                type="android.net.connectivity."+type;
                stub=Class.forName(type+"$Stub");
            }
            Object resolver=stub.getMethod("asInterface",IBinder.class).invoke(null,binder);
            Class.forName(type).getMethod("flushNetworkCache",int.class)
                    .invoke(resolver,Integer.parseInt(args[0]));
            System.out.println("DROIDLAN_DNS_FLUSHED");
        }catch(android.os.RemoteException|ReflectiveOperationException|LinkageError|RuntimeException unsupported){
            // Some ROMs omit the stub or limit resolver access to system_server.
        }
    }
    static boolean validId(String id){
        return id!=null&&id.matches("[1-9][0-9]{0,4}")&&Integer.parseInt(id)<=65535;
    }
    private static String system(String apk,String id){
        if(!validId(id))return "未取得当前网络编号，未刷新系统缓存";
        if(apk==null||!apk.matches("/data/app/[a-zA-Z0-9_~=/.-]+/net[.]droidlan-[a-zA-Z0-9_=-]+/base[.]apk"))
            return "当前环境无法调用系统刷新接口";
        Process p=null;
        try{
            p=new ProcessBuilder("su","-c","IFS= read -r apk && IFS= read -r id || exit 1\n"
                    +"svc=/apex/com.android.tethering/javalib/service-connectivity.jar\n"
                    +"if [ -r \"$svc\" ]; then apk=\"$apk:$svc\"; fi\n"
                    +"export CLASSPATH=\"$apk\"\nexec /system/bin/app_process /system/bin net.droidlan.ResolverFlush \"$id\"")
                    .redirectErrorStream(true).start();
            try(OutputStream out=p.getOutputStream()){
                out.write((apk+"\n"+id+"\n").getBytes(StandardCharsets.US_ASCII));
            }
            if(!p.waitFor(4,TimeUnit.SECONDS))return "系统刷新超时，结果未确认";
            try(BufferedReader reader=new BufferedReader(new InputStreamReader(p.getInputStream(),StandardCharsets.UTF_8))){
                String line;
                while((line=reader.readLine())!=null)
                    if(line.equals("DROIDLAN_DNS_FLUSHED")&&p.exitValue()==0)return "Android 已确认刷新当前网络 DNS 缓存";
            }
        }catch(IOException ignored){
        }catch(InterruptedException e){Thread.currentThread().interrupt();}
        finally{if(p!=null&&p.isAlive())p.destroy();}
        return "系统未确认刷新，接口可能不可用或权限不足";
    }
    static void afterLoss(Context ctx){
        request(ctx,"隧道中断，已清理网络规则",true);
    }
    static void afterRepair(Context ctx){
        request(ctx,"已清理中断会话的网络规则",true);
    }
    // Called on the main thread only after a lease change or teardown.
    static void request(Context ctx,String local){
        request(ctx,local,false);
    }
    private static void request(Context ctx,String local,boolean recheck){
        int request=++generation;
        String apk=ctx.getApplicationInfo().sourceDir;
        ConnectivityManager cm=ctx.getSystemService(ConnectivityManager.class);
        Network network=cm.getActiveNetwork();
        String id=network==null?"":network.toString();
        new Thread(()->{
            String status=system(apk,id);
            new Handler(Looper.getMainLooper()).post(()->{
                if(request!=generation)return;
                TunnelService.log(local+"。"+status+"。");
                if(!recheck||network==null||(TunnelService.busy&&!TunnelService.waiting))return;
                try{
                    if(!network.equals(cm.getActiveNetwork()))return;
                    NetworkCapabilities caps=cm.getNetworkCapabilities(network);
                    if(caps!=null&&caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                            &&caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                            &&!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
                        cm.reportNetworkConnectivity(network,true);
                }catch(RuntimeException unavailable){
                    TunnelService.log("无法请求系统重新验证当前网络");
                }
            });
        },"resolver-flush").start();
    }
}
