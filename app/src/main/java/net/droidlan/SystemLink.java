package net.droidlan;

import android.content.Context;
import android.widget.LinearLayout;
import android.widget.Switch;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;

final class SystemLink {
    static final String VPN="disconnectVpnOnConnect",ICONS="statusIcons";
    private static final ExecutorService iconWorker=Executors.newSingleThreadExecutor();
    private static String apk;
    private static boolean enabled;
    private static volatile int desired;
    private static Pipe icons;
    private static int traffic;
    private static boolean iconUnavailable;

    static void settings(MainActivity a,LinearLayout body){
        a.sectionHeader(body,"系统联动",null,null);
        LinearLayout card=a.groupCard();
        Switch vpn=a.switchControl();vpn.setContentDescription("连接时断开系统 VPN");
        vpn.setChecked(Profile.index(a).getBoolean(VPN,false));
        vpn.setOnCheckedChangeListener((v,on)->Profile.index(a).edit().putBoolean(VPN,on).apply());
        a.groupedRow(card,false,"wg",a.ui.indigo,"连接时断开系统 VPN",
                "仅在主动连接时断开当前 VPN，断开隧道后不会自动恢复。始终开启的 VPN 不受影响。",vpn,vpn::toggle);
        Switch show=a.switchControl();show.setContentDescription("状态栏连接图标");
        show.setChecked(Profile.index(a).getBoolean(ICONS,true));
        show.setOnCheckedChangeListener((v,on)->{
            Profile.index(a).edit().putBoolean(ICONS,on).apply();attach(a);
        });
        a.groupedRow(card,true,"pulse",a.ui.teal,"状态栏连接图标",
                "专用热点开启后改用双波纹图标，左下为下载，右上为上传。每个方向达到 4 KB/s 才闪动，速率相差 4 倍及以上时只亮较快的箭头。",show,show::toggle);
        a.groupedRow(card,true,"vx",a.ui.primary,"添加「本机 DHCP」磁贴",
                "在快捷设置中开关本机完整隧道",null,()->LanTile.add(a,false));
        if(LocalApService.supported(a))a.groupedRow(card,true,"hotspot",a.ui.orange,"添加「热点 + 本机 DHCP」磁贴",
                "开启时连接本机并桥接热点，关闭时仅停止热点，保留本机 DHCP",null,()->LanTile.add(a,true));
        a.block(body,card);
    }

    static void attach(Context context){
        apk=context.getApplicationInfo().sourceDir;
        enabled=Profile.index(context).getBoolean(ICONS,true);
        refreshIcons();
    }
    static int flags(){
        LocalApService.Session s=LocalApService.session();
        return (TunnelService.wgReady&&!TunnelService.address.isEmpty()&&!TunnelService.sharedIsolated?1:0)
                |(s!=null&&s.active()?2:0);
    }
    static void traffic(int directions){
        traffic=directions;
        refreshIcons();
    }
    static void refreshIcons(){
        int state=enabled&&apk!=null?flags():0;
        if((state&1)==0)traffic=0;
        final int mask=state|(traffic<<2);
        if(desired==mask)return;
        desired=mask;
        String source=apk;
        iconWorker.execute(()->{
            if(desired!=mask)return;
            if(mask==0){closeIcons();iconUnavailable=false;return;}
            // An unsupported ROM must not trigger a new su command on every pulse.
            if(iconUnavailable)return;
            try{
                if(icons==null||!icons.process.isAlive()){
                    closeIcons();
                    icons=new Pipe(source,"icons");
                }
                icons.send(mask);
                if(!"OK".equals(icons.read(5000,()->desired==0)))throw new IOException();
            }catch(Exception unavailable){
                closeIcons();
                if(desired!=0){
                    iconUnavailable=true;
                    TunnelService.log("系统状态栏图标不可用，请查看前台通知");
                }
            }
        });
    }
    private static void closeIcons(){
        if(icons!=null){icons.close();icons=null;}
    }
    static String disconnectVpn(Context context,BooleanSupplier cancelled){
        try(Pipe pipe=new Pipe(context.getApplicationInfo().sourceDir,"vpn")){
            if(!"READY".equals(pipe.read(15000,cancelled))||cancelled.getAsBoolean())return "UNAVAILABLE";
            // Android assigns 100000 UIDs per user. Do not target other users or work profiles.
            pipe.send(android.os.Process.myUid()/100000);
            return pipe.read(5000,cancelled);
        }catch(Exception unavailable){return "UNAVAILABLE";}
    }
    private static final class Pipe implements AutoCloseable {
        final Process process;
        final BufferedReader output;
        final OutputStream input;
        Pipe(String apk,String mode)throws IOException{
            process=new ProcessBuilder("su","-c","IFS= read -r apk || exit 1\nexport CLASSPATH=\"$apk\"\n"
                    +"exec /system/bin/app_process /system/bin --nice-name=droidlan-system net.droidlan.RootSystem "+mode)
                    .redirectError(ProcessBuilder.Redirect.to(new File("/dev/null"))).start();
            output=new BufferedReader(new InputStreamReader(process.getInputStream(),StandardCharsets.US_ASCII));
            input=process.getOutputStream();
            try{input.write((apk+"\n").getBytes(StandardCharsets.UTF_8));input.flush();}
            catch(IOException e){close();throw e;}
        }
        void send(int value)throws IOException{
            input.write((value+"\n").getBytes(StandardCharsets.US_ASCII));input.flush();
        }
        String read(int timeout,BooleanSupplier cancelled)throws IOException,InterruptedException{
            long deadline=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(timeout);
            while(!output.ready()){
                if(cancelled.getAsBoolean()||System.nanoTime()>=deadline)throw new IOException();
                if(!process.isAlive())break;
                Thread.sleep(25);
            }
            return output.readLine();
        }
        @Override public void close(){
            try{input.close();}catch(IOException ignored){}
            try{if(!process.waitFor(2,TimeUnit.SECONDS))process.destroy();}
            catch(InterruptedException interrupted){process.destroy();Thread.currentThread().interrupt();}
            try{output.close();}catch(IOException ignored){}
        }
    }
}
