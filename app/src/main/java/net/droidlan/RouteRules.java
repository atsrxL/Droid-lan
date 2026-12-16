package net.droidlan;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.util.AtomicFile;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.*;
import javax.net.ssl.HttpsURLConnection;

/** Bundle offline lists and only replace each one after a complete, validated HTTPS download. */
final class RouteRules {
    static final String CN="chnroutes.txt", GFW="gfwlist.txt";
    private static final int LIMIT=2*1024*1024;
    private RouteRules(){}

    private static int ip4(String value){
        int n=0;
        for(String part:value.split("\\."))n=(n<<8)|Integer.parseInt(part);
        return n;
    }
    static String network(Profile p,Context ctx){
        String peer=p.v[4],local=p.v[3],bits=p.wizard(ctx).getString("saved11","");
        if(!Profile.ipv4(peer)||!Profile.ipv4(local))return "等待配置";
        if(!bits.matches("[1-9]|[12][0-9]|30"))return peer+"/32";
        int mask=-1<<(32-Integer.parseInt(bits)),base=ip4(peer)&mask;
        if(base!=(ip4(local)&mask))return peer+"/32";
        return (base>>>24)+"."+(base>>>16&255)+"."+(base>>>8&255)+"."+(base&255)+"/"+bits;
    }
    static boolean contains(String cidr,String address){
        String[] parts=cidr.split("/");
        int mask=-1<<(32-Integer.parseInt(parts[1]));
        return (ip4(parts[0])&mask)==(ip4(address)&mask);
    }
    private static LinkProperties link(Context ctx){
        ConnectivityManager cm=ctx.getSystemService(ConnectivityManager.class);
        return cm.getLinkProperties(cm.getActiveNetwork());
    }
    static boolean privateDnsActive(Context ctx){
        LinkProperties lp=link(ctx);
        return lp!=null&&lp.isPrivateDnsActive();
    }
    static String privateDns(Context ctx){
        LinkProperties lp=link(ctx);
        if(lp==null)return "无法确认系统私人 DNS 状态。";
        if(lp.isPrivateDnsActive())return "系统私人 DNS 已启用，可能绕过分流。";
        if(lp.getPrivateDnsServerName()!=null)return "系统已指定私人 DNS，当前未生效。";
        return "当前网络未检测到生效的系统私人 DNS。";
    }
    static String resolver(Context ctx,Profile p)throws IOException{
        if(!p.validDns())throw new IOException("请检查自定义 DNS 地址");
        LinkProperties lp=link(ctx);
        String dev=lp==null?null:lp.getInterfaceName();
        String server="-";
        if(dev==null||!dev.matches("[a-zA-Z0-9_.-]{1,15}")||dev.equals("dltap0")||dev.equals("dlwg0")||dev.equals("lo"))dev="-";
        else for(InetAddress dns:lp.getDnsServers()){
            if(dns.isLoopbackAddress()||dns.isAnyLocalAddress()||dns.isMulticastAddress())continue;
            String host=dns.getHostAddress();
            if(dns instanceof Inet4Address&&Profile.ipv4(host)){server=host;break;}
            if(dns instanceof Inet6Address&&server.equals("-")){
                int zone=host.indexOf('%');
                if(zone>=0)host=host.substring(0,zone);
                server=host+(dns.isLinkLocalAddress()?"%"+dev:"");
            }
        }
        String mode=p.dnsMode,custom="-";
        if(mode.equals("custom")){
            custom=p.customDns;
            if(p.customViaHome)mode="custom-home";
            else if(dev.equals("-"))throw new IOException("自定义 DNS 需要可用的本地网络接口");
            else if(custom.contains(":")&&InetAddress.getByName(custom).isLinkLocalAddress())custom+="%"+dev;
        }
        return server+" "+dev+" "+mode+" "+custom;
    }
    static String status(Context ctx){
        return "白名单  "+date(ctx,CN)+"     黑名单  "+date(ctx,GFW);
    }
    private static String date(Context ctx,String name){
        long stamp=new File(ctx.getFilesDir(),name).lastModified();
        return stamp==0?"内置":new SimpleDateFormat("MM-dd HH:mm",Locale.CHINA).format(new Date(stamp));
    }
    private static byte[] read(InputStream stream)throws IOException{
        try(InputStream in=stream;ByteArrayOutputStream out=new ByteArrayOutputStream()){
            byte[] b=new byte[8192];int n;
            while((n=in.read(b))!=-1){
                if(out.size()+n>LIMIT)throw new IOException("size");
                out.write(b,0,n);
            }
            return out.toByteArray();
        }
    }
    static boolean validRules(Context ctx,String name,byte[] data)throws IOException{
        // The same executable parses these bytes before installing routes. No su is needed here.
        File tool=new File(ctx.getApplicationInfo().nativeLibraryDir,"libdroute.so");
        Process check=new ProcessBuilder(tool.getPath(),"--check",CN.equals(name)?"white":"black").start();
        try{
            try(OutputStream out=check.getOutputStream()){out.write(data);}
            int status=check.waitFor();
            if(status==0)return true;
            if(status==1)return false; // parser rejected this list
            throw new IOException("rule checker unavailable");
        }catch(InterruptedException e){
            Thread.currentThread().interrupt();
            throw new InterruptedIOException();
        }finally{check.destroy();}
    }
    static synchronized String payload(Context ctx,String mode)throws IOException{
        if(!mode.equals("white")&&!mode.equals("black"))return "";
        String name=mode.equals("white")?CN:GFW;
        return Base64.getMimeEncoder(768,new byte[]{10}).encodeToString(current(ctx,name))+"\n.\n";
    }
    private static byte[] current(Context ctx,String name)throws IOException{
        byte[] bytes=null;
        try{
            bytes=read(new AtomicFile(new File(ctx.getFilesDir(),name)).openRead());
            if(!validRules(ctx,name,bytes))bytes=null;
        }catch(IOException unavailable){
            // If only the app-UID checker failed, the tunnel still checks the cached bytes.
        }
        return bytes==null?read(ctx.getAssets().open(name)):bytes;
    }
    static final class Update {
        final ArrayList<String> changed=new ArrayList<>(), failed=new ArrayList<>();
        String message(){
            if(!failed.isEmpty())return String.join("、",failed)+"更新失败，保留原规则";
            return changed.isEmpty()?"分流规则已是最新":"分流规则已更新";
        }
    }
    static Update update(Context ctx){
        Update result=new Update();
        for(String name:new String[]{CN,GFW}){
            try{
                String url=name.equals(CN)?"https://raw.githubusercontent.com/misakaio/chnroutes2/master/chnroutes.txt":
                        "https://raw.githubusercontent.com/gfwlist/gfwlist/master/gfwlist.txt";
                HttpsURLConnection conn=(HttpsURLConnection)new URL(url).openConnection();
                conn.setConnectTimeout(6000);conn.setReadTimeout(10000);conn.setInstanceFollowRedirects(false);
                byte[] bytes;
                try{
                    if(conn.getResponseCode()!=200)throw new IOException("HTTP");
                    bytes=read(conn.getInputStream());
                }finally{conn.disconnect();}
                if(name.equals(GFW))bytes=Base64.getDecoder().decode(new String(bytes,StandardCharsets.US_ASCII).replaceAll("\\s",""));
                if(!validRules(ctx,name,bytes))throw new IOException("invalid rules");
                if(install(ctx,name,bytes))result.changed.add(name.equals(CN)?"white":"black");
            }catch(Exception e){result.failed.add(name.equals(CN)?"白名单":"黑名单");}
        }
        return result;
    }
    static synchronized boolean install(Context ctx,String name,byte[] bytes)throws IOException{
        if(Arrays.equals(bytes,current(ctx,name)))return false;
        AtomicFile file=new AtomicFile(new File(ctx.getFilesDir(),name));
        FileOutputStream out=file.startWrite();
        try{out.write(bytes);file.finishWrite(out);}
        catch(IOException ex){file.failWrite(out);throw ex;}
        return true;
    }
}
