package net.droidlan;

import android.content.Context;
import android.net.*;
import android.os.Handler;
import android.os.Looper;
import java.io.*;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import static net.droidlan.HomeNetwork.State;

/** One watcher shared by the visible activity and the foreground tunnel service. */
final class HomeWatch {
    private static HomeWatch instance;
    static HomeWatch get(Context context){
        if(instance==null)instance=new HomeWatch(context.getApplicationContext());
        return instance;
    }
    private final Context app;
    private final ConnectivityManager cm;
    private final Handler main=new Handler(Looper.getMainLooper());
    private final Set<Runnable> listeners=new LinkedHashSet<>();
    private boolean wifiChanged;
    private final Runnable sample=()->scan(wifiChanged);
    private final ConnectivityManager.NetworkCallback wifi=new Events(),uplink=new Events();
    private int serial;
    private String selection="";
    private Link last;
    State state=State.OFF;
    boolean internet;
    String address="",network="",dnsScope="-";
    // Cleared whenever the monitored link changes. Only expose the latest completed match.
    HomeNetwork observed;
    static String warning(State value){
        if(value==State.CONFLICT)return "当前 Wi-Fi 与家庭网段重叠，请切换网络";
        if(value==State.UNKNOWN)return "网段重叠，无法核实家庭 Wi-Fi，请重新检测";
        return "";
    }
    private HomeWatch(Context ctx){
        app=ctx;cm=ctx.getSystemService(ConnectivityManager.class);
    }
    private final class Events extends ConnectivityManager.NetworkCallback {
        @Override public void onAvailable(Network n){schedule(this==wifi);}
        @Override public void onLost(Network n){schedule(this==wifi);}
        @Override public void onCapabilitiesChanged(Network n,NetworkCapabilities caps){schedule(this==wifi);}
        @Override public void onLinkPropertiesChanged(Network n,LinkProperties links){schedule(this==wifi);}
    }
    private void schedule(boolean recheck){
        // A network can keep the same Android network ID and IPv4 lease after an SSID change.
        wifiChanged|=recheck;
        if(!listeners.isEmpty()&&!main.hasCallbacks(sample))main.postDelayed(sample,550);
    }
    void listen(Runnable listener){
        if(!listeners.add(listener))return;
        if(listeners.size()==1){
            cm.registerNetworkCallback(new NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build(),wifi,main);
            cm.registerDefaultNetworkCallback(uplink,main);
        }
        scan(false);
    }
    void remove(Runnable listener){
        if(!listeners.remove(listener)||!listeners.isEmpty())return;
        cm.unregisterNetworkCallback(wifi);cm.unregisterNetworkCallback(uplink);
        main.removeCallbacks(sample);serial++;last=null;state=State.OFF;internet=false;
        address=network="";dnsScope="-";observed=null;wifiChanged=false;
    }
    void refresh(){scan(true);}
    Network uplinkNetwork(){return last==null?null:last.active;}
    boolean settled(){
        // A new callback may still be inside the debounce window when recovery is due.
        if(link().same(last)){
            if(!wifiChanged)return true;
            // A capabilities update may only be an RSSI change. A new SSID
            // cannot match home outside its saved subnet.
            Profile p=new Profile(app);
            if(!p.homeEnabled||p.home==null||!p.home.network.equals(network))return true;
        }
        scan(true);
        return false;
    }
    private void publish(State value){
        state=value;
        for(Runnable listener:new ArrayList<>(listeners))listener.run();
    }
    private void scan(boolean force){
        if(listeners.isEmpty())return;
        String id=Profile.selected(app);
        Link link=link();
        if(!force&&id.equals(selection)&&link.same(last))return;
        boolean recheckingHome=wifiChanged&&state==State.HOME&&id.equals(selection)
                &&last!=null&&Objects.equals(last.wifi,link.wifi);
        wifiChanged=false;
        int ticket=++serial;
        selection=id;last=link;internet=link.online;address=link.address;network=link.network;dnsScope=link.dnsScope;
        Profile p=new Profile(app,id);
        HomeNetwork saved=p.homeEnabled?p.home:null;
        String tunnel=TunnelService.subnet;
        if(tunnel.isEmpty()&&saved!=null)tunnel=p.prefs.getString("lastSubnet","");
        final String remote=tunnel;
        if(saved==null||!link.network.equals(saved.network)){
            observed=null;
            publish(HomePolicy.classify(saved,network,remote,null));
        }else{
            // Keep the last confirmed home screen during a same-WLAN roaming notification.
            if(!recheckingHome||!saved.matches(observed)){
                observed=null;
                publish(State.CHECKING);
            }
            probe(link,identity->{
                if(ticket!=serial||wifiChanged)return;
                if(!link.same(link())){scan(true);return;}
                observed=identity;
                publish(HomePolicy.classify(saved,network,remote,identity));
            });
        }
    }
    void capture(Consumer<HomeNetwork> done){
        Link now=link();
        probe(now,result->done.accept(now.same(link())?result:null));
    }
    private static final class Link {
        Network wifi,active;
        boolean online;
        String address="",network="",dnsScope="-";
        boolean same(Link other){
            return other!=null&&Objects.equals(wifi,other.wifi)&&Objects.equals(active,other.active)&&online==other.online
                    &&network.equals(other.network)&&address.equals(other.address)&&dnsScope.equals(other.dnsScope);
        }
    }
    // Link-local DNS addresses belong to a specific interface. Send only
    // these numeric addresses, never the configured search domains.
    static String dnsScope(LinkProperties lp){
        String device=lp==null?null:lp.getInterfaceName();
        if(device==null||!device.matches("[A-Za-z0-9_.-]{1,15}")||device.equals("lo"))return "-";
        Set<String> servers=new LinkedHashSet<>();
        for(InetAddress address:lp.getDnsServers()){
            if(!(address instanceof Inet6Address)||!address.isLinkLocalAddress())continue;
            String ip=address.getHostAddress().split("%",2)[0];
            if(ip.matches("[0-9a-fA-F:]+"))servers.add(ip);
            if(servers.size()==4)break;
        }
        return servers.isEmpty()?"-":device+" "+String.join(" ",servers);
    }
    private Link link(){
        Link result=new Link();
        Network active=cm.getActiveNetwork();
        result.active=active;
        if(active!=null)result.dnsScope=dnsScope(cm.getLinkProperties(active));
        NetworkCapabilities caps=cm.getNetworkCapabilities(active);
        result.online=caps!=null&&caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
        // A local-only Wi-Fi can still own the home subnet while cellular is the default.
        for(Network n:cm.getAllNetworks()){
            NetworkCapabilities c=cm.getNetworkCapabilities(n);
            if(c==null||!c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                    ||!c.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN))continue;
            LinkProperties lp=cm.getLinkProperties(n);
            if(lp==null)continue;
            for(LinkAddress a:lp.getLinkAddresses()){
                if(!(a.getAddress() instanceof Inet4Address)||a.getPrefixLength()==0)continue;
                result.wifi=n;
                result.address=a.getAddress().getHostAddress();
                result.network=HomeNetwork.prefix(result.address,a.getPrefixLength());
                break;
            }
            if(n.equals(active)&&n.equals(result.wifi))break;
        }
        return result;
    }
    private void probe(Link link,Consumer<HomeNetwork> done){
        if(link.network.isEmpty()){done.accept(null);return;}
        new Thread(()->{
            HomeNetwork identity=readWifi(link);
            main.post(()->done.accept(identity));
        },"home-wifi").start();
    }
    // No names, addresses or saved profile fields are interpolated into the root command.
    private HomeNetwork readWifi(Link link){
        Process child=null;
        try{
            child=new ProcessBuilder("su","-c",TunnelService.asset(app,"home-wifi.sh")).start();
            child.getOutputStream().close();
            if(!child.waitFor(8,TimeUnit.SECONDS)||child.exitValue()!=0)return null;
            try(BufferedReader reader=new BufferedReader(new InputStreamReader(child.getInputStream(),StandardCharsets.UTF_8))){
                StringBuilder output=new StringBuilder();String line;
                while((line=reader.readLine())!=null)output.append(line).append('\n');
                return HomeNetwork.parse(output.toString(),link.network);
            }
        }catch(IOException e){return null;}
        catch(InterruptedException e){Thread.currentThread().interrupt();return null;}
        finally{if(child!=null)child.destroy();}
    }
}
