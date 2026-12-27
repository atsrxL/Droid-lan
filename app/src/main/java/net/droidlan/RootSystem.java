package net.droidlan;

import android.os.IBinder;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.lang.reflect.Method;

/** Entry point for the two optional system integrations. Runs only in app_process. */
public final class RootSystem {
    private static Object service(String name,Class<?> type)throws Exception{
        IBinder binder=(IBinder)Class.forName("android.os.ServiceManager")
                .getMethod("getService",String.class).invoke(null,name);
        if(binder==null||!type.getName().equals(binder.getInterfaceDescriptor()))throw new IOException();
        return Class.forName(type.getName()+"$Stub").getMethod("asInterface",IBinder.class).invoke(null,binder);
    }
    private static String disconnect(int user)throws Exception{
        Class<?> type=Class.forName("android.net.IVpnManager");
        Object vpn=service("vpn_management",type);
        Method config=type.getMethod("getVpnConfig",int.class);
        if(config.invoke(vpn,user)==null)return "NONE";
        if(type.getMethod("getAlwaysOnVpnPackage",int.class).invoke(vpn,user)!=null||
                (boolean)type.getMethod("isVpnLockdownEnabled",int.class).invoke(vpn,user))return "PROTECTED";
        // Match Android's disconnect operation. Never revoke authorization,
        // edit always-on/lockdown settings or force-stop another application.
        Object legacy=Class.forName("com.android.internal.net.VpnConfig").getField("LEGACY_VPN").get(null);
        if(!(boolean)type.getMethod("prepareVpn",String.class,String.class,int.class)
                .invoke(vpn,null,legacy,user))return "BLOCKED";
        for(int i=0;i<20;i++){
            if(config.invoke(vpn,user)==null)return "DISCONNECTED";
            Thread.sleep(100);
        }
        return "BLOCKED";
    }
    static int statusIcon(int flags){
        if(flags<=0||flags>15||flags>3&&(flags&1)==0)return 0;
        return TunnelRate.icon(flags>>2,(flags&2)!=0);
    }
    private static void icons(BufferedReader input,PrintStream reply)throws Exception{
        Class<?> type=Class.forName("com.android.internal.statusbar.IStatusBarService");
        Object bar=service("statusbar",type);
        Method add=type.getMethod("setIcon",String.class,String.class,int.class,int.class,String.class);
        Method remove=type.getMethod("removeIcon",String.class);
        String slot="net.droidlan.lease";
        int shown=0;
        try{
            // The two modes share one slot. Clear the separate slot used by older builds.
            remove.invoke(bar,"net.droidlan.ap");
            String line;
            while((line=input.readLine())!=null&&line.matches("[0-9]{1,2}")){
                int flags=Integer.parseInt(line);
                int id=statusIcon(flags);
                if(id==0)break;
                if(shown!=id){
                    String label=(flags&2)!=0?"Droid LAN 专用热点已开启":"Droid LAN 本机 DHCP 已连接";
                    add.invoke(bar,slot,"net.droidlan",id,0,label);
                    shown=id;
                }
                reply.println("OK");
            }
        }finally{
            // EOF also releases the slot on app process death.
            try{remove.invoke(bar,slot);}catch(ReflectiveOperationException ignored){}
        }
    }
    public static void main(String[] args){
        if(android.os.Process.myUid()!=0||args.length!=1)return;
        PrintStream out=new PrintStream(new FileOutputStream(FileDescriptor.out),true);
        try(BufferedReader input=new BufferedReader(new InputStreamReader(
                new FileInputStream(FileDescriptor.in),StandardCharsets.US_ASCII))){
            if("icons".equals(args[0]))icons(input,out);
            else if("vpn".equals(args[0])){
                out.println("READY");
                String user=input.readLine();
                if(user!=null&&user.matches("[0-9]{1,5}"))out.println(disconnect(Integer.parseInt(user)));
            }
        }catch(Exception|LinkageError unsupported){out.println("UNAVAILABLE");}
    }
}
